package io.tryvital.vitalhealthcore.syncProgress

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.vitalhealthcore.model.VitalResource
import java.time.Instant

@JsonClass(generateAdapter = true)
data class SyncProgress(
    @Json(name = "backfill_types")
    val backfillTypes: MutableMap<BackfillType, Resource> = mutableMapOf()
) {
    @JsonClass(generateAdapter = false)
    enum class SystemEventType(override val rawValue: Int): RawIntRepresentable {
        healthConnectCalloutBackground(0),
        healthConnectCalloutForeground(1),
        backgroundProcessingTask(2),
        healthConnectCalloutAppLaunching(3),
        healthConnectCalloutAppTerminating(4);

        companion object {
            fun of(value: Int): SystemEventType = values().first { it.rawValue == value }
        }
    }

    @JsonClass(generateAdapter = true)
    data class Event<T>(
        val timestamp: Instant,
        val type: T,
        var count: Int = 1,
        @Json(name = "error_details")
        val errorDetails: String? = null
    ) {
        val id: Instant get() = timestamp
    }

    @JsonClass(generateAdapter = false)
    enum class SyncStatus(override val rawValue: Int): RawIntRepresentable {
        deprioritized(0),
        started(1),
        readChunk(2),
        uploadedChunk(3),
        cancelled(4),
        completed(5),
        noData(6),
        error(7),
        revalidatingSyncState(8),
        timedOut(9),
        expectedError(10),
        connectionPaused(11),
        connectionDestroyed(12);

        val isInProgress: Boolean
            get() = when (this) {
                deprioritized, started, readChunk, uploadedChunk, revalidatingSyncState -> true
                else -> false
            }

        companion object {
            fun of(value: Int): SyncStatus = values().first { it.rawValue == value }
        }
    }

    @JsonClass(generateAdapter = true)
    data class Sync(
        val start: Instant,
        var end: Instant? = null,
        val tags: MutableSet<SyncContextTag> = mutableSetOf(),
        val statuses: MutableList<Event<SyncStatus>> = mutableListOf(),
        @Json(name = "data_count")
        var dataCount: Int = 0
    ) {
        val id: Instant get() = start
        val lastStatus: SyncStatus get() = statuses.last().type
        val isHistorical: Boolean get() = SyncContextTag.historicalStage in tags

        fun append(status: SyncStatus, timestamp: Instant = Instant.now(), errorDetails: String? = null) {
            statuses += Event(timestamp, status, errorDetails = errorDetails)
        }

        fun pruneDeprioritizedStatus(afterFirst: Int) {
            val indices = statuses
                .asSequence()
                .drop(afterFirst)
                .withIndex()
                .filter { it.value.type == SyncStatus.deprioritized }
                .map { it.index + afterFirst }
                .toSet()
            statuses.removeAll(statuses.filterIndexed { i, _ -> i in indices })
        }

        /**
         * Keeps the first status and the latest [count] statuses. A historical stage retried
         * across many syncs would otherwise grow without bound.
         */
        fun pruneStatuses(keepingLast: Int) {
            if (statuses.size <= keepingLast + 1) return
            statuses.subList(1, statuses.size - keepingLast).clear()
        }
    }

    @JsonClass(generateAdapter = true)
    data class SyncID(
        val resource: VitalResource,
        val start: Instant = Instant.now(),
        val tags: Set<SyncContextTag> = emptySet()
    )

    @JsonClass(generateAdapter = false)
    enum class BackgroundDeliveryFrequency {
        @Json(name = "immediate") immediate,
        @Json(name = "hourly") hourly,
        @Json(name = "daily") daily,
        @Json(name = "weekly") weekly,
    }

    /** The background sync registration of a resource. */
    @JsonClass(generateAdapter = true)
    data class BackgroundDelivery(
        /**
         * How often the resource syncs in the background: its configured frequency, or
         * [BackgroundDeliveryFrequency.immediate] (i.e., on every background sync alarm) if it
         * has none. `null` if it is not registered.
         */
        @Json(name = "applied_frequency")
        val appliedFrequency: BackgroundDeliveryFrequency?,
        @Json(name = "updated_at")
        val updatedAt: Instant,
    )

    @JsonClass(generateAdapter = true)
    data class Resource(
        val syncs: MutableList<Sync> = mutableListOf(),
        @Json(name = "system_events")
        val systemEvents: MutableList<Event<SystemEventType>> = mutableListOf(),
        @Json(name = "data_count")
        var dataCount: Int = 0,
        @Json(name = "first_asked")
        var firstAsked: Instant? = null,
        /** `null` until background sync is enabled for the resource. */
        @Json(name = "background_delivery")
        var backgroundDelivery: BackgroundDelivery? = null,
    ) {
        /** The most recently updated sync of either lane. */
        val latestSync: Sync? get() = syncs.lastOrNull()

        /**
         * The most recently updated daily sync, falling back to [latestSync] before the first one.
         * Historical syncs log separately, so they must not hide the state of daily sync.
         */
        val latestDailySync: Sync? get() = syncs.lastOrNull { !it.isHistorical } ?: latestSync

        /** The most recently updated historical stage sync. */
        val latestHistoricalSync: Sync? get() = syncs.lastOrNull { it.isHistorical }

        inline fun with(action: Resource.() -> Unit) = action()

        /**
         * Record [status] for the sync [id]. SDK internal; use [SyncProgressStore.recordSync].
         *
         * `syncs` is ordered by last update. The daily and historical lanes of a resource can
         * report progress concurrently, so a sync is matched by its start and lane, not only
         * against the latest sync. Each lane keeps its own most recent syncs, so that frequent
         * daily syncs never purge the historical ones.
         */
        fun recordSync(
            id: SyncID,
            status: SyncStatus,
            tags: Set<SyncContextTag>,
            now: Instant,
            errorDetails: String? = null,
            dataCount: Int = 0,
        ) {
            val isHistorical = SyncContextTag.historicalStage in id.tags
            val latest = syncs.lastOrNull()
            val index = when {
                latest != null && latest.isHistorical == isHistorical && (
                    latest.start == id.start ||
                        (status == SyncStatus.deprioritized && latest.lastStatus == SyncStatus.deprioritized)
                    ) -> syncs.lastIndex
                else -> syncs.indexOfLast { it.start == id.start && it.isHistorical == isHistorical }
            }

            if (index >= 0) {
                val sync = syncs.removeAt(index)
                sync.append(status, now, errorDetails)
                sync.tags += tags
                sync.dataCount += dataCount

                when (status) {
                    SyncStatus.completed, SyncStatus.error, SyncStatus.cancelled, SyncStatus.noData -> sync.end = now
                    SyncStatus.started -> sync.end = null
                    SyncStatus.deprioritized -> sync.pruneDeprioritizedStatus(afterFirst = 10)
                    else -> Unit
                }
                sync.pruneStatuses(keepingLast = MAX_STATUSES_PER_SYNC)
                syncs += sync

            } else {
                val lane = syncs.filter { it.isHistorical == isHistorical }
                val limit = if (isHistorical) MAX_HISTORICAL_SYNCS else MAX_DAILY_SYNCS
                if (lane.size > limit) {
                    syncs.remove(lane.first())
                }

                syncs += Sync(
                    start = id.start,
                    statuses = mutableListOf(Event(id.start, status, errorDetails = errorDetails)),
                    tags = tags.toMutableSet(),
                    dataCount = dataCount,
                )
            }

            this.dataCount += dataCount
        }

        companion object {
            const val MAX_DAILY_SYNCS = 50
            const val MAX_HISTORICAL_SYNCS = 10
            const val MAX_STATUSES_PER_SYNC = 100
        }
    }

    @JsonClass(generateAdapter = false)
    enum class SyncContextTag(override val rawValue: Int): RawIntRepresentable {
        foreground(0),
        background(1),
        healthKit(2),
        processingTask(3),
        historicalStage(4),
        barUnavailable(5),
        lowPowerMode(6),
        maintenanceTask(7),
        manual(8),
        appLaunching(9),
        appTerminating(10);

        companion object {
            fun of(value: Int): SyncContextTag = values().first { it.rawValue == value }
        }
    }
}
