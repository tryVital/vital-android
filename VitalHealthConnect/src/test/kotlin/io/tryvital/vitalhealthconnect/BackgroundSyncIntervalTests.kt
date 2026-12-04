package io.tryvital.vitalhealthconnect

import io.tryvital.client.services.data.BackgroundSyncFrequency
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class BackgroundSyncIntervalTests {
    @Test
    fun `Use local interval while historical sync is incomplete`() {
        val localInterval = 30.minutes
        assertEquals(
            localInterval,
            effectiveBackgroundSyncInterval(localInterval, BackgroundSyncFrequency.Daily) { false },
        )
    }

    @Test
    fun `Use daily interval after historical sync completes`() {
        assertEquals(24.hours, effectiveBackgroundSyncInterval(30.minutes, BackgroundSyncFrequency.Daily) { true })
    }

    @Test
    fun `Use hourly interval even when the local interval is longer`() {
        assertEquals(1.hours, effectiveBackgroundSyncInterval(2.hours, BackgroundSyncFrequency.Hourly) { true })
    }

    @Test
    fun `Use custom local interval when the backend frequency is unset`() {
        val localInterval = 45.minutes
        assertEquals(localInterval, effectiveBackgroundSyncInterval(localInterval, null) { true })
    }
}
