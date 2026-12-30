package com.drmohammed.antiporn.core.device

import android.app.ActivityManager
import android.content.Context
import androidx.annotation.VisibleForTesting
import timber.log.Timber

/**
 * Process-lifetime hardware RAM tier detector for low-RAM devices (<= 3 GiB or `isLowRamDevice`).
 *
 * Queries [ActivityManager] once and caches the result because physical device RAM does not change
 * during a process lifetime. All UI and animation optimizations driven by this profile remain
 * silent and automatic with zero impact on protection or security guarantees.
 */
object LowRamDeviceProfile {

    private const val TAG = "LowRamDeviceProfile"

    /**
     * Single source of truth for the low-RAM threshold (3 GiB).
     */
    const val LOW_RAM_THRESHOLD_BYTES: Long = 3L * 1024L * 1024L * 1024L

    @Volatile
    private var cachedIsLowRam: Boolean? = null

    internal data class DeviceMemorySnapshot(
        val isLowRamDevice: Boolean,
        val totalMemBytes: Long
    )

    internal fun readMemorySnapshot(context: Context): DeviceMemorySnapshot? {
        val appCtx = context.applicationContext ?: context
        val am = try {
            appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "ActivityManager unavailable")
            null
        } ?: return null

        var anyFailed = false
        val isLowRamFlag = try {
            am.isLowRamDevice
        } catch (e: Exception) {
            anyFailed = true
            Timber.tag(TAG).w(e, "Failed reading isLowRamDevice")
            false
        }

        val totalMemBytes = try {
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            memInfo.totalMem.coerceAtLeast(0L)
        } catch (e: Exception) {
            anyFailed = true
            Timber.tag(TAG).w(e, "Failed reading ActivityManager.MemoryInfo")
            0L
        }

        if (anyFailed && !isLowRamFlag && totalMemBytes <= 0L) {
            return null
        }
        if (anyFailed && !isLowRamFlag && totalMemBytes > LOW_RAM_THRESHOLD_BYTES) {
            return null
        }
        return DeviceMemorySnapshot(
            isLowRamDevice = isLowRamFlag,
            totalMemBytes = totalMemBytes
        )
    }

    /**
     * Returns `true` when the device reports `ActivityManager.isLowRamDevice` or has
     * total physical RAM at or below [LOW_RAM_THRESHOLD_BYTES].
     *
     * Returns `false` without caching if [ActivityManager] is unavailable or IPC fails.
     */
    fun isLowRamTier(context: Context): Boolean {
        cachedIsLowRam?.let { return it }

        synchronized(this) {
            cachedIsLowRam?.let { return it }

            val snapshot = readMemorySnapshot(context) ?: return false
            val ipcFailed = snapshot.totalMemBytes <= 0L
            val result = evaluatePure(
                isLowRamFlag = snapshot.isLowRamDevice,
                totalMemBytes = snapshot.totalMemBytes.takeIf { it > 0L }
            )
            if (result || !ipcFailed) {
                cachedIsLowRam = result
            }
            return result
        }
    }

    @VisibleForTesting
    internal fun evaluatePure(isLowRamFlag: Boolean, totalMemBytes: Long?): Boolean =
        isLowRamFlag || (totalMemBytes != null && totalMemBytes <= LOW_RAM_THRESHOLD_BYTES)

    @VisibleForTesting
    fun resetForTesting() {
        cachedIsLowRam = null
    }
}
