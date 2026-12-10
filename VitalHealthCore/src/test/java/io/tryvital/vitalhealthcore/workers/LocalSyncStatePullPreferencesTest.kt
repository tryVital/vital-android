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

    private fun state(
        pullPreferences: HistoricalPullPreferences? = null,
        defaultDaysToBackfill: Long = 30,
        ingestionStart: Instant? = null,
    ) = LocalSyncState(
        historicalStageAnchor = anchor,
        defaultDaysToBackfill = defaultDaysToBackfill,
        ingestionEnd = null,
        ingestionStart = ingestionStart,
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
                backfillTypeOverrides = mapOf("heartrate" to 7),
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
                backfillTypeOverrides = mapOf("heartrate" to 365),
            )
        )

        assertEquals(30, daysBack(state.historicalStartDate(VitalResource.HeartRate.remapped())))
        assertEquals(30, daysBack(state.historicalStartDate(VitalResource.Steps.remapped())))
    }

    @Test
    fun `Keep every backend slug, including ones this SDK version does not know`() {
        val preferences = TeamDataPullPreferences(
            historicalDaysToPull = 14,
            backfillTypeOverrides = mapOf("heartrate_variability" to 3, "unknown_type" to 1),
        ).toHistoricalPullPreferences()

        assertEquals(mapOf("heartrate_variability" to 3L, "unknown_type" to 1L), preferences.backfillTypeOverrides)
        assertEquals(3L, preferences.historicalDaysToPull(BackfillType.HEARTRATE_VARIABILITY))
        assertEquals(14L, preferences.historicalDaysToPull(BackfillType.HEARTRATE))
    }

    @Test
    fun `Without a team default, pull the override, else the SDK default`() {
        val state = state(
            HistoricalPullPreferences(historicalDaysToPull = null, backfillTypeOverrides = mapOf("heartrate" to 7)),
            defaultDaysToBackfill = 20,
        )

        assertEquals(7, daysBack(state.historicalStartDate(VitalResource.HeartRate.remapped())))
        assertEquals(20, daysBack(state.historicalStartDate(VitalResource.Steps.remapped())))
    }

    @Test
    fun `Never start before the ingestion start`() {
        val tenDaysBack = anchor.minus(10, ChronoUnit.DAYS)
        assertEquals(10, daysBack(state(ingestionStart = tenDaysBack).historicalStartDate(VitalResource.Steps.remapped())))
        // An earlier ingestion start does not widen the range.
        assertEquals(30, daysBack(state(ingestionStart = anchor.minus(90, ChronoUnit.DAYS)).historicalStartDate(VitalResource.Steps.remapped())))
    }

    @Test
    fun `An ingestion start after the anchor floors the start at the anchor`() {
        val state = state(ingestionStart = anchor.plus(5, ChronoUnit.DAYS))
        assertEquals(anchor, state.historicalStartDate(VitalResource.Steps.remapped()))
    }

    @Test
    fun `Zero days starts at the anchor`() {
        assertEquals(0, daysBack(state(HistoricalPullPreferences(0)).historicalStartDate(VitalResource.Steps.remapped())))
    }

    private val adapter = Moshi.Builder()
        .add(Instant::class.java, InstantJsonAdapter)
        .build()
        .adapter(LocalSyncState::class.java)

    @Test
    fun `Round-trip pull preferences through persistence`() {
        val state = state(HistoricalPullPreferences(14, mapOf("sleep" to 21)))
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
