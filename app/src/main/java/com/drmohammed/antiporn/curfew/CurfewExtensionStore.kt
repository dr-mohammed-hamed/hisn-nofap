package com.drmohammed.antiporn.curfew

import android.content.Context
import android.provider.Settings
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import timber.log.Timber

/**
 * Persists a one-time extension deadline for the currently active Night Curfew window
 * using dual-clock (TrustedTimeProvider wall clock + monotonic elapsedRealtime + boot count)
 * without mutating the recurring daily schedule in [CurfewConfig].
 */
object CurfewExtensionStore {

    private const val TAG = "AntiPorn_CurfewExt"
    private const val PREFS_NAME = "curfew_extension_prefs"
    private const val KEY_EXTENDED_UNTIL_WALL_MS = "extended_until_wall_ms"
    private const val KEY_EXTENDED_UNTIL_ELAPSED_MS = "extended_until_elapsed_ms"
    private const val KEY_BOOT_COUNT = "boot_count"
    const val DEFAULT_EXTEND_MINUTES = 30

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun readBootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed reading Settings.Global.BOOT_COUNT")
        -1
    }

    @Synchronized
    fun isExtensionActive(
        context: Context,
        nowWallMs: Long = TrustedTimeProvider.currentTimeMillis(context),
        nowElapsedMs: Long? = null
    ): Boolean {
        val p = prefs(context)
        val endWall = p.getLong(KEY_EXTENDED_UNTIL_WALL_MS, 0L)
        if (endWall <= 0L) return false
        val endElapsed = p.getLong(KEY_EXTENDED_UNTIL_ELAPSED_MS, 0L)
        val elapsed = nowElapsedMs ?: TrustedTimeProvider.elapsedRealtimeProvider()

        val savedBoot = p.getInt(KEY_BOOT_COUNT, -1)
        val currentBoot = readBootCount(context)
        val sameBoot = savedBoot != -1 && currentBoot != -1 && savedBoot == currentBoot

        val active = nowWallMs < endWall || (sameBoot && endElapsed > 0L && elapsed < endElapsed)
        return active
    }

    @Synchronized
    fun getRemainingMs(
        context: Context,
        nowWallMs: Long = TrustedTimeProvider.currentTimeMillis(context),
        nowElapsedMs: Long? = null
    ): Long {
        val p = prefs(context)
        val endWall = p.getLong(KEY_EXTENDED_UNTIL_WALL_MS, 0L)
        if (endWall <= 0L) return 0L
        val endElapsed = p.getLong(KEY_EXTENDED_UNTIL_ELAPSED_MS, 0L)
        val elapsed = nowElapsedMs ?: TrustedTimeProvider.elapsedRealtimeProvider()

        val savedBoot = p.getInt(KEY_BOOT_COUNT, -1)
        val currentBoot = readBootCount(context)
        val sameBoot = savedBoot != -1 && currentBoot != -1 && savedBoot == currentBoot

        val wallRemaining = (endWall - nowWallMs).coerceAtLeast(0L)
        val elapsedRemaining = if (sameBoot && endElapsed > 0L) (endElapsed - elapsed).coerceAtLeast(0L) else 0L
        return maxOf(wallRemaining, elapsedRemaining)
    }

    @Synchronized
    fun getExtendedUntilWallMs(context: Context): Long {
        if (!isExtensionActive(context)) return 0L
        return prefs(context).getLong(KEY_EXTENDED_UNTIL_WALL_MS, 0L)
    }

    @Synchronized
    fun getEffectiveEndWallMs(context: Context, scheduledEndWallMs: Long): Long {
        val extWall = getExtendedUntilWallMs(context)
        return if (extWall > scheduledEndWallMs) extWall else scheduledEndWallMs
    }

    @Synchronized
    fun extendCurfew(
        context: Context,
        addMinutes: Int = DEFAULT_EXTEND_MINUTES,
        baseEndWallMs: Long,
        maxEndWallMs: Long = 0L
    ): Long {
        if (addMinutes <= 0) return 0L
        val appContext = context.applicationContext ?: context
        val nowWall = TrustedTimeProvider.currentTimeMillis(appContext)
        val nowElapsed = TrustedTimeProvider.elapsedRealtimeProvider()
        val currentExtWall = if (isExtensionActive(appContext, nowWall, nowElapsed)) {
            prefs(appContext).getLong(KEY_EXTENDED_UNTIL_WALL_MS, 0L)
        } else {
            0L
        }

        val anchorWall = maxOf(baseEndWallMs, currentExtWall, nowWall)
        val rawNewEndWall = anchorWall + (addMinutes.toLong() * 60_000L)
        val cappedNewEndWall = if (maxEndWallMs > 0L && rawNewEndWall > maxEndWallMs) {
            maxEndWallMs
        } else {
            rawNewEndWall
        }
        if (cappedNewEndWall <= anchorWall || cappedNewEndWall <= nowWall) return 0L

        val remainingMs = cappedNewEndWall - nowWall
        val newEndElapsed = nowElapsed + remainingMs
        val bootCount = readBootCount(appContext)

        prefs(appContext).edit()
            .putLong(KEY_EXTENDED_UNTIL_WALL_MS, cappedNewEndWall)
            .putLong(KEY_EXTENDED_UNTIL_ELAPSED_MS, newEndElapsed)
            .putInt(KEY_BOOT_COUNT, bootCount)
            .commit()

        Timber.tag(TAG).i("Extended Night Curfew by %d min until wall=%d", addMinutes, cappedNewEndWall)
        return cappedNewEndWall
    }

    @Synchronized
    fun clearExtension(context: Context) {
        prefs(context).edit()
            .remove(KEY_EXTENDED_UNTIL_WALL_MS)
            .remove(KEY_EXTENDED_UNTIL_ELAPSED_MS)
            .remove(KEY_BOOT_COUNT)
            .commit()
    }
}
