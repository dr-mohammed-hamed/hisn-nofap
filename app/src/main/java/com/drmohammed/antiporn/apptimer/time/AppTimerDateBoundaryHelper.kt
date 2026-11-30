package com.drmohammed.antiporn.apptimer.time

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Computes tamper-resistant daily keys (`yyyy-MM-dd`) and exact midnight epoch timestamps
 * using [TrustedTimeProvider] and the device policy's configured timezone.
 */
object AppTimerDateBoundaryHelper {

    private const val TAG = "AntiPorn_AppTimerTime"
    private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    @VisibleForTesting
    @Volatile
    internal var nowEpochOverride: (() -> Long)? = null

    @VisibleForTesting
    @Volatile
    internal var zoneIdOverride: (() -> ZoneId)? = null

    fun currentEpochMs(context: Context): Long =
        nowEpochOverride?.invoke() ?: TrustedTimeProvider.currentTimeMillis(context)

    fun resolveZoneId(context: Context): ZoneId {
        zoneIdOverride?.let { return it() }
        return try {
            ZoneId.of(CurfewConfig.getTargetTimeZoneId(context))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Invalid policy timezone; falling back to system default")
            ZoneId.systemDefault()
        }
    }

    fun currentDateKey(
        context: Context,
        epochMs: Long = currentEpochMs(context)
    ): String {
        val zoneId = resolveZoneId(context)
        val localDate = Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate()
        return localDate.format(DATE_FORMATTER)
    }

    fun nextMidnightEpochMs(
        context: Context,
        epochMs: Long = currentEpochMs(context)
    ): Long {
        val zoneId = resolveZoneId(context)
        val localDate = Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate()
        return localDate.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
    }

    fun retentionCutoffDateKey(
        context: Context,
        daysToKeep: Long = 14L,
        epochMs: Long = currentEpochMs(context)
    ): String {
        val zoneId = resolveZoneId(context)
        val localDate = Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate()
        return localDate.minusDays(maxOf(1L, daysToKeep)).format(DATE_FORMATTER)
    }
}
