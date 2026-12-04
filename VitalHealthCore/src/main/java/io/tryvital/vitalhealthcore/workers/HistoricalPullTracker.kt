package io.tryvital.vitalhealthcore.workers

import android.content.SharedPreferences
import com.squareup.moshi.JsonClass
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.Moshi
import io.tryvital.client.services.data.SDKSkippedWindow
import io.tryvital.client.services.data.UploadChunkInfo
import io.tryvital.client.services.data.UserSDKHistoricalStageBeginBody
import io.tryvital.client.utils.InstantJsonAdapter
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.vitalhealthcore.records.UploadFailure
import java.time.Instant
import java.util.UUID

/**
 * A historical stage of one backfill type, optionally tracked by the backend as a "historical pull".
 *
 * Android histories are at most 30 days, i.e., a single window covering [rangeStart, rangeEnd).
 * So the whole stage is one window: it ends either with a successful final upload, or by being
 * skipped after repeated irrecoverable failures.
 */
@JsonClass(generateAdapter = true)
data class HistoricalPull(
    /** Frozen for the lifetime of the pull. Sent as the historical `start_date` / `end_date`. */
    val rangeStart: Instant,
    val rangeEnd: Instant,
    val idempotencyKey: String,
    /** `null` until registered, or when the backend does not track the pull. */
    val pullId: String? = null,
    val skippedWindows: List<SDKSkippedWindow> = emptyList(),
    /** Irrecoverable failures of the (single) window. Recoverable failures in between do not reset it. */
    val irrecoverableFailures: Int = 0,
    /** The window has been skipped; only the empty final ("close") upload remains. */
    val closePending: Boolean = false,
)

interface HistoricalPullStorage {
    fun get(type: BackfillType): HistoricalPull?
    fun set(type: BackfillType, pull: HistoricalPull?)
}

/**
 * `POST sdk_start_historical_stage`. Returns the pull ID, or `null` if the backend does not track
 * the pull (older backend, or this SDK version is not opted in). Throws [UploadFailure] on errors.
 */
fun interface HistoricalStageRegistrar {
    suspend fun register(body: UserSDKHistoricalStageBeginBody): String?
}

/**
 * The health data store rejected a historical read as invalid, e.g. Health Connect's
 * `IllegalArgumentException` or Samsung Health's `InvalidRequestException`. Such failures repeat on
 * every retry, so they count towards skipping the window (reported as `sdk_read_error`).
 *
 * Transient read failures (service unavailable, rate limits, etc) must not be wrapped in this.
 */
class HistoricalReadFailure(cause: Throwable) : Exception(cause.message, cause)

sealed class HistoricalFailureOutcome {
    /** Transient (offline, 5xx, auth, read failure, etc). Retry later; not counted. */
    object Recoverable : HistoricalFailureOutcome()

    /** The pull was superseded or not registered. Re-registered with a new key before the next attempt; not counted. */
    object Reregister : HistoricalFailureOutcome()

    /** Irrecoverable, but below the skip threshold. Retry later. */
    data class Counted(val failures: Int) : HistoricalFailureOutcome()

    /**
     * The window is skipped. The caller should send an empty final upload with
     * [HistoricalPullTracker.closeChunkInfo], then [HistoricalPullTracker.complete] the stage.
     */
    object Skip : HistoricalFailureOutcome()
}

/**
 * Client side of SDK historical progress (vital-mono#21206), mirroring vital-ios#375 for a
 * single-window history.
 *
 * - Registers the stage via [HistoricalStageRegistrar] with an idempotency key, and echoes the
 *   returned pull ID on every historical upload. Registration failures are recoverable: like any
 *   setup failure, they say nothing about the window's data, so they never count towards skipping.
 * - Coded 409s (pull superseded, stage not registered, idempotency key conflict) rotate the key, so
 *   the next attempt re-registers, and the latest registration wins. They are not counted.
 * - The same window failing irrecoverably (HTTP 400/413/422, payload encoding, or
 *   [HistoricalReadFailure]) [SKIP_THRESHOLD] times is skipped, and reported in
 *   `skipped_windows` on the final upload (only for a tracked pull).
 *
 * When the backend returns no pull ID, uploads carry no pull metadata, i.e., the legacy behavior,
 * and the next attempt registers again. A skipped untracked window is still closed, without
 * `skipped_windows`, which the backend accepts only for a tracked pull.
 */
class HistoricalPullTracker(
    private val storage: HistoricalPullStorage,
    private val registrar: HistoricalStageRegistrar,
    private val logger: VitalLogger = VitalLogger.getOrCreate(),
) {
    /**
     * Load the pull of [type], or start a new one. Registers it with the backend if needed.
     *
     * The stored pull and its frozen range are reused while the proposed [rangeStart] stays within
     * the stored range. The proposed start can drift forward day by day (it is derived from the
     * sync state anchor, which moves for users with ingestion bounds), and backward by a few hours
     * when the device time zone changes; neither may discard the pull's failure count, skipped
     * windows or pending close. A start a day or more before the stored range, or past its end,
     * means the history domain was reset (e.g. the team now backfills more days): the old pull and
     * its skips are discarded.
     *
     * @throws UploadFailure if registration fails recoverably (e.g. offline, 5xx).
     */
    suspend fun begin(type: BackfillType, rangeStart: Instant, rangeEnd: Instant): HistoricalPull {
        var pull = storage.get(type)
            ?.takeIf { !rangeStart.isBefore(it.rangeStart.minus(BACKWARD_DRIFT_TOLERANCE)) && rangeStart.isBefore(it.rangeEnd) }
            ?: HistoricalPull(rangeStart, rangeEnd, newIdempotencyKey()).also { storage.set(type, it) }

        // A skipped window registers too, so that its close reports the skip to the backend.
        if (pull.pullId == null) {
            pull = register(type, pull)
        }

        return pull
    }

    private suspend fun register(type: BackfillType, pull: HistoricalPull): HistoricalPull {
        var current = pull

        for (attempt in 0..1) {
            try {
                val pullId = registrar.register(
                    UserSDKHistoricalStageBeginBody(
                        rangeStart = current.rangeStart,
                        rangeEnd = current.rangeEnd,
                        backfillType = type.jsonName,
                        idempotencyKey = current.idempotencyKey,
                    )
                )

                current = current.copy(pullId = pullId)
                storage.set(type, current)
                logger.info { "HistoricalPull($type): registered; pullId=$pullId" }
                return current

            } catch (failure: UploadFailure) {
                if (failure.isCodedConflict) {
                    // Rotate the key, so that neither this retry nor the next attempt reuses it.
                    current = current.copy(idempotencyKey = newIdempotencyKey(), pullId = null)
                    storage.set(type, current)
                    if (attempt == 0) continue
                }

                throw failure
            }
        }

        error("unreachable")
    }

    /** Metadata for a historical upload of [pull]. */
    fun chunkInfo(pull: HistoricalPull, isFinalChunk: Boolean): UploadChunkInfo = UploadChunkInfo(
        isFinalChunk = isFinalChunk,
        historicalPullId = pull.pullId,
        skippedWindows = if (isFinalChunk && pull.pullId != null) pull.skippedWindows.takeIf { it.isNotEmpty() } else null,
    )

    /** Metadata for the empty final upload that closes a skipped window. */
    fun closeChunkInfo(pull: HistoricalPull): UploadChunkInfo = chunkInfo(pull, isFinalChunk = true)

    /** The final historical upload succeeded, or the stage was otherwise closed. */
    fun complete(type: BackfillType) {
        storage.set(type, null)
    }

    /** Forget all pulls, e.g. when the sync progress is reset on disconnect. */
    fun reset() {
        BackfillType.values().forEach { storage.set(it, null) }
    }

    /**
     * The close upload of a skipped window failed. The close is retried on the next sync, and only
     * the close: the window is never read again. A coded 409 means the backend no longer accepts
     * the pull, so the next attempt registers a new one with a new key.
     */
    fun recordCloseFailure(type: BackfillType, pull: HistoricalPull, failure: UploadFailure) {
        if (failure.isCodedConflict) {
            logger.info { "HistoricalPull($type): close rejected: ${failure.errorType}; will re-register" }
            storage.set(type, pull.copy(idempotencyKey = newIdempotencyKey(), pullId = null))
        }
    }

    /**
     * Classify a failed historical attempt of [pull], and update its state.
     *
     * Must not be called for cancellation (e.g. the shortService FGS deadline): a cancelled
     * attempt never counts as a failure.
     */
    fun recordFailure(type: BackfillType, pull: HistoricalPull, error: Throwable): HistoricalFailureOutcome {
        val failure = error.findUploadFailure()

        if (failure != null && failure.isCodedConflict) {
            // e.g. another install registered a newer pull. Registering again supersedes it.
            storage.set(type, pull.copy(idempotencyKey = newIdempotencyKey(), pullId = null))
            logger.info { "HistoricalPull($type): ${failure.errorType}; will re-register" }
            return HistoricalFailureOutcome.Reregister
        }

        val errorType = when {
            failure != null && failure.statusCode in irrecoverableStatusCodes -> "http_${failure.statusCode}"
            error.isEncodingError() -> "encoding"
            generateSequence(error) { it.cause }.any { it is HistoricalReadFailure } -> "sdk_read_error"
            else -> return HistoricalFailureOutcome.Recoverable
        }

        val failures = pull.irrecoverableFailures + 1
        if (failures < SKIP_THRESHOLD) {
            storage.set(type, pull.copy(irrecoverableFailures = failures))
            return HistoricalFailureOutcome.Counted(failures)
        }

        val skipped = SDKSkippedWindow(
            startDate = pull.rangeStart,
            endDate = pull.rangeEnd,
            errorType = errorType,
            errorDetails = (failure?.body ?: error.describeWithoutPayload()).truncateCodePoints(1024),
        )

        storage.set(
            type,
            pull.copy(
                // Recorded even while untracked: the close registers again, and reports it if tracked.
                skippedWindows = (pull.skippedWindows + skipped).distinctBy { Triple(it.startDate, it.endDate, it.errorType) },
                irrecoverableFailures = 0,
                closePending = true,
            )
        )
        logger.info { "HistoricalPull($type): skipping window after $failures failures ($errorType)" }
        return HistoricalFailureOutcome.Skip
    }

    companion object {
        const val SKIP_THRESHOLD = 3

        /** Below a day, so that backfilling one more day still resets the pull. */
        private val BACKWARD_DRIFT_TOLERANCE: java.time.Duration = java.time.Duration.ofHours(23)

        private val irrecoverableStatusCodes = setOf(400, 413, 422)

        private fun newIdempotencyKey() = UUID.randomUUID().toString()
    }
}

private val BackfillType.jsonName: String
    get() = BackfillType::class.java.getField(name).getAnnotation(com.squareup.moshi.Json::class.java)?.name ?: name.lowercase()

/** Pull superseded, stage not registered, or idempotency key conflict: register again with a new key. */
private val UploadFailure.isCodedConflict: Boolean
    get() = statusCode == 409 && errorType in reregisterErrorTypes

private val reregisterErrorTypes = setOf(
    "sdk_historical_pull_superseded",
    "sdk_historical_stage_not_registered",
    "idempotency_key_conflicted",
)

/**
 * The innermost cause's type and message. Retrofit's converter error message embeds the payload's
 * `toString()`, i.e. health data, which must not end up in `error_details` or the logs.
 */
private fun Throwable.describeWithoutPayload(): String {
    val root = generateSequence(this) { it.cause }.last()
    return "${root::class.java.simpleName}: ${root.message?.takeUnless { it.startsWith("Unable to convert") } ?: ""}"
}

private fun Throwable.findUploadFailure(): UploadFailure? =
    generateSequence(this) { it.cause }.filterIsInstance<UploadFailure>().firstOrNull()

/**
 * The upload payload could not be encoded, e.g. a non-finite number. Retrofit wraps converter
 * failures in an [IllegalArgumentException] ("Unable to convert ... to RequestBody").
 */
private fun Throwable.isEncodingError(): Boolean = generateSequence(this) { it.cause }.any {
    it is JsonEncodingException || it is JsonDataException ||
        (it is IllegalArgumentException && (
            it.message?.startsWith("Unable to convert") == true ||
                it.message?.startsWith("Numeric values must be finite") == true
            ))
}

private fun String.truncateCodePoints(max: Int): String =
    if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max))

/**
 * [HistoricalPullStorage] in the SDK's [SharedPreferences], which are cleared on sign-out.
 */
class SharedPreferencesHistoricalPullStorage(
    private val preferences: SharedPreferences,
    private val keyPrefix: String,
) : HistoricalPullStorage {
    override fun get(type: BackfillType): HistoricalPull? = try {
        preferences.getString(key(type), null)?.let(adapter::fromJson)
    } catch (exc: Exception) {
        VitalLogger.getOrCreate().exception(exc) { "HistoricalPull($type): failed to decode" }
        null
    }

    override fun set(type: BackfillType, pull: HistoricalPull?) {
        preferences.edit()
            .putString(key(type), pull?.let(adapter::toJson))
            .apply()
    }

    private fun key(type: BackfillType) = "$keyPrefix.historical_pull.${type.name}"

    companion object {
        private val adapter by lazy {
            Moshi.Builder()
                .add(Instant::class.java, InstantJsonAdapter)
                .build()
                .adapter(HistoricalPull::class.java)
        }
    }
}
