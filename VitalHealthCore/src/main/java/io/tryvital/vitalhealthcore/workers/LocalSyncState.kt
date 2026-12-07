package io.tryvital.vitalhealthcore.workers

import com.squareup.moshi.JsonClass
import io.tryvital.client.services.data.BackgroundSyncFrequency
import io.tryvital.client.services.data.UserSDKSyncStatus
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.backfillTypeOf
import java.time.Instant
import java.time.temporal.ChronoUnit

@JsonClass(generateAdapter = true)
data class LocalSyncState(
    val status: UserSDKSyncStatus? = null,
    val historicalStageAnchor: Instant,
    val defaultDaysToBackfill: Long,
    val ingestionEnd: Instant?,
    val perDeviceActivityTS: Boolean,
    val expiresAt: Instant,
    val reportingInterval: Long? = null,
    /**
     * Background sync frequency configured through the Junction Management API, per resource.
     * A resource without an entry is not throttled.
     */
    val backgroundSyncFrequencies: Map<BackfillType, BackgroundSyncFrequency> = emptyMap(),
) {
    fun historicalStartDate(@Suppress("UNUSED_PARAMETER") resource: RemappedVitalResource): Instant {
        return historicalStageAnchor.minus(defaultDaysToBackfill, ChronoUnit.DAYS)
    }
}

/**
 * Maps backend resource slugs to [BackfillType]s, dropping slugs this SDK version does not know.
 */
internal fun backgroundSyncFrequenciesByBackfillType(
    frequencies: Map<String, BackgroundSyncFrequency>,
): Map<BackfillType, BackgroundSyncFrequency> = buildMap {
    for ((slug, frequency) in frequencies) {
        val type = backfillTypeOf(slug) ?: continue
        put(type, frequency)
    }
}
