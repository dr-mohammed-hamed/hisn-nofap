package com.drmohammed.antiporn.analytics.ui

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.analytics.data.UsageAnalyticsRepository
import com.drmohammed.antiporn.analytics.model.ScreenTimeDashboardData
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
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class ScreenTimeAnalyticsUiState(
    val dashboard: ScreenTimeDashboardData? = null,
    val selectedDayIndex: Int = 6,
    val selectedDateKey: String? = null,
    val isLoading: Boolean = true
)

class ScreenTimeAnalyticsViewModel(
    application: Application,
    private val usageAnalyticsRepository: UsageAnalyticsRepository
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

    fun refresh() {
        val targetDateKey = _uiState.value.selectedDateKey
        val gen = refreshGeneration.incrementAndGet()
        val nextJob = activeScope.launch(ioDispatcher) {
            try {
                val data = dashboardLoaderOverride?.invoke(targetDateKey)
                    ?: usageAnalyticsRepository.loadDashboard(selectedDateKey = targetDateKey)
                val resolvedIndex = data.weeklyPoints.indexOfFirst { it.dateKey == data.selectedDateKey }
                    .takeIf { it >= 0 }
                    ?: (data.weeklyPoints.lastIndex.coerceAtLeast(0))

                if (gen != refreshGeneration.get()) return@launch
                _uiState.update {
                    it.copy(
                        dashboard = data,
                        selectedDayIndex = resolvedIndex,
                        selectedDateKey = data.selectedDateKey.ifBlank { null },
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
}
