package io.tryvital.vitalhealthconnect.workers

import android.content.Context
import android.content.SharedPreferences
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.response.ChangesResponse
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.adapters.PolymorphicJsonAdapterFactory
import io.tryvital.client.VitalClient
import io.tryvital.client.services.data.DataStage
import io.tryvital.client.services.data.UploadChunkInfo
import io.tryvital.client.utils.InstantJsonAdapter
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalhealthconnect.HealthConnectClientProvider
import io.tryvital.vitalhealthconnect.UnSecurePrefKeys
import io.tryvital.vitalhealthconnect.VitalHealthConnectManager
import io.tryvital.vitalhealthcore.exceptions.ConnectionDestroyed
import io.tryvital.vitalhealthcore.exceptions.ConnectionPaused
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.VitalResource
import io.tryvital.vitalhealthconnect.model.processedresource.ProcessedResourceData
import io.tryvital.vitalhealthconnect.model.processedresource.merged
import io.tryvital.vitalhealthconnect.model.recordTypeChangesToTriggerSync
import io.tryvital.vitalhealthconnect.records.HealthConnectRecordAggregator
import io.tryvital.vitalhealthconnect.records.HealthConnectRecordProcessor
import io.tryvital.vitalhealthconnect.records.HealthConnectRecordReader
import io.tryvital.vitalhealthconnect.records.ProcessorOptions
import io.tryvital.vitalhealthconnect.records.RecordProcessor
import io.tryvital.vitalhealthconnect.records.RecordReader
import io.tryvital.vitalhealthcore.records.RecordUploader
import io.tryvital.vitalhealthconnect.records.VitalClientRecordUploader
import io.tryvital.vitalhealthconnect.reevaluateBackgroundSyncAlarm
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SyncContextTag
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SyncID
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress
import io.tryvital.vitalhealthcore.syncProgress.SyncProgress.SyncStatus
import io.tryvital.vitalhealthcore.workers.LocalSyncState
import io.tryvital.vitalhealthcore.workers.SyncLane
import io.tryvital.vitalhealthcore.workers.HistoricalFailureOutcome
import io.tryvital.vitalhealthcore.workers.HistoricalPull
import io.tryvital.vitalhealthcore.ext.redactedStackTrace
import io.tryvital.vitalhealthcore.workers.HistoricalReadFailure
import io.tryvital.vitalhealthcore.model.backfillType
import io.tryvital.vitalhealthcore.records.UploadFailure
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.TimeZone
import kotlin.reflect.KClass

const val VITAL_SYNC_NOTIFICATION_ID = 123

internal val moshi by lazy {
    Moshi.Builder()
        .add(Instant::class.java, InstantJsonAdapter)
        .add(ResourceSyncState.adapterFactory)
        .build()
}

internal data class ResourceSyncWorkerInput(
    val resource: RemappedVitalResource,
    val tags: List<SyncProgress.SyncContextTag> = emptyList(),
    /** `null`: both lanes in one go, i.e., the stage the resource is in. Work enqueued by older SDK versions. */
    val lane: SyncLane? = null,
) {
    fun toData(): Data = Data.Builder().run {
        putString("resource", resource.toString())
        putIntArray("tags", tags.map { it.rawValue }.toIntArray())
        lane?.let { putString("lane", it.name) }
        build()
    }

    companion object {
        fun fromData(data: Data) = ResourceSyncWorkerInput(
            resource = RemappedVitalResource(
                VitalResource.valueOf(
                    data.getString("resource") ?: throw IllegalArgumentException("Missing resource")
                )
            ),
            tags = data.getIntArray("tags")?.map(SyncProgress.SyncContextTag::of) ?: emptyList(),
            lane = data.getString("lane")?.let(SyncLane::valueOf),
        )
    }
}

@JsonClass(generateAdapter = false)
internal sealed class ResourceSyncState {
    @JsonClass(generateAdapter = true)
    data class Historical(val start: Instant, val end: Instant) : ResourceSyncState() {
        override fun toString(): String = "historical(${start} ..< ${end})"
    }

    @JsonClass(generateAdapter = true)
    data class Incremental(val changesToken: String?, val lastSync: Instant) : ResourceSyncState() {
        override fun toString(): String =
            "incremental($changesToken; lastSync=${lastSync})"
    }

    companion object {
        val adapterFactory: PolymorphicJsonAdapterFactory<ResourceSyncState>
            get() = PolymorphicJsonAdapterFactory.of(ResourceSyncState::class.java, "type")
                .withSubtype(Historical::class.java, "historical")
                .withSubtype(Incremental::class.java, "incremental")
    }
}

internal sealed class SyncInstruction {
    data class DoHistorical(val start: Instant, val end: Instant) : SyncInstruction() {
        override fun toString(): String = "doHistorical(${start} ..< ${end})"
    }

    data class DoIncremental(val changesToken: String?, val lastSync: Instant, val start: Instant, val end: Instant? = null) :
        SyncInstruction() {
        override fun toString(): String =
            "doIncremental($changesToken at ${lastSync}; start = ${start}; end = ${end})"
    }
}

internal class ResourceSyncWorker(appContext: Context, workerParams: WorkerParameters) :
    CoroutineWorker(appContext, workerParams) {

    private val input: ResourceSyncWorkerInput by lazy {
        ResourceSyncWorkerInput.fromData(inputData)
    }

    private val vitalClient: VitalClient by lazy {
        VitalClient.getOrCreate(applicationContext)
    }
    private val manager: VitalHealthConnectManager by lazy {
        VitalHealthConnectManager.getOrCreate(applicationContext)
    }
    private val sharedPreferences: SharedPreferences get() = vitalClient.sharedPreferences
    private val healthConnectClientProvider get() = manager.healthConnectClientProvider
    private val recordReader: RecordReader get() = manager.recordReader
    private val recordProcessor: RecordProcessor get() = manager.recordProcessor
    private val recordUploader: RecordUploader get() = manager.recordUploader
    private val localSyncStateManager: LocalSyncStateManager get() = manager.localSyncStateManager
    private val syncProgressStore get() = manager.syncProgressStore
    private val syncProgressReporter get() = manager.syncProgressReporter
    private val vitalLogger = VitalLogger.getOrCreate()

    private val syncID by lazy {
        SyncProgress.SyncID(
            resource = input.resource.wrapped,
            tags = input.tags.toSet() + listOfNotNull(
                SyncProgress.SyncContextTag.historicalStage.takeIf { input.lane == SyncLane.Historical }
            ),
        )
    }

    override suspend fun doWork(): Result {
        syncProgressReporter.syncBegin(syncID)

        try {
            val result = doActualWork()
            syncProgressStore.recordSync(syncID, SyncProgress.SyncStatus.completed)
            markSyncSuccess()

            return result

        } catch (e: ConnectionPaused) {
            syncProgressStore.recordSync(
                syncID,
                SyncProgress.SyncStatus.connectionPaused,
            )
            vitalLogger.logI("${input.resource}: skipped because backend reported connection pause")
            return Result.success()

        } catch (e: ConnectionDestroyed) {
            syncProgressStore.recordSync(
                syncID,
                SyncProgress.SyncStatus.connectionDestroyed,
            )
            vitalLogger.logI("${input.resource}: skipped because backend reported connection destroyed")
            return Result.success()

        } catch (exc: CancellationException) {
            syncProgressStore.recordSync(
                syncID,
                SyncProgress.SyncStatus.cancelled,
            )
            throw exc

        } catch (exc: Throwable) {
            syncProgressStore.recordSync(
                syncID,
                SyncProgress.SyncStatus.error,
                errorDetails = exc.redactedStackTrace()
            )
            throw exc

        } finally {
            syncProgressStore.flush()
            syncProgressReporter.syncEnded(applicationContext, syncID)
        }
    }

    /**
     * Each instance of ResourceSyncWorker is responsible to sync one specific VitalResource type.
     * Sync state of each VitalResource type is stored and advanced independently.
     *
     * This separation enables the SDK to function with only partial permission grants (e.g., due to
     * resource types not needed by the customers, permissions not having been requested, or user
     * having revoked the permission).
     *
     * ## Generic Backfill process
     * generic_backfill(data_stage, start, end)
     * 1. Fetch initial changes token T_0.
     * 2. Fetch data given `[start, end)`
     * 3. Fetch any changes since T_0, and receive a new token T_1.
     * 4. Upload all fetched data with `stage=${data_stage}`
     * 5. Store (end, token T_1) as ResourceSyncState.Incremental.
     *
     * ## Historical stage
     * i.e. state is ResourceSyncState.Historical
     *
     * 1. `generic_backfill(stage="historical", start=now() - N days, end=now())`
     *
     * ## Daily/Incremental stage
     * i.e. state is ResourceSyncState.Incremental
     *
     * 1. Fetch any changes since `state.changesToken`.
     * 2. If fetch is successful:
     *     a. Upload all fetched data with `stage=daily`
     *     b. Store (now, token T_n) as ResourceSyncState.Incremental.
     * 3. If fetch has failed because e.g., token has expired:
     *    https://developer.android.com/guide/health-and-fitness/health-connect/data-and-data-types/differential-changes-api#integrating_with_the_differential_changes_api
     *    https://developer.android.com/guide/health-and-fitness/health-connect/common-workflows/sync-data#practical_considerations
     *     a. Fetch the maximum timestamp of the resource type as `max`.
     *     b. `generic_backfill(stage="daily", start=max(), end=now())`
     */
    private suspend fun doActualWork(): Result {
        val timeZone = TimeZone.getDefault()

        val (instruction, localSyncState) = computeSyncInstruction()

        vitalLogger.logI("${input.resource}: $instruction")

        val processorOptions = ProcessorOptions(
            perDeviceActivityTS = localSyncState.perDeviceActivityTS
        )

        when (instruction) {
            is SyncInstruction.DoHistorical -> when (input.lane) {
                SyncLane.Daily -> dailyLaneCatchUp(instruction, timeZone, processorOptions)
                SyncLane.Historical, null -> historicalBackfill(instruction, timeZone, processorOptions)
            }

            is SyncInstruction.DoIncremental -> when (input.lane) {
                SyncLane.Daily, null -> incrementalBackfill(instruction, timeZone, processorOptions)
                SyncLane.Historical -> vitalLogger.info { "${input.resource}: historical lane: nothing to do" }
            }
        }

        // TODO: Report synced vs nothing to sync
        return Result.success()
    }


    private suspend fun computeSyncInstruction(): Pair<SyncInstruction, LocalSyncState> {
        val resourceSyncState = sharedPreferences.getJson<ResourceSyncState>(input.resource.wrapped.syncStateKey)

        val localSyncState = localSyncStateManager.getLocalSyncState(
            grantedPermissions = { manager.checkAndUpdatePermissions().third.sorted() },
            onRevalidation = {
                syncProgressStore.recordSync(syncID, SyncStatus.revalidatingSyncState)
            }
        )

        val now = Instant.now()
        val reconciledStart = localSyncState.historicalStartDate(input.resource)
        val reconciledEnd = localSyncState.ingestionEnd ?: now

        val instruction = when (resourceSyncState) {
            is ResourceSyncState.Incremental -> SyncInstruction.DoIncremental(
                changesToken = resourceSyncState.changesToken,
                lastSync = resourceSyncState.lastSync,
                start = reconciledStart,
                end = reconciledEnd,
            )
            is ResourceSyncState.Historical -> SyncInstruction.DoHistorical(
                start = maxOf(reconciledStart, resourceSyncState.start),
                end = maxOf(resourceSyncState.end, reconciledEnd),
            )
            null -> SyncInstruction.DoHistorical(
                start = reconciledStart,
                end = reconciledEnd,
            )
        }

        return instruction to localSyncState
    }

    /**
     * The daily lane while the historical stage is pending: upload the recent days as daily data,
     * so they are not held back by the historical stage. The sync state is left untouched; the
     * historical stage later covers the same range, and the backend deduplicates.
     *
     * The range is `[max(historical start, end - 7 days, last catch-up end - 1 day), end)` with
     * `end` clamped to now: anchored to now, not to the historical stage anchor, which can lie
     * weeks back. The watermark keeps repeated syncs from re-uploading the same days while history
     * is pending; the 1-day overlap picks up data written late with past timestamps (e.g. a
     * wearable syncing to the phone hours later).
     */
    private suspend fun dailyLaneCatchUp(
        instruction: SyncInstruction.DoHistorical,
        timeZone: TimeZone,
        processorOptions: ProcessorOptions,
    ) {
        // The ingestion end from the backend is the end of a day, i.e. possibly in the future.
        val end = minOf(instruction.end, Instant.now())
        val watermarkKey = input.resource.wrapped.dailyLaneWatermarkKey
        val watermark = sharedPreferences.getLong(watermarkKey, -1)
            .takeIf { it >= 0 }
            ?.let(Instant::ofEpochMilli)

        val start = listOfNotNull(
            instruction.start,
            end.minus(SyncLane.DAILY_LANE_LOOKBACK_DAYS, ChronoUnit.DAYS),
            watermark?.minus(SyncLane.DAILY_LANE_OVERLAP_DAYS, ChronoUnit.DAYS),
        ).max()

        if (!start.isBefore(end)) {
            vitalLogger.info { "${input.resource}: daily lane: empty range" }
            return
        }

        vitalLogger.info { "${input.resource}: daily lane catch-up $start ..< $end" }

        val data = readResourceByTimeRange(
            resource = input.resource,
            startTime = start,
            endTime = end,
            stage = DataStage.Daily,
            timeZone = timeZone,
            reader = recordReader,
            processor = recordProcessor,
            processorOptions = processorOptions,
        )

        if (data.isNotEmpty()) {
            uploadResources(
                data,
                uploader = recordUploader,
                stage = DataStage.Daily,
                timeZoneId = timeZone.id,
                userId = VitalClient.checkUserId(),
            )
        }

        synchronized(SyncLane.stateLock) {
            // The historical lane may have finished meanwhile. The watermark must not outlive it.
            if (sharedPreferences.isHistoricalStagePending(input.resource)) {
                sharedPreferences.edit()
                    .putLong(watermarkKey, end.toEpochMilli())
                    .apply()
            }
        }
    }

    /**
     * The historical stage, tracked as an SDK historical pull when the backend supports it
     * (see [HistoricalPullTracker]).
     */
    private suspend fun historicalBackfill(
        state: SyncInstruction.DoHistorical,
        timeZone: TimeZone,
        processorOptions: ProcessorOptions,
    ) {
        val type = input.resource.wrapped.backfillType
        val tracker = manager.historicalPullTracker
        val pull = tracker.begin(type, state.start, state.end)

        if (pull.closePending) {
            return closeSkippedHistoricalStage(pull, timeZone)
        }

        try {
            genericBackfill(
                stage = DataStage.Historical,
                start = state.start,
                end = state.end,
                timeZone = timeZone,
                processorOptions = processorOptions,
                chunk = tracker.chunkInfo(pull, isFinalChunk = true),
                // The pull range is frozen at registration, and must be reported consistently.
                reportedRange = pull.rangeStart to pull.rangeEnd,
            )
            tracker.complete(type)
            manager.reevaluateBackgroundSyncAlarm()

        } catch (exc: CancellationException) {
            // e.g. the shortService FGS deadline. Never counted as a failure.
            throw exc

        } catch (exc: Throwable) {
            when (val outcome = tracker.recordFailure(type, pull, exc)) {
                HistoricalFailureOutcome.Skip -> {
                    // Not `$exc`: Retrofit's encoding error message embeds the payload (health data).
                    vitalLogger.info { "${input.resource}: historical stage skipped: ${exc::class.java.simpleName}" }
                    closeSkippedHistoricalStage(tracker.begin(type, pull.rangeStart, pull.rangeEnd), timeZone)
                }
                else -> {
                    vitalLogger.info { "${input.resource}: historical stage failed ($outcome)" }
                    throw exc
                }
            }
        }
    }

    /**
     * Close a skipped historical window: an empty final upload carrying the skipped windows,
     * then move on to the incremental stage. If the upload fails, only this upload is retried
     * on the next sync (until it succeeds), never the read.
     */
    private suspend fun closeSkippedHistoricalStage(pull: HistoricalPull, timeZone: TimeZone) {
        val type = input.resource.wrapped.backfillType
        val tracker = manager.historicalPullTracker

        // Taken before the close upload, so that a failure here leaves the pull intact.
        val changesToken = captureAnchorChangesToken()

        try {
            uploadResources(
                emptyResourceData(input.resource),
                uploader = recordUploader,
                stage = DataStage.Historical,
                start = pull.rangeStart,
                end = pull.rangeEnd,
                timeZoneId = timeZone.id,
                userId = VitalClient.checkUserId(),
                chunk = tracker.closeChunkInfo(pull),
            )
        } catch (exc: UploadFailure) {
            // Retry only the close on the next sync, re-registering first if the pull was superseded.
            tracker.recordCloseFailure(type, pull, exc)
            throw exc
        }

        // Leave the historical stage before forgetting the pull, so an interruption in between
        // cannot re-register and re-run a stage that has been closed.
        setIncremental(token = changesToken)
        tracker.complete(type)
        manager.reevaluateBackgroundSyncAlarm()
    }

    private suspend fun incrementalBackfill(
        state: SyncInstruction.DoIncremental,
        timeZone: TimeZone,
        processorOptions: ProcessorOptions,
    ) {
        val userId = VitalClient.checkUserId()
        val client = healthConnectClientProvider.getHealthConnectClient(applicationContext)

        // If the resource does not use record changes monitoring,
        // use the generic backfill path
        if (!useRecordChangesForIncrementalBackfill) {
            return genericBackfill(
                stage = DataStage.Daily,
                start = state.lastSync,
                end = minOf(Instant.now(), state.end ?: Instant.now()),
                timeZone = timeZone,
                processorOptions = processorOptions,
            )
        }

        val recordTypesToMonitor = recordTypesToMonitor().toSimpleNameSet()
        val monitoringTypes = monitoringRecordTypes()

        // The types being monitored by the current `changesToken` no longer match the set
        // we want to monitor, probably due to permission changes.
        // Treat this as if the changesToken has expired.
        if (state.changesToken == null || recordTypesToMonitor != monitoringTypes) {
            vitalLogger.info { "${input.resource}: types to monitor have changed from $monitoringTypes to $recordTypesToMonitor" }

            return genericBackfill(
                stage = DataStage.Daily,
                start = state.lastSync,
                end = minOf(Instant.now(), state.end ?: Instant.now()),
                timeZone = timeZone,
                processorOptions = processorOptions,
            )
        }

        var token = checkNotNull(state.changesToken)
        var changes: ChangesResponse

        do {
            changes = client.getChanges(token)

            if (changes.changesTokenExpired) {
                vitalLogger.info { "${input.resource}: changesToken expired" }

                return genericBackfill(
                    stage = DataStage.Daily,
                    start = state.lastSync,
                    end = minOf(Instant.now(), state.end ?: Instant.now()),
                    timeZone = timeZone,
                    processorOptions = processorOptions,
                )
            }

            if (changes.changes.isNotEmpty()) {
                vitalLogger.info { "${input.resource}: found ${changes.changes.count()} changes" }

                val delta = processChangesResponse(
                    resource = input.resource,
                    responses = changes,
                    timeZone = timeZone,
                    processor = recordProcessor,
                    processorOptions = processorOptions,
                    end = state.end,
                )

                syncProgressStore.recordSync(syncID, SyncProgress.SyncStatus.readChunk)

                // Skip empty POST requests
                if (delta.isNotEmpty()) {
                    uploadResources(
                        delta,
                        uploader = recordUploader,
                        stage = DataStage.Daily,
                        timeZoneId = timeZone.id,
                        userId = userId,
                    )
                    syncProgressStore.recordSync(syncID, SyncProgress.SyncStatus.uploadedChunk, dataCount = delta.count)

                } else {
                    syncProgressStore.recordSync(syncID, SyncProgress.SyncStatus.noData)
                }

            } else {
                vitalLogger.info { "${input.resource}: found no change" }
            }

            // Since we have successfully uploaded this batch of changes,
            // save the next change token, in case we get rate limited on the
            // next `getChanges(token)` call.
            setIncremental(token = changes.nextChangesToken)
            token = changes.nextChangesToken

        } while (changes.hasMore)
    }

    private suspend fun genericBackfill(
        stage: DataStage,
        start: Instant,
        end: Instant,
        timeZone: TimeZone,
        processorOptions: ProcessorOptions,
        chunk: UploadChunkInfo = UploadChunkInfo.Final,
        reportedRange: Pair<Instant, Instant>? = null,
    ) {
        val userId = VitalClient.checkUserId()
        val client = healthConnectClientProvider.getHealthConnectClient(applicationContext)

        val anchorChangesToken = captureAnchorChangesToken()

        val (stageStart, stageEnd) = when (stage) {
            // Historical stage must pass the same start ..< end throughout all the chunks.
            DataStage.Historical -> reportedRange ?: Pair(start, end)
            DataStage.Daily -> Pair(null, null)
        }

        vitalLogger.info { "${input.resource}: generic backfill $start ..< $end" }

        // TODO: Chunk by days
        val allData = mutableListOf<ProcessedResourceData>()
        allData += try {
            readResourceByTimeRange(
                resource = input.resource,
                startTime = start,
                endTime = end,
                stage = stage,
                timeZone = timeZone,
                reader = recordReader,
                processor = recordProcessor,
                processorOptions = processorOptions,
            )
        } catch (exc: IllegalArgumentException) {
            // The store rejected the request as invalid. This repeats on every retry.
            if (stage == DataStage.Historical) throw HistoricalReadFailure(exc) else throw exc
        }

        var tokenToStore: String? = null

        if (useRecordChangesForIncrementalBackfill) {
            tokenToStore = checkNotNull(anchorChangesToken)
            var changes: ChangesResponse

            do {
                changes = client.getChanges(tokenToStore!!)
                check(!changes.changesTokenExpired)

                vitalLogger.info { "${input.resource}: found ${changes.changes.count()} new changes after range request" }

                tokenToStore = changes.nextChangesToken

                if (changes.changes.isNotEmpty()) {
                    allData += processChangesResponse(
                        resource = input.resource,
                        responses = changes,
                        timeZone = timeZone,
                        processor = recordProcessor,
                        processorOptions = processorOptions,
                    )
                }

            } while (changes.hasMore)
        }

        val mergedData = allData.merged()
        // We always make a POST request in DataStage.Historical, even if there is no data, so that
        // the historical.data.*.created event is consistently triggered.
        //
        // Only skip empty POST requests when we are in DataStage.Daily.
        val shouldUpload = stage == DataStage.Historical || mergedData.isNotEmpty()

        if (shouldUpload) {
            uploadResources(
                mergedData,
                uploader = recordUploader,
                stage = stage,
                start = stageStart,
                end = stageEnd,
                timeZoneId = timeZone.id,
                userId = userId,
                chunk = chunk,
            )
        }

        setIncremental(token = tokenToStore)
    }

    /**
     * Get a changes token for the record types this resource monitors, if it uses record changes
     * for incremental sync. Taken before reading, so the token covers anything written during the read.
     */
    private suspend fun captureAnchorChangesToken(): String? {
        if (!useRecordChangesForIncrementalBackfill) return null

        val client = healthConnectClientProvider.getHealthConnectClient(applicationContext)
        val recordTypesToMonitor = recordTypesToMonitor()
        val token = client.getChangesToken(ChangesTokenRequest(recordTypes = recordTypesToMonitor))

        sharedPreferences.edit()
            .putStringSet(
                input.resource.wrapped.monitoringTypesKey,
                recordTypesToMonitor.toSimpleNameSet()
            )
            .apply()

        return token
    }

    private fun monitoringRecordTypes(): Set<String> {
        return sharedPreferences.getStringSet(input.resource.wrapped.monitoringTypesKey, null) ?: setOf()
    }

    private val useRecordChangesForIncrementalBackfill by lazy {
        input.resource.wrapped.recordTypeChangesToTriggerSync().isNotEmpty()
    }

    /**
     * Health Connect rejects the request if we include [Record] types we do not have permission
     * for. So we need to proactively filter out [Record] types based on what read permissions we
     * have at the moment.
     */
    private suspend fun recordTypesToMonitor(): Set<KClass<out Record>> {
        val client = healthConnectClientProvider.getHealthConnectClient(applicationContext)
        val grantedPermissions = client.permissionController.getGrantedPermissions()

        return input.resource.wrapped.recordTypeChangesToTriggerSync()
            .filterTo(mutableSetOf()) { recordType ->
                HealthPermission.getReadPermission(recordType) in grantedPermissions
            }
    }

    /**
     * Record when recent data of this resource last synced, for the background sync due check.
     * The historical lane alone does not count: the daily lane is what keeps recent data current.
     */
    private fun markSyncSuccess() {
        if (input.lane == SyncLane.Historical) return

        sharedPreferences.edit()
            .putLong(input.resource.wrapped.lastSuccessfulSyncKey, System.currentTimeMillis())
            .apply()
    }

    private fun setIncremental(token: String?) {
        val newState = ResourceSyncState.Incremental(token, lastSync = Instant.now())

        synchronized(SyncLane.stateLock) {
            sharedPreferences.edit()
                .putJson<ResourceSyncState>(input.resource.wrapped.syncStateKey, newState)
                // The daily-lane catch-up only applies while the historical stage is pending.
                .remove(input.resource.wrapped.dailyLaneWatermarkKey)
                .apply()
        }

        vitalLogger.info { "${input.resource}: updated to $newState" }
    }
}

internal inline fun <reified T : Any> SharedPreferences.getJson(key: String): T? =
    getJson(key, default = null)

internal inline fun <reified T> SharedPreferences.getJson(key: String, default: T): T {
    val jsonString = getString(key, null) ?: return default
    val adapter = moshi.adapter(T::class.java)
    return adapter.fromJson(jsonString)
        ?: throw IllegalStateException("Failed to decode JSON string")
}

internal inline fun <reified T : Any> SharedPreferences.Editor.putJson(
    key: String,
    value: T?
): SharedPreferences.Editor {
    val adapter = moshi.adapter(T::class.java)
    return putString(key, value?.let(adapter::toJson))
}

internal val VitalResource.syncStateKey get() = UnSecurePrefKeys.syncStateKey(this)
internal val VitalResource.dailyLaneWatermarkKey get() = "${UnSecurePrefKeys.syncStateKey(this)}.dailyLaneEnd"
internal val VitalResource.lastSuccessfulSyncKey get() = "${UnSecurePrefKeys.syncStateKey(this)}.lastSuccessfulSync"

/** Whether [resource] has not yet completed its historical stage. */
internal fun SharedPreferences.isHistoricalStagePending(resource: RemappedVitalResource): Boolean =
    getJson<ResourceSyncState>(resource.wrapped.syncStateKey) !is ResourceSyncState.Incremental
internal val VitalResource.monitoringTypesKey get() = UnSecurePrefKeys.monitoringTypesKey(this)

// All Record types are public JVM types, so they must have a simple name.
private fun Set<KClass<out Record>>.toSimpleNameSet(): Set<String> =
    mapTo(mutableSetOf()) { it.simpleName!! }
