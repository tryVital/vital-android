package io.tryvital.vitalhealthconnect.workers

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalhealthconnect.VitalHealthConnectManager
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SystemEventType
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SyncOnExactAlarmService: Service() {
    private val mainScope = MainScope()

    override fun onBind(p0: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        // This logic should be identical to that in ResourceSyncStarter
        // when input.startForeground is set to true.
        val syncNotificationBuilder = VitalHealthConnectManager.syncNotificationBuilder(applicationContext)
        val notification = syncNotificationBuilder.build(applicationContext, emptySet())

        ServiceCompat.startForeground(
            this,
            VITAL_SYNC_NOTIFICATION_ID,
            notification,
            foregroundServiceType()
        )

        VitalLogger.getOrCreate().info { "BgSync: started SyncOnExactAlarmService" }

        val manager = VitalHealthConnectManager.getOrCreate(applicationContext)
        val launched = manager.launchAutoSyncWorker(
            startForeground = false,
            systemEventType = SyncProgress.SystemEventType.healthConnectCalloutBackground,
            // Only alarm-triggered syncs honour the per-resource background sync frequency.
            onlyDueResources = true,
        ) {
            VitalLogger.getOrCreate().info { "BgSync: sync triggered by SyncOnExactAlarmService" }
        }

        if (launched) {
            // Use `invokeOnCompletion` so that `done()` is called unconditionally,
            // no matter whether the job is cancelled, completed or failed.
            mainScope.launch {
                manager.observeSyncWorkerCompleted()
                this@SyncOnExactAlarmService.done()
            }
        } else {
            this.done()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        mainScope.cancel()
    }

    /**
     * Android 14+: This service runs as a `shortService` FGS, which has a ~3 minute time limit.
     * When the limit is reached, the OS calls [onTimeout], and the service must stop itself within
     * a few seconds. Otherwise, the OS raises an ANR.
     *
     * [ResourceSyncStarter] imposes its own deadline to end the sync before the limit. This is the
     * backstop in case it does not finish in time.
     */
    override fun onTimeout(startId: Int) {
        // Android 15+ invokes both overloads, so let the newer one handle it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        handleTimeout()
    }

    /**
     * Android 15+ variant of [onTimeout].
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout()
    }

    private fun handleTimeout() {
        VitalLogger.getOrCreate().info { "BgSync: SyncOnExactAlarmService timed out" }

        // Without the FGS, the sync can no longer read health data in the background.
        VitalHealthConnectManager.getOrCreate(applicationContext).cancelSyncWorker()
        done()
    }

    private fun done() {
        // `stopSelf()` also removes the foreground state and its notification. There is no need
        // to call `stopForeground()` beforehand, which is an extra (and occasionally slow) Binder
        // call on the main thread.
        this.stopSelf()
        VitalLogger.getOrCreate().info { "BgSync: stopped SyncOnExactAlarmService" }
    }
}
