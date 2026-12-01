package io.tryvital.vitalhealthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectHistoryTests {
    @Test
    fun `a granted history permission allows a year of configured backfill`() {
        assertEquals(365L, healthConnectBackfillDays(365, hasHistoryPermission = true))
    }

    @Test
    fun `an unavailable or denied permission keeps the default limit`() {
        assertEquals(30L, healthConnectBackfillDays(365, hasHistoryPermission = false))
    }

    @Test
    fun `the effective range respects shorter requests and never exceeds a year`() {
        assertEquals(7L, healthConnectBackfillDays(7, hasHistoryPermission = true))
        assertEquals(0L, healthConnectBackfillDays(0, hasHistoryPermission = true))
        assertEquals(365L, healthConnectBackfillDays(730, hasHistoryPermission = true))
    }

    @Test
    fun `history permission is requested only for a longer range on a supported provider`() {
        assertTrue(shouldRequestHealthConnectHistory(365) { true })
        assertFalse(shouldRequestHealthConnectHistory(365) { false })
        assertFalse(shouldRequestHealthConnectHistory(30) { error("Default lookback should not query the feature") })
    }
}
