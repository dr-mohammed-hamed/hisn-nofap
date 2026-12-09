package com.drmohammed.antiporn.waqfa.data

import android.content.Context
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Lightweight SharedPreferences-backed store for tracking weekly Waqfa retreats
 * without requiring any Room schema migration.
 */
class WaqfaRetreatStatsStore(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val lock = Any()

    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** Records a retreat timestamp on [Dispatchers.IO] and returns the 7-day total. */
    suspend fun recordRetreat(nowMs: Long = TrustedTimeProvider.currentTimeMillis(appContext)): Int =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val existing = parseAndPruneTimestamps(prefs.getString(KEY_RETREAT_TIMESTAMPS, null), nowMs)
                val updated = (existing + nowMs).takeLast(MAX_ENTRIES)
                prefs.edit()
                    .putString(KEY_RETREAT_TIMESTAMPS, updated.joinToString(","))
                    .commit()
                updated.size
            }
        }

    /** Returns the number of retreats recorded within the trailing 7 days on [Dispatchers.IO]. */
    suspend fun getWeeklyRetreatCount(nowMs: Long = TrustedTimeProvider.currentTimeMillis(appContext)): Int =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val raw = prefs.getString(KEY_RETREAT_TIMESTAMPS, null)
                val pruned = parseAndPruneTimestamps(raw, nowMs)
                val serialized = pruned.joinToString(",")
                if (raw != null && raw != serialized) {
                    prefs.edit().putString(KEY_RETREAT_TIMESTAMPS, serialized).commit()
                }
                pruned.size
            }
        }

    companion object {
        private const val PREFS_NAME = "hisn_waqfa_retreat_stats"
        private const val KEY_RETREAT_TIMESTAMPS = "retreat_timestamps_ms"
        private const val MAX_ENTRIES = 500
        internal val SEVEN_DAYS_MS = TimeUnit.DAYS.toMillis(7)

        internal fun parseAndPruneTimestamps(raw: String?, nowMs: Long): List<Long> {
            if (raw.isNullOrBlank()) return emptyList()
            val cutoffMs = nowMs - SEVEN_DAYS_MS
            return raw.split(',')
                .asSequence()
                .mapNotNull { token -> token.trim().toLongOrNull() }
                .filter { ts -> ts in cutoffMs..nowMs }
                .toList()
        }
    }
}
