package com.drmohammed.antiporn.watchdog

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import timber.log.Timber

/**
 * Monitors `Settings.Secure` accessibility setting changes on a background [HandlerThread]
 * and performs rate-limited, backoff-protected silent healing when required by active policy.
 */
internal class AccessibilityDriftWatcher(
    private val isActiveGeneration: (Long) -> Boolean,
    private val clockMs: () -> Long = { safeElapsedRealtime() },
    private val scheduleRetry: ((delayMs: Long, action: () -> Unit) -> Unit)? = null
) {

    companion object {
        private const val TAG = "AntiPorn_A11yDriftWatch"
        internal const val RATE_LIMIT_MS = AccessibilityDriftBackoffTracker.RATE_LIMIT_MS
        internal const val FAILURE_WINDOW_MS = AccessibilityDriftBackoffTracker.FAILURE_WINDOW_MS
        internal const val MAX_CONSECUTIVE_FAILURES = AccessibilityDriftBackoffTracker.MAX_CONSECUTIVE_FAILURES
        internal const val BACKOFF_DURATION_MS = AccessibilityDriftBackoffTracker.BACKOFF_DURATION_MS
        internal const val UNVERIFIED_HEAL_WINDOW_MS = AccessibilityDriftBackoffTracker.UNVERIFIED_HEAL_WINDOW_MS
        internal const val MAX_UNVERIFIED_HEALS = AccessibilityDriftBackoffTracker.MAX_UNVERIFIED_HEALS
        internal const val UNVERIFIED_HEAL_BACKOFF_MS = AccessibilityDriftBackoffTracker.UNVERIFIED_HEAL_BACKOFF_MS
        private const val MAX_AUTO_BACKOFF_CYCLES = AccessibilityDriftBackoffTracker.MAX_AUTO_BACKOFF_CYCLES
        private val fallbackLogged = AtomicBoolean(false)

        private fun safeElapsedRealtime(): Long {
            return try {
                SystemClock.elapsedRealtime()
            } catch (e: RuntimeException) {
                if (fallbackLogged.compareAndSet(false, true)) {
                    Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
                }
                System.nanoTime() / 1_000_000L
            }
        }
    }

    private val lifecycleLock = Any()
    private val healLock = Any()
    private val activeGeneration = AtomicLong(0L)

    @Volatile
    private var registeredRuntimeGeneration: Long = 0L

    private var a11yObserverThread: HandlerThread? = null
    private var a11yObserver: ContentObserver? = null
    private val retryScheduler = AccessibilityDriftRetryScheduler(scheduleRetry)
    private val tracker = AccessibilityDriftBackoffTracker()

    fun register(appContext: Context, gen: Long) {
        val safeContext = appContext.applicationContext ?: appContext
        synchronized(lifecycleLock) {
            registeredRuntimeGeneration = gen
            if (a11yObserver != null) return

            val observerThread = HandlerThread(
                "AntiPorn_A11yObserver",
                Process.THREAD_PRIORITY_BACKGROUND
            ).apply { start() }

            val observerGen = activeGeneration.incrementAndGet()
            val observerHandler = Handler(observerThread.looper)
            val observer = object : ContentObserver(observerHandler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    val runtimeGen = registeredRuntimeGeneration
                    if (!isActiveGeneration(runtimeGen) || observerGen != activeGeneration.get()) return
                    try {
                        evaluateAndHeal(safeContext, uri = uri, gen = observerGen, runtimeGen = runtimeGen)
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Error handling accessibility drift change (uri=$uri)")
                    }
                }
            }

            try {
                val resolver = safeContext.contentResolver
                if (resolver == null) {
                    activeGeneration.incrementAndGet()
                    Timber.tag(TAG).w("ContentResolver unavailable; skipping Accessibility observer registration")
                    observerThread.quitSafely()
                    return
                }
                val enabledServicesUri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                val accessibilityEnabledUri = Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED)
                if (enabledServicesUri == null && accessibilityEnabledUri == null) {
                    activeGeneration.incrementAndGet()
                    Timber.tag(TAG).w("Settings.Secure URIs for Accessibility unavailable; skipping observer registration")
                    observerThread.quitSafely()
                    return
                }
                if (enabledServicesUri != null) {
                    resolver.registerContentObserver(enabledServicesUri, false, observer)
                }
                if (accessibilityEnabledUri != null) {
                    resolver.registerContentObserver(accessibilityEnabledUri, false, observer)
                }
                a11yObserverThread = observerThread
                retryScheduler.setHandler(observerHandler)
                a11yObserver = observer
                Timber.tag(TAG).i("ContentObserver registered for Accessibility settings on dedicated HandlerThread")
            } catch (e: Exception) {
                activeGeneration.incrementAndGet()
                retryScheduler.cancelPendingRetry()
                try {
                    safeContext.contentResolver?.unregisterContentObserver(observer)
                } catch (cleanupErr: Exception) {
                    Timber.tag(TAG).d(cleanupErr, "Error unregistering accessibility observer during cleanup")
                }
                try {
                    observerThread.quitSafely()
                } catch (quitErr: Exception) {
                    Timber.tag(TAG).w(quitErr, "Error quitting accessibility observer thread during cleanup")
                }
                a11yObserver = null
                retryScheduler.setHandler(null)
                a11yObserverThread = null
                Timber.tag(TAG).e(e, "Failed to register ContentObserver for Accessibility settings")
            }
        }
    }

    fun unregister(appContext: Context) {
        val safeContext = appContext.applicationContext ?: appContext
        synchronized(lifecycleLock) {
            activeGeneration.incrementAndGet()
            retryScheduler.cancelPendingRetry()
            a11yObserver?.let { observer ->
                try {
                    val resolver = safeContext.contentResolver
                    if (resolver != null) {
                        resolver.unregisterContentObserver(observer)
                        Timber.tag(TAG).i("Accessibility ContentObserver unregistered")
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed to unregister Accessibility ContentObserver")
                }
                a11yObserver = null
            }
            retryScheduler.setHandler(null)
            a11yObserverThread?.let { thread ->
                try {
                    thread.quitSafely()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed to quit Accessibility observer HandlerThread")
                }
                a11yObserverThread = null
            }
        }
    }

    internal fun evaluateAndHeal(
        appContext: Context,
        uri: Uri? = null,
        gen: Long = activeGeneration.get(),
        runtimeGen: Long? = null,
        isTeardownInProgress: () -> Boolean = { ProtectionTransitionGuard.isTeardownInProgress },
        isIntentionalDisableActive: () -> Boolean = { AccessibilitySelfActivator.isIntentionalDisableActive() },
        isCloaked: (Context) -> Boolean = { AccessibilitySelfActivator.isCloaked(it) },
        isOnDemandStandby: (Context) -> Boolean = { OnDemandA11yController.isStandbyHealthy(it) },
        isAccessibilityRequired: (Context) -> Boolean = { AccessibilityPolicyCoordinator.isAccessibilityRequired(it) },
        isServiceEnabledInSettings: (Context) -> Boolean = { AccessibilitySelfActivator.isServiceEnabledInSettings(it) },
        canWriteSecureSettings: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) },
        enableSilently: (Context) -> Boolean = { AccessibilitySelfActivator.enableSilently(it) },
        cancelStaleNotifications: (Context) -> Unit = {
            AccessibilityPolicyCoordinator.cancelStaleManualActivationNotifications(it)
        },
        recordA11y: (Context, String, Boolean, String?) -> Unit = { ctx, action, ok, details ->
            BlackBoxRecorder.recordA11y(ctx, action = action, isSuccess = ok, details = details)
        },
        isRebindToggleActive: () -> Boolean = { AccessibilitySelfActivator.isRebindToggleActive() },
        isServiceConnected: () -> Boolean = { HisnAccessibilityService.instance != null },
        enableSilentlyRebind: (Context) -> Boolean = { AccessibilitySelfActivator.enableSilently(it, forceRebindToggle = true) },
        lastServiceConnectedAtMs: () -> Long = { HisnAccessibilityService.lastConnectedElapsedMs }
    ): Boolean = synchronized(healLock) {
        val safeContext = appContext.applicationContext ?: appContext
        val currentGen = activeGeneration.get()
        if (gen != currentGen) return false
        if (runtimeGen != null && !isActiveGeneration(runtimeGen)) return false
        if (tracker.lastHealGeneration != currentGen) {
            tracker.reset(currentGen)
            retryScheduler.setPostBackoffRetryScheduled(false)
        }
        if (isTeardownInProgress() ||
            isIntentionalDisableActive() ||
            isRebindToggleActive() ||
            isCloaked(safeContext) ||
            isOnDemandStandby(safeContext) ||
            !isAccessibilityRequired(safeContext) ||
            isServiceEnabledInSettings(safeContext) ||
            !canWriteSecureSettings(safeContext)
        ) {
            retryScheduler.cancelPendingRetry()
            return false
        }

        val scheduleRetryEval: (Long, Long) -> Boolean = { delayMs, nowMs ->
            retryScheduler.scheduleCoalescedRetry(delayMs = delayMs, nowMs = nowMs) {
                if (gen != activeGeneration.get() || (runtimeGen != null && !isActiveGeneration(runtimeGen))) {
                    return@scheduleCoalescedRetry
                }
                try {
                    evaluateAndHeal(
                        appContext = safeContext,
                        uri = uri,
                        gen = gen,
                        runtimeGen = runtimeGen,
                        isTeardownInProgress = isTeardownInProgress,
                        isIntentionalDisableActive = isIntentionalDisableActive,
                        isCloaked = isCloaked,
                        isOnDemandStandby = isOnDemandStandby,
                        isAccessibilityRequired = isAccessibilityRequired,
                        isServiceEnabledInSettings = isServiceEnabledInSettings,
                        canWriteSecureSettings = canWriteSecureSettings,
                        enableSilently = enableSilently,
                        cancelStaleNotifications = cancelStaleNotifications,
                        recordA11y = recordA11y,
                        isRebindToggleActive = isRebindToggleActive,
                        isServiceConnected = isServiceConnected,
                        enableSilentlyRebind = enableSilentlyRebind,
                        lastServiceConnectedAtMs = lastServiceConnectedAtMs
                    )
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error handling scheduled accessibility drift retry (uri=$uri)")
                }
            }
        }

        val now = clockMs()
        if (tracker.isInBackoff) {
            val remainingBackoffMs = tracker.backoffUntilMs - now
            if (remainingBackoffMs > 0L) {
                if (tracker.consecutiveBackoffCycles < MAX_AUTO_BACKOFF_CYCLES && !retryScheduler.isPostBackoffRetryScheduled()) {
                    if (scheduleRetryEval(remainingBackoffMs, now)) {
                        retryScheduler.setPostBackoffRetryScheduled(true)
                        tracker.markBackoffCycleScheduled()
                    }
                }
                return false
            }
            tracker.clearExpiredBackoff()
            retryScheduler.setPostBackoffRetryScheduled(false)
        }

        val elapsed = now - tracker.lastAttemptMs
        if (tracker.hasAttempted && elapsed in 0L until RATE_LIMIT_MS) {
            scheduleRetryEval((RATE_LIMIT_MS - elapsed).coerceAtLeast(1L), now)
            return false
        }

        if (gen != activeGeneration.get() ||
            (runtimeGen != null && !isActiveGeneration(runtimeGen)) ||
            isTeardownInProgress() ||
            isIntentionalDisableActive() ||
            isRebindToggleActive() ||
            isCloaked(safeContext) ||
            isOnDemandStandby(safeContext) ||
            !isAccessibilityRequired(safeContext)
        ) {
            retryScheduler.cancelPendingRetry()
            return false
        }

        val connectedNow = isServiceConnected()
        if (tracker.checkUnboundProgress(now, connectedNow, lastServiceConnectedAtMs())) {
            retryScheduler.cancelPendingRetry()
            Timber.tag(TAG).w(
                "Accessibility drift healed $MAX_UNVERIFIED_HEALS times without binding; entering ${UNVERIFIED_HEAL_BACKOFF_MS}ms backoff"
            )
            recordA11y(
                safeContext,
                "A11Y_DRIFT_UNBOUND_BACKOFF",
                false,
                "backoffMs=$UNVERIFIED_HEAL_BACKOFF_MS, unverifiedHeals=$MAX_UNVERIFIED_HEALS"
            )
            return false
        }

        tracker.markAttempt(now)
        val useRebindToggle = tracker.shouldUseRebindToggle(connectedNow)
        val healed = if (useRebindToggle) enableSilentlyRebind(safeContext) else enableSilently(safeContext)
        val details = if (useRebindToggle) "uri=$uri; rebindRequested=true" else "uri=$uri"
        recordA11y(safeContext, "A11Y_DRIFT_FAST_HEAL", healed, details)

        if (healed) {
            retryScheduler.cancelPendingRetry()
            tracker.onHealSuccess(now, isServiceConnected())
            retryScheduler.setPostBackoffRetryScheduled(false)
            cancelStaleNotifications(safeContext)
            Timber.tag(TAG).i("Accessibility drift fast-healed silently ($details)")
            return true
        }

        if (tracker.onHealFailure(now)) {
            Timber.tag(TAG).w(
                "Accessibility drift fast-heal failed $MAX_CONSECUTIVE_FAILURES times; entering ${BACKOFF_DURATION_MS}ms backoff"
            )
            recordA11y(
                safeContext,
                "A11Y_DRIFT_HEAL_BACKOFF",
                false,
                "backoffMs=$BACKOFF_DURATION_MS, failures=$MAX_CONSECUTIVE_FAILURES"
            )
            if (tracker.consecutiveBackoffCycles < MAX_AUTO_BACKOFF_CYCLES) {
                val scheduled = scheduleRetryEval(BACKOFF_DURATION_MS, now)
                retryScheduler.setPostBackoffRetryScheduled(scheduled)
                if (scheduled) tracker.markBackoffCycleScheduled()
            } else {
                retryScheduler.setPostBackoffRetryScheduled(false)
                Timber.tag(TAG).w("Skipping auto post-backoff retry after ${tracker.consecutiveBackoffCycles} failed cycle(s); waiting for external drift event")
            }
        } else {
            Timber.tag(TAG).w("Accessibility drift fast-heal failed (uri=$uri, recentFailures=${tracker.recentFailureCount})")
        }
        return false
    }
}
