package io.tryvital.vitalhealthconnect

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BackgroundSyncPermissionTests {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val manager = mock<VitalHealthConnectManager>().also {
        whenever(it.context).thenReturn(context)
        whenever(it.sharedPreferences).thenReturn(context.getSharedPreferences("test", Context.MODE_PRIVATE))
    }

    @Test
    fun `grant in Settings enables sync even with a canceled result`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val contract = manager.enableBackgroundSyncContract()
        assertNull(contract.getSynchronousResult(context, Unit))

        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertTrue(contract.parseResult(Activity.RESULT_CANCELED, null))
        assertTrue(manager.isBackgroundSyncEnabled)
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isNotEmpty())
    }

    @Test
    fun `returning without permission leaves sync off even with an OK result`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse(manager.enableBackgroundSyncContract().parseResult(Activity.RESULT_OK, null))
        assertFalse(manager.isBackgroundSyncEnabled)
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isEmpty())
    }

    @Test
    fun `status reflects revocation and remembers opt-in when access returns`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertFalse(manager.isBackgroundSyncEnabled)
        assertTrue(manager.enableBackgroundSyncContract().getSynchronousResult(context, Unit)!!.value)

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse(manager.isBackgroundSyncEnabled)

        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertTrue(manager.isBackgroundSyncEnabled)
    }
}
