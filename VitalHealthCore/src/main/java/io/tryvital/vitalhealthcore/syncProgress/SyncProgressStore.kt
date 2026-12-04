package io.tryvital.vitalhealthcore.syncProgress

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.tryvital.client.services.data.ManualProviderSlug
import io.tryvital.vitalhealthcore.model.BackfillType
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.backfillType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SyncProgressStore private constructor(
    private val storage: VitalGistStorage,
    private val gistKey: VitalGistStorageKey<SyncProgress>,
) {
    private val state = MutableStateFlow(SyncProgress())
    private var hasChanges = false
    private val lock = ReentrantLock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val latestProcessState = AtomicReference<Lifecycle.State?>(null)

    // Guarded by [lock].
    private var isLoaded = false

    init {
        // The store is created on the main thread during app cold start (via the AndroidX Startup
        // initializer or the background sync broadcast receiver). Reading and decoding the
        // persisted progress JSON there has been observed to cause ANRs. So we load it in the
        // background, and any accessor arriving earlier loads it synchronously via [ensureLoaded].
        scope.launch { lock.withLock { ensureLoaded() } }

        scope.launch {
            while (isActive) {
                delay(10_000)
                flush()
            }
        }

        // Lifecycle.addObserver must be called on the main thread. Runs inline if we are already
        // on the main thread.
        scope.launch(Dispatchers.Main.immediate) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : LifecycleEventObserver {
                    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                        latestProcessState.set(source.lifecycle.currentState)
                        if (event == Lifecycle.Event.ON_PAUSE) {
                            this@SyncProgressStore.flush()
                        }
                    }
                }
            )
        }
    }

    /**
     * Must be called with [lock] held.
     */
    private fun ensureLoaded() {
        if (isLoaded) return
        isLoaded = true

        state.value = storage.get(gistKey) ?: return
    }

    fun get(): SyncProgress = lock.withLock {
        ensureLoaded()
        state.value
    }

    fun flow(): Flow<SyncProgress> = state

    fun flush() = lock.withLock {
        if (hasChanges) {
            storage.set(state.value, gistKey)
            hasChanges = false
        }
    }

    fun clear() = lock.withLock {
        isLoaded = true
        state.value = SyncProgress()
        storage.set(null, gistKey)
    }

    fun recordSync(
        id: SyncProgress.SyncID,
        status: SyncProgress.SyncStatus,
        errorDetails: String? = null,
        dataCount: Int = 0
    ) {
        val augmentedTags = id.tags.toMutableSet().also(::insertAppStateTags)
        mutate(listOf(id.resource.backfillType)) { res ->
            val now = Instant.now()
            val latest = res.syncs.lastOrNull()
            val appendsToLatest = latest?.start == id.start ||
                (status == SyncProgress.SyncStatus.deprioritized && latest?.lastStatus == SyncProgress.SyncStatus.deprioritized)

            if (appendsToLatest && latest != null) {
                latest.append(status, now, errorDetails)
                latest.tags += augmentedTags
                latest.dataCount += dataCount

                when (status) {
                    SyncProgress.SyncStatus.completed,
                    SyncProgress.SyncStatus.error,
                    SyncProgress.SyncStatus.cancelled,
                    SyncProgress.SyncStatus.noData -> latest.end = now
                    SyncProgress.SyncStatus.deprioritized -> latest.pruneDeprioritizedStatus(afterFirst = 10)
                    else -> Unit
                }
            } else {
                if (res.syncs.size > 50) res.syncs.removeAt(0)
                res.syncs += SyncProgress.Sync(
                    start = id.start,
                    statuses = mutableListOf(SyncProgress.Event(id.start, status, errorDetails = errorDetails)),
                    tags = augmentedTags,
                    dataCount = dataCount,
                )
            }

            res.dataCount += dataCount
        }
    }

    // `recordAsk` and `recordSystem` are called on the main thread. They are recorded
    // asynchronously, so that the main thread never waits for the persisted state to load.

    fun recordAsk(resources: Collection<RemappedVitalResource>) {
        val date = Instant.now()
        scope.launch {
            mutate(resources.map { it.wrapped.backfillType }) { it.firstAsked = date }
        }
    }

    fun recordSystem(resources: Collection<RemappedVitalResource>, eventType: SyncProgress.SystemEventType) {
        val now = Instant.now()
        scope.launch {
            recordSystem(resources, eventType, now)
        }
    }

    private fun recordSystem(
        resources: Collection<RemappedVitalResource>,
        eventType: SyncProgress.SystemEventType,
        now: Instant,
    ) {
        mutate(resources.map { it.wrapped.backfillType }) { res ->
            val last = res.systemEvents.lastOrNull()
            val within5Seconds = last != null &&
                last.type == eventType &&
                now.epochSecond - last.timestamp.epochSecond <= 5

            if (within5Seconds) {
                last!!.count += 1
            } else {
                if (res.systemEvents.size > 25) res.systemEvents.removeAt(0)
                res.systemEvents += SyncProgress.Event(now, eventType)
            }
        }
    }

    private inline fun mutate(backfillTypes: Collection<BackfillType>, action: (SyncProgress.Resource) -> Unit) {
        lock.withLock {
            ensureLoaded()
            val snapshot = state.value.copy()
            backfillTypes.forEach { type ->
                val res = snapshot.backfillTypes.getOrPut(type) { SyncProgress.Resource() }
                action(res)
            }
            state.value = snapshot
            hasChanges = true
        }
    }

    private fun insertAppStateTags(tags: MutableSet<SyncProgress.SyncContextTag>) {
        when (latestProcessState.get()) {
            null -> tags += SyncProgress.SyncContextTag.appLaunching
            Lifecycle.State.INITIALIZED, Lifecycle.State.CREATED -> tags += SyncProgress.SyncContextTag.background
            Lifecycle.State.STARTED, Lifecycle.State.RESUMED -> tags += SyncProgress.SyncContextTag.foreground
            Lifecycle.State.DESTROYED -> Unit
        }
    }

    companion object {
        private val shared: MutableMap<ManualProviderSlug, SyncProgressStore> = mutableMapOf()

        fun getOrCreate(
            context: Context,
            providerSlug: ManualProviderSlug = ManualProviderSlug.HealthConnect,
        ) = synchronized(this) {
            val resolvedProvider = requireSupportedProvider(providerSlug)
            shared.getOrPut(resolvedProvider) {
                SyncProgressStore(
                    VitalGistStorage.getOrCreate(context),
                    SyncProgressGistKey(resolvedProvider),
                )
            }
        }

        private fun SyncProgressGistKey(providerSlug: ManualProviderSlug) =
            VitalGistStorageKey<SyncProgress>(
                type = SyncProgress::class.java,
                key = when (providerSlug) {
                    // Keep Health Connect storage location unchanged.
                    ManualProviderSlug.HealthConnect -> "vital_health_connect_progress"
                    ManualProviderSlug.SamsungHealth -> "vital_samsung_health_progress"
                    else -> throw IllegalArgumentException(
                        "Unsupported provider slug for sync progress storage: $providerSlug"
                    )
                }
            )

        private fun requireSupportedProvider(providerSlug: ManualProviderSlug): ManualProviderSlug {
            return when (providerSlug) {
                ManualProviderSlug.HealthConnect, ManualProviderSlug.SamsungHealth -> providerSlug
                else -> throw IllegalArgumentException(
                    "Unsupported provider slug for sync progress storage: $providerSlug"
                )
            }
        }
    }
}
