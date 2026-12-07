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
    fun `Round-trip per-resource background sync frequencies`() {
        val state = LocalSyncState(
            status = UserSDKSyncStatus.Active,
            historicalStageAnchor = Instant.parse("2026-11-01T00:00:00Z"),
            defaultDaysToBackfill = 30,
            ingestionEnd = null,
            perDeviceActivityTS = false,
            expiresAt = Instant.parse("2026-11-02T00:00:00Z"),
            backgroundSyncFrequencies = mapOf(
                BackfillType.HEARTRATE to BackgroundSyncFrequency.Hourly,
                BackfillType.CALORIES_ACTIVE to BackgroundSyncFrequency.Daily,
            ),
        )

        val json = adapter.toJson(state)
        assertEquals(state, adapter.fromJson(json))
    }

    @Test
    fun `Map backend slugs to backfill types and drop unknown slugs`() {
        assertEquals(
            mapOf(
                BackfillType.HEARTRATE to BackgroundSyncFrequency.Hourly,
                BackfillType.CALORIES_ACTIVE to BackgroundSyncFrequency.Daily,
                BackfillType.WORKOUTS to BackgroundSyncFrequency.Hourly,
            ),
            backgroundSyncFrequenciesByBackfillType(
                mapOf(
                    "heartrate" to BackgroundSyncFrequency.Hourly,
                    "calories_active" to BackgroundSyncFrequency.Daily,
                    "workouts" to BackgroundSyncFrequency.Hourly,
                    "not_a_resource" to BackgroundSyncFrequency.Daily,
                )
            ),
        )
    }
}
