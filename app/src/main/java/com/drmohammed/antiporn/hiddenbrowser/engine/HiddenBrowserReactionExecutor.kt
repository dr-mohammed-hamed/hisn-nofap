package com.drmohammed.antiporn.hiddenbrowser.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.fortress.engine.FortressActivationCoordinator
import com.drmohammed.antiporn.fortress.engine.FortressActivationResult
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Classification of the detected hidden browser surface for telemetry and escalation checks.
 */
enum class HiddenBrowserKind {
    WEBVIEW,
    CUSTOM_TAB,
    IN_APP_ACTIVITY
}

/**
 * Executes the configured Hidden Browser Shield reaction when an in-app browser or Custom Tab
 * is detected for a targeted host application.
 */
object HiddenBrowserReactionExecutor {

    private const val TAG = "AntiPorn_HiddenBrowserExec"
    internal const val FALLBACK_FREEZE_MINUTES = 5
    internal const val CLOSE_ONLY_ESCALATE_DELAY_MS = 350L
    internal const val BACK_TO_HOME_DELAY_MS = 250L
    private const val TOAST_THROTTLE_MS = 2_000L

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.tag(TAG).e(throwable, "Uncaught error in HiddenBrowserReactionExecutor")
    }

    private val executorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val lastToastElapsedMs = AtomicLong(0L)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @VisibleForTesting
    @Volatile
    internal var globalBackActionOverride: ((AccessibilityService) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var globalHomeActionOverride: ((AccessibilityService) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var toastDisplayOverride: ((Context) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var freezeLeaseAcquirerOverride: ((Context, String, String, Int) -> FreezeLeaseStore.FreezeLease?)? = null

    @VisibleForTesting
    @Volatile
    internal var freezeNotificationOverride: ((Context, String, Int) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var fortressActivatorOverride: (suspend (Context, String, DevicePolicyBundle) -> FortressActivationResult)? = null

    @VisibleForTesting
    @Volatile
    internal var blackBoxRecorderOverride: ((Context, String, Boolean, String?) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var ioDispatcherOverride: CoroutineDispatcher? = null

    @VisibleForTesting
    @Volatile
    internal var clockMsOverride: (() -> Long)? = null

    /**
     * Executes the reaction specified in [config] for [hostPackage].
     * Returns the launched [Job] for asynchronous escalation/freeze/fortress steps, or `null`
     * if [hostPackage] is immune or invalid.
     */
    fun executeReaction(
        service: AccessibilityService,
        hostPackage: String,
        browserKind: HiddenBrowserKind,
        config: HiddenBrowserShieldConfig,
        policy: DevicePolicyBundle,
        isStillVisibleCheck: () -> Boolean
    ): Job? {
        val appContext = service.applicationContext ?: service
        if (
            hostPackage.isBlank() ||
            hostPackage == appContext.packageName ||
            AppPolicyRegistry.isImmune(hostPackage) ||
            BankingAppRegistry.isAllowed(hostPackage)
        ) {
            return null
        }

        val appName = resolveAppName(appContext, hostPackage)
        val dispatcher = ioDispatcherOverride ?: Dispatchers.IO

        return when (config.reaction) {
            HiddenBrowserReaction.CLOSE_ONLY -> {
                performBack(service)
                showThrottledClosedToast(appContext)
                recordEvent(
                    appContext,
                    "CLOSE_ONLY_BACK",
                    true,
                    "host=$hostPackage, kind=$browserKind"
                )
                executorScope.launch(dispatcher) {
                    try {
                        delay(CLOSE_ONLY_ESCALATE_DELAY_MS)
                        if (ProtectionTransitionGuard.isTeardownInProgress) return@launch
                        if (isStillVisibleCheck()) {
                            performHome(service)
                            recordEvent(
                                appContext,
                                "CLOSE_ONLY_ESCALATED_HOME",
                                true,
                                "host=$hostPackage, kind=$browserKind"
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "CLOSE_ONLY escalation failed for host=%s", hostPackage)
                    }
                }
            }

            HiddenBrowserReaction.EXIT_AND_FREEZE -> {
                val duration = config.freezeDurationMinutes.coerceIn(
                    HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES,
                    HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES
                )
                executorScope.launch(dispatcher) {
                    try {
                        performBack(service)
                        delay(BACK_TO_HOME_DELAY_MS)
                        if (ProtectionTransitionGuard.isTeardownInProgress) return@launch
                        performHome(service)
                        val lease = acquireFreeze(appContext, hostPackage, appName, duration)
                        if (lease != null) {
                            postFreezeNotification(appContext, appName, duration)
                        }
                        recordEvent(
                            appContext,
                            "REACTION_EXIT_AND_FREEZE",
                            true,
                            "host=$hostPackage, kind=$browserKind, mins=$duration, frozen=${lease != null}"
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "EXIT_AND_FREEZE failed for host=%s", hostPackage)
                    }
                }
            }

            HiddenBrowserReaction.APPLY_FORTRESS -> {
                val targetId = config.targetFortressId?.takeIf { it.isNotBlank() }
                    ?: FortressProfile.EMERGENCY_FORTRESS_ID
                executorScope.launch(dispatcher) {
                    try {
                        performBack(service)
                        delay(BACK_TO_HOME_DELAY_MS)
                        if (ProtectionTransitionGuard.isTeardownInProgress) return@launch
                        performHome(service)
                        executeApplyFortress(appContext, hostPackage, appName, browserKind, targetId, policy)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "APPLY_FORTRESS failed for host=%s", hostPackage)
                    }
                }
            }
        }
    }

    private suspend fun executeApplyFortress(
        appContext: Context,
        hostPackage: String,
        appName: String,
        browserKind: HiddenBrowserKind,
        targetId: String,
        policy: DevicePolicyBundle
    ) {
        try {
            if (ProtectionTransitionGuard.isTeardownInProgress) return
            val activator = fortressActivatorOverride
            val result = if (activator != null) {
                activator(appContext, targetId, policy)
            } else {
                FortressActivationCoordinator.activateOrEscalateFortress(appContext, targetId, policy)
            }
            when (result) {
                is FortressActivationResult.Started -> {
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATED",
                        true,
                        "host=$hostPackage, kind=$browserKind, fortress=${result.profile.id}"
                    )
                }

                is FortressActivationResult.Escalated -> {
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATED",
                        true,
                        "host=$hostPackage, kind=$browserKind, escalatedTo=${result.profile.id}"
                    )
                }

                FortressActivationResult.TargetNotFound -> {
                    Timber.tag(TAG).w("Target fortress missing for Hidden Browser Shield; falling back to 5m freeze (host=%s)", hostPackage)
                    val lease = acquireFreeze(appContext, hostPackage, appName, FALLBACK_FREEZE_MINUTES)
                    if (lease != null) {
                        postFreezeNotification(appContext, appName, FALLBACK_FREEZE_MINUTES)
                    }
                    recordEvent(
                        appContext,
                        "FORTRESS_NOT_FOUND_FALLBACK_FREEZE",
                        true,
                        "host=$hostPackage, kind=$browserKind, frozen=${lease != null}"
                    )
                }

                is FortressActivationResult.AlreadyActiveOrStricter -> {
                    val lease = acquireFreeze(appContext, hostPackage, appName, FALLBACK_FREEZE_MINUTES)
                    if (lease != null) {
                        postFreezeNotification(appContext, appName, FALLBACK_FREEZE_MINUTES)
                    }
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVE_FALLBACK_FREEZE",
                        true,
                        "host=$hostPackage, kind=$browserKind, active=${result.activeSession.fortressId}, frozen=${lease != null}"
                    )
                }

                FortressActivationResult.DeviceOwnerRequired,
                FortressActivationResult.Failed -> {
                    Timber.tag(TAG).w("Fortress activation failed (%s) for host=%s", result::class.simpleName, hostPackage)
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATION_FAILED",
                        false,
                        "host=$hostPackage, kind=$browserKind, reason=${result::class.simpleName}"
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Unexpected error in APPLY_FORTRESS reaction for host=%s", hostPackage)
            recordEvent(appContext, "FORTRESS_ACTIVATION_ERROR", false, "host=$hostPackage, kind=$browserKind")
        }
    }

    /**
     * Cancels pending reaction jobs and releases all Hidden Browser Shield freeze leases during Device Owner teardown.
     */
    suspend fun teardown(context: Context) {
        val children = executorScope.coroutineContext[Job]?.children?.toList().orEmpty()
        children.forEach { it.cancelAndJoin() }
        val appContext = context.applicationContext ?: context
        Timber.tag(TAG).i("Executing HiddenBrowserShield teardown: clearing freeze leases...")
        val leases = FreezeLeaseStore.getAllLeases(appContext)
            .filter { it.ownerShieldId == FreezeLeaseStore.SHIELD_HIDDEN_BROWSER }
        for (lease in leases) {
            AppFreezeLeaseManager.releaseFreezeLease(
                context = appContext,
                ownerShieldId = FreezeLeaseStore.SHIELD_HIDDEN_BROWSER,
                packageName = lease.packageName
            )
        }
    }

    private fun performBack(service: AccessibilityService): Boolean {
        globalBackActionOverride?.let { return it(service) }
        return try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "performGlobalAction(BACK) failed")
            false
        }
    }

    private fun performHome(service: AccessibilityService): Boolean {
        globalHomeActionOverride?.let { return it(service) }
        return try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "performGlobalAction(HOME) failed")
            false
        }
    }

    private fun showThrottledClosedToast(appContext: Context) {
        val now = currentClockMs()
        val previous = lastToastElapsedMs.get()
        if (previous > 0L && (now - previous) < TOAST_THROTTLE_MS) return
        if (!lastToastElapsedMs.compareAndSet(previous, now)) return

        toastDisplayOverride?.let {
            it(appContext)
            return
        }
        mainHandler.post {
            try {
                Toast.makeText(
                    appContext,
                    R.string.hidden_browser_closed_toast,
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed showing hidden browser closed toast")
            }
        }
    }

    private fun acquireFreeze(
        appContext: Context,
        hostPackage: String,
        appName: String,
        durationMinutes: Int
    ): FreezeLeaseStore.FreezeLease? {
        freezeLeaseAcquirerOverride?.let { return it(appContext, hostPackage, appName, durationMinutes) }
        return AppFreezeLeaseManager.acquireFreezeLease(
            context = appContext,
            ownerShieldId = FreezeLeaseStore.SHIELD_HIDDEN_BROWSER,
            packageName = hostPackage,
            appName = appName,
            durationMinutes = durationMinutes
        )
    }

    private fun postFreezeNotification(appContext: Context, appName: String, durationMinutes: Int) {
        freezeNotificationOverride?.let {
            it(appContext, appName, durationMinutes)
            return
        }
        HiddenBrowserNotificationHelper.postFreezeStartedNotification(appContext, appName, durationMinutes)
    }

    private fun recordEvent(context: Context, action: String, isSuccess: Boolean, details: String?) {
        blackBoxRecorderOverride?.let {
            it(context, action, isSuccess, details)
            return
        }
        BlackBoxRecorder.recordHiddenBrowser(context, action = action, isSuccess = isSuccess, details = details)
    }

    private fun resolveAppName(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving app name for %s", packageName)
            packageName
        }
    }

    private fun currentClockMs(): Long {
        clockMsOverride?.let { return it() }
        return try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }
    }

    @VisibleForTesting
    internal fun resetOverridesForTesting() {
        globalBackActionOverride = null
        globalHomeActionOverride = null
        toastDisplayOverride = null
        freezeLeaseAcquirerOverride = null
        freezeNotificationOverride = null
        fortressActivatorOverride = null
        blackBoxRecorderOverride = null
        ioDispatcherOverride = null
        clockMsOverride = null
        lastToastElapsedMs.set(0L)
    }
}
