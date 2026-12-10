package io.tryvital.vitalhealthcore.syncProgress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class SyncProgressBackgroundDeliveryTest {
    private val adapter = VitalGistStorage.moshi.adapter(SyncProgress.Resource::class.java)

    @Test
    fun `Encode the background delivery of a resource`() {
        val resource = SyncProgress.Resource(
            backgroundDelivery = SyncProgress.BackgroundDelivery(
                appliedFrequency = SyncProgress.BackgroundDeliveryFrequency.daily,
                updatedAt = Instant.parse("2026-12-01T12:00:00Z"),
            )
        )

        val json = adapter.toJson(resource)
        assert(json.contains(""""background_delivery":{"applied_frequency":"daily","updated_at":"""")) { json }
        assertEquals(resource, adapter.fromJson(json))
    }

    @Test
    fun `Decode a resource stored before background delivery was added`() {
        val resource = adapter.fromJson("""{"syncs":[],"system_events":[],"data_count":0}""")!!
        assertNull(resource.backgroundDelivery)
    }
}
