@file:OptIn(ExperimentalVitalApi::class)

package io.tryvital.vitalhealthconnect

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import androidx.activity.result.contract.ActivityResultContract
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectClient.Companion.ACTION_HEALTH_CONNECT_SETTINGS
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Volume
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.asFlow
import androidx.work.*
import io.tryvital.client.VitalClient
import io.tryvital.client.createConnectedSourceIfNotExist
import io.tryvital.client.services.VitalPrivateApi
import io.tryvital.client.services.data.*
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalhealthcore.model.ConnectionPolicy
import io.tryvital.vitalhealthcore.model.ConnectionStatus
import io.tryvital.vitalhealthcore.model.PermissionStatus
import io.tryvital.vitalhealthcore.model.ProviderAvailability
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.SyncStatus
import io.tryvital.vitalhealthcore.model.VitalResource
import io.tryvital.vitalhealthcore.model.WritableVitalResource
import io.tryvital.vitalhealthcore.records.RecordUploader
import io.tryvital.vitalhealthcore.exceptions.ConnectionDestroyed
import io.tryvital.vitalhealthconnect.model.*
import io.tryvital.vitalhealthconnect.model.processedresource.ProcessedResourceData
import io.tryvital.vitalhealthconnect.records.*
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SyncContextTag
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress
import io.tryvital.vitalhealthcore.syncProgress.SyncProgressReporter
import io.tryvital.vitalhealthcore.syncProgress.SyncProgressStore
import io.tryvital.vitalhealthcore.workers.HistoricalPullTracker
import io.tryvital.vitalhealthcore.workers.SharedPreferencesHistoricalPullStorage
import io.tryvital.vitalhealthcore.records.UploadFailure
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SystemEventType
import io.tryvital.vitalhealthconnect.workers.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneOffset
import java.util.*
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass


@Suppress("MemberVisibilityCanBePrivate")
class VitalHealthConnectManager private constructor(
    internal val context: Context,
    internal val healthConnectClientProvider: HealthConnectClientProvider,
    internal val vitalClient: VitalClient,
    internal val recordReader: RecordReader,
    internal val recordProcessor: RecordProcessor,
    internal val recordUploader: RecordUploader,
    internal val localSyncStateManager: LocalSyncStateManager,
    internal val syncProgressReporter: SyncProgressReporter,
    internal val syncProgressStore: SyncProgressStore,
) {
    val sharedPreferences get() = vitalClient.sharedPreferences

    @OptIn(VitalPrivateApi::class)
    internal val historicalPullTracker: HistoricalPullTracker by lazy {
        HistoricalPullTracker(
            storage = SharedPreferencesHistoricalPullStorage(sharedPreferences, keyPrefix = "hc"),
            registrar = { body ->
                val response = vitalClient.vitalPrivateService.sdkStartHistoricalStage(
                    VitalClient.checkUserId(), ManualProviderSlug.HealthConnect, body
                )
                if (!response.isSuccessful) {
                    throw UploadFailure(response.code(), response.errorBody()?.string() ?: "empty body")
                }
                response.body()?.historicalPullId
            },
        )
    }
    private val permissionMutex = Mutex()
    private val connectionMutex = Mutex()

    /**
     * Pause all synchronization, both automatic syncs and any manual [syncData] calls.
     *
     * When unpausing, a sync is automatically triggered on all previously asked-for resources.
     */
    var pauseSynchronization: Boolean
        get() = sharedPreferences.getBoolean(UnSecurePrefKeys.pauseSyncKey, false)
        set(newValue) {
            check(Looper.getMainLooper().isCurrentThread)

            val oldValue = sharedPreferences.getBoolean(UnSecurePrefKeys.pauseSyncKey, false)
            sharedPreferences.edit()
                .putBoolean(UnSecurePrefKeys.pauseSyncKey, newValue)
                .apply()

            // Cancel any pending exact alarm and running sync if we are pausing.
            // NOTE: This must not depend on `isBackgroundSyncEnabled`, which also reflects the
            // current exact alarm permission. A sync can be running (e.g., foreground triggered)
            // regardless of the background sync state.
            if (!oldValue && newValue) {
                cancelPendingAlarm()
                cancelSyncWorker()
            }

            if (oldValue && !newValue) {
                // Re-schedule exact alarm if we are un-pausing.
                scheduleNextExactAlarmIfEnabled(force = true)

                // Auto-trigger a sync on unpausing
                launchAutoSyncWorker(startForeground = true) {
                    vitalLogger.info { "BgSync: sync triggered by unpause" }
                }
            }
        }

    val connectionStatus get() = localSyncStateManager.connectionStatus

    private val vitalLogger = vitalClient.vitalLogger

    @Deprecated("Use `VitalHealthConnectManager.Companion.syncNotificationBuilder` and `VitalHealthConnectManager.Companion.setSyncNotificationBuilder` instead.")
    var syncNotificationBuilder: SyncNotificationBuilder
        get() = syncNotificationBuilder(context)
        set(newValue) = setSyncNotificationBuilder(newValue)

    // Unlimited buffering for slow subscribers.
    // https://github.com/Kotlin/kotlinx.coroutines/issues/2034#issuecomment-630381961
    private val _status = MutableSharedFlow<SyncStatus>(replay = 1, extraBufferCapacity = Int.MAX_VALUE)
    val status: SharedFlow<SyncStatus> = _status

    // Use SupervisorJob so that:
    // 1. child job failure would not cancel the whole scope (it would by default of structured concurrency).
    // 2. cancelling the scope would cancel all running child jobs.
    internal var taskScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var processLifecycleObserver: LifecycleObserver

    init {
        vitalLogger.logI("VitalHealthConnectManager initialized")
        _status.tryEmit(SyncStatus.Unknown)
        localSyncStateManager.onRemoteStateStored = { refreshBackgroundSyncProgress() }
        // The historical range may have changed; pulls registered for the old one must go.
        localSyncStateManager.onPullPreferencesAdopted = { historicalPullTracker.reset() }

        taskScope.launch(Dispatchers.Main.immediate) {
            processLifecycleObserver = processLifecycleObserver(this@VitalHealthConnectManager)
                .also { ProcessLifecycleOwner.get().lifecycle.addObserver(it) }
        }

        setupSyncWorkerObservation()
    }

    private suspend fun resetAutoSync() {
        cancelSyncWorker().await()
        resetSyncProgress()
        disableBackgroundSync()
        syncProgressStore.clear()
        taskScope.cancel()
        taskScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @Suppress("unused")
    fun createPermissionRequestContract(
        readResources: Set<VitalResource> = emptySet(),
        writeResources: Set<WritableVitalResource> = emptySet(),
    ): ActivityResultContract<Unit, Deferred<PermissionOutcome>>
        = VitalPermissionRequestContract(readResources, writeResources, this, taskScope)

    @Suppress("unused")
    fun hasAskedForPermission(resource: VitalResource): Boolean {
        return sharedPreferences.getBoolean(UnSecurePrefKeys.readResourceGrant(resource), false)
    }

    @Suppress("unused")
    fun permissionStatus(resources: List<VitalResource>): Map<VitalResource, PermissionStatus> {
        return resources.associateWith { resource ->
            val hasAsked =
                sharedPreferences.getBoolean(UnSecurePrefKeys.readResourceGrant(resource), false)
            if (hasAsked) PermissionStatus.Asked else PermissionStatus.NotAsked
        }
    }

    @Suppress("unused")
    fun hasAskedForPermission(resource: WritableVitalResource): Boolean {
        return sharedPreferences.getBoolean(UnSecurePrefKeys.writeResourceGrant(resource), false)
    }

    fun resourcesWithReadPermission(): Set<VitalResource> {
        return VitalResource.values()
            .filter { sharedPreferences.getBoolean(UnSecurePrefKeys.readResourceGrant(it), false) }
            .toSet()
    }

    @Suppress("unused")
    suspend fun reloadPermissions() {
        checkAndUpdatePermissions()
    }

    internal fun resetSyncProgress() {
        val editor = sharedPreferences.edit()
        for (resource in VitalResource.values()) {
            editor.remove(UnSecurePrefKeys.syncStateKey(resource))
            editor.remove(UnSecurePrefKeys.monitoringTypesKey(resource))
            editor.remove(resource.dailyLaneWatermarkKey)
            editor.remove(resource.lastSuccessfulSyncKey)
        }
        editor.apply()
        historicalPullTracker.reset()
        localSyncStateManager.setPersistedLocalSyncState(null)
    }

    internal suspend fun checkConnectionActive(): Boolean {
        // Try to revalidate the LocalSyncState if a revalidation is due.
        // Gracefully ignore the exception thrown by getLocalSyncState().
        runCatching {
            localSyncStateManager.getLocalSyncState(
                grantedPermissions = { checkAndUpdatePermissions().third.sorted() }
            )
        }

        return localSyncStateManager.connectionStatus.value.let {
            it == ConnectionStatus.AutoConnect || it == ConnectionStatus.Connected
        }
    }

    internal suspend fun checkAndUpdatePermissions(): Triple<Set<VitalResource>, Set<VitalResource>, Set<String>> = permissionMutex.withLock {
        if (isAvailable(context) != ProviderAvailability.Installed) {
            return Triple(emptySet(), emptySet(), emptySet())
        }

        val lastKnownGrantedResources = resourcesWithReadPermission()
        val currentGrants = getGrantedPermissions(context)

        val readResourcesByStatus = VitalResource.values().groupBy { resource ->
            return@groupBy resource.recordTypeDependencies().isResourceActive { recordType ->
                val readPermission = HealthPermission.getReadPermission(recordType)
                return@isResourceActive readPermission in currentGrants
            }
        }

        val writeResourcesByStatus = WritableVitalResource.values()
            .groupBy { currentGrants.containsAll(permissionsRequiredToWriteResources(setOf(it))) }

        val upToDateGrantedResources = readResourcesByStatus.getOrDefault(true, listOf()).toSet()

        sharedPreferences.edit().run {
            readResourcesByStatus.forEach { (hasGranted, resources) ->
                resources.forEach { putBoolean(UnSecurePrefKeys.readResourceGrant(it), hasGranted) }
            }
            writeResourcesByStatus.forEach { (hasGranted, resources) ->
                resources.forEach { putBoolean(UnSecurePrefKeys.writeResourceGrant(it), hasGranted) }
            }
            apply()
        }

        // Sync progress records the background sync frequency of each granted resource.
        if (upToDateGrantedResources != lastKnownGrantedResources) {
            refreshBackgroundSyncProgress()
        }

        return Triple(upToDateGrantedResources, upToDateGrantedResources - lastKnownGrantedResources, currentGrants)
    }

    internal fun permissionsRequiredToWriteResources(resources: Set<WritableVitalResource>): Set<String> {
        val recordTypes = mutableSetOf<KClass<out Record>>()

        for (resource in resources) {
            val records = when (resource) {
                WritableVitalResource.Water -> listOf(HydrationRecord::class)
                WritableVitalResource.Glucose -> listOf(BloodGlucoseRecord::class)
            }

            recordTypes.addAll(records)
        }

        return recordTypes.map { HealthPermission.getWritePermission(it) }.toSet()
    }

    internal fun readPermissionsRequiredByResources(resources: Set<VitalResource>): Set<String> {
        return resources
            .flatMapTo(mutableSetOf()) { it.recordTypeDependencies().required }
            .map { HealthPermission.getReadPermission(it) }
            .toSet()
    }

    internal fun readPermissionsToRequestForResources(resources: Set<VitalResource>): Set<String> {
        return resources
            .flatMapTo(mutableSetOf()) { it.recordTypeDependencies().allRecordTypes }
            .map { HealthPermission.getReadPermission(it) }
            .toSet()
    }

    /**
     * @param syncNotificationBuilder When you provide a builder, Vital SDK will start resource
     * sync workers as foreground services, with the user-visible notification info returned by
     * your [SyncNotificationBuilder]. This allows the sync process to continue even when the
     * user has switched away from your app.
     */
    @SuppressLint("ApplySharedPref")
    fun configureHealthConnectClient(
        logsEnabled: Boolean = false,
        syncOnAppStart: Boolean = true,
        numberOfDaysToBackFill: Int = 30,
        syncNotificationBuilder: SyncNotificationBuilder? = null,
        connectionPolicy: ConnectionPolicy = ConnectionPolicy.AutoConnect,
    ) {
        if (VitalClient.Status.Configured !in VitalClient.status) {
            throw IllegalStateException("VitalClient has not been configured.")
        }

        if (syncNotificationBuilder != null) {
            setSyncNotificationBuilder(syncNotificationBuilder)
        }

        vitalLogger.enabled = logsEnabled

        localSyncStateManager.setConnectionPolicy(connectionPolicy)
        sharedPreferences.edit()
            .putBoolean(UnSecurePrefKeys.loggerEnabledKey, logsEnabled)
            .putBoolean(UnSecurePrefKeys.syncOnAppStartKey, syncOnAppStart)
            .putInt(UnSecurePrefKeys.numberOfDaysToBackFillKey, numberOfDaysToBackFill)
            .apply()

        taskScope.launch {
            // Try to revalidate the LocalSyncState if a revalidation is due.
            // Gracefully ignore the exception thrown by getLocalSyncState().
            runCatching {
                localSyncStateManager.getLocalSyncState(
                    grantedPermissions = { checkAndUpdatePermissions().third.sorted() }
                )
            }
        }
    }

    /**
     * Setup a Health Connect connection with this device.
     *
     * @precondition You must configure the Health SDK to use [ConnectionPolicy.Explicit].
     */
    suspend fun connect(): Unit = connectionMutex.withLock {
        if (localSyncStateManager.connectionPolicy == ConnectionPolicy.AutoConnect) {
            throw IllegalStateException("connect() only works with ConnectionPolicy.Explicit.")
        }

        val (grantedResources, grantedPermissions) = checkAndUpdatePermissions()
            .let { (a, _, c) -> a to c.sorted() }

        @OptIn(VitalPrivateApi::class)
        vitalClient.createConnectedSourceIfNotExist(ManualProviderSlug.HealthConnect, grantedPermissions)

        try {
            localSyncStateManager.getLocalSyncState(
                grantedPermissions = { grantedPermissions },
                forceRemoteCheck = true,
            )

            // Check if there are already granted read permissions.
            // If so, trigger a data sync immediately.
            if (grantedResources.isNotEmpty()) {
                taskScope.launch {
                    syncData()
                }
            }

        } catch (e: ConnectionDestroyed) {
            throw IllegalStateException("connection has been destroyed concurrently through the Junction API")
        }
    }

    /**
     * Disconnect the active Health Connect connection on this device.
     *
     * @precondition You must configure the Health SDK to use [ConnectionPolicy.Explicit].
     */
    suspend fun disconnect(): Unit = connectionMutex.withLock {
        if (localSyncStateManager.connectionPolicy == ConnectionPolicy.AutoConnect) {
            throw IllegalStateException("connect() only works with ConnectionPolicy.Explicit.")
        }

        vitalClient.userService.deregisterProvider(provider = ProviderSlug.HealthConnect)

        try {
            localSyncStateManager.getLocalSyncState(
                // We are disconnecting, so let's report empty permissions, even if technically
                // the permissions are app-bound and hence not revoked.
                grantedPermissions = { emptyList() },
                forceRemoteCheck = true
            )

            // Connection is still active unexpectedly.
            throw IllegalStateException("connection has been re-instated concurrently by another SDK installation")

        } catch (e: ConnectionDestroyed) {
            // Connection is destroyed as expected
            resetAutoSync()
            return
        }
    }

    suspend fun syncData(resources: Set<VitalResource>? = null) {
        if (pauseSynchronization) {
            return
        }

        if (VitalClient.Status.SignedIn !in VitalClient.status) {
            return
        }

        if (isSyncWorkerActive()) {
            VitalLogger.getOrCreate().info { "syncData: found active worker; wait for completion" }
            observeSyncWorkerCompleted()
            VitalLogger.getOrCreate().info { "syncData: observed worker completion" }
            return
        }

        try {
            checkAndUpdatePermissions()

            val available = resourcesWithReadPermission()
            val candidate = resources?.let { resources.intersect(available) } ?: available

            if (candidate.isEmpty()) {
                return
            }

            // Remap and deduplicate resources before spawning workers
            // e.g. (Activity | ActiveEnergyBurned | BasalEnergyBurned) => Activity
            val remappedCandidates = candidate.mapTo(mutableSetOf()) { it.remapped() }

            // Sync each resource one by one for now to lower the possibility of
            // triggering rate limit
            startSyncWorker(
                remappedCandidates,
                startForeground = true,
                tags = listOf(SyncProgress.SyncContextTag.manual)
            )

            // Wait until the sync worker completes.
            observeSyncWorkerCompleted()

        } catch (e: Exception) {
            vitalLogger.logE("Error syncing data", e)
            _status.tryEmit(SyncStatus.Unknown)
        }
    }

    /**
     * Synchronous, no suspension
     * Does not wait for [ResourceSyncStarter] completion before returning
     * Intended for [SyncBroadcastReceiver] and [processLifecycleObserver].
     *
     * If the last sync occurs recently within the [AUTO_SYNC_THROTTLE] threshold, the sync is
     * skipped.
     *
     * @param onlyDueResources Sync only the resources due per their configured background sync
     * frequency (see [resourcesDueForBackgroundSync]). Set only for exact-alarm-triggered syncs.
     * @param beforeEnqueue Block to invoke before enqueuing the work. Will not be invoke if we
     * are not going to spawn a sync worker, e.g., due to [pauseSynchronization].
     */
    internal fun launchAutoSyncWorker(
        startForeground: Boolean,
        systemEventType: SyncProgress.SystemEventType? = null,
        onlyDueResources: Boolean = false,
        beforeEnqueue: () -> Unit
    ): Boolean {
        check(Looper.getMainLooper().isCurrentThread)

        // We assume:
        // 1. Permissions in our SharedPerfs are up-to-date
        // 2. ConnectedSource is already created.
        // Fail gracefully if these assumptions are not satisfied.

        if (pauseSynchronization) {
            VitalLogger.getOrCreate().info { "BgSync: skipped by pause" }
            return false
        }

        if (shouldSkipAutoSync) {
            VitalLogger.getOrCreate().info {
                "BgSync: skipped by throttle; last synced at ${Instant.ofEpochMilli(lastAutoSyncedAt)}"
            }
            return false
        }

        if (!context.isConnectedToInternet) {
            VitalLogger.getOrCreate().info { "BgSync: skipped; no internet" }
            return false
        }

        val candidates = resourcesWithReadPermission()
        if (candidates.isEmpty()) {
            VitalLogger.getOrCreate().info { "BgSync: skipped; no grant" }
            return false
        }

        // Remap and deduplicate resources before spawning workers
        // e.g. (Activity | ActiveEnergyBurned | BasalEnergyBurned) => Activity
        val remappedCandidates = candidates.mapTo(mutableSetOf()) { it.remapped() }

        val resourcesToSync = if (onlyDueResources) {
            resourcesDueForBackgroundSync(backgroundSyncResourceStates(remappedCandidates), Instant.now())
        } else {
            remappedCandidates
        }

        if (resourcesToSync.isEmpty()) {
            VitalLogger.getOrCreate().info { "BgSync: skipped; no resource is due" }
            return false
        }

        if (resourcesToSync.size < remappedCandidates.size) {
            VitalLogger.getOrCreate().info {
                "BgSync: not due: ${remappedCandidates - resourcesToSync}"
            }
        }

        if (systemEventType != null) {
            syncProgressStore.recordSystem(resourcesToSync, systemEventType)
        }

        startSyncWorker(resourcesToSync, startForeground, emptyList(), beforeEnqueue)
        return true
    }

    suspend fun writeRecord(
        resource: WritableVitalResource,
        startDate: Instant,
        endDate: Instant,
        value: Double
    ) {
        val healthConnectClient = healthConnectClientProvider.getHealthConnectClient(context)

        when (resource) {
            WritableVitalResource.Water -> {
                healthConnectClient.insertRecords(
                    listOf(
                        HydrationRecord(
                            startTime = startDate,
                            startZoneOffset = ZoneOffset.UTC,
                            endTime = if (startDate <= endDate) startDate.plusSeconds(1) else endDate,
                            endZoneOffset = ZoneOffset.UTC,
                            volume = Volume.milliliters(value),
                            metadata = Metadata.manualEntry(),
                        )
                    )
                )
            }
            WritableVitalResource.Glucose -> {
                healthConnectClient.insertRecords(
                    listOf(
                        BloodGlucoseRecord(
                            time = startDate,
                            zoneOffset = ZoneOffset.UTC,
                            level = BloodGlucose.milligramsPerDeciliter(value),
                            metadata = Metadata.manualEntry(),
                        )
                    )
                )
            }
        }

        syncData()
    }

    @Suppress("unused")
    suspend fun read(
        resource: VitalResource,
        startTime: Instant,
        endTime: Instant,
        processorOptions: ProcessorOptions = ProcessorOptions(),
    ): ProcessedResourceData {
        return readResourceByTimeRange(
            resource.remapped(),
            startTime = startTime,
            endTime = endTime,
            stage = DataStage.Daily,
            timeZone = TimeZone.getDefault(),
            reader = recordReader,
            processor = recordProcessor,
            processorOptions = processorOptions,
        )
    }

    /**
     * Create a new [ResourceSyncStarter] for the given [resources]. It uses [ExistingWorkPolicy.KEEP],
     * so if there is an active [ResourceSyncStarter], another one would not spawn.
     *
     * The returned Job completes only after [ResourceSyncStarter] has succeeded, cancelled
     * or failed.
     *
     * Worker status change will be mirrored to SDK sync status via [updateStatusFromJob].
     */
    @SuppressLint("MissingPermission")
    private fun startSyncWorker(
        resources: Set<RemappedVitalResource>,
        startForeground: Boolean,
        tags: List<SyncProgress.SyncContextTag> = emptyList(),
        beforeEnqueue: (() -> Unit)? = null
    ) {
        val input = ResourceSyncStarterInput(resources = resources, startForeground = startForeground, tags = tags)
        val workRequest = OneTimeWorkRequestBuilder<ResourceSyncStarter>()
            .setInputData(input.toData())
            .build()

        val workManager = WorkManager.getInstance(context)
        val work = workManager.beginUniqueWork(
            WorkNames.resourceSyncStarter,
            ExistingWorkPolicy.KEEP,
            workRequest
        )

        beforeEnqueue?.invoke()
        work.enqueue()
    }

    internal fun cancelSyncWorker(): Operation {
        return WorkManager.getInstance(context)
            .cancelUniqueWork(WorkNames.resourceSyncStarter)
    }

    private suspend fun isSyncWorkerActive(): Boolean {
        val work = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkLiveData(WorkNames.resourceSyncStarter)
            .asFlow()
            .first()

        return work.hasActiveWork()
    }

    internal suspend fun observeSyncWorkerCompleted() {
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkLiveData(WorkNames.resourceSyncStarter)
            .asFlow()
            .takeWhile { it.hasActiveWork() }
            .collect()
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun setupSyncWorkerObservation() {
        // This runs as part of manager initialization, which happens on the main thread during
        // app cold start. Set up the observation in the background, since WorkManager
        // initialization and its database queries have been observed to cause ANRs.
        //
        // Note that `LiveData.asFlow()` registers its LiveData observer on the main thread by
        // itself, so the flow can be collected on any dispatcher.
        //
        // This is a permanent observation, not a cancellable task on logOut().
        GlobalScope.launch(Dispatchers.Default) {
            observeSyncWorker()
        }
    }

    private suspend fun observeSyncWorker() {
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkLiveData(WorkNames.resourceSyncStarter)
            .asFlow()
            // There should only be one [ResourceSyncStarter] at any given time.
            .mapNotNull { it.singleOrNull() }
            .onEach {
                val resources = it.progress.getStringArray("resources") ?: emptyArray()
                for (resource in resources) {
                    updateStatusFromJob(it, VitalResource.valueOf(resource))
                }

                when (it.state) {
                    WorkInfo.State.SUCCEEDED -> {
                        if (it.outputData.getBoolean(ResourceSyncStarterOutput.DEADLINE_REACHED, false)) {
                            // Android 14+: The sync was cut short to stay within the shortService
                            // FGS time limit. Do not report completion.
                            val unfinished = it.outputData.getStringArray(ResourceSyncStarterOutput.UNFINISHED_RESOURCES) ?: emptyArray()
                            for (resource in unfinished) {
                                _status.tryEmit(SyncStatus.ResourceSyncFailed(VitalResource.valueOf(resource)))
                            }
                        } else {
                            _status.tryEmit(SyncStatus.SyncingCompleted)
                        }
                    }
                    else -> {}
                }
            }
            .collect()
    }

    private fun updateStatusFromJob(workInfo: WorkInfo, resource: VitalResource) {
        when (workInfo.state) {
            WorkInfo.State.RUNNING -> _status.tryEmit(SyncStatus.ResourceSyncing(resource))
            WorkInfo.State.SUCCEEDED -> _status.tryEmit(SyncStatus.ResourceSyncingComplete(resource))
            WorkInfo.State.FAILED -> _status.tryEmit(SyncStatus.ResourceSyncFailed(resource))
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED, WorkInfo.State.CANCELLED -> {}
        }
    }

    companion object {
        private const val packageName = "com.google.android.apps.healthdata"

        private val _customSyncNotificationBuilder = AtomicReference<SyncNotificationBuilder?>(null)

        /**
         * When the Vital SDK launches a Foreground Service to handle data synchronization,
         * it asks the current [SyncNotificationBuilder] to produce a user-facing notification
         * indicating that such sync task is ongoing. This is **required** by the Android platform.
         *
         * Running as a Foreground Service ensures that Vital SDK can read from Health Connect, as well
         * as synchronization not being interrupted when the user switches away from your app.
         *
         * In some cases, the system may grant a grace period of 10 seconds before notifying the user.
         * This means if the SDK data sync ends within the grace period, the user may not be notified
         * in the end.
         *
         * Ref: https://developer.android.com/develop/background-work/services/foreground-services
         */
        fun syncNotificationBuilder(context: Context): SyncNotificationBuilder {
            // IMPORTANT: The logic here should be kept to the minimum.
            //
            // This runs between context.startForegroundService -> ServiceCompact.startForeground,
            // so every additional call increases the chance of breaching the 5-second timeout
            // imposed by the Android OS.
            return _customSyncNotificationBuilder.get()
                ?: DefaultSyncNotificationBuilder.getOrCreate(context)
        }

        fun setSyncNotificationBuilder(builder: SyncNotificationBuilder) {
            _customSyncNotificationBuilder.set(builder)
        }

        @SuppressLint("StaticFieldLeak")
        private var sharedInstance: VitalHealthConnectManager? = null

        @Suppress("unused")
        fun isAvailable(context: Context): ProviderAvailability {
            return when (HealthConnectClient.getSdkStatus(context, packageName)) {
                HealthConnectClient.SDK_UNAVAILABLE -> ProviderAvailability.NotSupportedSDK
                HealthConnectClient.SDK_AVAILABLE -> ProviderAvailability.Installed
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> ProviderAvailability.NotInstalled
                else -> ProviderAvailability.NotSupportedSDK
            }
        }

        @Suppress("unused")
        fun openHealthConnectIntent(context: Context): Intent? {
            return when (isAvailable(context)) {
                ProviderAvailability.NotSupportedSDK,
                ProviderAvailability.OnboardingIncomplete,
                ProviderAvailability.AppNotAllowed,
                ProviderAvailability.ServiceUnavailable -> null
                ProviderAvailability.NotInstalled -> {
                    Intent(Intent.ACTION_VIEW).apply {
                        data = Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata")
                        setPackage("com.android.vending")
                    }
                }
                ProviderAvailability.Installed -> {
                    Intent(ACTION_HEALTH_CONNECT_SETTINGS)
                }
            }
        }

        fun getOrCreate(context: Context): VitalHealthConnectManager = synchronized(VitalHealthConnectManager) {
            val appContext = context.applicationContext
            var instance = sharedInstance

            if (instance == null) {
                val coreClient = VitalClient.getOrCreate(appContext)
                val healthConnectClientProvider = HealthConnectClientProvider()

                val localSyncStateManager = LocalSyncStateManager(coreClient, VitalLogger.getOrCreate(), coreClient.sharedPreferences)
                val syncProgressStore = SyncProgressStore.getOrCreate(appContext, ManualProviderSlug.HealthConnect)

                instance = VitalHealthConnectManager(
                    appContext,
                    healthConnectClientProvider,
                    coreClient,
                    HealthConnectRecordReader(appContext, healthConnectClientProvider),
                    HealthConnectRecordProcessor(
                        HealthConnectRecordReader(appContext, healthConnectClientProvider),
                        HealthConnectRecordAggregator(appContext, healthConnectClientProvider),
                    ),
                    VitalClientRecordUploader(coreClient),
                    localSyncStateManager,
                    SyncProgressReporter(
                        syncProgressStore,
                        coreClient,
                        localSyncStateManager,
                        ManualProviderSlug.HealthConnect
                    ),
                    syncProgressStore,
                )
                sharedInstance = instance
                bind(instance, coreClient)
            }

            return instance
        }

        /**
         * Must be called exactly once after both Core SDK and Health SDK are initialized.
         */
        @OptIn(DelicateCoroutinesApi::class)
        private fun bind(client: VitalHealthConnectManager, coreClient: VitalClient) {
            coreClient.childSDKShouldReset
                .onEach { client.resetAutoSync() }
                .launchIn(GlobalScope + Dispatchers.Main)
        }
    }
}

private fun List<WorkInfo>?.hasActiveWork(): Boolean {
    if (isNullOrEmpty()) {
        return false
    }

    return firstOrNull { it.state in setOf(WorkInfo.State.RUNNING, WorkInfo.State.ENQUEUED) } != null
}
