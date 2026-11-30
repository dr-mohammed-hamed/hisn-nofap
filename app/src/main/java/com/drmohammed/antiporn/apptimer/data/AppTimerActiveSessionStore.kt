package com.drmohammed.antiporn.apptimer.data

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Synchronous persistent store for the currently active foreground timer session,
 * protecting elapsed time and `UsageEvents` cursors against process kills or reboots.
 */
class AppTimerActiveSessionStore(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _trackedDayKeyFlow = MutableStateFlow<String?>(getLastTrackedDayKey())
    val trackedDayKeyFlow: StateFlow<String?> = _trackedDayKeyFlow.asStateFlow()

    @VisibleForTesting
    @Volatile
    internal var bootCountOverride: (() -> Int)? = null

    data class ActiveTimerSession(
        val packageName: String,
        val dayKey: String,
        val startElapsedMs: Long,
        val startEpochMs: Long,
        val bootCount: Int
    )

    fun saveActiveSessionSync(session: ActiveTimerSession) {
        // Synchronous commit is intentional: the session must survive an immediate process kill.
        prefs.edit(commit = true) {
            putString(KEY_ACTIVE_PKG, session.packageName)
            putString(KEY_ACTIVE_DAY_KEY, session.dayKey)
            putLong(KEY_ACTIVE_START_ELAPSED_MS, session.startElapsedMs)
            putLong(KEY_ACTIVE_START_EPOCH_MS, session.startEpochMs)
            putInt(KEY_ACTIVE_BOOT_COUNT, session.bootCount)
            putString(KEY_LAST_TRACKED_DAY_KEY, session.dayKey)
        }
        _trackedDayKeyFlow.value = session.dayKey
    }

    fun getActiveSession(): ActiveTimerSession? {
        val pkg = prefs.getString(KEY_ACTIVE_PKG, null)?.takeIf { it.isNotBlank() } ?: return null
        val dayKey = prefs.getString(KEY_ACTIVE_DAY_KEY, null)?.takeIf { it.isNotBlank() } ?: return null
        val startElapsed = prefs.getLong(KEY_ACTIVE_START_ELAPSED_MS, -1L)
        val startEpoch = prefs.getLong(KEY_ACTIVE_START_EPOCH_MS, -1L)
        val bootCount = prefs.getInt(KEY_ACTIVE_BOOT_COUNT, -1)
        if (startElapsed < 0L || startEpoch <= 0L) return null
        return ActiveTimerSession(pkg, dayKey, startElapsed, startEpoch, bootCount)
    }

    fun clearActiveSessionSync() {
        // Synchronous commit is intentional: clearing must be durable before returning.
        prefs.edit(commit = true) {
            remove(KEY_ACTIVE_PKG)
            remove(KEY_ACTIVE_DAY_KEY)
            remove(KEY_ACTIVE_START_ELAPSED_MS)
            remove(KEY_ACTIVE_START_EPOCH_MS)
            remove(KEY_ACTIVE_BOOT_COUNT)
        }
    }

    fun getLastTrackedDayKey(): String? =
        prefs.getString(KEY_LAST_TRACKED_DAY_KEY, null)?.takeIf { it.isNotBlank() }

    fun setLastTrackedDayKeySync(dayKey: String) {
        prefs.edit(commit = true) { putString(KEY_LAST_TRACKED_DAY_KEY, dayKey) }
        _trackedDayKeyFlow.value = dayKey
    }

    fun getLastUsageCursorEpochMs(): Long = prefs.getLong(KEY_USAGE_CURSOR_EPOCH_MS, 0L)

    fun setLastUsageCursorEpochMsSync(epochMs: Long) {
        if (epochMs > 0L) {
            prefs.edit(commit = true) { putLong(KEY_USAGE_CURSOR_EPOCH_MS, epochMs) }
        }
    }

    fun getAccessibilityDroppedAtEpochMs(): Long = prefs.getLong(KEY_A11Y_DROPPED_EPOCH_MS, 0L)

    fun setAccessibilityDroppedAtEpochMsSync(epochMs: Long) {
        if (epochMs > 0L) {
            prefs.edit(commit = true) { putLong(KEY_A11Y_DROPPED_EPOCH_MS, epochMs) }
        } else {
            prefs.edit(commit = true) { remove(KEY_A11Y_DROPPED_EPOCH_MS) }
        }
    }

    fun resolveCurrentBootCount(): Int {
        bootCountOverride?.let { return it() }
        return try {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "BOOT_COUNT unavailable on device")
            -1
        }
    }

    fun computeLiveDeltaMs(
        session: ActiveTimerSession?,
        packageName: String,
        dayKey: String,
        nowElapsedMs: Long
    ): Long {
        if (session == null || session.packageName != packageName || session.dayKey != dayKey) return 0L
        val currentBoot = resolveCurrentBootCount()
        if (session.bootCount != -1 && currentBoot != -1 && session.bootCount != currentBoot) return 0L
        return if (nowElapsedMs >= session.startElapsedMs) nowElapsedMs - session.startElapsedMs else 0L
    }

    fun clearAllSync() {
        prefs.edit(commit = true) { clear() }
        _trackedDayKeyFlow.value = null
    }

    companion object {
        private const val TAG = "AntiPorn_TimerSessionStore"
        private const val PREFS_NAME = "hisn_app_timer_runtime_prefs"
        private const val KEY_ACTIVE_PKG = "active_pkg"
        private const val KEY_ACTIVE_DAY_KEY = "active_day_key"
        private const val KEY_ACTIVE_START_ELAPSED_MS = "active_start_elapsed_ms"
        private const val KEY_ACTIVE_START_EPOCH_MS = "active_start_epoch_ms"
        private const val KEY_ACTIVE_BOOT_COUNT = "active_boot_count"
        private const val KEY_LAST_TRACKED_DAY_KEY = "last_tracked_day_key"
        private const val KEY_USAGE_CURSOR_EPOCH_MS = "usage_cursor_epoch_ms"
        private const val KEY_A11Y_DROPPED_EPOCH_MS = "a11y_dropped_epoch_ms"
    }
}
