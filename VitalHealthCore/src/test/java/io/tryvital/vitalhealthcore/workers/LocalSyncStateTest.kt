package io.tryvital.vitalhealthcore.workers

import com.squareup.moshi.Moshi
import io.tryvital.client.services.data.BackgroundSyncFrequency
import io.tryvital.client.services.data.UserSDKSyncStatus
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.client.utils.InstantJsonAdapter
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class LocalSyncStateTest {
    private val adapter = Moshi.Builder()
        .add(Instant::class.java, InstantJsonAdapter)
        .build()
        .adapter(LocalSyncState::class.java)

    @Test
    fun `Deserialize state stored before background sync frequency was added`() {
        val json = """
            {
                "status": "active",
                "historicalStageAnchor": "2026-11-01T00:00:00Z",
                "defaultDaysToBackfill": 30,
                "perDeviceActivityTS": true,
                "expiresAt": "2026-11-02T00:00:00Z"
            }
        """.trimIndent()

        assertEquals(
            LocalSyncState(
                status = UserSDKSyncStatus.Active,
                historicalStageAnchor = Instant.parse("2026-11-01T00:00:00Z"),
                defaultDaysToBackfill = 30,
                ingestionEnd = null,
                perDeviceActivityTS = true,
                expiresAt = Instant.parse("2026-11-02T00:00:00Z"),
                backgroundSyncFrequencies = emptyMap(),
            ),
            adapter.fromJson(json),
        )
    }

    @Test
    fun `Decode frequencies persisted before they were kept as strings`() {
        // The previous Map<BackfillType, BackgroundSyncFrequency> wrote the same JSON.
        val json = """
            {
                "historicalStageAnchor": "2026-11-01T00:00:00Z",
                "defaultDaysToBackfill": 30,
                "perDeviceActivityTS": false,
                "expiresAt": "2026-11-02T00:00:00Z",
                "backgroundSyncFrequencies": {"heartrate": "hourly", "calories_active": "daily"}
            }
        """.trimIndent()

        val state = adapter.fromJson(json)!!
        assertEquals(BackgroundSyncFrequency.Hourly, state.backgroundSyncFrequency(BackfillType.HEARTRATE))
        assertEquals(BackgroundSyncFrequency.Daily, state.backgroundSyncFrequency(BackfillType.CALORIES_ACTIVE))
        assertEquals(null, state.backgroundSyncFrequency(BackfillType.STEPS))
    }

    @Test
    fun `Decode frequencies this SDK version does not know, ignoring them`() {
        // e.g. written by a newer SDK before an app downgrade.
        val json = """
            {
                "historicalStageAnchor": "2026-11-01T00:00:00Z",
                "defaultDaysToBackfill": 30,
                "perDeviceActivityTS": false,
                "expiresAt": "2026-11-02T00:00:00Z",
                "backgroundSyncFrequencies": {"heartrate": "weekly", "future_type": "hourly", "steps": "daily"}
            }
        """.trimIndent()

        val state = adapter.fromJson(json)!!
        assertEquals(null, state.backgroundSyncFrequency(BackfillType.HEARTRATE))
        assertEquals(BackgroundSyncFrequency.Daily, state.backgroundSyncFrequency(BackfillType.STEPS))
    }

    @Test
    fun `Round-trip background sync frequencies`() {
        val state = LocalSyncState(
            status = UserSDKSyncStatus.Active,
            historicalStageAnchor = Instant.parse("2026-11-01T00:00:00Z"),
            defaultDaysToBackfill = 30,
            ingestionEnd = null,
            perDeviceActivityTS = false,
            expiresAt = Instant.parse("2026-11-02T00:00:00Z"),
            backgroundSyncFrequencies = mapOf("heartrate" to "hourly", "calories_active" to "daily"),
        )

        assertEquals(state, adapter.fromJson(adapter.toJson(state)))
    }

    @Test
    fun `An active response replaces the ingestion start, including removing it`() {
        val previous = Instant.parse("2026-10-01T00:00:00Z")
        val reported = Instant.parse("2026-10-15T00:00:00Z")

        assertEquals(reported, reconcileIngestionStart(UserSDKSyncStatus.Active, reported, previous))
        assertEquals(null, reconcileIngestionStart(UserSDKSyncStatus.Active, null, previous))
    }

    @Test
    fun `Paused and error responses keep the known ingestion start`() {
        val previous = Instant.parse("2026-10-01T00:00:00Z")

        assertEquals(previous, reconcileIngestionStart(UserSDKSyncStatus.Paused, null, previous))
        assertEquals(previous, reconcileIngestionStart(UserSDKSyncStatus.Error, null, previous))
    }
}
