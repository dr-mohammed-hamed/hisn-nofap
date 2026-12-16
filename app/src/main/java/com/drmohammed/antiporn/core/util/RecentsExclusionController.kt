package com.drmohammed.antiporn.core.util

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import timber.log.Timber

/**
 * Dynamically controls whether Hisn's task appears in the OS Recents overview.
 * When Background Keep-Alive is enabled on a Device Owner device, excluding the task
 * prevents MIUI/OEM Recents swipe-to-kill without requiring a user-controlled Recents lock.
 */
object RecentsExclusionController {

    private const val TAG = "AntiPorn_RecentsExcl"
    private val syncLock = Any()

    fun shouldExcludeFromRecents(
        isDeviceOwner: Boolean,
        isTeardownInProgress: Boolean,
        isBackgroundKeepAliveEnabled: Boolean,
        isRecentsLockGuardEnabled: Boolean = false
    ): Boolean {
        return isDeviceOwner &&
            !isTeardownInProgress &&
            isBackgroundKeepAliveEnabled &&
            !isRecentsLockGuardEnabled
    }

    /**
     * Synchronizes OS Recents task exclusion via [ActivityManager.getAppTasks].
     * MUST be called from a background dispatcher (e.g., Dispatchers.IO) because
     * `getAppTasks()` and `setExcludeFromRecents()` perform synchronous Binder IPC
     * to ActivityTaskManagerService and can stall the Main Thread during cold start / OTA.
     */
    fun syncTaskExclusionOffMain(appContext: Context, exclude: Boolean) {
        synchronized(syncLock) {
            try {
                val am = appContext.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
                am.appTasks.orEmpty().forEach { task ->
                    try {
                        task?.setExcludeFromRecents(exclude)
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed updating setExcludeFromRecents($exclude) on appTask")
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error synchronizing Recents exclusion state (exclude=$exclude)")
            }
        }
    }

    fun syncTaskExclusion(activity: Activity, exclude: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        syncTaskExclusionOffMain(activity.applicationContext, exclude)
    }
}
