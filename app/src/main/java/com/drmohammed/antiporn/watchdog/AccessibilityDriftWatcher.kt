package com.drmohammed.antiporn.watchdog

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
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
        internal const val RATE_LIMIT_MS = 1_500L
        internal const val FAILURE_WINDOW_MS = 30_000L
        internal const val MAX_CONSECUTIVE_FAILURES = 3
        internal const val BACKOFF_DURATION_MS = 60_000L
        private const val MAX_AUTO_BACKOFF_CYCLES = 1

        private fun saturatingAdd(baseMs: Long, deltaMs: Long): Long =
            if (deltaMs > 0L && baseMs > Long.MAX_VALUE - deltaMs) Long.MAX_VALUE else baseMs + deltaMs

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
    private val retryLock = Any()
    private val activeGeneration = AtomicLong(0L)

    @Volatile
    private var registeredRuntimeGeneration: Long = 0L

    private var a11yObserverThread: HandlerThread? = null
    private var a11yObserverHandler: Handler? = null
    private var a11yObserver: ContentObserver? = null
    private var pendingRetryRunnable: Runnable? = null
    private var pendingRetryDueMs: Long = Long.MAX_VALUE

    private var lastHealGeneration: Long = -1L
    private var hasAttempted: Boolean = false
    private var lastAttemptMs: Long = -1L
    private var isInBackoff: Boolean = false
    private var backoffUntilMs: Long = -1L
    private var postBackoffRetryScheduled: Boolean = false
    private var consecutiveBackoffCycles: Int = 0
    private val inSyncRetry = ThreadLocal.withInitial { false }
    private val failureTimestamps = ArrayDeque<Long>()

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
                synchronized(retryLock) {
                    a11yObserverHandler = observerHandler
                }
                a11yObserver = observer
                Timber.tag(TAG).i("ContentObserver registered for Accessibility settings on dedicated HandlerThread")
            } catch (e: Exception) {
                activeGeneration.incrementAndGet()
                cancelPendingRetry()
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
                synchronized(retryLock) {
                    a11yObserverHandler = null
                }
                a11yObserverThread = null
                Timber.tag(TAG).e(e, "Failed to register ContentObserver for Accessibility settings")
            }
        }
    }

    fun unregister(appContext: Context) {
        val safeContext = appContext.applicationContext ?: appContext
        synchronized(lifecycleLock) {
            activeGeneration.incrementAndGet()
            cancelPendingRetry()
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
            synchronized(retryLock) {
                a11yObserverHandler = null
            }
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

    private fun cancelPendingRetry() {
        synchronized(retryLock) {
            val pending = pendingRetryRunnable
            if (pending != null) {
                a11yObserverHandler?.removeCallbacks(pending)
                pendingRetryRunnable = null
                pendingRetryDueMs = Long.MAX_VALUE
            }
            postBackoffRetryScheduled = false
        }
    }

    private fun isPostBackoffRetryScheduled(): Boolean = synchronized(retryLock) { postBackoffRetryScheduled }

    private fun setPostBackoffRetryScheduled(value: Boolean) {
        synchronized(retryLock) {
            postBackoffRetryScheduled = value
        }
    }

    private fun scheduleCoalescedRetry(
        delayMs: Long,
        nowMs: Long,
        retryAction: () -> Unit
    ): Boolean {
        val safeDelayMs = delayMs.coerceAtLeast(1L)
        val dueMs = saturatingAdd(nowMs, safeDelayMs)
        lateinit var runnable: Runnable
        runnable = Runnable {
            val shouldRun = synchronized(retryLock) {
                if (pendingRetryRunnable !== runnable) {
                    false
                } else {
                    pendingRetryRunnable = null
                    pendingRetryDueMs = Long.MAX_VALUE
                    true
                }
            }
            if (!shouldRun) return@Runnable
            retryAction()
        }

        val customScheduler = scheduleRetry
        val handler = synchronized(retryLock) {
            val currentPending = pendingRetryRunnable
            if (currentPending != null && pendingRetryDueMs <= dueMs) {
                return false
            }
            val observerHandler = a11yObserverHandler
            if (customScheduler == null && observerHandler == null) {
                Timber.tag(TAG).w("No observer handler available to schedule accessibility drift retry (delayMs=%d)", safeDelayMs)
                return false
            }
            if (currentPending != null) {
                observerHandler?.removeCallbacks(currentPending)
            }
            pendingRetryRunnable = runnable
            pendingRetryDueMs = dueMs
            observerHandler
        }

        if (customScheduler != null) {
            if (inSyncRetry.get() == true) {
                synchronized(retryLock) {
                    if (pendingRetryRunnable === runnable) {
                        pendingRetryRunnable = null
                        pendingRetryDueMs = Long.MAX_VALUE
                    }
                }
                Timber.tag(TAG).w("Skipped re-entrant synchronous accessibility drift retry (delayMs=%d)", safeDelayMs)
                return false
            }
            return try {
                inSyncRetry.set(true)
                customScheduler(safeDelayMs) { runnable.run() }
                true
            } catch (e: Exception) {
                synchronized(retryLock) {
                    if (pendingRetryRunnable === runnable) {
                        pendingRetryRunnable = null
                        pendingRetryDueMs = Long.MAX_VALUE
                    }
                }
                Timber.tag(TAG).e(e, "Custom retry scheduler threw while scheduling accessibility drift retry")
                false
            } finally {
                inSyncRetry.set(false)
            }
        }
        if (handler != null && handler.postDelayed(runnable, safeDelayMs)) {
            return true
        }
        synchronized(retryLock) {
            if (pendingRetryRunnable === runnable) {
                pendingRetryRunnable = null
                pendingRetryDueMs = Long.MAX_VALUE
            }
        }
        Timber.tag(TAG).w("Failed posting accessibility drift retry (delayMs=%d)", safeDelayMs)
        return false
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
        }
    ): Boolean = synchronized(healLock) {
        val safeContext = appContext.applicationContext ?: appContext
        val currentGen = activeGeneration.get()
        if (gen != currentGen) return false
        if (runtimeGen != null && !isActiveGeneration(runtimeGen)) return false
        if (lastHealGeneration != currentGen) {
            lastHealGeneration = currentGen
            hasAttempted = false
            lastAttemptMs = -1L
            isInBackoff = false
            backoffUntilMs = -1L
            setPostBackoffRetryScheduled(false)
            consecutiveBackoffCycles = 0
            failureTimestamps.clear()
        }
        if (isTeardownInProgress() ||
            isIntentionalDisableActive() ||
            isCloaked(safeContext) ||
            isOnDemandStandby(safeContext) ||
            !isAccessibilityRequired(safeContext) ||
            isServiceEnabledInSettings(safeContext) ||
            !canWriteSecureSettings(safeContext)
        ) {
            cancelPendingRetry()
            return false
        }

        val scheduleRetryEval: (Long, Long) -> Boolean = { delayMs, nowMs ->
            scheduleCoalescedRetry(delayMs = delayMs, nowMs = nowMs) {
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
                        recordA11y = recordA11y
                    )
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error handling scheduled accessibility drift retry (uri=$uri)")
                }
            }
        }

        val now = clockMs()
        if (isInBackoff) {
            val remainingBackoffMs = backoffUntilMs - now
            if (remainingBackoffMs > 0L) {
                if (consecutiveBackoffCycles < MAX_AUTO_BACKOFF_CYCLES && !isPostBackoffRetryScheduled()) {
                    val scheduled = scheduleRetryEval(remainingBackoffMs, now)
                    if (scheduled) {
                        setPostBackoffRetryScheduled(true)
                        consecutiveBackoffCycles++
                    }
                }
                return false
            }
            isInBackoff = false
            backoffUntilMs = -1L
            setPostBackoffRetryScheduled(false)
        }

        val elapsed = now - lastAttemptMs
        if (hasAttempted && elapsed in 0L until RATE_LIMIT_MS) {
            val remainingMs = (RATE_LIMIT_MS - elapsed).coerceAtLeast(1L)
            scheduleRetryEval(remainingMs, now)
            return false
        }

        if (gen != activeGeneration.get() ||
            (runtimeGen != null && !isActiveGeneration(runtimeGen)) ||
            isTeardownInProgress() ||
            isIntentionalDisableActive() ||
            isCloaked(safeContext) ||
            isOnDemandStandby(safeContext) ||
            !isAccessibilityRequired(safeContext)
        ) {
            cancelPendingRetry()
            return false
        }

        hasAttempted = true
        lastAttemptMs = now

        val healed = enableSilently(safeContext)
        recordA11y(safeContext, "A11Y_DRIFT_FAST_HEAL", healed, "uri=$uri")

        if (healed) {
            cancelPendingRetry()
            failureTimestamps.clear()
            isInBackoff = false
            backoffUntilMs = -1L
            setPostBackoffRetryScheduled(false)
            consecutiveBackoffCycles = 0
            cancelStaleNotifications(safeContext)
            Timber.tag(TAG).i("Accessibility drift fast-healed silently (uri=$uri)")
            return true
        }

        while (failureTimestamps.isNotEmpty() && (now - failureTimestamps.first()) > FAILURE_WINDOW_MS) {
            failureTimestamps.removeFirst()
        }
        failureTimestamps.addLast(now)

        if (failureTimestamps.size >= MAX_CONSECUTIVE_FAILURES) {
            backoffUntilMs = saturatingAdd(now, BACKOFF_DURATION_MS)
            isInBackoff = true
            failureTimestamps.clear()
            Timber.tag(TAG).w(
                "Accessibility drift fast-heal failed $MAX_CONSECUTIVE_FAILURES times; entering ${BACKOFF_DURATION_MS}ms backoff"
            )
            recordA11y(
                safeContext,
                "A11Y_DRIFT_HEAL_BACKOFF",
                false,
                "backoffMs=$BACKOFF_DURATION_MS, failures=$MAX_CONSECUTIVE_FAILURES"
            )
            if (consecutiveBackoffCycles < MAX_AUTO_BACKOFF_CYCLES) {
                val scheduled = scheduleRetryEval(BACKOFF_DURATION_MS, now)
                setPostBackoffRetryScheduled(scheduled)
                if (scheduled) {
                    consecutiveBackoffCycles++
                }
            } else {
                setPostBackoffRetryScheduled(false)
                Timber.tag(TAG).w("Skipping auto post-backoff retry after $consecutiveBackoffCycles failed cycle(s); waiting for external drift event")
            }
        } else {
            Timber.tag(TAG).w(
                "Accessibility drift fast-heal failed (uri=$uri, recentFailures=${failureTimestamps.size})"
            )
        }
        return false
    }
}
