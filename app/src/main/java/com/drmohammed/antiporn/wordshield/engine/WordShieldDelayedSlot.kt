package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.os.Handler

/**
 * Thread-safe, single-slot delayed callback scheduler keyed by foreground package name.
 */
internal class WordShieldDelayedSlot(
    private val keepExistingSamePkg: Boolean,
    private val mainHandlerProvider: () -> Handler,
    private val customScheduler: ((Long, Runnable) -> Unit)?,
    private val isStillRelevant: (AccessibilityService, String) -> Boolean,
    private val onFire: (AccessibilityService, String) -> Unit
) {
    private val lock = Any()
    private var pendingRunnable: Runnable? = null
    private var pendingPkg: String? = null

    fun schedule(service: AccessibilityService, pkg: String, delayMs: Long) {
        val runnable = object : Runnable {
            override fun run() {
                synchronized(lock) {
                    if (pendingRunnable !== this) return
                    pendingRunnable = null
                    pendingPkg = null
                }
                if (isStillRelevant(service, pkg)) {
                    onFire(service, pkg)
                }
            }
        }
        synchronized(lock) {
            if (keepExistingSamePkg && pendingRunnable != null && pendingPkg == pkg) return
            clearLocked()
            pendingPkg = pkg
            pendingRunnable = runnable
            if (customScheduler != null) {
                customScheduler.invoke(delayMs, runnable)
            } else if (!mainHandlerProvider().postDelayed(runnable, delayMs)) {
                pendingRunnable = null
                pendingPkg = null
            }
        }
    }

    fun cancel() {
        synchronized(lock) { clearLocked() }
    }

    private fun clearLocked() {
        pendingRunnable?.let { prev ->
            if (customScheduler == null) mainHandlerProvider().removeCallbacks(prev)
            pendingRunnable = null
        }
        pendingPkg = null
    }
}
