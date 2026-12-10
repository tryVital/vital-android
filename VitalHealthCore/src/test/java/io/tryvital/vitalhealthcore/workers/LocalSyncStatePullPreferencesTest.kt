package io.tryvital.vitalhealthcore.workers

import com.squareup.moshi.Moshi
import io.tryvital.client.services.data.TeamDataPullPreferences
import io.tryvital.client.utils.InstantJsonAdapter
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.vitalhealthcore.model.VitalResource
import io.tryvital.vitalhealthcore.model.remapped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

class LocalSyncStatePullPreferencesTest {
    private val anchor = Instant.parse("2026-12-01T00:00:00Z")

    private fun state(pullPreferences: HistoricalPullPreferences? = null, defaultDaysToBackfill: Long = 30) = LocalSyncState(
        historicalStageAnchor = anchor,
        defaultDaysToBackfill = defaultDaysToBackfill,
        ingestionEnd = null,
        perDeviceActivityTS = false,
        expiresAt = anchor,
        pullPreferences = pullPreferences,
    )

    private fun daysBack(start: Instant) = ChronoUnit.DAYS.between(start, anchor)

    @Test
    fun `Without pull preferences, pull the SDK default`() {
        assertEquals(20, daysBack(state(defaultDaysToBackfill = 20).historicalStartDate(VitalResource.Steps.remapped())))
    }

    @Test
    fun `Pull the override of the backfill type, else the team default`() {
        val state = state(
            HistoricalPullPreferences(
                historicalDaysToPull = 14,
                backfillTypeOverrides = mapOf(BackfillType.HEARTRATE to 7),
            )
        )

        assertEquals(7, daysBack(state.historicalStartDate(VitalResource.HeartRate.remapped())))
        assertEquals(14, daysBack(state.historicalStartDate(VitalResource.Steps.remapped())))
    }

    @Test
    fun `Never pull more than 30 days`() {
        val state = state(
            HistoricalPullPreferences(
                historicalDaysToPull = 90,
                backfillTypeOverrides = mapOf(BackfillType.HEARTRATE to 365),
            )
        )

        assertEquals(30, daysBack(state.historicalStartDate(VitalResource.HeartRate.remapped())))
        assertEquals(30, daysBack(state.historicalStartDate(VitalResource.Steps.remapped())))
    }

    @Test
    fun `Map backend slugs to backfill types, dropping unknown ones`() {
        assertEquals(
            HistoricalPullPreferences(
                historicalDaysToPull = 14,
                backfillTypeOverrides = mapOf(BackfillType.HEARTRATE to 7, BackfillType.HEARTRATE_VARIABILITY to 3),
            ),
            TeamDataPullPreferences(
                historicalDaysToPull = 14,
                backfillTypeOverrides = mapOf("heartrate" to 7, "heartrate_variability" to 3, "unknown_type" to 1),
            ).toHistoricalPullPreferences(),
        )
    }

    private val adapter = Moshi.Builder()
        .add(Instant::class.java, InstantJsonAdapter)
        .build()
        .adapter(LocalSyncState::class.java)

    @Test
    fun `Round-trip pull preferences through persistence`() {
        val state = state(HistoricalPullPreferences(14, mapOf(BackfillType.SLEEP to 21)))
        assertEquals(state, adapter.fromJson(adapter.toJson(state)))
    }

    @Test
    fun `Decode state persisted before pull preferences were added`() {
        val decoded = adapter.fromJson(
            """{"historicalStageAnchor":"2026-12-01T00:00:00Z","defaultDaysToBackfill":30,"perDeviceActivityTS":false,"expiresAt":"2026-12-01T00:00:00Z"}"""
        )!!
        assertNull(decoded.pullPreferences)
    }
}
