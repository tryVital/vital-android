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
    Hourly,
    Daily;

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
    @Json(name = "per_device_activity_ts")
    val perDeviceActivityTS: Boolean = false,
    @Json(name = "expires_in")
    val expiresIn: Long = 14400,
    @Json(name = "background_sync_frequency")
    val backgroundSyncFrequency: String? = null,
) {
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
