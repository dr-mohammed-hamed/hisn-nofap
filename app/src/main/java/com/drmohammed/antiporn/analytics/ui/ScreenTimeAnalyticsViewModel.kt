package com.drmohammed.antiporn.analytics.ui

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.analytics.data.UsageAnalyticsRepository
import com.drmohammed.antiporn.analytics.data.UsageStatsDailyReader
import com.drmohammed.antiporn.analytics.model.ScreenTimeDashboardData
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class ScreenTimeAnalyticsUiState(
    val dashboard: ScreenTimeDashboardData? = null,
    val selectedDayIndex: Int = 6,
    val selectedDateKey: String? = null,
    val excludedPackages: Set<String> = emptySet(),
    val installedApps: List<SelectableAppItem> = emptyList(),
    val isLoading: Boolean = true
)

class ScreenTimeAnalyticsViewModel(
    application: Application,
    private val usageAnalyticsRepository: UsageAnalyticsRepository,
    private val policyRepository: PolicyRepository
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    @VisibleForTesting
    internal var dashboardLoaderOverride: (suspend (String?) -> ScreenTimeDashboardData)? = null

    private val activeScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    private val _uiState = MutableStateFlow(ScreenTimeAnalyticsUiState())
    val uiState: StateFlow<ScreenTimeAnalyticsUiState> = _uiState.asStateFlow()

    private val refreshGeneration = AtomicLong(0L)
    private val refreshJob = AtomicReference<Job?>(null)
    private val saveMutex = Mutex()

    @Volatile
    private var cachedInstalledApps: List<SelectableAppItem> = emptyList()

    fun refresh() {
        val targetDateKey = _uiState.value.selectedDateKey
        val gen = refreshGeneration.incrementAndGet()
        val nextJob = activeScope.launch(ioDispatcher) {
            try {
                val app = getApplication<Application>()
                val apps = runCatching {
                    UsageStatsDailyReader.resolveLauncherPackagesAndLabels(app.packageManager)
                        .filterKeys { it != app.packageName }
                        .entries
                        .map { SelectableAppItem(it.key, it.value) }
                        .sortedBy { it.appLabel.lowercase() }
                }.getOrNull()?.takeIf { it.isNotEmpty() } ?: cachedInstalledApps
                cachedInstalledApps = apps

                val data = dashboardLoaderOverride?.invoke(targetDateKey)
                    ?: usageAnalyticsRepository.loadDashboard(selectedDateKey = targetDateKey)
                val excluded = policyRepository.getCurrentPolicy().appTimerConfig.excludedAnalyticsPackages
                val resolvedIndex = data.weeklyPoints.indexOfFirst { it.dateKey == data.selectedDateKey }
                    .takeIf { it >= 0 }
                    ?: (data.weeklyPoints.lastIndex.coerceAtLeast(0))

                if (gen != refreshGeneration.get()) return@launch
                _uiState.update {
                    it.copy(
                        dashboard = data,
                        selectedDayIndex = resolvedIndex,
                        selectedDateKey = data.selectedDateKey.ifBlank { null },
                        excludedPackages = excluded,
                        installedApps = apps,
                        isLoading = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("Hisn_AnalyticsVM").w(e, "Failed refreshing screen time analytics")
                if (gen == refreshGeneration.get()) {
                    _uiState.update { it.copy(isLoading = false) }
                }
            }
        }
        refreshJob.getAndSet(nextJob)?.cancel()
    }

    fun selectDay(index: Int) {
        val current = _uiState.value.dashboard ?: return
        val point = current.weeklyPoints.getOrNull(index) ?: return
        _uiState.update {
            it.copy(selectedDayIndex = index, selectedDateKey = point.dateKey, isLoading = true)
        }
        refresh()
    }

    fun saveExcludedPackages(packages: Set<String>) {
        activeScope.launch(ioDispatcher) {
            saveMutex.withLock {
                try {
                    policyRepository.mergeAndSaveSelfPolicyPatch(requireDeviceOwner = false) { latest ->
                        val updatedTimer = latest.appTimerConfig.copy(
                            excludedAnalyticsPackages = packages
                        ).normalized()
                        latest.copy(appTimerConfig = updatedTimer)
                    }
                    refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag("Hisn_AnalyticsVM").w(e, "Failed saving excluded analytics packages")
                }
            }
        }
    }
}
