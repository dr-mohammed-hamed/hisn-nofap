package com.drmohammed.antiporn.apptimer.data

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.apptimer.model.AppDailyUsageSummary
import com.drmohammed.antiporn.apptimer.model.AppTimerRemainingProvider
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.koin.core.context.GlobalContext

/**
 * Local repository uniting Room daily usage records, live active-session elapsed deltas,
 * and policy limits into immutable [AppDailyUsageSummary] projections.
 */
class AppTimerRepository(
    context: Context,
    private val dao: AppDailyUsageDao = HisnRoomDatabase.getInstance(context).appDailyUsageDao(),
    private val activeSessionStore: AppTimerActiveSessionStore = AppTimerActiveSessionStore(context)
) : AppTimerRemainingProvider {

    private val appContext = context.applicationContext ?: context

    @VisibleForTesting
    @Volatile
    internal var policyProvider: () -> DevicePolicyBundle = {
        PolicyRepository.getInstance(appContext).getCurrentPolicy()
    }

    @VisibleForTesting
    @Volatile
    internal var elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }

    @VisibleForTesting
    @Volatile
    internal var freezeCheckOverride: ((String) -> Boolean)? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeUsageMapForToday(): Flow<Map<String, AppDailyUsageEntity>> =
        activeSessionStore.trackedDayKeyFlow
            .map { it ?: AppTimerDateBoundaryHelper.currentDateKey(appContext) }
            .distinctUntilChanged()
            .flatMapLatest { dayKey ->
                dao.observeUsageForDate(dayKey).map { list ->
                    list.associateBy { it.packageName }
                }
            }

    fun getTodayUsageBlocking(packageName: String): AppDailyUsageEntity? {
        val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext)
        return dao.getUsageForPackageBlocking(dayKey, packageName)
    }

    fun getUsageForPackageBlocking(dateKey: String, packageName: String): AppDailyUsageEntity? =
        dao.getUsageForPackageBlocking(dateKey, packageName)

    fun getUsageForDateBlocking(dateKey: String): Map<String, AppDailyUsageEntity> =
        dao.getUsageForDateBlocking(dateKey).associateBy { it.packageName }

    fun addUsedMillisBlocking(
        dateKey: String,
        packageName: String,
        deltaMillis: Long,
        updatedEpochMs: Long
    ): AppDailyUsageEntity = dao.addUsedMillisAtomic(dateKey, packageName, deltaMillis, updatedEpochMs)

    fun incrementLaunchAndSessionBlocking(
        dateKey: String,
        packageName: String,
        sessionMillis: Long,
        incrementLaunch: Boolean,
        updatedEpochMs: Long
    ) {
        dao.incrementLaunchAndSessionBlocking(dateKey, packageName, sessionMillis, incrementLaunch, updatedEpochMs)
    }

    fun markWarned5mBlocking(dateKey: String, packageName: String, nowEpochMs: Long) {
        dao.updateAlertFlagsBlocking(dateKey, packageName, warned5m = true, updatedEpochMs = nowEpochMs)
    }

    fun markWarned1mBlocking(dateKey: String, packageName: String, nowEpochMs: Long) {
        dao.updateAlertFlagsBlocking(dateKey, packageName, warned1m = true, updatedEpochMs = nowEpochMs)
    }

    fun markFrozenNotifiedBlocking(dateKey: String, packageName: String, nowEpochMs: Long) {
        dao.updateAlertFlagsBlocking(dateKey, packageName, limitFrozenNotified = true, updatedEpochMs = nowEpochMs)
    }

    fun resetAlertFlagsBlocking(
        dateKey: String,
        packageName: String,
        clearWarn5m: Boolean,
        clearWarn1m: Boolean,
        clearFrozen: Boolean,
        nowEpochMs: Long
    ) {
        dao.resetAlertFlagsBlocking(dateKey, packageName, clearWarn5m, clearWarn1m, clearFrozen, nowEpochMs)
    }

    fun pruneOldUsageBlocking(cutoffDateKey: String): Int = dao.deleteOlderThanBlocking(cutoffDateKey)

    fun clearAllBlocking() {
        dao.clearAllBlocking()
        activeSessionStore.clearAllSync()
    }

    override fun getRemainingSummaryBlocking(packageName: String): AppDailyUsageSummary? {
        val limitMinutes = policyProvider().appTimerConfig.limitMinutesFor(packageName) ?: return null
        val nowEpochMs = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
        val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpochMs)
        val committed = dao.getUsageForPackageBlocking(dayKey, packageName)?.usedMillis ?: 0L
        val liveExtra = computeLiveSessionDeltaMs(packageName, dayKey)
        val totalUsedMs = committed + liveExtra
        val limitMs = limitMinutes * 60_000L
        val remainingMs = maxOf(0L, limitMs - totalUsedMs)
        val frozen = freezeCheckOverride?.invoke(packageName)
            ?: AppFreezeLeaseManager.isFrozenByShield(appContext, FreezeLeaseStore.SHIELD_APP_TIMER, packageName)
        return AppDailyUsageSummary(
            packageName = packageName,
            dateKey = dayKey,
            usedMillis = totalUsedMs,
            limitMinutes = limitMinutes,
            remainingMillis = remainingMs,
            isExhausted = remainingMs <= 0L,
            isFrozenByTimer = frozen
        )
    }

    private fun computeLiveSessionDeltaMs(packageName: String, dayKey: String): Long {
        val active = activeSessionStore.getActiveSession()
        return activeSessionStore.computeLiveDeltaMs(active, packageName, dayKey, elapsedRealtimeProvider())
    }

    companion object {
        @Volatile
        private var instance: AppTimerRepository? = null

        fun getInstance(context: Context): AppTimerRepository {
            return instance ?: synchronized(this) {
                instance ?: try {
                    GlobalContext.getOrNull()?.get<AppTimerRepository>()
                } catch (_: Throwable) {
                    null
                } ?: AppTimerRepository(context.applicationContext ?: context).also { instance = it }
            }
        }

        fun setInstance(repo: AppTimerRepository?) {
            instance = repo
        }
    }
}
