package io.tryvital.vitalsamsunghealth.workers

import android.content.Context
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.asFlow
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalsamsunghealth.SyncNotificationBuilder
import io.tryvital.vitalsamsunghealth.UnSecurePrefKeys
import io.tryvital.vitalsamsunghealth.VitalSamsungHealthManager
import io.tryvital.vitalsamsunghealth.isConnectedToInternet
import io.tryvital.vitalsamsunghealth.markAutoSyncSuccess
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.workers.SyncLane
import io.tryvital.vitalhealthcore.model.VitalResource
import io.tryvital.vitalhealthcore.model.remapped
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SyncContextTag
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import java.util.UUID

internal data class ResourceSyncStarterInput(
    val resources: Set<RemappedVitalResource>,
    /**
     * Whether the work should request WorkManager to start a foregorund service.
     * For sync triggered by user interaction, or sync triggered by ProcessLifecycle ON_START,
     * this should be `true`.
     *
     * However, if the sync is triggered by [SyncOnExactAlarmService], the service itself must
     * have been an FGS. So [ResourceSyncStarter] should not start another FGS. Otherwise, it
     * violates the short service FGS requirement.
     */
    val startForeground: Boolean,

    val tags: List<SyncProgress.SyncContextTag> = emptyList(),
) {
    fun toData(): Data = Data.Builder().run {
        putStringArray("resources", resources.map { it.wrapped.toString() }.toTypedArray())
        putBoolean("startForeground", startForeground)
        putIntArray("tags", tags.map { it.rawValue }.toIntArray())
        build()
    }

    companion object {
        fun fromData(data: Data) = ResourceSyncStarterInput(
            resources = data.getStringArray("resources")?.mapTo(mutableSetOf()) {
                RemappedVitalResource(VitalResource.valueOf(it))
            } ?: emptySet(),
            startForeground = data.getBoolean("startForeground", true),
            tags = data.getIntArray("tags")?.map(SyncProgress.SyncContextTag::of) ?: emptyList()
        )
    }
}

/**
 * An umbrella worker which we use to spawn `ResourceSyncWorker`s.
 *
 * This ensures that we only need to start Foreground Service once at the beginning
 * for all the requested [VitalResource], while the app is most likely still in the foreground.
 *
 * Android OS rejects [setForeground] when the app is in background.
 */
internal class ResourceSyncStarter(appContext: Context, workerParams: WorkerParameters) :
    CoroutineWorker(appContext, workerParams) {

    private val input: ResourceSyncStarterInput by lazy {
        ResourceSyncStarterInput.fromData(inputData)
    }

    private val manager by lazy {
        VitalSamsungHealthManager.getOrCreate(applicationContext)
    }

    private val syncNotificationBuilder: SyncNotificationBuilder by lazy {
        VitalSamsungHealthManager.syncNotificationBuilder(applicationContext)
    }

    override suspend fun doWork(): Result {
        val logger = VitalLogger.getOrCreate()

        logger.logI("ResourceSyncStarter begin")
        setProgress(
            Data.Builder()
                .putStringArray("resources", input.resources.map { it.toString() }.toTypedArray())
                .build()
        )

        if (!applicationContext.isConnectedToInternet) {
            VitalLogger.getOrCreate().info { "ResourceSyncStarter: cancelled; no internet" }
            return Result.failure()
        }

        // Normally we would want to start foreground.
        // But if this worker is enqueued by SyncOnExactAlarmService, the service would have
        // already started a shortService FGS. Starting another one would violate the shortService
        // FGS requirement (that it cannot start another FGS).
        if (input.startForeground) {
            val processState = ProcessLifecycleOwner.get().lifecycle.currentState
            if (!processState.isAtLeast(Lifecycle.State.CREATED)) {
                // We aren't in foreground
                logger.logI("ResourceSyncStarter cancelled: not in foreground")
                return Result.failure()
            }

            val notification = syncNotificationBuilder.build(
                applicationContext,
                input.resources.mapTo(mutableSetOf()) { it.wrapped }
            )

            setForeground(
                ForegroundInfo(VITAL_SYNC_NOTIFICATION_ID, notification, foregroundServiceType())
            )
        } else {
            val lastSeenWorkId = manager.sharedPreferences
                .getString(UnSecurePrefKeys.lastSeenWorkIdKey, null)
                ?.let { UUID.fromString(it) }
            val workId = id

            if (lastSeenWorkId == workId) {
                // This work request is likely a retry of an interrupted ResourceSyncStarter
                // due to system restart. Since we are not in an FGS in this case, we can't read
                // Health Connect. No point to continue.
                logger.logI("ResourceSyncStarter cancelled: likely not inside FGS")
                return Result.failure()
            }

            manager.sharedPreferences.edit()
                .putString(UnSecurePrefKeys.lastSeenWorkIdKey, workId.toString())
                .apply()
        }

        // Refresh once for the whole sync. Child workers and record readers use the persisted
        // raw permission snapshot instead of querying Samsung Health before each operation.
        val grantedResources = manager.checkAndUpdatePermissions().first
            .mapTo(mutableSetOf()) { it.remapped() }
        val prioritizedResources = input.resources
            .filter { it in grantedResources }
            .sortedBy { it.wrapped.priority }

        // Run one resource sync worker in the given lane, and wait for it to finish.
        suspend fun runResourceSyncWorker(resource: RemappedVitalResource, lane: SyncLane) {
            val input = ResourceSyncWorkerInput(
                resource = resource,
                tags = input.tags,
                lane = lane,
            )

            val workRequest = OneTimeWorkRequestBuilder<ResourceSyncWorker>()
                .setInputData(input.toData())
                .addTag(resource.wrapped.name)
                .build()

            val workManager = WorkManager.getInstance(applicationContext)
            val workName = WorkNames.resourceSyncWorker(resource)
            val work = workManager.beginUniqueWork(
                workName,
                ExistingWorkPolicy.REPLACE,
                workRequest
            )

            work.workInfosLiveData.asFlow()
                .mapNotNull { workInfos -> workInfos.firstOrNull { it.id == workRequest.id } }
                .transformWhile { info ->
                    emit(info)
                    return@transformWhile when (info.state) {
                        // Work is running; continue the observation
                        WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED -> true
                        // Work has ended; stop the observation
                        WorkInfo.State.SUCCEEDED, WorkInfo.State.CANCELLED, WorkInfo.State.FAILED -> false
                    }
                }
                .onStart { work.enqueue() }
                .onCompletion {
                    if (it is CancellationException) {
                        workManager.cancelUniqueWork(workName)
                    }
                }
                // NOTE: No `flowOn(Dispatchers.Main)`. `LiveData.asFlow()` already registers its
                // observer on the main thread by itself. Everything else here (incl. the work
                // enqueue & cancellation) need not occupy the main thread, which has been
                // observed to contribute to ANRs.
                .collect {}
        }

        // Resources whose lanes all finished.
        val finishedResources = mutableSetOf<RemappedVitalResource>()

        val completed = withTimeoutOrNull(syncDeadline()) {
            // Daily lane of every resource first, so recent data is never held back by a slow
            // or failing historical backfill, and the deadline cuts into history rather than
            // recent data.
            // The daily lane does not change the sync stage, so this can be decided upfront.
            val historicalResources = prioritizedResources.filter {
                manager.sharedPreferences.isHistoricalStagePending(it)
            }.toSet()

            for (resource in prioritizedResources) {
                runResourceSyncWorker(resource, SyncLane.Daily)
                if (resource !in historicalResources) {
                    finishedResources += resource
                }
            }

            for (resource in prioritizedResources.filter { it in historicalResources }) {
                runResourceSyncWorker(resource, SyncLane.Historical)
                finishedResources += resource
            }
        }

        if (completed == null) {
            // Do not mark auto sync success, so that the next auto sync trigger is not throttled.
            //
            // Report the resources we did not get to finish, so that the status observation
            // does not report the sync as having completed.
            val unfinished = prioritizedResources.filterNot { it in finishedResources }
            logger.logI("ResourceSyncStarter ends: deadline reached; unfinished = $unfinished")

            return Result.success(
                Data.Builder()
                    .putBoolean(ResourceSyncStarterOutput.DEADLINE_REACHED, true)
                    .putStringArray(
                        ResourceSyncStarterOutput.UNFINISHED_RESOURCES,
                        unfinished.map { it.wrapped.name }.toTypedArray(),
                    )
                    .build()
            )
        }

        logger.logI("ResourceSyncStarter ends")
        manager.markAutoSyncSuccess()

        return Result.success()
    }
}

/**
 * Android 14+: [ResourceSyncStarter] always runs under a `shortService` foreground service.
 * Either WorkManager's own FGS (via [CoroutineWorker.setForeground]), or [SyncOnExactAlarmService].
 *
 * A shortService FGS has a ~3 minute time limit, after which the OS raises an ANR if the service
 * has not stopped. So we stop the sync voluntarily ahead of the limit. Any remaining work resumes
 * on the next sync trigger.
 */
private fun syncDeadline(): Duration = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
    150.seconds
} else {
    Duration.INFINITE
}

internal object ResourceSyncStarterOutput {
    /** Boolean. Whether the sync was cut short by [syncDeadline]. */
    const val DEADLINE_REACHED = "deadlineReached"

    /** String array of [io.tryvital.vitalhealthcore.model.VitalResource] names. */
    const val UNFINISHED_RESOURCES = "unfinishedResources"
}
