package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import com.drmohammed.antiporn.accessibility.util.AccessibilityInputHelper
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.freeze.UnsuspendDecision
import com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.FortressActivationCoordinator
import com.drmohammed.antiporn.fortress.engine.FortressActivationResult
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Executes the configured Word Shield reaction when a blocked word is detected.
 *
 * Privacy invariants:
 * - Never receives, stores, logs, or transmits the typed text or matched word.
 * - Never triggers guardian alerts.
 * - Never freezes `com.drmohammed.antiporn` or immune system/launcher/IME packages.
 */
object WordShieldReactionExecutor {

    private const val TAG = "AntiPorn_WordShieldExec"
    internal const val FALLBACK_FREEZE_MINUTES = 5
    private const val PULSE_PREFS_NAME = "hisn_wordshield_pulse_prefs"
    private const val KEY_PENDING_PULSE_PACKAGES = "pending_pulse_packages"
    internal const val PULSE_RETRY_DELAY_MS = 1_000L
    internal const val MAX_PULSE_UNSUSPEND_RETRIES = 2

    private val executorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @VisibleForTesting
    @Volatile
    internal var clearInputOverride: ((AccessibilityService, AccessibilityEvent?) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var globalHomeActionOverride: ((AccessibilityService) -> Boolean)? = null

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
    internal var pulseSuspensionOverride: ((Context, String, DevicePolicyBundle) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var isDeviceOwnerOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var dpmSuspendOverride: ((Context, Array<String>, Boolean) -> DpmExecutionResult<Array<String>>)? = null

    @VisibleForTesting
    @Volatile
    internal var latestPolicyProviderOverride: ((Context) -> DevicePolicyBundle)? = null

    @VisibleForTesting
    @Volatile
    internal var pendingPulseTrackerOverride: ((Context, String, Boolean) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var pulseRetryDelayMsOverride: Long? = null

    /**
     * Executes the reaction specified in [config] for [packageName].
     * Returns the launched async [Job] when [WordShieldReaction.APPLY_FORTRESS],
     * [WordShieldReaction.EXIT_AND_FREEZE], or [WordShieldReaction.EXIT_ONLY] pulse suspension
     * runs asynchronously, or `null` when no background job is launched.
     */
    fun executeReaction(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        packageName: String,
        config: WordShieldConfig,
        policy: DevicePolicyBundle
    ): Job? {
        val appContext = service.applicationContext ?: service
        if (packageName.isBlank() || packageName == appContext.packageName) {
            return null
        }

        val appName = resolveAppName(appContext, packageName)

        return when (config.reaction) {
            WordShieldReaction.ERASE_ONLY -> {
                clearInput(service, event, packageName)
                recordEvent(appContext, "REACTION_ERASE_ONLY", true, "pkg=$packageName")
                null
            }

            WordShieldReaction.EXIT_ONLY -> {
                clearInput(service, event, packageName)
                goHome(service)
                val pulseJob = triggerSafePulseSuspension(appContext, packageName, policy)
                recordEvent(appContext, "REACTION_EXIT_ONLY", true, "pkg=$packageName")
                pulseJob
            }

            WordShieldReaction.EXIT_AND_FREEZE -> {
                clearInput(service, event, packageName)
                goHome(service)
                val duration = config.freezeDurationMinutes.coerceIn(
                    WordShieldConfig.MIN_FREEZE_MINUTES,
                    WordShieldConfig.MAX_FREEZE_MINUTES
                )
                val dispatcher = ioDispatcherOverride ?: Dispatchers.IO
                executorScope.launch(dispatcher) {
                    if (ProtectionTransitionGuard.isTeardownInProgress) return@launch
                    val lease = acquireFreeze(appContext, packageName, appName, duration)
                    if (lease != null) {
                        postFreezeNotification(appContext, appName, duration)
                    }
                    recordEvent(
                        appContext,
                        "REACTION_EXIT_AND_FREEZE",
                        true,
                        "pkg=$packageName, mins=$duration, frozen=${lease != null}"
                    )
                }
            }

            WordShieldReaction.APPLY_FORTRESS -> {
                clearInput(service, event, packageName)
                goHome(service)
                val targetId = config.targetFortressId?.takeIf { it.isNotBlank() }
                    ?: FortressProfile.EMERGENCY_FORTRESS_ID
                val dispatcher = ioDispatcherOverride ?: Dispatchers.IO
                executorScope.launch(dispatcher) {
                    executeApplyFortress(appContext, packageName, appName, targetId, policy)
                }
            }
        }
    }

    private suspend fun executeApplyFortress(
        appContext: Context,
        packageName: String,
        appName: String,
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
                        "pkg=$packageName, fortress=${result.profile.id}"
                    )
                }

                is FortressActivationResult.Escalated -> {
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATED",
                        true,
                        "pkg=$packageName, escalatedTo=${result.profile.id}"
                    )
                }

                FortressActivationResult.TargetNotFound -> {
                    Timber.tag(TAG).w("Target fortress missing for Word Shield; falling back to 5m freeze (pkg=%s)", packageName)
                    val lease = acquireFreeze(appContext, packageName, appName, FALLBACK_FREEZE_MINUTES)
                    if (lease != null) {
                        postFreezeNotification(appContext, appName, FALLBACK_FREEZE_MINUTES)
                    }
                    recordEvent(
                        appContext,
                        "FORTRESS_NOT_FOUND_FALLBACK_FREEZE",
                        true,
                        "pkg=$packageName, frozen=${lease != null}"
                    )
                }

                is FortressActivationResult.AlreadyActiveOrStricter -> {
                    val lease = acquireFreeze(appContext, packageName, appName, FALLBACK_FREEZE_MINUTES)
                    if (lease != null) {
                        postFreezeNotification(appContext, appName, FALLBACK_FREEZE_MINUTES)
                    }
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVE_FALLBACK_FREEZE",
                        true,
                        "pkg=$packageName, active=${result.activeSession.fortressId}, frozen=${lease != null}"
                    )
                }

                FortressActivationResult.DeviceOwnerRequired,
                FortressActivationResult.Failed -> {
                    Timber.tag(TAG).w("Fortress activation failed (%s) for pkg=%s", result::class.simpleName, packageName)
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATION_FAILED",
                        false,
                        "pkg=$packageName, reason=${result::class.simpleName}"
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Unexpected error in APPLY_FORTRESS reaction for pkg=%s", packageName)
            recordEvent(appContext, "FORTRESS_ACTIVATION_ERROR", false, "pkg=$packageName")
        }
    }

    private fun triggerSafePulseSuspension(
        appContext: Context,
        packageName: String,
        policy: DevicePolicyBundle
    ): Job? {
        pulseSuspensionOverride?.let {
            it(appContext, packageName, policy)
            return null
        }
        val dispatcher = ioDispatcherOverride ?: Dispatchers.IO
        return executorScope.launch(dispatcher) {
            executeSafePulseSuspension(appContext, packageName, policy)
        }
    }

    private suspend fun executeSafePulseSuspension(
        appContext: Context,
        packageName: String,
        policy: DevicePolicyBundle
    ) {
        try {
            val isDo = isDeviceOwnerOverride?.invoke(appContext) ?: SafeDpmGateway.isDeviceOwner(appContext)
            if (ProtectionTransitionGuard.isTeardownInProgress ||
                BankingAppRegistry.isAllowed(packageName) ||
                AppFreezeLeaseManager.isImmunePackage(appContext, packageName) ||
                !isDo
            ) {
                return
            }
            val targets = arrayOf(packageName)
            var needsRetry = false
            withContext(NonCancellable) {
                synchronized(CurfewEnforcer) {
                    if (ProtectionTransitionGuard.isTeardownInProgress) {
                        return@synchronized
                    }
                    val currentPolicy = resolveLatestPolicy(appContext, policy)
                    if (UnsuspendSafetyGuard.evaluateUnsuspend(appContext, packageName, currentPolicy) != UnsuspendDecision.Allowed) {
                        return@synchronized
                    }
                    updatePendingPulseMarker(appContext, packageName, pending = true)
                    val suspendRes = setPackagesSuspendedBlocking(appContext, targets, suspended = true)
                    val actuallySuspended = suspendRes is DpmExecutionResult.Success &&
                        suspendRes.data.none { it == packageName }
                    if (!actuallySuspended) {
                        updatePendingPulseMarker(appContext, packageName, pending = false)
                        return@synchronized
                    }
                    val postPolicy = resolveLatestPolicy(appContext, currentPolicy)
                    if (UnsuspendSafetyGuard.evaluateUnsuspend(appContext, packageName, postPolicy) != UnsuspendDecision.Allowed) {
                        updatePendingPulseMarker(appContext, packageName, pending = false)
                        return@synchronized
                    }
                    val unsuspendRes = setPackagesSuspendedBlocking(appContext, targets, suspended = false)
                    val unsuspended = unsuspendRes is DpmExecutionResult.Success &&
                        unsuspendRes.data.none { it == packageName }
                    if (unsuspended) {
                        updatePendingPulseMarker(appContext, packageName, pending = false)
                    } else {
                        needsRetry = true
                    }
                }
                if (needsRetry) {
                    val recovered = retryUnsuspendPulse(appContext, packageName, policy)
                    if (!recovered) {
                        Timber.tag(TAG).e("Failed to unsuspend pkg=%s after pulseSuspension", packageName)
                        recordEvent(appContext, "REACTION_PULSE_UNSUSPEND_FAILED", false, "pkg=$packageName")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed pulseSuspension for pkg=%s", packageName)
        }
    }

    private suspend fun retryUnsuspendPulse(
        appContext: Context,
        packageName: String,
        fallbackPolicy: DevicePolicyBundle
    ): Boolean {
        val delayMs = pulseRetryDelayMsOverride ?: PULSE_RETRY_DELAY_MS
        val targets = arrayOf(packageName)
        repeat(MAX_PULSE_UNSUSPEND_RETRIES) {
            if (delayMs > 0L) delay(delayMs)
            synchronized(CurfewEnforcer) {
                if (ProtectionTransitionGuard.isTeardownInProgress) return true
                val latestPolicy = resolveLatestPolicy(appContext, fallbackPolicy)
                if (UnsuspendSafetyGuard.evaluateUnsuspend(appContext, packageName, latestPolicy) != UnsuspendDecision.Allowed) {
                    updatePendingPulseMarker(appContext, packageName, pending = false)
                    return true
                }
                val res = setPackagesSuspendedBlocking(appContext, targets, suspended = false)
                val unsuspended = res is DpmExecutionResult.Success && res.data.none { it == packageName }
                if (unsuspended) {
                    updatePendingPulseMarker(appContext, packageName, pending = false)
                    return true
                }
            }
        }
        return false
    }

    /**
     * Repairs any package stranded in suspended state by an interrupted `EXIT_ONLY` pulse
     * (e.g. process death or transient DPM failure), while honoring [UnsuspendSafetyGuard].
     */
    fun repairPendingPulseSuspensions(context: Context): Int {
        val appContext = context.applicationContext ?: context
        if (ProtectionTransitionGuard.isTeardownInProgress) return 0
        val isDo = isDeviceOwnerOverride?.invoke(appContext) ?: SafeDpmGateway.isDeviceOwner(appContext)
        if (!isDo) return 0

        val pending = readPendingPulsePackages(appContext)
        if (pending.isEmpty()) return 0

        var repaired = 0
        for (pkg in pending) {
            if (pkg.isBlank() || BankingAppRegistry.isAllowed(pkg) || AppFreezeLeaseManager.isImmunePackage(appContext, pkg)) {
                updatePendingPulseMarker(appContext, pkg, pending = false)
                continue
            }
            synchronized(CurfewEnforcer) {
                if (ProtectionTransitionGuard.isTeardownInProgress) return repaired
                val latestPolicy = resolveLatestPolicy(appContext, DevicePolicyBundle.defaultPolicy())
                if (UnsuspendSafetyGuard.evaluateUnsuspend(appContext, pkg, latestPolicy) != UnsuspendDecision.Allowed) {
                    updatePendingPulseMarker(appContext, pkg, pending = false)
                    return@synchronized
                }
                val res = setPackagesSuspendedBlocking(appContext, arrayOf(pkg), suspended = false)
                if (res is DpmExecutionResult.Success && res.data.none { it == pkg }) {
                    updatePendingPulseMarker(appContext, pkg, pending = false)
                    repaired++
                }
            }
        }
        return repaired
    }

    private fun resolveLatestPolicy(appContext: Context, fallback: DevicePolicyBundle): DevicePolicyBundle {
        latestPolicyProviderOverride?.let { return it(appContext) }
        return try {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading latest policy; falling back to snapshot")
            fallback
        }
    }

    private fun readPendingPulsePackages(appContext: Context): Set<String> {
        return try {
            val prefs = appContext.getSharedPreferences(PULSE_PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getStringSet(KEY_PENDING_PULSE_PACKAGES, emptySet())?.toSet().orEmpty()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading pending pulse packages")
            emptySet()
        }
    }

    private fun updatePendingPulseMarker(appContext: Context, packageName: String, pending: Boolean) {
        pendingPulseTrackerOverride?.let {
            it(appContext, packageName, pending)
            return
        }
        try {
            val prefs = appContext.getSharedPreferences(PULSE_PREFS_NAME, Context.MODE_PRIVATE)
            val updated = HashSet(prefs.getStringSet(KEY_PENDING_PULSE_PACKAGES, emptySet()).orEmpty())
            val changed = if (pending) updated.add(packageName) else updated.remove(packageName)
            if (changed) {
                prefs.edit(commit = true) {
                    putStringSet(KEY_PENDING_PULSE_PACKAGES, updated)
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed updating pending pulse marker for pkg=%s", packageName)
        }
    }

    private fun setPackagesSuspendedBlocking(
        appContext: Context,
        targets: Array<String>,
        suspended: Boolean
    ): DpmExecutionResult<Array<String>> {
        dpmSuspendOverride?.let { return it(appContext, targets, suspended) }
        return SafeDpmGateway.setPackagesSuspendedBlocking(
            context = appContext,
            packages = targets,
            suspended = suspended,
            tag = BlackBoxRecorder.TAG_WORD_SHIELD
        )
    }

    private fun clearInput(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        packageName: String
    ): Boolean {
        clearInputOverride?.let { return it(service, event) }
        return AccessibilityInputHelper.clearFocusedInputOrHideKeyboard(service, event, packageName)
    }

    private fun goHome(service: AccessibilityService): Boolean {
        globalHomeActionOverride?.let { return it(service) }
        return try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "performGlobalAction(GLOBAL_ACTION_HOME) failed")
            false
        }
    }

    private fun acquireFreeze(
        appContext: Context,
        packageName: String,
        appName: String,
        durationMinutes: Int
    ): FreezeLeaseStore.FreezeLease? {
        freezeLeaseAcquirerOverride?.let { return it(appContext, packageName, appName, durationMinutes) }
        return AppFreezeLeaseManager.acquireFreezeLease(
            context = appContext,
            ownerShieldId = FreezeLeaseStore.SHIELD_WORD_SHIELD,
            packageName = packageName,
            appName = appName,
            durationMinutes = durationMinutes
        )
    }

    private fun postFreezeNotification(appContext: Context, appName: String, durationMinutes: Int) {
        freezeNotificationOverride?.let {
            it(appContext, appName, durationMinutes)
            return
        }
        WordShieldNotificationHelper.postFreezeStartedNotification(appContext, appName, durationMinutes)
    }

    private fun recordEvent(context: Context, action: String, isSuccess: Boolean, details: String?) {
        blackBoxRecorderOverride?.let {
            it(context, action, isSuccess, details)
            return
        }
        BlackBoxRecorder.recordWordShield(context, action, isSuccess = isSuccess, details = details)
    }

    private fun resolveAppName(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving app label for pkg=%s", packageName)
            packageName
        }
    }

    @VisibleForTesting
    internal fun resetOverridesForTesting() {
        clearInputOverride = null
        globalHomeActionOverride = null
        freezeLeaseAcquirerOverride = null
        freezeNotificationOverride = null
        fortressActivatorOverride = null
        blackBoxRecorderOverride = null
        ioDispatcherOverride = null
        pulseSuspensionOverride = null
        isDeviceOwnerOverride = null
        dpmSuspendOverride = null
        latestPolicyProviderOverride = null
        pendingPulseTrackerOverride = null
        pulseRetryDelayMsOverride = null
    }
}
