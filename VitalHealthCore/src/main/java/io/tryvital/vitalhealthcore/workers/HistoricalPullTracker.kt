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
    /** Consecutive irrecoverable failures of the close upload. */
    val closeFailures: Int = 0,
    /** Re-registrations caused by coded 409s on uploads. */
    val reregistrations: Int = 0,
    /**
     * Gave up on tracking this pull: registration was rejected, or uploads kept being superseded.
     * Uploads carry no pull metadata, and registration is not retried for this pull.
     */
    val untracked: Boolean = false,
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

    /** The pull was superseded or not registered. Re-registered before the next attempt; not counted. */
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
 *   returned pull ID on every historical upload.
 * - Coded 409s (pull superseded, stage not registered, idempotency key conflict) rotate the key, so
 *   the next attempt re-registers. They are not counted as failures.
 * - The same window failing irrecoverably (HTTP 400/413/422, payload encoding, or
 *   [HistoricalReadFailure]) [SKIP_THRESHOLD] times is skipped, and reported in
 *   `skipped_windows` on the final upload (only for a tracked pull).
 *
 * When the backend returns no pull ID, uploads carry no pull metadata, i.e., the legacy behavior.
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

        if (pull.pullId == null && !pull.closePending && !pull.untracked) {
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
                if (attempt == 0 && failure.statusCode == 409 && failure.errorType in reregisterErrorTypes) {
                    current = current.copy(idempotencyKey = newIdempotencyKey(), pullId = null)
                    storage.set(type, current)
                    continue
                }

                if (failure.isDeterministicClientError) {
                    // Registration would fail the same way on every retry. Rather than stalling the
                    // historical stage (which never needed registration before), continue untracked.
                    logger.info { "HistoricalPull($type): registration rejected (${failure.statusCode}); continuing untracked" }
                    current = current.copy(untracked = true)
                    storage.set(type, current)
                    return current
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
     * The close upload of a skipped window failed.
     *
     * @return `true` if the close should be dropped: the pull is gone (coded 409), or the close
     * failed irrecoverably [SKIP_THRESHOLD] times (e.g. the backend rejects the time zone). The
     * caller then moves on to the incremental stage without it. `false`: retry the close later.
     */
    fun recordCloseFailure(type: BackfillType, pull: HistoricalPull, failure: UploadFailure): Boolean {
        if (failure.statusCode == 409 && failure.errorType in reregisterErrorTypes) {
            logger.info { "HistoricalPull($type): dropping close: ${failure.errorType}" }
            return true
        }

        // An uncoded 409 is counted too: the close carries no data, so retrying it indefinitely
        // cannot help.
        if (failure.statusCode !in irrecoverableStatusCodes && failure.statusCode != 409) {
            return false
        }

        val failures = pull.closeFailures + 1
        if (failures >= SKIP_THRESHOLD) {
            logger.info { "HistoricalPull($type): dropping close after $failures failures (${failure.statusCode})" }
            return true
        }

        storage.set(type, pull.copy(closeFailures = failures))
        return false
    }

    /**
     * Classify a failed historical attempt of [pull], and update its state.
     *
     * Must not be called for cancellation (e.g. the shortService FGS deadline): a cancelled
     * attempt never counts as a failure.
     */
    fun recordFailure(type: BackfillType, pull: HistoricalPull, error: Throwable): HistoricalFailureOutcome {
        val failure = error.findUploadFailure()

        val isCodedConflict = failure != null && failure.statusCode == 409 && failure.errorType in reregisterErrorTypes

        if (isCodedConflict && !pull.untracked) {
            val reregistrations = pull.reregistrations + 1

            if (reregistrations >= SKIP_THRESHOLD) {
                // Bound the loop of "superseded -> re-register -> superseded". Continue untracked:
                // uploads report the frozen range without a pull ID. The backend accepts that only
                // while our range matches the pull it holds for the resource; if another pull
                // (e.g. from another device) holds it, the coded 409s now count towards skipping.
                storage.set(type, pull.copy(pullId = null, untracked = true, reregistrations = reregistrations))
                logger.info { "HistoricalPull($type): ${failure.errorType} $reregistrations times; continuing untracked" }
            } else {
                storage.set(type, pull.copy(idempotencyKey = newIdempotencyKey(), pullId = null, reregistrations = reregistrations))
                logger.info { "HistoricalPull($type): ${failure.errorType}; will re-register" }
            }
            return HistoricalFailureOutcome.Reregister
        }

        val errorType = when {
            // Only for an untracked pull, which never reports skipped windows; the value is not sent.
            isCodedConflict -> "http_409"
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
                skippedWindows = if (pull.untracked) pull.skippedWindows else
                    (pull.skippedWindows + skipped).distinctBy { Triple(it.startDate, it.endDate, it.errorType) },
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

        private val reregisterErrorTypes = setOf(
            "sdk_historical_pull_superseded",
            "sdk_historical_stage_not_registered",
            "idempotency_key_conflicted",
        )

        private fun newIdempotencyKey() = UUID.randomUUID().toString()
    }
}

private val BackfillType.jsonName: String
    get() = BackfillType::class.java.getField(name).getAnnotation(com.squareup.moshi.Json::class.java)?.name ?: name.lowercase()

/**
 * 4xx responses that repeat on every retry. Excludes auth (401/403), timeouts (408),
 * conflicts (409, handled separately) and rate limiting (429).
 */
private val UploadFailure.isDeterministicClientError: Boolean
    get() = statusCode in 400..499 && statusCode !in setOf(401, 403, 408, 409, 429)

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
