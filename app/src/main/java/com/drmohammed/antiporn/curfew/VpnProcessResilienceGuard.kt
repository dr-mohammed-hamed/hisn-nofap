package com.drmohammed.antiporn.curfew

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import timber.log.Timber

/**
 * Determines whether the current device environment is unsafe for silent-bound VPN execution
 * (e.g., low-RAM hardware or recent OEM aggressive process kills such as MIUI PeriodicCleaner)
 * and therefore requires a persistent Foreground Service notification to prevent Fail-Open DNS leaks.
 */
internal object VpnProcessResilienceGuard {

    private const val TAG = "VpnProcessResilience"
    internal const val LOW_RAM_THRESHOLD_BYTES: Long = 3L * 1024L * 1024L * 1024L // 3 GiB
    internal const val RECENT_KILL_WINDOW_MS: Long = 24L * 60L * 60L * 1000L // 24 hours
    private const val CACHE_TTL_MS: Long = 5L * 60L * 1000L // 5 minutes

    enum class ForcedFgsReason {
        NONE,
        LOW_RAM_DEVICE,
        RECENT_AGGRESSIVE_OS_KILL
    }

    data class EvaluationSnapshot(
        val reason: ForcedFgsReason,
        val totalRamMb: Long? = null,
        val matchedExitDescription: String? = null
    ) {
        val requiresForcedFgs: Boolean get() = reason != ForcedFgsReason.NONE
    }

    private data class CachedEntry(
        val snapshot: EvaluationSnapshot,
        val cachedAtMonotonicMs: Long
    )

    private val cacheLock = Any()

    @Volatile
    private var cachedEntry: CachedEntry? = null

    fun requiresForcedFgs(context: Context): Boolean = evaluate(context).requiresForcedFgs

    fun evaluate(
        context: Context,
        nowWallMs: Long? = null,
        nowMonotonicMs: Long = SystemClock.elapsedRealtime(),
        forceRefresh: Boolean = false
    ): EvaluationSnapshot {
        val existing = cachedEntry
        if (!forceRefresh && existing != null && (nowMonotonicMs - existing.cachedAtMonotonicMs) in 0L..CACHE_TTL_MS) {
            return existing.snapshot
        }

        synchronized(cacheLock) {
            val rechecked = cachedEntry
            if (!forceRefresh && rechecked != null && (nowMonotonicMs - rechecked.cachedAtMonotonicMs) in 0L..CACHE_TTL_MS) {
                return rechecked.snapshot
            }

            val appCtx = context.applicationContext ?: context
            val effectiveNowWallMs = nowWallMs ?: try {
                TrustedTimeProvider.currentTimeMillis(appCtx)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "TrustedTimeProvider unavailable; falling back to wall clock")
                System.currentTimeMillis()
            }

            var ipcFailed = false
            val am = try {
                appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            } catch (e: Exception) {
                ipcFailed = true
                Timber.tag(TAG).w(e, "ActivityManager unavailable")
                null
            }
            if (am == null) {
                ipcFailed = true
            }

            val isLowRamFlag = try {
                am?.isLowRamDevice == true
            } catch (e: Exception) {
                ipcFailed = true
                Timber.tag(TAG).w(e, "Failed reading isLowRamDevice")
                false
            }

            val totalMemBytes = try {
                if (am != null) {
                    val memInfo = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(memInfo)
                    memInfo.totalMem.takeIf { it > 0L }
                } else {
                    null
                }
            } catch (e: Exception) {
                ipcFailed = true
                Timber.tag(TAG).w(e, "Failed reading ActivityManager.MemoryInfo")
                null
            }

            val exitRecords = readRecentExitRecords(appCtx, am)
            val result = evaluatePure(
                isLowRamFlag = isLowRamFlag,
                totalMemBytes = totalMemBytes,
                recentExits = exitRecords,
                nowWallMs = effectiveNowWallMs
            )

            // Do not cache fail-open NONE if ActivityManager IPC failed transiently
            if (result.requiresForcedFgs || !ipcFailed) {
                cachedEntry = CachedEntry(result, nowMonotonicMs)
            }
            return result
        }
    }

    internal data class ExitRecord(
        val reason: Int,
        val importance: Int,
        val timestampMs: Long,
        val description: String?
    )

    @VisibleForTesting
    internal fun evaluatePure(
        isLowRamFlag: Boolean,
        totalMemBytes: Long?,
        recentExits: List<ExitRecord>,
        nowWallMs: Long
    ): EvaluationSnapshot {
        val totalRamMb = totalMemBytes?.let { it / (1024L * 1024L) }
        if (isLowRamFlag || (totalMemBytes != null && totalMemBytes <= LOW_RAM_THRESHOLD_BYTES)) {
            return EvaluationSnapshot(
                reason = ForcedFgsReason.LOW_RAM_DEVICE,
                totalRamMb = totalRamMb
            )
        }

        val aggressiveKill = recentExits.firstOrNull { exit ->
            val ageMs = nowWallMs - exit.timestampMs
            val isRecent = ageMs in 0L..RECENT_KILL_WINDOW_MS
            if (!isRecent) return@firstOrNull false

            val desc = exit.description.orEmpty()
            val isOemCleaner = desc.contains("PeriodicCleaner", ignoreCase = true) ||
                desc.contains("OneKeyClean", ignoreCase = true) ||
                desc.contains("ProcessKiller", ignoreCase = true) ||
                desc.contains("SmartPower", ignoreCase = true)
            val isLowMemoryKill = exit.reason == ApplicationExitInfo.REASON_LOW_MEMORY
            val isHighImportanceOtherKill = exit.reason == ApplicationExitInfo.REASON_OTHER &&
                exit.importance in 1..ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE

            isOemCleaner || isLowMemoryKill || isHighImportanceOtherKill
        }

        if (aggressiveKill != null) {
            return EvaluationSnapshot(
                reason = ForcedFgsReason.RECENT_AGGRESSIVE_OS_KILL,
                totalRamMb = totalRamMb,
                matchedExitDescription = aggressiveKill.description?.take(64)
            )
        }

        return EvaluationSnapshot(
            reason = ForcedFgsReason.NONE,
            totalRamMb = totalRamMb
        )
    }

    private fun readRecentExitRecords(context: Context, am: ActivityManager?): List<ExitRecord> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || am == null) return emptyList()
        return try {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                .orEmpty()
                .filter { it != null && it.processName == context.packageName }
                .take(5)
                .mapNotNull { info ->
                    if (info == null) return@mapNotNull null
                    ExitRecord(
                        reason = info.reason,
                        importance = info.importance,
                        timestampMs = info.timestamp,
                        description = info.description
                    )
                }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Unable to query historical process exit reasons")
            emptyList()
        }
    }

    @VisibleForTesting
    internal fun clearCacheForTest() {
        cachedEntry = null
    }
}
