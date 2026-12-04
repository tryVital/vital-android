package io.tryvital.vitalhealthconnect

import com.squareup.moshi.JsonEncodingException
import io.tryvital.client.services.data.UserSDKHistoricalStageBeginBody
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.vitalhealthcore.records.UploadFailure
import io.tryvital.vitalhealthcore.workers.HistoricalFailureOutcome
import io.tryvital.vitalhealthcore.workers.HistoricalPull
import io.tryvital.vitalhealthcore.workers.HistoricalPullStorage
import io.tryvital.vitalhealthcore.workers.HistoricalPullTracker
import io.tryvital.vitalhealthcore.workers.HistoricalReadFailure
import io.tryvital.vitalhealthcore.ext.redactedStackTrace
import io.tryvital.vitalhealthcore.workers.HistoricalStageRegistrar
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class HistoricalPullTrackerTests {

    private class MemoryStorage : HistoricalPullStorage {
        val pulls = mutableMapOf<BackfillType, HistoricalPull>()
        override fun get(type: BackfillType) = pulls[type]
        override fun set(type: BackfillType, pull: HistoricalPull?) {
            if (pull == null) pulls.remove(type) else pulls[type] = pull
        }
    }

    private class FakeRegistrar(var respond: (UserSDKHistoricalStageBeginBody) -> String?) : HistoricalStageRegistrar {
        val calls = mutableListOf<UserSDKHistoricalStageBeginBody>()
        override suspend fun register(body: UserSDKHistoricalStageBeginBody): String? {
            calls += body
            return respond(body)
        }
    }

    private val type = BackfillType.HEARTRATE
    private val start = Instant.parse("2026-11-01T00:00:00Z")
    private val end = Instant.parse("2026-12-01T00:00:00Z")
    private val storage = MemoryStorage()
    private val registrar = FakeRegistrar { "pull-1" }
    private val tracker = HistoricalPullTracker(storage, registrar, VitalLogger.getOrCreate().apply { enabled = false })

    private fun conflict(errorType: String) =
        UploadFailure(409, """{"detail":"x","error_type":"$errorType"}""")

    @Test
    fun `registers with idempotency key and echoes pull ID`() = runBlocking {
        val pull = tracker.begin(type, start, end)

        assertEquals("pull-1", pull.pullId)
        val body = registrar.calls.single()
        assertEquals("heartrate", body.backfillType)
        assertEquals(start, body.rangeStart)
        assertEquals(end, body.rangeEnd)
        assertTrue(!body.idempotencyKey.isNullOrBlank())

        val chunk = tracker.chunkInfo(pull, isFinalChunk = true)
        assertEquals("pull-1", chunk.historicalPullId)
        assertTrue(chunk.isFinalChunk)
        assertNull("no skipped windows to report", chunk.skippedWindows)
    }

    @Test
    fun `untracked pull sends no pull metadata`() = runBlocking {
        registrar.respond = { null }
        val pull = tracker.begin(type, start, end)

        val chunk = tracker.chunkInfo(pull, isFinalChunk = true)
        assertNull(chunk.historicalPullId)
        assertNull(chunk.skippedWindows)
        assertTrue(chunk.isFinalChunk)
    }

    @Test
    fun `range is frozen across attempts while start is unchanged`() = runBlocking {
        tracker.begin(type, start, end)
        val again = tracker.begin(type, start, end.plusSeconds(3600))

        assertEquals(end, again.rangeEnd)
        assertEquals("registered once", 1, registrar.calls.size)
    }

    @Test
    fun `earlier start resets the pull`() = runBlocking {
        val first = tracker.begin(type, start, end)
        val second = tracker.begin(type, start.minusSeconds(86400), end)

        assertNotEquals(first.idempotencyKey, second.idempotencyKey)
        assertEquals(2, registrar.calls.size)
    }

    @Test
    fun `time zone change keeps the pull`() = runBlocking {
        val first = tracker.begin(type, start, end)
        val shifted = tracker.begin(type, start.minusSeconds(9 * 3600), end)

        assertEquals(first.idempotencyKey, shifted.idempotencyKey)
        assertEquals(start, shifted.rangeStart)
    }

    @Test
    fun `reset forgets all pulls`() = runBlocking {
        tracker.begin(type, start, end)
        tracker.begin(BackfillType.SLEEP, start, end)
        tracker.reset()

        assertNull(storage.get(type))
        assertNull(storage.get(BackfillType.SLEEP))
    }

    @Test
    fun `start past the stored range resets the pull`() = runBlocking {
        val first = tracker.begin(type, start, end)
        val second = tracker.begin(type, end, end.plusSeconds(86400))

        assertNotEquals(first.idempotencyKey, second.idempotencyKey)
    }

    @Test
    fun `start drifting forward keeps the pull and its failure count`() = runBlocking {
        val pull = tracker.begin(type, start, end)
        tracker.recordFailure(type, pull, UploadFailure(413, "too large"))

        val drifted = tracker.begin(type, start.plusSeconds(86400), end.plusSeconds(86400))
        assertEquals(pull.idempotencyKey, drifted.idempotencyKey)
        assertEquals(start, drifted.rangeStart)
        assertEquals(end, drifted.rangeEnd)
        assertEquals(1, drifted.irrecoverableFailures)
        assertEquals(1, registrar.calls.size)
    }

    @Test
    fun `deterministic registration rejection continues untracked`() = runBlocking {
        registrar.respond = { throw UploadFailure(400, "bad request") }
        val pull = tracker.begin(type, start, end)

        assertNull(pull.pullId)
        assertNull(tracker.chunkInfo(pull, isFinalChunk = true).historicalPullId)
    }

    @Test(expected = UploadFailure::class)
    fun `transient registration failure is thrown`(): Unit = runBlocking {
        registrar.respond = { throw UploadFailure(503, "unavailable") }
        tracker.begin(type, start, end)
    }

    @Test
    fun `close is dropped on coded 409 or after repeated irrecoverable failures`() = runBlocking {
        val pull = tracker.begin(type, start, end)

        assertTrue(tracker.recordCloseFailure(type, pull, conflict("sdk_historical_pull_superseded")))
        assertTrue("transient: retry", !tracker.recordCloseFailure(type, pull, UploadFailure(503, "")))

        repeat(HistoricalPullTracker.SKIP_THRESHOLD - 1) {
            assertTrue(!tracker.recordCloseFailure(type, storage.get(type)!!, UploadFailure(422, "bad time zone")))
        }
        assertTrue(tracker.recordCloseFailure(type, storage.get(type)!!, UploadFailure(422, "bad time zone")))
    }

    @Test
    fun `encoding error details do not include the payload`() = runBlocking {
        var pull = tracker.begin(type, start, end)
        val error = IllegalArgumentException(
            "Unable to convert SummaryPayload(data=[secret health data]) to RequestBody",
            JsonEncodingException("Numeric values must be finite, but was NaN"),
        )
        repeat(HistoricalPullTracker.SKIP_THRESHOLD) {
            tracker.recordFailure(type, pull, error)
            pull = storage.get(type)!!
        }

        val details = storage.get(type)!!.skippedWindows.single().errorDetails
        assertTrue(details, "secret" !in details)
        assertTrue(details, details.contains("Numeric values must be finite"))
    }

    @Test
    fun `coded 409 rotates key and re-registers, not counted`() = runBlocking {
        val pull = tracker.begin(type, start, end)

        val outcome = tracker.recordFailure(type, pull, conflict("sdk_historical_pull_superseded"))
        assertEquals(HistoricalFailureOutcome.Reregister, outcome)

        registrar.respond = { "pull-2" }
        val next = tracker.begin(type, start, end)
        assertEquals("pull-2", next.pullId)
        assertNotEquals(pull.idempotencyKey, next.idempotencyKey)
        assertEquals(0, next.irrecoverableFailures)
    }

    @Test
    fun `idempotency conflict at registration retries once with a new key`() = runBlocking {
        var first = true
        registrar.respond = {
            if (first) { first = false; throw conflict("idempotency_key_conflicted") }
            "pull-3"
        }

        val pull = tracker.begin(type, start, end)
        assertEquals("pull-3", pull.pullId)
        assertEquals(2, registrar.calls.size)
        assertNotEquals(registrar.calls[0].idempotencyKey, registrar.calls[1].idempotencyKey)
    }

    @Test
    fun `other 409 and transient errors are recoverable and not counted`() = runBlocking {
        val pull = tracker.begin(type, start, end)

        assertEquals(HistoricalFailureOutcome.Recoverable, tracker.recordFailure(type, pull, UploadFailure(409, "{}")))
        assertEquals(HistoricalFailureOutcome.Recoverable, tracker.recordFailure(type, pull, UploadFailure(503, "")))
        assertEquals(HistoricalFailureOutcome.Recoverable, tracker.recordFailure(type, pull, java.io.IOException("offline")))
        assertEquals(0, storage.get(type)!!.irrecoverableFailures)
    }

    @Test
    fun `third irrecoverable failure skips the window and reports it on the final chunk`() = runBlocking {
        var pull = tracker.begin(type, start, end)

        assertEquals(HistoricalFailureOutcome.Counted(1), tracker.recordFailure(type, pull, UploadFailure(413, "too large")))
        pull = tracker.begin(type, start, end)
        assertEquals(HistoricalFailureOutcome.Counted(2), tracker.recordFailure(type, pull, UploadFailure(413, "too large")))
        pull = tracker.begin(type, start, end)
        assertEquals(HistoricalFailureOutcome.Skip, tracker.recordFailure(type, pull, UploadFailure(413, "too large")))

        val closing = tracker.begin(type, start, end)
        assertTrue(closing.closePending)

        val chunk = tracker.closeChunkInfo(closing)
        assertTrue(chunk.isFinalChunk)
        assertEquals("pull-1", chunk.historicalPullId)
        val skipped = chunk.skippedWindows!!.single()
        assertEquals("http_413", skipped.errorType)
        assertEquals(start, skipped.startDate)
        assertEquals(end, skipped.endDate)

        tracker.complete(type)
        assertNull(storage.get(type))
    }

    @Test
    fun `encoding errors are irrecoverable`() = runBlocking {
        val pull = tracker.begin(type, start, end)
        val wrapped = IllegalArgumentException("Unable to convert X to RequestBody", JsonEncodingException("bad"))

        assertEquals(HistoricalFailureOutcome.Counted(1), tracker.recordFailure(type, pull, wrapped))
    }

    @Test
    fun `invalid read requests are irrecoverable as sdk_read_error`() = runBlocking {
        var pull = tracker.begin(type, start, end)
        repeat(HistoricalPullTracker.SKIP_THRESHOLD) {
            tracker.recordFailure(type, pull, HistoricalReadFailure(IllegalArgumentException("bad range")))
            pull = storage.get(type)!!
        }

        assertEquals("sdk_read_error", storage.get(type)!!.skippedWindows.single().errorType)
    }

    @Test
    fun `repeated supersession continues untracked without re-registering`() = runBlocking {
        repeat(HistoricalPullTracker.SKIP_THRESHOLD) {
            val pull = tracker.begin(type, start, end)
            assertEquals(HistoricalFailureOutcome.Reregister, tracker.recordFailure(type, pull, conflict("sdk_historical_pull_superseded")))
        }
        val calls = registrar.calls.size

        val pull = tracker.begin(type, start, end)
        assertTrue(pull.untracked)
        assertNull(pull.pullId)
        assertNull(tracker.chunkInfo(pull, isFinalChunk = true).historicalPullId)
        assertEquals("no more registrations", calls, registrar.calls.size)
        assertEquals("range stays frozen", start, pull.rangeStart)
    }

    @Test
    fun `untracked pull superseded by another pull is skipped, not looped`() = runBlocking {
        repeat(HistoricalPullTracker.SKIP_THRESHOLD) {
            tracker.recordFailure(type, tracker.begin(type, start, end), conflict("sdk_historical_pull_superseded"))
        }
        assertTrue(tracker.begin(type, start, end).untracked)

        // Another pull holds the resource, so untracked uploads keep getting coded 409s.
        assertEquals(HistoricalFailureOutcome.Counted(1), tracker.recordFailure(type, tracker.begin(type, start, end), conflict("sdk_historical_pull_superseded")))
        assertEquals(HistoricalFailureOutcome.Counted(2), tracker.recordFailure(type, tracker.begin(type, start, end), conflict("sdk_historical_pull_superseded")))
        assertEquals(HistoricalFailureOutcome.Skip, tracker.recordFailure(type, tracker.begin(type, start, end), conflict("sdk_historical_pull_superseded")))

        val closing = tracker.begin(type, start, end)
        assertTrue(closing.closePending)
        assertTrue(closing.skippedWindows.isEmpty())
        assertNull(tracker.closeChunkInfo(closing).skippedWindows)
        // The close then hits the same coded 409, and is dropped.
        assertTrue(tracker.recordCloseFailure(type, closing, conflict("sdk_historical_pull_superseded")))
    }

    @Test
    fun `rejected registration is not retried for the pull`() = runBlocking {
        registrar.respond = { throw UploadFailure(400, "bad request") }
        tracker.begin(type, start, end)
        tracker.begin(type, start, end)

        assertEquals(1, registrar.calls.size)
    }

    @Test
    fun `uncoded 409 on close counts towards dropping it`() = runBlocking {
        val pull = tracker.begin(type, start, end)
        repeat(HistoricalPullTracker.SKIP_THRESHOLD - 1) {
            assertTrue(!tracker.recordCloseFailure(type, storage.get(type)!!, UploadFailure(409, "{}")))
        }
        assertTrue(tracker.recordCloseFailure(type, storage.get(type)!!, UploadFailure(409, "{}")))
    }

    @Test
    fun `redacted stack trace hides payloads`() {
        val error = RuntimeException(
            "wrapper",
            IllegalArgumentException("Unable to convert SummaryPayload(data=[secret\nhealth data]) to RequestBody"),
        )
        val trace = error.redactedStackTrace()

        assertTrue(trace, "secret" !in trace)
        assertTrue(trace, trace.contains("Unable to convert <redacted> to RequestBody"))
        assertTrue(trace, trace.contains("wrapper"))
    }

    @Test
    fun `untracked pull never reports skipped windows`() = runBlocking {
        registrar.respond = { null }
        repeat(HistoricalPullTracker.SKIP_THRESHOLD) {
            tracker.recordFailure(type, tracker.begin(type, start, end), UploadFailure(400, "bad"))
        }

        val closing = tracker.begin(type, start, end)
        assertTrue(closing.closePending)
        assertNull(tracker.closeChunkInfo(closing).skippedWindows)
    }

    @Test
    fun `error details are truncated to 1024 code points`() = runBlocking {
        var pull = tracker.begin(type, start, end)
        repeat(HistoricalPullTracker.SKIP_THRESHOLD) {
            tracker.recordFailure(type, pull, UploadFailure(422, "😀".repeat(2000)))
            pull = storage.get(type)!!
        }

        val details = storage.get(type)!!.skippedWindows.single().errorDetails
        assertEquals(1024, details.codePointCount(0, details.length))
    }
}
