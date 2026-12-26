package com.drmohammed.antiporn.waqfa.data

import android.content.Context
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Snapshot of today's and lifetime dhikr completions recorded during Waqfa gates.
 */
data class WaqfaDhikrStats(
    val todayCount: Int = 0,
    val totalCount: Int = 0
)

/**
 * Lightweight SharedPreferences-backed store tracking daily and lifetime Waqfa dhikr counts
 * without requiring any Room schema migration.
 */
class WaqfaDhikrStatsStore(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val lock = Any()

    private val _statsUpdated = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val statsUpdated: SharedFlow<Unit> = _statsUpdated.asSharedFlow()

    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Adds [delta] dhikr counts on [Dispatchers.IO] and returns the updated [WaqfaDhikrStats].
     * Non-positive deltas are ignored without mutating storage.
     * If committing to SharedPreferences fails, returns the previously persisted snapshot.
     */
    suspend fun addCount(
        delta: Int,
        nowMs: Long? = null,
        notifyWidgets: Boolean = true
    ): WaqfaDhikrStats = withContext(Dispatchers.IO) {
        val effectiveNowMs = nowMs ?: TrustedTimeProvider.currentTimeMillis(appContext)
        synchronized(lock) {
            val rawTodayKey = WaqfaDailyOpenStatsStore.formatDayKey(effectiveNowMs)
            val storedDay = prefs.getString(KEY_TODAY_DATE, null)
            val storedToday = prefs.getInt(KEY_TODAY_COUNT, 0)
            val storedTotal = prefs.getInt(KEY_TOTAL_COUNT, 0)
            val effectiveDayKey = resolveEffectiveDayKey(storedDay, rawTodayKey)

            val current = resolveStats(storedDay, storedToday, storedTotal, effectiveDayKey)
            if (delta <= 0) {
                return@withContext current
            }

            val updated = computeUpdatedStats(current, delta)
            val committed = prefs.edit()
                .putString(KEY_TODAY_DATE, effectiveDayKey)
                .putInt(KEY_TODAY_COUNT, updated.todayCount)
                .putInt(KEY_TOTAL_COUNT, updated.totalCount)
                .commit()
            if (!committed) {
                Timber.tag(TAG).w("Failed committing Waqfa dhikr stats")
                return@withContext current
            }
            _statsUpdated.tryEmit(Unit)
            if (notifyWidgets) {
                com.drmohammed.antiporn.plus.widget.PlusWidgetRefresher.refreshDhikrWidgets(appContext)
            }
            updated
        }
    }

    /**
     * Returns today's and lifetime dhikr counts on [Dispatchers.IO].
     * Automatically resets [WaqfaDhikrStats.todayCount] to 0 when the local calendar day advances
     * while preserving [WaqfaDhikrStats.totalCount].
     */
    suspend fun getStats(
        nowMs: Long? = null
    ): WaqfaDhikrStats = withContext(Dispatchers.IO) {
        val effectiveNowMs = nowMs ?: TrustedTimeProvider.currentTimeMillis(appContext)
        synchronized(lock) {
            val storedDay = prefs.getString(KEY_TODAY_DATE, null)
            val rawTodayKey = WaqfaDailyOpenStatsStore.formatDayKey(effectiveNowMs)
            val effectiveDayKey = resolveEffectiveDayKey(storedDay, rawTodayKey)
            resolveStats(
                storedDayKey = storedDay,
                storedTodayCount = prefs.getInt(KEY_TODAY_COUNT, 0),
                storedTotalCount = prefs.getInt(KEY_TOTAL_COUNT, 0),
                currentDayKey = effectiveDayKey
            )
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaDhikrStats"
        private const val PREFS_NAME = "hisn_waqfa_dhikr_stats"
        private const val KEY_TODAY_DATE = "today_date_key"
        private const val KEY_TODAY_COUNT = "today_count"
        private const val KEY_TOTAL_COUNT = "total_count"

        /**
         * Guards against backward wall-clock/timezone shifts wiping today's count.
         * Expects ISO `yyyy-MM-dd` keys from [WaqfaDailyOpenStatsStore.formatDayKey].
         */
        internal fun resolveEffectiveDayKey(storedDayKey: String?, rawTodayKey: String): String {
            return if (!storedDayKey.isNullOrBlank() && rawTodayKey < storedDayKey) {
                storedDayKey
            } else {
                rawTodayKey
            }
        }

        internal fun resolveStats(
            storedDayKey: String?,
            storedTodayCount: Int,
            storedTotalCount: Int,
            currentDayKey: String
        ): WaqfaDhikrStats {
            val safeToday = if (storedDayKey == currentDayKey) {
                storedTodayCount.coerceAtLeast(0)
            } else {
                0
            }
            val safeTotal = maxOf(storedTotalCount.coerceAtLeast(0), safeToday)
            return WaqfaDhikrStats(todayCount = safeToday, totalCount = safeTotal)
        }

        internal fun computeUpdatedStats(current: WaqfaDhikrStats, delta: Int): WaqfaDhikrStats {
            if (delta <= 0) return current
            return WaqfaDhikrStats(
                todayCount = saturatingAdd(current.todayCount, delta),
                totalCount = saturatingAdd(current.totalCount, delta)
            )
        }

        private fun saturatingAdd(base: Int, delta: Int): Int {
            return (base.toLong() + delta.toLong())
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
        }
    }
}
