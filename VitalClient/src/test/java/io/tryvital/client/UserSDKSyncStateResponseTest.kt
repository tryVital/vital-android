package io.tryvital.client

import com.squareup.moshi.Moshi
import io.tryvital.client.services.data.BackgroundSyncFrequency
import io.tryvital.client.services.data.UserSDKSyncStateResponse
import io.tryvital.client.services.data.UserSDKSyncStatus
import io.tryvital.client.utils.InstantJsonAdapter
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class UserSDKSyncStateResponseTest {
    private val adapter = Moshi.Builder()
        .add(Instant::class.java, InstantJsonAdapter)
        .build()
        .adapter(UserSDKSyncStateResponse::class.java)

    @Test
    fun `Decode per-resource background sync frequency`() {
        assertFrequency(
            """{"status":"active","background_sync_frequency":{"heartrate":"hourly","steps":"daily"}}""",
            mapOf("heartrate" to BackgroundSyncFrequency.Hourly, "steps" to BackgroundSyncFrequency.Daily),
        )
    }

    @Test
    fun `Absent, null, empty or non-object background sync frequency decodes as empty`() {
        assertFrequency("""{"status":"active"}""", emptyMap())
        assertFrequency("""{"status":"active","background_sync_frequency":null}""", emptyMap())
        assertFrequency("""{"status":"active","background_sync_frequency":{}}""", emptyMap())
        assertFrequency("""{"status":"active","background_sync_frequency":"hourly"}""", emptyMap())
        assertFrequency("""{"status":"active","background_sync_frequency":["hourly"]}""", emptyMap())
        assertFrequency("""{"status":"active","background_sync_frequency":42}""", emptyMap())
    }

    @Test
    fun `Unknown or malformed entries are dropped individually`() {
        assertFrequency(
            """
            {"status":"active","background_sync_frequency":{
                "heartrate":"hourly",
                "steps":"weekly",
                "sleep":null,
                "workouts":1,
                "glucose":{"nested":"daily"},
                "some_future_resource":"daily"
            },"expires_in":60}
            """.trimIndent(),
            mapOf("heartrate" to BackgroundSyncFrequency.Hourly, "some_future_resource" to BackgroundSyncFrequency.Daily),
        )
    }

    @Test
    fun `Other fields still decode alongside a malformed frequency`() {
        val response = decode("""{"status":"paused","background_sync_frequency":"daily","expires_in":60}""")
        assertEquals(UserSDKSyncStatus.Paused, response.status)
        assertEquals(60L, response.expiresIn)
    }

    private fun decode(json: String) = requireNotNull(adapter.fromJson(json))

    private fun assertFrequency(json: String, expected: Map<String, BackgroundSyncFrequency>) {
        assertEquals(expected, decode(json).backgroundSyncFrequency)
    }
}
