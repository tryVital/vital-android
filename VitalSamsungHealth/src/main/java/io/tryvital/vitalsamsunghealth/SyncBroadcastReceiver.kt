package io.tryvital.vitalsamsunghealth

import android.app.AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_BOOT_COMPLETED
import android.os.Build
import io.tryvital.client.utils.VitalLogger
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import io.tryvital.vitalhealthcore.model.ProviderAvailability
import io.tryvital.vitalsamsunghealth.workers.SyncOnExactAlarmService

const val ACTION_SYNC_DATA = "io.tryvital.vitalsamsunghealth.action.SYNC_DATA"
private val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"

class SyncBroadcastReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val handler: (Context) -> Unit = when (action) {
            ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED, ACTION_BOOT_COMPLETED, ACTION_QUICKBOOT_POWERON -> {
                { exactAlarmPermissionStateChanged(it, action) }
            }
            ACTION_SYNC_DATA -> ::exactAlarmFired
            else -> return
        }

        // These broadcasts often arrive when the app process is cold started for them.
        // SDK initialization, provider availability checks and exact alarm (re)scheduling all
        // involve disk I/O and Binder calls. Doing them on the main thread has been observed to
        // cause ANRs. So we move them to a background thread, and keep the broadcast alive
        // through `goAsync()` until the work is done.
        val pendingResult = goAsync()
        val appContext = context.applicationContext

        executor.execute {
            try {
                handler(appContext)
            } catch (exc: Throwable) {
                VitalLogger.getOrCreate().exception(exc) { "BgSync: failed to handle $action" }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun exactAlarmPermissionStateChanged(context: Context, action: String) {
        VitalLogger.getOrCreate().info { "BgSync: exactAlarmPermissionStateChanged because $action" }

        val manager = VitalSamsungHealthManager.getOrCreate(context)

        // Just in case we are on an earlier Android OS version, in which one can uninstall
        // Health Connect.
        if (VitalSamsungHealthManager.isAvailable(manager.context) != ProviderAvailability.Installed) {
            return VitalLogger.getOrCreate().info { "BgSync: SamsungHealth gone" }
        }

        manager.scheduleNextExactAlarmIfEnabled(force = true)
    }

    private fun exactAlarmFired(context: Context) {
        VitalLogger.getOrCreate().info { "BgSync: exactAlarmFired" }

        val manager = VitalSamsungHealthManager.getOrCreate(context)

        // Just in case we are on an earlier Android OS version, in which one can uninstall
        // Health Connect.
        if (VitalSamsungHealthManager.isAvailable(manager.context) != ProviderAvailability.Installed) {
            return VitalLogger.getOrCreate().info { "BgSync: SamsungHealth gone" }
        }

        // The enabled check happens atomically with the rescheduling, so that a concurrent
        // `disableBackgroundSync()` cannot leave a stray alarm behind.
        if (!manager.scheduleNextExactAlarmIfEnabled(force = true)) {
            return VitalLogger.getOrCreate().info { "BgSync: skipped launch - backgroundSync is disabled or paused" }
        }

        // By platform contract, we MUST call Context.startForegroundService.
        // But we cannot enqueue WorkManager foreground work through Context.startForegroundService.
        //
        // [SyncOnExactAlarmService] bridges this abstraction gap. It starts as a FGS, then
        // asks WorkManager to start [ResourceSyncStarter] without an FGS. It then finally waits for
        // the enqueued work to complete, before stopping itself.
        try {
            context.startForegroundService(
                Intent(context, SyncOnExactAlarmService::class.java)
            )

        } catch (exc: Throwable) {
            // startForegroundService throws ForegroundServiceStartNotAllowedException in the wild
            // for no good reason, despite handling exact alarm being an exempted case.
            // https://issuetracker.google.com/issues/307329994
            VitalLogger.getOrCreate().info { "BgSync: failed to start: ${exc::class.qualifiedName} ${exc.message}" }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && exc is ForegroundServiceStartNotAllowedException) {
                // Bail out gracefully
                return
            }

            // Rethrow the exception. It is logged by the executor task in `onReceive`.
            throw exc
        }
    }

    companion object {
        // Single thread, so that broadcasts are still handled one at a time, in order.
        private val executor: Executor by lazy { Executors.newSingleThreadExecutor() }
    }
}
