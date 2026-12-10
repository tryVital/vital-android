package io.tryvital.vitalhealthcore.workers

import com.squareup.moshi.JsonClass
import io.tryvital.client.services.data.BackgroundSyncFrequency
import io.tryvital.client.services.data.TeamDataPullPreferences
import io.tryvital.client.services.data.UserSDKSyncStatus
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.backfillType
import io.tryvital.vitalhealthcore.model.jsonName
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The most days of history the historical stage pulls before its anchor, whatever is configured.
 * Health Connect cannot read further back than 30 days before the first permission grant without
 * the history permission. Pulling a longer history is not supported yet.
 */
const val MAX_HISTORICAL_DAYS_TO_PULL = 30L

@JsonClass(generateAdapter = true)
data class LocalSyncState(
    val status: UserSDKSyncStatus? = null,
    val historicalStageAnchor: Instant,
    val defaultDaysToBackfill: Long,
    val ingestionEnd: Instant?,
    /** The start of the connection's ingestion bounds; the historical stage never starts earlier. */
    val ingestionStart: Instant? = null,
    val perDeviceActivityTS: Boolean,
    val expiresAt: Instant,
    val reportingInterval: Long? = null,
    /**
     * Background sync frequency configured through the Junction Management API, as raw values
     * (`hourly`, `daily`) per backend backfill type slug (e.g. `heartrate`). A resource without an
     * entry is not throttled. Use [backgroundSyncFrequency].
     *
     * Kept as strings, so that persisted state never fails to decode over a [BackfillType] or
     * [BackgroundSyncFrequency] this SDK version does not know, e.g. after an app downgrade.
     */
    val backgroundSyncFrequencies: Map<String, String> = emptyMap(),
    /**
     * The team's data pull preferences, kept from the first sync state that has them, so that
     * the historical range does not move once decided. `null` if the team has none.
     */
    val pullPreferences: HistoricalPullPreferences? = null,
) {
    /** The background sync frequency configured for [type]; `null` if it is not throttled. */
    fun backgroundSyncFrequency(type: BackfillType): BackgroundSyncFrequency? =
        backgroundSyncFrequencies[type.jsonName]?.let(BackgroundSyncFrequency::fromRawValue)

    /**
     * The start of the historical stage of [resource]: the days configured for its backfill type,
     * else the team's default, else the SDK's [defaultDaysToBackfill], before the anchor. Never
     * more than [MAX_HISTORICAL_DAYS_TO_PULL] days, and never before [ingestionStart].
     *
     * An ingestion start after the anchor (i.e., in the future at the first sync) floors the start
     * at the anchor instead, so that the historical range is never inverted.
     */
    fun historicalStartDate(resource: RemappedVitalResource): Instant {
        val days = pullPreferences?.historicalDaysToPull(resource.wrapped.backfillType)
            ?: defaultDaysToBackfill
        val start = historicalStageAnchor.minus(days.coerceIn(0, MAX_HISTORICAL_DAYS_TO_PULL), ChronoUnit.DAYS)
        val floor = ingestionStart?.let { minOf(it, historicalStageAnchor) } ?: return start
        return maxOf(start, floor)
    }
}

/**
 * How many days of history the historical stage pulls, as configured by the team.
 *
 * @param historicalDaysToPull The team's default; `null` if the team has not chosen, in which
 * case the app's own setting applies.
 * @param backfillTypeOverrides Overrides of the default, per backend backfill type slug (e.g.
 * `heartrate`). Kept as slugs, so that the preferences are kept whole: a type this SDK version
 * does not know applies once a later version knows it, and persisted state never fails to decode
 * over a [BackfillType] change.
 */
@JsonClass(generateAdapter = true)
data class HistoricalPullPreferences(
    val historicalDaysToPull: Long? = null,
    val backfillTypeOverrides: Map<String, Long> = emptyMap(),
) {
    /** The days configured for [type], else the team default; `null` if neither is set. */
    fun historicalDaysToPull(type: BackfillType): Long? =
        backfillTypeOverrides[type.jsonName] ?: historicalDaysToPull
}

internal fun TeamDataPullPreferences.toHistoricalPullPreferences() = HistoricalPullPreferences(
    historicalDaysToPull = historicalDaysToPull?.toLong(),
    backfillTypeOverrides = backfillTypeOverrides.mapValues { it.value.toLong() },
)

/**
 * Only an active sync state response carries the ingestion bounds, so there an absent ingestion
 * start means it was removed. Paused and error responses keep the known one.
 */
internal fun reconcileIngestionStart(
    status: UserSDKSyncStatus,
    reported: Instant?,
    previous: Instant?,
): Instant? = when (status) {
    UserSDKSyncStatus.Active -> reported
    UserSDKSyncStatus.Paused, UserSDKSyncStatus.Error -> reported ?: previous
}
