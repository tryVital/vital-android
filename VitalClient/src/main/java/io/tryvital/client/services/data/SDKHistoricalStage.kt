package io.tryvital.client.services.data

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import java.time.Instant

/**
 * Body of `POST /user/{user_id}/sdk_start_historical_stage/{provider}`.
 *
 * With an [idempotencyKey], a backend that supports SDK historical progress registers a tracked
 * historical pull, and returns its ID. The same key returns the same pull.
 */
// @VitalPrivateApi
@JsonClass(generateAdapter = true)
data class UserSDKHistoricalStageBeginBody(
    @Json(name = "range_start")
    val rangeStart: Instant,
    @Json(name = "range_end")
    val rangeEnd: Instant,
    /** JSON name of the backfill type, e.g. `heartrate`. */
    @Json(name = "backfill_type")
    val backfillType: String,
    @Json(name = "idempotency_key")
    val idempotencyKey: String?,
)

// @VitalPrivateApi
@JsonClass(generateAdapter = true)
data class UserSDKHistoricalStageBeginResponse(
    @Json(name = "historical_pull_id")
    val historicalPullId: String?,
)

/**
 * A historical window the SDK skipped after repeated irrecoverable upload failures.
 *
 * [errorType] must be one of the values the backend accepts:
 * `http_400`, `http_413`, `http_422`, `encoding` or `sdk_read_error`.
 */
// @VitalPrivateApi
@JsonClass(generateAdapter = true)
data class SDKSkippedWindow(
    @Json(name = "start_date")
    val startDate: Instant,
    @Json(name = "end_date")
    val endDate: Instant,
    @Json(name = "error_type")
    val errorType: String,
    @Json(name = "error_details")
    val errorDetails: String,
)

/**
 * Chunking and historical pull metadata of a summary or timeseries upload.
 */
data class UploadChunkInfo(
    /**
     * Whether this is the last chunk of the stage. The backend emits stage completion events
     * (e.g., `historical.data.*.created`) only upon the final chunk.
     */
    val isFinalChunk: Boolean = true,
    /** The tracked historical pull this upload belongs to, if one is registered. */
    val historicalPullId: String? = null,
    /** Only sent on the final historical chunk of a tracked pull. */
    val skippedWindows: List<SDKSkippedWindow>? = null,
) {
    companion object {
        val Final = UploadChunkInfo()
    }
}
