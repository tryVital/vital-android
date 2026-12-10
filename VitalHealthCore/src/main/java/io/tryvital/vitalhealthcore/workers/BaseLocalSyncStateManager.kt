package io.tryvital.vitalhealthcore.workers

import android.content.SharedPreferences
import com.squareup.moshi.Moshi
import io.tryvital.client.VitalClient
import io.tryvital.client.createConnectedSourceIfNotExist
import io.tryvital.client.services.VitalPrivateApi
import io.tryvital.client.services.data.ManualProviderSlug
import io.tryvital.client.services.data.UserSDKSyncStateBody
import io.tryvital.client.services.data.UserSDKSyncStatus
import io.tryvital.client.utils.InstantJsonAdapter
import io.tryvital.client.utils.VitalLogger
import io.tryvital.vitalhealthcore.model.ConnectionPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.TimeZone

class BaseLocalSyncStateManager<ConnectionStatus>(
    private val vitalClient: VitalClient,
    private val vitalLogger: VitalLogger,
    private val preferences: SharedPreferences,
    private val providerSlug: ManualProviderSlug,
    private val localSyncStateKey: String,
    private val connectionPolicyKey: String,
    private val numberOfDaysToBackfillKey: String,
    private val statusMapper: (ConnectionPolicy, UserSDKSyncStatus?) -> ConnectionStatus,
    private val connectionPausedFactory: () -> Throwable,
    private val connectionDestroyedFactory: () -> Throwable,
    private val onRemoteStateStored: (() -> Unit)? = null,
    /**
     * Invoked when the team's pull preferences are first adopted, before the new state is stored.
     * The historical range may have changed, so pulls registered for the old range must go.
     */
    private val onPullPreferencesAdopted: (() -> Unit)? = null,
) : LocalSyncStateProvider {

    override fun getPersistedLocalSyncState(): LocalSyncState? =
        preferences.getJson(localSyncStateKey, LocalSyncState::class.java)

    val connectionPolicy: ConnectionPolicy
        get() = preferences.getJson(connectionPolicyKey, ConnectionPolicy::class.java) ?: ConnectionPolicy.AutoConnect

    fun setConnectionPolicy(policy: ConnectionPolicy) {
        preferences.edit()
            .putJson(connectionPolicyKey, policy)
            .apply()
        connectionStatusDidChange()
    }

    fun setPersistedLocalSyncState(newValue: LocalSyncState?) {
        preferences.edit()
            .putJson(localSyncStateKey, newValue)
            .apply()
        connectionStatusDidChange()
    }

    val connectionStatus: StateFlow<ConnectionStatus> get() = _connectionStatus

    private val _computedConnectionStatus: ConnectionStatus
        get() = statusMapper(connectionPolicy, getPersistedLocalSyncState()?.status)

    // Lazy: This is computed on first use rather than at construction time. The manager is
    // constructed by the AndroidX Startup initializer on the main thread during app cold start,
    // where SharedPreferences disk load + JSON decoding have been observed to cause ANRs.
    private val _connectionStatus: MutableStateFlow<ConnectionStatus> by lazy {
        MutableStateFlow(_computedConnectionStatus)
    }

    private fun connectionStatusDidChange() {
        _connectionStatus.value = _computedConnectionStatus
    }

    @OptIn(VitalPrivateApi::class)
    suspend fun getLocalSyncState(
        grantedPermissions: suspend () -> List<String>,
        forceRemoteCheck: Boolean = false,
        onRevalidation: (() -> Unit)? = null,
    ): LocalSyncState {
        val state = getPersistedLocalSyncState()
        if (state != null && !forceRemoteCheck && state.expiresAt > Instant.now()) {
            checkLocalSyncState(state)
            return state
        }

        return localSyncStateMutex.withLock {
            val previousState = getPersistedLocalSyncState()
            if (previousState != null && !forceRemoteCheck && previousState.expiresAt > Instant.now()) {
                checkLocalSyncState(previousState)
                return@withLock previousState
            }

            vitalLogger.info { "LocalSyncState: revalidating" }
            onRevalidation?.invoke()

            val grantedPermissions = grantedPermissions()

            when (connectionPolicy) {
                ConnectionPolicy.AutoConnect -> {
                    vitalClient.createConnectedSourceIfNotExist(providerSlug, grantedPermissions)
                }

                ConnectionPolicy.Explicit -> {
                    // No-op; If the connection has been destroyed via the Junction API,
                    // healthConnectSdkSyncState will report status=error.
                }
            }

            val now = Instant.now()

            val numberOfDaysToBackfill =
                minOf(preferences.getInt(numberOfDaysToBackfillKey, 30).toLong(), MAX_HISTORICAL_DAYS_TO_PULL)
            val proposedStart = now.minus(numberOfDaysToBackfill, ChronoUnit.DAYS)
            val backendState = vitalClient.vitalPrivateService.sdkSyncState(
                VitalClient.checkUserId(),
                providerSlug,
                UserSDKSyncStateBody(
                    tzinfo = TimeZone.getDefault().id,
                    requestStartDate = proposedStart,
                    requestEndDate = now,
                    grantedPermissions = grantedPermissions,
                ),
            )

            val newState = LocalSyncState(
                status = backendState.status,
                // Fixed at the first sync state, like iOS. `request_start_date` is not an anchor: it
                // is the proposed start, already `numberOfDaysToBackfill` days back, moved to the
                // ingestion start if later. Anchoring on it pulled up to twice the days, and from
                // before the ingestion start.
                historicalStageAnchor = previousState?.historicalStageAnchor ?: now,
                ingestionStart = reconcileIngestionStart(backendState.status, backendState.ingestionStart, previousState?.ingestionStart),
                defaultDaysToBackfill = previousState?.defaultDaysToBackfill ?: numberOfDaysToBackfill,
                ingestionEnd = backendState.requestEndDate,
                perDeviceActivityTS = backendState.perDeviceActivityTS,
                expiresAt = now.plusSeconds(backendState.expiresIn),
                backgroundSyncFrequencies = backendState.backgroundSyncFrequency.mapValues { it.value.rawValue },
                // Kept once known, like iOS, so that the historical range does not move.
                pullPreferences = previousState?.pullPreferences
                    ?: backendState.pullPreferences?.toHistoricalPullPreferences(),
            )

            if (previousState?.pullPreferences == null && newState.pullPreferences != null) {
                vitalLogger.info { "LocalSyncState: adopted pull preferences ${newState.pullPreferences}" }
                onPullPreferencesAdopted?.invoke()
            }

            setPersistedLocalSyncState(newState)
            onRemoteStateStored?.invoke()

            vitalLogger.info { "LocalSyncState: updated; $newState" }

            checkLocalSyncState(newState)

            return@withLock newState
        }
    }

    private fun checkLocalSyncState(state: LocalSyncState) {
        when (state.status) {
            UserSDKSyncStatus.Paused -> {
                vitalLogger.info { "LocalSyncState: connection is paused" }
                throw connectionPausedFactory()
            }

            UserSDKSyncStatus.Error -> {
                vitalLogger.info { "LocalSyncState: connection is destroyed" }
                throw connectionDestroyedFactory()
            }

            UserSDKSyncStatus.Active, null -> {
                // No-op
            }
        }
    }

    companion object {
        internal val localSyncStateMutex = Mutex(false)

        private val moshi: Moshi by lazy {
            Moshi.Builder()
                .add(Instant::class.java, InstantJsonAdapter)
                .build()
        }

        // NOTE: Adapters are resolved by Java Class, not the reified `Moshi.adapter<T>()`
        // extension. The latter uses `typeOf<T>()`, which bootstraps the whole kotlin-reflect
        // runtime when kotlin-reflect is on the host app classpath (observed cold start ANRs).

        private fun <T : Any> SharedPreferences.getJson(key: String, type: Class<T>): T? {
            val jsonString = getString(key, null) ?: return null
            return moshi.adapter(type).fromJson(jsonString)
                ?: throw IllegalStateException("Failed to decode JSON string")
        }

        private inline fun <reified T : Any> SharedPreferences.Editor.putJson(
            key: String,
            value: T?,
        ): SharedPreferences.Editor {
            val adapter = moshi.adapter(T::class.java)
            return putString(key, value?.let(adapter::toJson))
        }
    }
}
