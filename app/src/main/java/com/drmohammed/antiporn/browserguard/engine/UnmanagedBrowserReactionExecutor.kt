package com.drmohammed.antiporn.browserguard.engine

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.wordshield.engine.BrowserUrlBarExtractor
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Executes the configured enforcement reaction (`EXIT_HOME` or `BACK_THEN_HOME`)
 * when an unmanaged browser visits a blocked host.
 */
object UnmanagedBrowserReactionExecutor {

    private const val TAG = "AntiPorn_UnmanagedGuard"
    private const val COOLDOWN_MS = 1_500L
    private const val BACK_ESCALATION_DELAY_MS = 300L

    private val lastActionTimestamps = ConcurrentHashMap<String, Long>()
    private val pendingRechecks = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val fallbackExecutor by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "hisn-unmanaged-recheck").apply { isDaemon = true }
        }
    }

    fun execute(
        service: AccessibilityService,
        packageName: String,
        matchedHost: String,
        reaction: UnmanagedBrowserReaction,
        nowMs: Long,
        delayedScheduler: ((Long, Runnable) -> Boolean)? = null,
        urlHostExtractor: (AccessibilityService, String) -> String? = { svc, pkg ->
            BrowserUrlBarExtractor.extractUrlTarget(svc, pkg, allowHeuristicFallback = true)
        },
        evaluatorProvider: () -> UnmanagedBrowserUrlEvaluator? = { null }
    ): Boolean {
        return when (reaction) {
            UnmanagedBrowserReaction.EXIT_HOME -> {
                if (!tryAcquireCooldown(packageName, nowMs)) return false
                performExitHome(service, packageName, matchedHost, "EXIT_HOME")
                true
            }
            UnmanagedBrowserReaction.BACK_THEN_HOME -> {
                if (!tryAcquireCooldown(packageName, nowMs)) return false
                runCatching {
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                }.onFailure {
                    Timber.tag(TAG).w(it, "GLOBAL_ACTION_BACK failed for %s", packageName)
                }
                val serviceRef = WeakReference(service)
                val recheck = Runnable {
                    pendingRechecks.remove(packageName)
                    val svc = serviceRef.get() ?: return@Runnable
                    if (!isServiceStillForeground(svc, packageName)) return@Runnable
                    val currentHost = runCatching { urlHostExtractor(svc, packageName) }
                        .onFailure { Timber.tag(TAG).d(it, "Recheck URL extraction failed for %s", packageName) }
                        .getOrNull()
                    val evaluator = evaluatorProvider()
                    val stillBlocked = currentHost != null &&
                        evaluator?.evaluate(currentHost) is UnmanagedBrowserUrlEvaluator.EvaluationResult.Blocked
                    if (stillBlocked) {
                        performExitHome(svc, packageName, currentHost, "BACK_THEN_HOME")
                    }
                }
                val scheduled = delayedScheduler?.invoke(BACK_ESCALATION_DELAY_MS, recheck) == true
                if (!scheduled) {
                    pendingRechecks.remove(packageName)?.cancel(false)
                    runCatching {
                        val future = fallbackExecutor.schedule(recheck, BACK_ESCALATION_DELAY_MS, TimeUnit.MILLISECONDS)
                        pendingRechecks[packageName] = future
                    }.onFailure {
                        Timber.tag(TAG).w(it, "Failed scheduling BACK_THEN_HOME recheck for %s", packageName)
                    }
                }
                true
            }
            UnmanagedBrowserReaction.SUSPEND_BROWSER,
            UnmanagedBrowserReaction.ALLOW_UNRESTRICTED -> false
        }
    }

    private fun tryAcquireCooldown(packageName: String, nowMs: Long): Boolean {
        val lastAt = lastActionTimestamps[packageName]
        if (lastAt != null && nowMs - lastAt in 0L until COOLDOWN_MS) {
            return false
        }
        lastActionTimestamps[packageName] = nowMs
        return true
    }

    private fun isServiceStillForeground(service: AccessibilityService, packageName: String): Boolean {
        val hisnService = service as? HisnAccessibilityService ?: return true
        return HisnAccessibilityService.instance === hisnService &&
            hisnService.currentForegroundPackage == packageName
    }

    private fun performExitHome(
        service: AccessibilityService,
        packageName: String,
        matchedHost: String,
        reactionName: String
    ) {
        runCatching {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.onFailure {
            Timber.tag(TAG).w(it, "GLOBAL_ACTION_HOME failed for %s", packageName)
        }

        val appContext = runCatching { service.applicationContext }
            .onFailure { Timber.tag(TAG).d(it, "Failed reading service applicationContext") }
            .getOrNull() ?: return
        mainHandler.post {
            runCatching {
                val message = appContext.getString(R.string.toast_unmanaged_browser_site_blocked, matchedHost)
                Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
            }.onFailure {
                Timber.tag(TAG).d(it, "Failed showing unmanaged browser block toast")
            }
        }
        runCatching {
            BlackBoxRecorder.record(
                context = appContext,
                tag = BlackBoxRecorder.TAG_SHIELD,
                actionName = "UNMANAGED_BROWSER_URL_BLOCKED",
                isSuccess = true,
                metadata = "pkg=$packageName, reaction=$reactionName"
            )
        }.onFailure {
            Timber.tag(TAG).d(it, "Failed recording unmanaged browser block event")
        }
    }

    fun removePackage(packageName: String) {
        lastActionTimestamps.remove(packageName)
        pendingRechecks.remove(packageName)?.cancel(false)
    }

    fun clearState() {
        lastActionTimestamps.clear()
        val iterator = pendingRechecks.entries.iterator()
        while (iterator.hasNext()) {
            iterator.next().value.cancel(false)
            iterator.remove()
        }
    }

    internal fun resetForTesting() {
        clearState()
    }
}
