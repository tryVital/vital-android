package io.tryvital.vitalhealthconnect

import io.tryvital.vitalhealthcore.model.VitalResource
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SyncContextTag
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SyncProgressRecordTests {

    private val resource = SyncProgress.Resource()
    private val t0 = Instant.parse("2026-12-01T00:00:00Z")

    private fun daily(start: Instant) = SyncProgress.SyncID(VitalResource.HeartRate, start, emptySet())
    private fun historical(start: Instant) =
        SyncProgress.SyncID(VitalResource.HeartRate, start, setOf(SyncContextTag.historicalStage))

    private fun SyncProgress.Resource.record(id: SyncProgress.SyncID, status: SyncStatus, at: Instant = t0) =
        recordSync(id, status, id.tags, at)

    @Test
    fun `interleaved lanes update their own syncs`() {
        val d = daily(t0)
        val h = historical(t0.plusMillis(1))

        resource.record(h, SyncStatus.started)
        resource.record(d, SyncStatus.started)
        resource.record(h, SyncStatus.uploadedChunk)
        resource.record(d, SyncStatus.completed, at = t0.plusSeconds(5))

        assertEquals(2, resource.syncs.size)
        assertEquals(listOf(SyncStatus.started, SyncStatus.uploadedChunk), resource.latestHistoricalSync!!.statuses.map { it.type })
        assertEquals(listOf(SyncStatus.started, SyncStatus.completed), resource.latestDailySync!!.statuses.map { it.type })
        assertSame("ordered by last update", resource.latestDailySync, resource.latestSync)
    }

    @Test
    fun `lanes with the same start stay separate`() {
        resource.record(daily(t0), SyncStatus.started)
        resource.record(historical(t0), SyncStatus.started)
        resource.record(daily(t0), SyncStatus.completed)

        assertEquals(2, resource.syncs.size)
        assertEquals(SyncStatus.started, resource.latestHistoricalSync!!.lastStatus)
        assertEquals(SyncStatus.completed, resource.latestDailySync!!.lastStatus)
    }

    @Test
    fun `daily syncs never purge historical ones`() {
        repeat(3) { resource.record(historical(t0.plusSeconds(it.toLong())), SyncStatus.error) }
        repeat(200) { resource.record(daily(t0.plusSeconds(100L + it)), SyncStatus.completed) }

        assertEquals(3, resource.syncs.count { it.isHistorical })
        assertEquals(SyncProgress.Resource.MAX_DAILY_SYNCS + 1, resource.syncs.count { !it.isHistorical })
    }

    @Test
    fun `historical syncs have their own cap`() {
        repeat(30) { resource.record(historical(t0.plusSeconds(it.toLong())), SyncStatus.error) }

        assertEquals(SyncProgress.Resource.MAX_HISTORICAL_SYNCS + 1, resource.syncs.size)
        assertEquals("oldest evicted first", t0.plusSeconds(29), resource.latestHistoricalSync!!.start)
        assertEquals(t0.plusSeconds(19), resource.syncs.first().start)
    }

    @Test
    fun `statuses are pruned to the first and the latest`() {
        val h = historical(t0)
        resource.record(h, SyncStatus.started)
        repeat(300) { resource.record(h, SyncStatus.uploadedChunk) }
        resource.record(h, SyncStatus.completed)

        val statuses = resource.syncs.single().statuses
        assertEquals(SyncProgress.Resource.MAX_STATUSES_PER_SYNC + 1, statuses.size)
        assertEquals(SyncStatus.started, statuses.first().type)
        assertEquals(SyncStatus.completed, statuses.last().type)
    }

    @Test
    fun `started clears the end`() {
        val d = daily(t0)
        resource.record(d, SyncStatus.started)
        resource.record(d, SyncStatus.completed, at = t0.plusSeconds(1))
        assertTrue(resource.syncs.single().end != null)

        resource.record(d, SyncStatus.started, at = t0.plusSeconds(2))
        assertNull(resource.syncs.single().end)
    }

    @Test
    fun `latest daily sync falls back to the latest sync`() {
        resource.record(historical(t0), SyncStatus.started)
        assertSame(resource.latestSync, resource.latestDailySync)
    }
}
