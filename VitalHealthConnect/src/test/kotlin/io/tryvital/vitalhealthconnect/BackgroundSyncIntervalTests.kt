package io.tryvital.vitalhealthconnect

import io.tryvital.client.services.data.BackgroundSyncFrequency
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

class BackgroundSyncIntervalTests {
    private val now = Instant.parse("2026-12-01T12:00:00Z")

    private fun state(
        frequency: BackgroundSyncFrequency?,
        lastSyncedAt: Instant? = null,
    ) = BackgroundSyncResourceState(frequency, lastSyncedAt)

    private fun ago(duration: kotlin.time.Duration): Instant = now.minus(duration.toJavaDuration())

    // Alarm interval

    @Test
    fun `Use local interval when no resource is granted`() {
        assertEquals(45.minutes, effectiveBackgroundSyncInterval(45.minutes, emptyList()))
    }

    @Test
    fun `Use local interval when any resource is unconfigured`() {
        assertEquals(
            45.minutes,
            effectiveBackgroundSyncInterval(
                45.minutes,
                listOf(state(BackgroundSyncFrequency.Daily), state(null)),
            ),
        )
    }


    @Test
    fun `Use daily interval when every resource is daily`() {
        assertEquals(
            24.hours,
            effectiveBackgroundSyncInterval(
                30.minutes,
                listOf(state(BackgroundSyncFrequency.Daily), state(BackgroundSyncFrequency.Daily)),
            ),
        )
    }

    @Test
    fun `Use the most frequent configured interval`() {
        assertEquals(
            1.hours,
            effectiveBackgroundSyncInterval(
                30.minutes,
                listOf(state(BackgroundSyncFrequency.Daily), state(BackgroundSyncFrequency.Hourly)),
            ),
        )
    }

    @Test
    fun `Use hourly interval even when the local interval is longer`() {
        assertEquals(
            1.hours,
            effectiveBackgroundSyncInterval(2.hours, listOf(state(BackgroundSyncFrequency.Hourly))),
        )
    }

    // Per-resource due-ness

    @Test
    fun `Unconfigured resources are always due`() {
        assertEquals(true, state(null, lastSyncedAt = ago(1.minutes)).isDueForBackgroundSync(now))
    }

    @Test
    fun `Configured resources are throttled regardless of the historical stage`() {
        // The historical stage does not factor in: a recently synced daily resource is not due.
        assertEquals(false, state(BackgroundSyncFrequency.Daily, lastSyncedAt = ago(1.minutes)).isDueForBackgroundSync(now))
    }

    @Test
    fun `Configured resources that never synced are due`() {
        assertEquals(true, state(BackgroundSyncFrequency.Daily).isDueForBackgroundSync(now))
    }

    @Test
    fun `Configured resources are due once the interval minus 10 percent has elapsed`() {
        // Daily: due at >= 21.6h.
        assertEquals(false, state(BackgroundSyncFrequency.Daily, lastSyncedAt = ago(21.hours)).isDueForBackgroundSync(now))
        assertEquals(true, state(BackgroundSyncFrequency.Daily, lastSyncedAt = ago(22.hours)).isDueForBackgroundSync(now))
        assertEquals(true, state(BackgroundSyncFrequency.Daily, lastSyncedAt = ago(30.hours)).isDueForBackgroundSync(now))

        // Hourly: due at >= 54min.
        assertEquals(false, state(BackgroundSyncFrequency.Hourly, lastSyncedAt = ago(50.minutes)).isDueForBackgroundSync(now))
        assertEquals(true, state(BackgroundSyncFrequency.Hourly, lastSyncedAt = ago(55.minutes)).isDueForBackgroundSync(now))
    }

    // Applied frequency, reported in sync progress

    @Test
    fun `Applied frequency is the configured frequency, or immediate if unconfigured`() {
        assertEquals(SyncProgress.BackgroundDeliveryFrequency.immediate, state(null).appliedFrequency)
        assertEquals(SyncProgress.BackgroundDeliveryFrequency.hourly, state(BackgroundSyncFrequency.Hourly).appliedFrequency)
        assertEquals(SyncProgress.BackgroundDeliveryFrequency.daily, state(BackgroundSyncFrequency.Daily).appliedFrequency)
    }

    @Test
    fun `A last sync in the future counts as due`() {
        val state = state(BackgroundSyncFrequency.Daily, lastSyncedAt = now.plusSeconds(3600))
        assertEquals(true, state.isDueForBackgroundSync(now))
    }

    @Test
    fun `Filter resources due for an alarm-triggered sync`() {
        val resources = mapOf(
            "heartrate" to state(BackgroundSyncFrequency.Daily, lastSyncedAt = ago(2.hours)),
            "steps" to state(BackgroundSyncFrequency.Hourly, lastSyncedAt = ago(2.hours)),
            "sleep" to state(null, lastSyncedAt = ago(1.minutes)),
            "workouts" to state(BackgroundSyncFrequency.Daily),
            "glucose" to state(BackgroundSyncFrequency.Hourly, lastSyncedAt = ago(10.minutes)),
        )

        assertEquals(setOf("steps", "sleep", "workouts"), resourcesDueForBackgroundSync(resources, now))
    }
}
