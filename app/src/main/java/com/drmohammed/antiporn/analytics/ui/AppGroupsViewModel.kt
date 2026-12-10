package com.drmohammed.antiporn.analytics.ui

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.analytics.data.UsageStatsDailyReader
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.AppTimerGroup
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

sealed interface AppGroupsEvent {
    data class CustomMessageSaveResult(val saved: Boolean) : AppGroupsEvent
    object MutationFailed : AppGroupsEvent
}

data class SelectableAppItem(
    val packageName: String,
    val appLabel: String
)

data class AppGroupDisplayItem(
    val group: AppTimerGroup,
    val todayUsedMillis: Long,
    val memberLabels: List<String>
)

data class AppGroupsUiState(
    val groups: List<AppGroupDisplayItem> = emptyList(),
    val customBlockMessage: String = "",
    val sessionCooldownMinutes: Int = AppTimerConfig.DEFAULT_SESSION_COOLDOWN_MINUTES,
    val installedApps: List<SelectableAppItem> = emptyList(),
    val isLoading: Boolean = true,
    val isSaving: Boolean = false
)

class AppGroupsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository,
    private val appDailyUsageDao: AppDailyUsageDao
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    private val activeScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    private val _uiState = MutableStateFlow(AppGroupsUiState())
    val uiState: StateFlow<AppGroupsUiState> = _uiState.asStateFlow()

    private val _events = Channel<AppGroupsEvent>(Channel.BUFFERED)
    val events: Flow<AppGroupsEvent> = _events.receiveAsFlow()

    private val mutationMutex = Mutex()
    private val refreshGeneration = AtomicLong(0L)
    private var refreshJob: Job? = null

    @Volatile
    private var cachedAppLabels: Map<String, String> = emptyMap()

    fun refresh() {
        val gen = refreshGeneration.incrementAndGet()
        refreshJob?.cancel()
        refreshJob = activeScope.launch(ioDispatcher) {
            try {
                refreshInternal(gen)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("Hisn_AppGroupsVM").w(e, "Failed refreshing app groups")
                if (gen == refreshGeneration.get()) {
                    _uiState.update { it.copy(isLoading = false) }
                }
            }
        }
    }

    private fun refreshInternal(expectedGen: Long = refreshGeneration.incrementAndGet()) {
        val app = getApplication<Application>()
        val labels = runCatching {
            UsageStatsDailyReader.resolveLauncherPackagesAndLabels(app.packageManager)
                .filterKeys { it != app.packageName }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: cachedAppLabels
        cachedAppLabels = labels

        val appsList = labels.entries
            .map { SelectableAppItem(it.key, it.value) }
            .sortedBy { it.appLabel.lowercase() }

        val policy = policyRepository.getCurrentPolicy()
        val config = policy.appTimerConfig.normalized()
        val nowMs = runCatching { AppTimerDateBoundaryHelper.currentEpochMs(app) }
            .onFailure { Timber.tag("Hisn_AppGroupsVM").w(it, "Failed resolving currentEpochMs") }
            .getOrDefault(0L)
        val todayKey = if (nowMs > 0L) {
            runCatching { AppTimerDateBoundaryHelper.currentDateKey(app, nowMs) }
                .onFailure { Timber.tag("Hisn_AppGroupsVM").w(it, "Failed resolving currentDateKey") }
                .getOrDefault("")
        } else {
            runCatching { AppTimerDateBoundaryHelper.currentDateKey(app) }
                .onFailure { Timber.tag("Hisn_AppGroupsVM").w(it, "Failed resolving currentDateKey") }
                .getOrDefault("")
        }
        val usageByPkg = if (todayKey.isNotBlank()) {
            appDailyUsageDao.getUsageForDateBlocking(todayKey).associateBy { it.packageName }
        } else {
            emptyMap()
        }
        val startMs = if (nowMs > 0L) {
            runCatching {
                val zoneId = AppTimerDateBoundaryHelper.resolveZoneId(app)
                Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().atStartOfDay(zoneId).toInstant().toEpochMilli()
            }.onFailure {
                Timber.tag("Hisn_AppGroupsVM").w(it, "Failed resolving start-of-day epoch")
            }.getOrDefault(0L)
        } else {
            0L
        }
        val sysUsage = if (startMs in 1L until nowMs) {
            runCatching { UsageStatsDailyReader.queryDailySystemUsage(app, startMs, nowMs) }
                .onFailure { Timber.tag("Hisn_AppGroupsVM").w(it, "Failed querying daily system usage") }
                .getOrDefault(emptyMap())
        } else {
            emptyMap()
        }

        val items = config.appGroups.map { group ->
            val usedMs = group.packages.sumOf { pkg ->
                maxOf(usageByPkg[pkg]?.usedMillis ?: 0L, sysUsage[pkg]?.usedMillis ?: 0L)
            }
            val memberLabels = group.packages.map { pkg -> labels[pkg] ?: pkg }.sorted()
            AppGroupDisplayItem(group = group, todayUsedMillis = usedMs, memberLabels = memberLabels)
        }

        if (expectedGen != refreshGeneration.get()) return
        _uiState.update {
            it.copy(
                groups = items,
                customBlockMessage = config.customBlockMessage,
                sessionCooldownMinutes = config.sessionCooldownMinutes,
                installedApps = appsList,
                isLoading = false
            )
        }
    }

    fun upsertGroup(group: AppTimerGroup) {
        val clean = group.normalized() ?: return
        mutateTimerConfig { config ->
            val updatedList = config.appGroups.filterNot { it.id == clean.id } + clean
            config.copy(isEnabled = true, appGroups = updatedList).normalized()
        }
    }

    fun toggleGroupEnabled(groupId: String, enabled: Boolean) {
        mutateTimerConfig { config ->
            val updatedList = config.appGroups.map {
                if (it.id == groupId) it.copy(isEnabled = enabled) else it
            }
            config.copy(appGroups = updatedList).normalized()
        }
    }

    fun deleteGroup(groupId: String) {
        mutateTimerConfig { config ->
            config.copy(appGroups = config.appGroups.filterNot { it.id == groupId }).normalized()
        }
    }

    fun saveCustomBlockMessage(message: String) {
        mutateTimerConfig(
            onCompleted = { saved -> _events.trySend(AppGroupsEvent.CustomMessageSaveResult(saved)) }
        ) { config ->
            config.copy(customBlockMessage = message.trim().take(AppTimerConfig.MAX_CUSTOM_BLOCK_MESSAGE_LEN)).normalized()
        }
    }

    fun setSessionCooldownMinutes(minutes: Int) {
        val coerced = minutes.coerceIn(
            AppTimerConfig.MIN_SESSION_COOLDOWN_MINUTES,
            AppTimerConfig.MAX_SESSION_COOLDOWN_MINUTES
        )
        mutateTimerConfig { config ->
            config.copy(sessionCooldownMinutes = coerced).normalized()
        }
    }

    private fun mutateTimerConfig(
        onCompleted: ((Boolean) -> Unit)? = null,
        transform: (AppTimerConfig) -> AppTimerConfig
    ) {
        activeScope.launch(ioDispatcher) {
            mutationMutex.withLock {
                _uiState.update { it.copy(isSaving = true) }
                try {
                    val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                        val updatedTimer = transform(latest.appTimerConfig.normalized())
                        latest.copy(appTimerConfig = updatedTimer)
                    }
                    val ok = savedPolicy != null
                    if (!ok) _events.trySend(AppGroupsEvent.MutationFailed)
                    onCompleted?.invoke(ok)
                    runCatching { refreshInternal() }
                        .onFailure { Timber.tag("Hisn_AppGroupsVM").w(it, "Post-mutation refresh failed") }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag("Hisn_AppGroupsVM").w(e, "Failed mutating app groups config")
                    _events.trySend(AppGroupsEvent.MutationFailed)
                    onCompleted?.invoke(false)
                } finally {
                    _uiState.update { it.copy(isSaving = false) }
                }
            }
        }
    }
}
