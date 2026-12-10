package io.tryvital.client.services.data

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import java.time.Instant


@JsonClass(generateAdapter = true)
data class UserSDKSyncStateBody(
    val tzinfo: String,
    @Json(name = "request_start_date")
    val requestStartDate: Instant?,
    @Json(name = "request_end_date")
    val requestEndDate: Instant?,
    @Json(name = "granted_permissions")
    val grantedPermissions: List<String>?,
)

@JsonClass(generateAdapter = false)
enum class UserSDKSyncStatus {
    @Json(name = "paused") Paused,
    @Json(name = "error") Error,
    @Json(name = "active") Active;
}

@JsonClass(generateAdapter = false)
enum class BackgroundSyncFrequency {
    @Json(name = "hourly") Hourly,
    @Json(name = "daily") Daily;

    companion object {
        fun fromRawValue(value: String?): BackgroundSyncFrequency? = when (value) {
            "hourly" -> Hourly
            "daily" -> Daily
            else -> null
        }
    }
}

@JsonClass(generateAdapter = true)
data class UserSDKSyncStateResponse(
    val status: UserSDKSyncStatus,
    @Json(name = "request_start_date")
    val requestStartDate: Instant?,
    @Json(name = "request_end_date")
    val requestEndDate: Instant?,
    /** The start of the connection's ingestion bounds, if it has one. */
    @Json(name = "ingestion_start")
    val ingestionStart: Instant? = null,
    @Json(name = "per_device_activity_ts")
    val perDeviceActivityTS: Boolean = false,
    @Json(name = "expires_in")
    val expiresIn: Long = 14400,
    /**
     * Raw `background_sync_frequency`: `{ backend resource slug: "hourly" | "daily" }`.
     * Decoded as an untyped JSON value, so that a malformed field never fails the whole decode.
     * Use [backgroundSyncFrequency] instead.
     */
    @Json(name = "background_sync_frequency")
    internal val rawBackgroundSyncFrequency: Any? = null,
    /**
     * Raw `pull_preferences`: `{ historical_days_to_pull, backfill_type_overrides? }`.
     * Decoded as an untyped JSON value, so that a malformed field never fails the whole decode.
     * Use [pullPreferences] instead.
     */
    @Json(name = "pull_preferences")
    internal val rawPullPreferences: Any? = null,
) {
    /**
     * Background sync frequency per backend resource slug (e.g. `heartrate`). Entries with
     * non-string or unknown values are dropped. Empty when absent, null or not a JSON object.
     */
    val backgroundSyncFrequency: Map<String, BackgroundSyncFrequency>
        get() = decodeBackgroundSyncFrequency(rawBackgroundSyncFrequency)

    /** The team's data pull preferences, or `null` when absent or malformed. */
    val pullPreferences: TeamDataPullPreferences?
        get() = decodeTeamDataPullPreferences(rawPullPreferences)

    override fun toString(): String = buildString {
        append("(status=${status.name}, perDeviceActivityTs=$perDeviceActivityTS, expiresIn=$expiresIn")
        if (requestStartDate != null) {
            append(", start=")
            append(requestStartDate.toString())
        }
        if (requestEndDate != null) {
            append(", end=")
            append(requestEndDate.toString())
        }
        append(")")
    }
}

@JsonClass(generateAdapter = true)
data class ManualProviderRequest(
    @Json(name = "user_id")
    val userId: String,
    @Json(name = "provider_id")
    val providerId: String? = null,
    @Json(name = "granted_permissions")
    val grantedPermissions: List<String>? = null,
)

@JsonClass(generateAdapter = true)
data class ManualProviderResponse(
    @Json(name = "success")
    val success: Boolean,
)

internal fun decodeBackgroundSyncFrequency(raw: Any?): Map<String, BackgroundSyncFrequency> {
    val map = raw as? Map<*, *> ?: return emptyMap()
    return buildMap {
        for ((key, value) in map) {
            val slug = key as? String ?: continue
            val frequency = BackgroundSyncFrequency.fromRawValue(value as? String) ?: continue
            put(slug, frequency)
        }
    }
}

/**
 * The team's data pull preferences for the SDK.
 *
 * @param historicalDaysToPull How many days of history the historical stage pulls; `null` if the
 * team has not chosen, in which case the app's own setting applies.
 * @param backfillTypeOverrides Per backend resource slug (e.g. `heartrate`), overriding
 * [historicalDaysToPull].
 */
data class TeamDataPullPreferences(
    val historicalDaysToPull: Int?,
    val backfillTypeOverrides: Map<String, Int> = emptyMap(),
)

/**
 * Decodes `pull_preferences` leniently: `null` if it is not an object. A missing or malformed
 * `historical_days_to_pull` decodes as `null` (no team default), and malformed overrides are
 * dropped.
 */
internal fun decodeTeamDataPullPreferences(raw: Any?): TeamDataPullPreferences? {
    val map = raw as? Map<*, *> ?: return null
    val historicalDaysToPull = map["historical_days_to_pull"].asWholeNumber()
    val overrides = (map["backfill_type_overrides"] as? Map<*, *>).orEmpty()

    return TeamDataPullPreferences(
        historicalDaysToPull = historicalDaysToPull,
        backfillTypeOverrides = buildMap {
            for ((key, value) in overrides) {
                val slug = key as? String ?: continue
                val days = (value as? Map<*, *>)?.get("historical_days_to_pull").asWholeNumber() ?: continue
                put(slug, days)
            }
        },
    )
}

/** Untyped JSON numbers decode as [Double]. */
private fun Any?.asWholeNumber(): Int? {
    val number = (this as? Number)?.toDouble() ?: return null
    if (number % 1.0 != 0.0 || number < 0 || number > Int.MAX_VALUE) return null
    return number.toInt()
}
