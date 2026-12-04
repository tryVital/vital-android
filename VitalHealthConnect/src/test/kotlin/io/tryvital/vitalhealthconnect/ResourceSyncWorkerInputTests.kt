package io.tryvital.vitalhealthconnect

import androidx.work.Data
import io.tryvital.vitalhealthconnect.workers.ResourceSyncWorkerInput
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.VitalResource
import io.tryvital.vitalhealthcore.workers.SyncLane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResourceSyncWorkerInputTests {
    private val resource = RemappedVitalResource(VitalResource.HeartRate)

    @Test
    fun `lane round trips`() {
        for (lane in SyncLane.values()) {
            val input = ResourceSyncWorkerInput(resource, lane = lane)
            assertEquals(input, ResourceSyncWorkerInput.fromData(input.toData()))
        }
    }

    @Test
    fun `work enqueued by older SDK versions has no lane`() {
        val legacy = Data.Builder()
            .putString("resource", resource.toString())
            .putIntArray("tags", intArrayOf())
            .build()

        assertNull(ResourceSyncWorkerInput.fromData(legacy).lane)
    }
}
