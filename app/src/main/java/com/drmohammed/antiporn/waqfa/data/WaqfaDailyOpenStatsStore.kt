package com.drmohammed.antiporn.waqfa.data

import android.content.Context
import android.os.SystemClock
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight SharedPreferences-backed store tracking per-package daily open attempts
 * for the current local calendar day (no Room schema migration required).
 */
class WaqfaDailyOpenStatsStore(
    context: Context
) {

    private var clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() }

    internal constructor(
        context: Context,
        clockElapsedMs: () -> Long
    ) : this(context) {
        this.clockElapsedMs = clockElapsedMs
    }

    private val appContext = context.applicationContext ?: context
    private val lock = Any()
    private val recentRecordElapsedMs = ConcurrentHashMap<String, Long>()

    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Increments today's open-attempt counter for [packageName] on [Dispatchers.IO]
     * and returns the updated 1-based count for today.
     */
    suspend fun recordOpenAttempt(
        packageName: String,
        nowMs: Long? = null
    ): Int = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext 0
        val effectiveNowMs = nowMs ?: TrustedTimeProvider.currentTimeMillis(appContext)
        val elapsedNowMs = clockElapsedMs()
        synchronized(lock) {
            val todayKey = formatDayKey(effectiveNowMs)
            val storedDay = prefs.getString(KEY_STORED_DAY, null)
            val isSameDay = storedDay == todayKey
            val lastElapsedMs = recentRecordElapsedMs[packageName]
            if (isSameDay && lastElapsedMs != null && (elapsedNowMs - lastElapsedMs) in 0 until OPEN_DEDUP_WINDOW_MS) {
                return@withContext prefs.getInt(pkgKey(packageName), 0).coerceAtLeast(0)
            }
            val editor = prefs.edit()
            val currentCount = if (!isSameDay) {
                recentRecordElapsedMs.clear()
                editor.clear()
                editor.putString(KEY_STORED_DAY, todayKey)
                0
            } else {
                prefs.getInt(pkgKey(packageName), 0).coerceAtLeast(0)
            }
            val updated = currentCount + 1
            val committed = editor.putInt(pkgKey(packageName), updated).commit()
            if (!committed) {
                Timber.tag(TAG).w("Failed committing daily open stats for %s", packageName)
            }
            recentRecordElapsedMs[packageName] = elapsedNowMs
            updated
        }
    }

    /**
     * Returns today's open-attempt count for [packageName] on [Dispatchers.IO].
     */
    suspend fun getTodayOpenCount(
        packageName: String,
        nowMs: Long? = null
    ): Int = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext 0
        val effectiveNowMs = nowMs ?: TrustedTimeProvider.currentTimeMillis(appContext)
        synchronized(lock) {
            val todayKey = formatDayKey(effectiveNowMs)
            val storedDay = prefs.getString(KEY_STORED_DAY, null)
            if (storedDay != todayKey) return@withContext 0
            prefs.getInt(pkgKey(packageName), 0).coerceAtLeast(0)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaOpenStats"
        private const val PREFS_NAME = "hisn_waqfa_daily_open_stats"
        private const val KEY_STORED_DAY = "stored_day_key"
        private const val KEY_PKG_PREFIX = "pkg_count_"
        internal const val OPEN_DEDUP_WINDOW_MS = 5_000L

        private fun pkgKey(packageName: String): String = KEY_PKG_PREFIX + packageName

        internal fun formatDayKey(nowMs: Long): String {
            val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
            return String.format(
                Locale.US,
                "%04d-%02d-%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
        }
    }
}
