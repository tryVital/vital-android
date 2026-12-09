@file:Suppress("unused")
@file:OptIn(ExperimentalVitalApi::class)

package io.tryvital.vitalhealthconnect

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.AlarmManagerCompat
import io.tryvital.client.services.data.BackgroundSyncFrequency
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalhealthconnect.model.remapped
import io.tryvital.vitalhealthconnect.workers.lastSuccessfulSyncKey
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.backfillType
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

val AUTO_SYNC_THROTTLE_DEFAULT = 5.seconds

private val BACKGROUND_SYNC_INTERVAL_MINIMUM = 15.minutes
private val BACKGROUND_SYNC_INTERVAL_DEFAULT = 1.hours

val VitalHealthConnectManager.isBackgroundSyncEnabled: Boolean
    get() = sharedPreferences.getBoolean(UnSecurePrefKeys.useExactAlarmKey, false) && context.hasExactAlarmPermission()

private fun Context.hasExactAlarmPermission(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S || getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

val VitalHealthConnectManager.backgroundSyncScheduledAt: Instant?
    get() = sharedPreferences.getLong(UnSecurePrefKeys.nextAlarmAtKey, -1)
        .takeIf { it >= System.currentTimeMillis() }
        ?.let { Instant.ofEpochMilli(it) }

var VitalHealthConnectManager.autoSyncThrottle: Duration
    get() = maxOf(
        sharedPreferences.getLong(UnSecurePrefKeys.autoSyncThrottleKey, 0).milliseconds,
        AUTO_SYNC_THROTTLE_DEFAULT,
    )
    set(newValue) {
        sharedPreferences.edit()
            .putLong(UnSecurePrefKeys.autoSyncThrottleKey, newValue.inWholeMilliseconds)
            .apply()
    }

/**
 * The local minimum interval between background sync alarms.
 *
 * Once every granted resource has a background sync frequency configured through the Junction
 * Management API, this setting is ignored in favour of the most frequent configured frequency.
 */
var VitalHealthConnectManager.backgroundSyncMinimumInterval: Duration
    get() = maxOf(
        sharedPreferences.getLong(UnSecurePrefKeys.backgroundSyncMinIntervalKey, -1).let {
            if (it > 0) {
                it.milliseconds
            } else {
                BACKGROUND_SYNC_INTERVAL_DEFAULT
            }
        },
        BACKGROUND_SYNC_INTERVAL_MINIMUM,
    )
    set(newValue) {
        sharedPreferences.edit()
            .putLong(UnSecurePrefKeys.backgroundSyncMinIntervalKey, newValue.inWholeMilliseconds)
            .apply()

        // Reschedule a pending alarm if the effective interval changed.
        reevaluateBackgroundSyncAlarm()
    }

/**
 * The background sync inputs of one resource.
 *
 * @param frequency The frequency configured through the Junction Management API; `null` if the
 * resource is not configured, i.e., it syncs on every alarm, as it did before this setting existed.
 * Throttling applies regardless of the historical stage.
 * @param lastSyncedAt When the resource last synced successfully, if ever.
 */
internal data class BackgroundSyncResourceState(
    val frequency: BackgroundSyncFrequency?,
    val lastSyncedAt: Instant?,
)

internal val BackgroundSyncFrequency.interval: Duration
    get() = when (this) {
        BackgroundSyncFrequency.Hourly -> 1.hours
        BackgroundSyncFrequency.Daily -> 24.hours
    }

/** The configured interval, or `null` if the resource is not throttled. */
private val BackgroundSyncResourceState.throttledInterval: Duration?
    get() = frequency?.interval

/**
 * The alarm interval is the most frequent need among the granted resources: the local
 * [localInterval] if any resource is unconfigured; otherwise the smallest configured interval.
 */
internal fun effectiveBackgroundSyncInterval(
    localInterval: Duration,
    resources: Collection<BackgroundSyncResourceState>,
): Duration {
    if (resources.isEmpty()) return localInterval
    return resources.minOf { it.throttledInterval ?: return localInterval }
}

/**
 * Slack for the due check, so that an alarm firing slightly early does not skip a resource
 * for a whole interval.
 */
private const val DUE_SLACK_FRACTION = 0.1

/**
 * Whether the resource should be synced by an alarm-triggered background sync: it is not
 * throttled, has never synced, or its last successful sync is at least (interval - 10%) ago.
 */
internal fun BackgroundSyncResourceState.isDueForBackgroundSync(now: Instant): Boolean {
    val interval = throttledInterval ?: return true
    val lastSyncedAt = lastSyncedAt ?: return true
    // A last sync in the future means the wall clock moved backwards. Do not wait it out.
    if (lastSyncedAt.isAfter(now)) return true

    val elapsed = java.time.Duration.between(lastSyncedAt, now).toMillis().milliseconds
    return elapsed >= interval * (1 - DUE_SLACK_FRACTION)
}

/** The resources an alarm-triggered background sync should sync. */
internal fun <Resource> resourcesDueForBackgroundSync(
    resources: Map<Resource, BackgroundSyncResourceState>,
    now: Instant,
): Set<Resource> = resources.filterValues { it.isDueForBackgroundSync(now) }.keys

internal fun VitalHealthConnectManager.backgroundSyncResourceStates(
    resources: Collection<RemappedVitalResource>,
): Map<RemappedVitalResource, BackgroundSyncResourceState> {
    val frequencies = localSyncStateManager.getPersistedLocalSyncState()?.backgroundSyncFrequencies.orEmpty()

    return resources.associateWith { resource ->
        BackgroundSyncResourceState(
            frequency = frequencies[resource.wrapped.backfillType],
            lastSyncedAt = sharedPreferences.getLong(resource.wrapped.lastSuccessfulSyncKey, -1)
                .takeIf { it >= 0 }
                ?.let(Instant::ofEpochMilli),
        )
    }
}

private fun VitalHealthConnectManager.grantedBackgroundSyncResourceStates() =
    backgroundSyncResourceStates(resourcesWithReadPermission().mapTo(mutableSetOf()) { it.remapped() })

/**
 * The frequency at which a resource syncs in the background: its configured frequency, or
 * [SyncProgress.BackgroundDeliveryFrequency.immediate] (i.e., on every alarm) if it has none.
 */
internal val BackgroundSyncResourceState.appliedFrequency: SyncProgress.BackgroundDeliveryFrequency
    get() = when (frequency) {
        null -> SyncProgress.BackgroundDeliveryFrequency.immediate
        BackgroundSyncFrequency.Hourly -> SyncProgress.BackgroundDeliveryFrequency.hourly
        BackgroundSyncFrequency.Daily -> SyncProgress.BackgroundDeliveryFrequency.daily
    }

/**
 * Records the background sync frequency of each granted resource in sync progress, which is
 * reported to the backend. Resources not granted are no longer registered.
 */
private fun VitalHealthConnectManager.recordBackgroundDeliveryProgress(
    resourceStates: Map<RemappedVitalResource, BackgroundSyncResourceState>,
) {
    val now = Instant.now()
    syncProgressStore.recordBackgroundDelivery(
        resourceStates.entries.associate { (resource, state) ->
            resource.wrapped.backfillType to SyncProgress.BackgroundDelivery(
                appliedFrequency = state.appliedFrequency,
                updatedAt = now,
            )
        }
    )
}

internal val VitalHealthConnectManager.lastAutoSyncedAt: Long
    get() = sharedPreferences.getLong(UnSecurePrefKeys.lastAutoSyncedAtKey, 0)

internal val VitalHealthConnectManager.shouldSkipAutoSync: Boolean
    get() = lastAutoSyncedAt
        .let { System.currentTimeMillis() < it + autoSyncThrottle.inWholeMilliseconds }

internal fun VitalHealthConnectManager.markAutoSyncSuccess() {
    sharedPreferences.edit()
        .putLong(UnSecurePrefKeys.lastAutoSyncedAtKey, System.currentTimeMillis())
        .apply()
}

/**
 * An [ActivityResultContract] to enable automatic data sync. This includes requesting permissions
 * from the end user whenever necessary.
 *
 * Vital SDK achieves automatic data sync through Android [AlarmManager] exact alarms.
 *
 * Refer to the [Vital Health Connect guide for full context and setup instructions](https://docs.tryvital.io/wearables/guides/android_health_connect).
 *
 * ## Gist on Exact Alarms
 *
 * "Exact Alarm" here refers to the Android Exact Alarm mechanism. The Vital SDK asks the Android OS
 * to fire the next data sync after the effective interval, which defaults to 60 minutes. The OS
 * may fulfill the request at the requested time, e.g., when the user happens to be actively using
 * the device. However, it may also choose to defer it arbitrarily, under the influence of
 * power-saving policies like [Doze mode](https://developer.android.com/training/monitoring-device-state/doze-standby#understand_doze).
 *
 * On Android 12 (API Level 31) or above, this contract would automatically initiate the OS-required
 * user consent flow for Exact Alarm usage. If the permission has been granted prior, this activity
 * contract shall return synchronously.
 *
 * On Android 13 (API Level 33) or above, you have the option to use (with platform policy caveats)
 * the [android.Manifest.permission.USE_EXACT_ALARM] permission instead, which does not require an
 * explicit consent flow. This contract would return synchronously in this scenario.
 *
 * Regardless of API Level, your App Manifest must declare [android.Manifest.permission.RECEIVE_BOOT_COMPLETED].
 * Otherwise, background sync stops once the phone encounters a cold reboot or a quick restart.
 *
 * @return `true` if the background sync has been enabled successfully. `false` otherwise.
 */
fun VitalHealthConnectManager.enableBackgroundSyncContract() = object: ActivityResultContract<Unit, Boolean>() {
    override fun getSynchronousResult(
        context: Context,
        input: Unit?
    ): SynchronousResult<Boolean>? {
        if (context.hasExactAlarmPermission()) {
            VitalLogger.getOrCreate().info { "BgSync: can enable exact alarm non-interactively" }
            return enableBackgroundSync().let(::SynchronousResult)
        }

        return null
    }

    @SuppressLint("InlinedApi")
    override fun createIntent(context: Context, input: Unit?): Intent {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)

        VitalLogger.getOrCreate().info { "BgSync: will request explicit exact alarm permission" }
        return Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            Uri.parse("package:${context.packageName}")
        )
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Boolean {
        VitalLogger.getOrCreate().info { "BgSync: permission request result: $resultCode" }

        // Settings can return RESULT_CANCELED even when the user granted access. So we re-read
        // the current permission state instead of relying on the result code.
        if (context.hasExactAlarmPermission()) {
            return enableBackgroundSync()
        }

        // The user returned without granting access. Clear any earlier opt-in, so that the stored
        // state matches the `false` we report. Otherwise, a later grant (for any reason) would
        // silently resume background sync that the host app was told is not enabled.
        disableBackgroundSync()
        return false
    }
}

fun VitalHealthConnectManager.disableBackgroundSync() {
    check(Looper.getMainLooper().isCurrentThread)

    // The alarm cancellation and the flag update must be atomic with respect to
    // [scheduleNextExactAlarmIfEnabled], so that it cannot reschedule after we have disabled.
    synchronized(exactAlarmLock) {
        cancelPendingAlarmLocked()

        sharedPreferences.edit()
            .putLong(UnSecurePrefKeys.nextAlarmAtKey, -1)
            .remove(UnSecurePrefKeys.scheduledAlarmIntervalKey)
            .putBoolean(UnSecurePrefKeys.useExactAlarmKey, false)
            .apply()

        syncProgressStore.recordBackgroundDelivery(emptyMap())
    }

    VitalLogger.getOrCreate().info { "BgSync: disabled" }
}

/**
 * Serializes exact alarm (re)scheduling and the background sync enabled flag, which are accessed
 * on the main thread (process lifecycle, public APIs) as well as on a background thread
 * ([SyncBroadcastReceiver]).
 */
private val exactAlarmLock = Any()

internal fun VitalHealthConnectManager.cancelPendingAlarm() = synchronized(exactAlarmLock) {
    cancelPendingAlarmLocked()
}

private fun VitalHealthConnectManager.cancelPendingAlarmLocked() {
    val pendingIntent = makeSyncPendingIntent(PendingIntent.FLAG_NO_CREATE)
    if (pendingIntent != null) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        pendingIntent.cancel()
        alarmManager.cancel(pendingIntent)

        VitalLogger.getOrCreate().info { "BgSync: cancelled alarm" }
    } else {
        VitalLogger.getOrCreate().info { "BgSync: skipped cancelling; found none" }
    }
}

/**
 * This is private. Customers should all use [enableBackgroundSyncContract], which has integrated
 * permission handling.
 */
private fun VitalHealthConnectManager.enableBackgroundSync(): Boolean = synchronized(exactAlarmLock) {
    scheduleNextExactAlarmLocked(force = false).also { success ->
        sharedPreferences.edit()
            .putBoolean(UnSecurePrefKeys.useExactAlarmKey, success)
            .apply()
    }
}

/**
 * Re-applies the effective background sync interval after it may have changed (remote sync state
 * stored, resource grants changed, or the local minimum interval changed). Thread-safe; runs on
 * the caller's thread.
 */
internal fun VitalHealthConnectManager.reevaluateBackgroundSyncAlarm() {
    scheduleNextExactAlarmIfEnabled(force = false)
}

/**
 * (Re)schedule the next exact alarm, but only if background sync is enabled. The check and the
 * scheduling happen atomically with respect to [disableBackgroundSync].
 *
 * Thread-safe. Can be called from any thread.
 *
 * @return `true` if background sync is enabled and the alarm is scheduled.
 */
internal fun VitalHealthConnectManager.scheduleNextExactAlarmIfEnabled(force: Boolean): Boolean = synchronized(exactAlarmLock) {
    if (!isBackgroundSyncEnabled) {
        VitalLogger.getOrCreate().info { "BgSync: scheduling skipped; background sync is disabled" }
        return@synchronized false
    }

    scheduleNextExactAlarmLocked(force)
}

private fun VitalHealthConnectManager.scheduleNextExactAlarmLocked(force: Boolean): Boolean {
    if (pauseSynchronization) {
        VitalLogger.getOrCreate().info { "BgSync: scheduling skipped; sync is paused" }
        return false
    }

    if (!context.hasExactAlarmPermission()) {
        VitalLogger.getOrCreate().info { "BgSync: scheduling aborted; no permission to use exact alarm" }
        return false
    }

    val now = System.currentTimeMillis()
    val hasPendingIntent = makeSyncPendingIntent(PendingIntent.FLAG_NO_CREATE) != null

    val resourceStates = grantedBackgroundSyncResourceStates()
    // Configuration or grants may have changed even when the alarm interval has not.
    recordBackgroundDeliveryProgress(resourceStates)

    val interval = effectiveBackgroundSyncInterval(backgroundSyncMinimumInterval, resourceStates.values)
        .inWholeMilliseconds
    val scheduledInterval = sharedPreferences.getLong(UnSecurePrefKeys.scheduledAlarmIntervalKey, -1)
    val forceReschedule = force || scheduledInterval != interval
    val scheduledAt = sharedPreferences.getLong(UnSecurePrefKeys.nextAlarmAtKey, -1)
    if (hasPendingIntent && scheduledAt >= now && !forceReschedule) {
        // Pending alarm not yet fired; skip setting a new one
        VitalLogger.getOrCreate().info { "BgSync: scheduling skipped; existing at ${Instant.ofEpochMilli(scheduledAt)}" }
        return true
    }

    val nextAlarmAt = now + interval

    // The requested alarm time is subject to OS throttling such as Doze mode.
    AlarmManagerCompat.setExact(
        context.getSystemService(AlarmManager::class.java),
        AlarmManager.RTC_WAKEUP,
        nextAlarmAt,
        makeSyncPendingIntent(PendingIntent.FLAG_UPDATE_CURRENT)!!,
    )

    sharedPreferences.edit()
        .putLong(UnSecurePrefKeys.nextAlarmAtKey, nextAlarmAt)
        .putLong(UnSecurePrefKeys.scheduledAlarmIntervalKey, interval)
        .apply()

    VitalLogger.getOrCreate().info { "BgSync: scheduled next alarm at ${Instant.ofEpochMilli(nextAlarmAt)}" }
    return true
}

internal fun VitalHealthConnectManager.makeSyncPendingIntent(flags: Int): PendingIntent? {
    val syncBroadcastReceiver = Intent(context, SyncBroadcastReceiver::class.java)
    syncBroadcastReceiver.action = ACTION_SYNC_DATA

    return PendingIntent.getBroadcast(
        context,
        0,
        syncBroadcastReceiver,
        flags or PendingIntent.FLAG_IMMUTABLE,
    )
}
