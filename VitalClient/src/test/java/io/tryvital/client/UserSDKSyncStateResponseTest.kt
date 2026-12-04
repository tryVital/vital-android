package io.tryvital.client

import com.squareup.moshi.Moshi
import io.tryvital.client.services.data.BackgroundSyncFrequency
import io.tryvital.client.services.data.UserSDKSyncStateResponse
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
    fun `Decode and map background sync frequency`() {
        assertFrequency(
            """{"status":"active","background_sync_frequency":"hourly"}""",
            "hourly",
            BackgroundSyncFrequency.Hourly,
        )
        assertFrequency(
            """{"status":"active","background_sync_frequency":"daily"}""",
            "daily",
            BackgroundSyncFrequency.Daily,
        )
        assertFrequency("""{"status":"active","background_sync_frequency":null}""", null, null)
        assertFrequency("""{"status":"active"}""", null, null)
        assertFrequency("""{"status":"active","background_sync_frequency":"weekly"}""", "weekly", null)
    }

    private fun assertFrequency(json: String, rawValue: String?, frequency: BackgroundSyncFrequency?) {
        val response = requireNotNull(adapter.fromJson(json))
        assertEquals(rawValue, response.backgroundSyncFrequency)
        assertEquals(frequency, BackgroundSyncFrequency.fromRawValue(response.backgroundSyncFrequency))
    }
}
