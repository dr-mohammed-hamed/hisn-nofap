package com.drmohammed.antiporn.core.engine

import android.content.Context
import android.os.Build
import android.os.UserManager
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

/**
 * Universal self-healing guard for Hisn's own Device Owner package state.
 *
 * Uses strict Check-Before-Write invariants so healthy devices perform zero DPM writes,
 * coalesces repeated startup sweeps via a short healthy cooldown, and aborts cleanly
 * if teardown or promotion starts mid-sweep.
 *
 * Note on install restrictions: no active Hisn shield sets [UserManager.DISALLOW_INSTALL_APPS],
 * [UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES], or [UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY].
 * Clearing orphaned instances ensures legacy/OEM/ADB sideload locks cannot permanently block
 * Hisn's own APK updates (OTA).
 */
object SelfPackageHealingGuard {

    private const val TAG = "AntiPorn_SelfHeal"
    internal const val HEALTHY_COOLDOWN_MS = SelfPackageHealingSupport.HEALTHY_COOLDOWN_MS
    internal const val FAILURE_DIAGNOSTIC_COOLDOWN_MS = SelfPackageHealingSupport.FAILURE_DIAGNOSTIC_COOLDOWN_MS

    private val healLock = Any()
    private val activeHealCount = AtomicInteger(0)

    data class HealOutcome(
        val isDeviceOwner: Boolean,
        val wasSuspended: Boolean = false,
        val unsuspendedSuccessfully: Boolean = false,
        val wasHidden: Boolean = false,
        val unhiddenSuccessfully: Boolean = false,
        val launcherRestored: Boolean = false,
        val clearedInstallRestrictions: List<String> = emptyList(),
        val brandingRefreshed: Boolean = false,
        val appEnabledRestored: Boolean = false
    ) {
        val hadAnomaly: Boolean
            get() = wasSuspended || wasHidden || launcherRestored || appEnabledRestored || clearedInstallRestrictions.isNotEmpty()
    }

    @VisibleForTesting
    internal data class UnsuspendCallResult(
        val callSucceeded: Boolean,
        val failedPackages: List<String> = emptyList()
    )

    @VisibleForTesting
    internal interface HealingOperations {
        fun isDeviceOwner(): Boolean
        fun isSelfDpmSuspended(): Boolean?
        fun hasSelfSuspendedFlag(): Boolean?
        fun unsuspendSelf(): UnsuspendCallResult
        fun isSelfHidden(): Boolean?
        fun unhideSelf(): Boolean
        fun getMainActivityEnabledState(): Int?
        fun restoreMainActivityEnabled(): Boolean
        fun getSelfApplicationEnabledState(): Int? = null
        fun restoreSelfApplicationEnabled(): Boolean = false
        fun getActiveUserRestrictions(): Set<String>?
        fun clearUserRestriction(restrictionKey: String): Boolean
        fun applyBranding()
        fun recordDiagnostic(action: String, isSuccess: Boolean, details: String, error: String? = null)
    }

    fun healSelfAsync(
        context: Context,
        scope: CoroutineScope,
        trigger: String,
        refreshBranding: Boolean = true,
        force: Boolean = false
    ) {
        val appContext = context.applicationContext ?: context
        scope.launch(Dispatchers.IO) {
            try {
                healSelfBlocking(appContext, trigger = trigger, refreshBranding = refreshBranding, force = force)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Async self-healing failed (trigger=%s)", trigger)
            }
        }
    }

    internal suspend fun awaitIdleForTeardown(timeoutMs: Long = 8_000L) {
        val deadline = SelfPackageHealingSupport.safeElapsedRealtimeMs() + timeoutMs
        while (activeHealCount.get() > 0 && SelfPackageHealingSupport.safeElapsedRealtimeMs() < deadline) {
            delay(25L)
        }
    }

    fun healSelfBlocking(
        context: Context,
        trigger: String,
        refreshBranding: Boolean = true,
        force: Boolean = false
    ): HealOutcome {
        val shouldAbort = {
            ProtectionTransitionGuard.isTeardownInProgress || DeviceOwnerPromoter.isPromotionActive
        }
        if (shouldAbort()) return HealOutcome(isDeviceOwner = false)

        activeHealCount.incrementAndGet()
        try {
            return synchronized(healLock) {
                if (shouldAbort()) return@synchronized HealOutcome(isDeviceOwner = false)
                val appContext = context.applicationContext ?: context
                val pkg = SelfPackageHealingSupport.runSafelyValue { appContext.packageName }
                if (pkg.isNullOrBlank()) return@synchronized HealOutcome(isDeviceOwner = false)

                val ops = SelfPackageHealingSupport.createAndroidOperations(appContext, pkg)
                val nowMs = SelfPackageHealingSupport.safeElapsedRealtimeMs()
                if (!force && SelfPackageHealingSupport.isHealthyCooldownActive(nowMs)) {
                    val brandingNeeded = refreshBranding && !SelfPackageHealingSupport.isBrandingCooldownActive(nowMs)
                    if (!brandingNeeded) return@synchronized HealOutcome(isDeviceOwner = true)
                    var brandingDone = false
                    if (!shouldAbort()) {
                        SelfPackageHealingSupport.runSafely("refreshBranding") {
                            ops.applyBranding()
                            SelfPackageHealingSupport.markBrandingRefreshed(nowMs)
                            brandingDone = true
                        }
                    }
                    return@synchronized HealOutcome(isDeviceOwner = true, brandingRefreshed = brandingDone)
                }

                var hadFailureOrAbort = false
                val outcome = healSelfInternal(
                    ops = ops,
                    apiLevel = Build.VERSION.SDK_INT,
                    trigger = trigger,
                    refreshBranding = refreshBranding,
                    shouldAbort = shouldAbort,
                    nowMs = nowMs,
                    onIncomplete = { hadFailureOrAbort = true }
                )
                if (outcome.isDeviceOwner && !outcome.hadAnomaly && !hadFailureOrAbort && !shouldAbort()) {
                    SelfPackageHealingSupport.markHealthy(nowMs)
                }
                if (outcome.brandingRefreshed) {
                    SelfPackageHealingSupport.markBrandingRefreshed(nowMs)
                }
                outcome
            }
        } finally {
            activeHealCount.decrementAndGet()
        }
    }

    @VisibleForTesting
    internal fun resetThrottleStateForTesting() = SelfPackageHealingSupport.resetForTesting()

    @VisibleForTesting
    internal fun resolveDisallowedInstallRestrictions(apiLevel: Int): List<String> =
        SelfPackageHealingSupport.resolveDisallowedInstallRestrictions(apiLevel)

    @VisibleForTesting
    internal fun healSelfInternal(
        ops: HealingOperations,
        apiLevel: Int,
        trigger: String,
        refreshBranding: Boolean = true,
        shouldAbort: () -> Boolean = { false },
        nowMs: Long = SelfPackageHealingSupport.safeElapsedRealtimeMs(),
        onIncomplete: () -> Unit = {}
    ): HealOutcome {
        if (shouldAbort()) {
            onIncomplete()
            return HealOutcome(isDeviceOwner = false)
        }
        val isDo = SelfPackageHealingSupport.runSafelyValue { ops.isDeviceOwner() } ?: run {
            onIncomplete()
            return HealOutcome(isDeviceOwner = false)
        }
        if (!isDo) return HealOutcome(isDeviceOwner = false)

        val (wasSuspended, unsuspendedOk) = healSuspensionStep(ops, apiLevel, trigger, shouldAbort, nowMs, onIncomplete)
        val (wasHidden, unhiddenOk) = healHiddenStep(ops, trigger, shouldAbort, nowMs, onIncomplete)
        val launcherRestored = healEnabledStateStep(
            ops, "healMainLauncherComponent", "launcher",
            "SELF_LAUNCHER_HEALED", "SELF_LAUNCHER_HEAL_FAILED",
            "MainActivity remained disabled or could not be verified after restore attempt",
            trigger, shouldAbort, nowMs, onIncomplete, { ops.getMainActivityEnabledState() }, { ops.restoreMainActivityEnabled() }
        )
        val appEnabledRestored = healEnabledStateStep(
            ops, "healApplicationEnabledState", "app_enabled",
            "SELF_APP_ENABLED_HEALED", "SELF_APP_ENABLED_HEAL_FAILED",
            "Host application remained disabled or could not be verified after restore attempt",
            trigger, shouldAbort, nowMs, onIncomplete, { ops.getSelfApplicationEnabledState() }, { ops.restoreSelfApplicationEnabled() }
        )
        val clearedRestrictions = clearOrphanedRestrictionsStep(ops, apiLevel, trigger, shouldAbort, nowMs, onIncomplete)

        var brandingRefreshed = false
        if (refreshBranding && !shouldAbort()) {
            SelfPackageHealingSupport.runSafely("refreshBranding") { ops.applyBranding(); brandingRefreshed = true }
        } else if (shouldAbort()) onIncomplete()

        return HealOutcome(
            isDeviceOwner = true, wasSuspended = wasSuspended, unsuspendedSuccessfully = unsuspendedOk,
            wasHidden = wasHidden, unhiddenSuccessfully = unhiddenOk, launcherRestored = launcherRestored,
            clearedInstallRestrictions = clearedRestrictions, brandingRefreshed = brandingRefreshed,
            appEnabledRestored = appEnabledRestored
        )
    }

    private fun healSuspensionStep(
        ops: HealingOperations,
        apiLevel: Int,
        trigger: String,
        shouldAbort: () -> Boolean,
        nowMs: Long,
        onIncomplete: () -> Unit
    ): Pair<Boolean, Boolean> {
        var wasSuspended = false
        var unsuspendedOk = false
        if (apiLevel < Build.VERSION_CODES.N || shouldAbort()) return wasSuspended to unsuspendedOk
        SelfPackageHealingSupport.runSafely("healSelfSuspension") {
            val dpmBefore = SelfPackageHealingSupport.runSafelyValue { ops.isSelfDpmSuspended() }
            val flagBefore = SelfPackageHealingSupport.runSafelyValue { ops.hasSelfSuspendedFlag() }
            if (dpmBefore == null || flagBefore == null) onIncomplete()
            if (dpmBefore == true || flagBefore == true) {
                wasSuspended = true
                if (shouldAbort()) {
                    onIncomplete()
                    return@runSafely
                }
                val unsuspendResult = ops.unsuspendSelf()
                val dpmAfter = SelfPackageHealingSupport.runSafelyValue { ops.isSelfDpmSuspended() }
                val flagAfter = SelfPackageHealingSupport.runSafelyValue { ops.hasSelfSuspendedFlag() }
                unsuspendedOk = unsuspendResult.callSucceeded &&
                    unsuspendResult.failedPackages.isEmpty() &&
                    dpmAfter == false &&
                    flagAfter == false
                val failedText = unsuspendResult.failedPackages.joinToString(",").ifBlank { "none" }
                val details = "trigger=$trigger, callOk=${unsuspendResult.callSucceeded}, " +
                    "dpmBefore=${dpmBefore ?: "unknown"}, flagBefore=${flagBefore ?: "unknown"}, " +
                    "dpmAfter=${dpmAfter ?: "unknown"}, flagAfter=${flagAfter ?: "unknown"}, failed=$failedText"
                if (unsuspendedOk) {
                    SelfPackageHealingSupport.clearFailure("suspension")
                    ops.recordDiagnostic("SELF_SUSPENSION_HEALED", true, details, null)
                } else {
                    onIncomplete()
                    SelfPackageHealingSupport.recordFailureDeduped(
                        ops, "suspension", "${unsuspendResult.callSucceeded}|$dpmAfter|$flagAfter|$failedText", nowMs,
                        "SELF_SUSPENSION_HEAL_FAILED", details,
                        "Host package remained suspended or could not be verified after DPM unsuspend attempt"
                    )
                }
            }
        }
        return wasSuspended to unsuspendedOk
    }

    private fun healHiddenStep(
        ops: HealingOperations,
        trigger: String,
        shouldAbort: () -> Boolean,
        nowMs: Long,
        onIncomplete: () -> Unit
    ): Pair<Boolean, Boolean> {
        var wasHidden = false
        var unhiddenOk = false
        if (shouldAbort()) return wasHidden to unhiddenOk
        SelfPackageHealingSupport.runSafely("healSelfHidden") {
            val hiddenBefore = SelfPackageHealingSupport.runSafelyValue { ops.isSelfHidden() }
            if (hiddenBefore == null) {
                onIncomplete()
            } else if (hiddenBefore) {
                wasHidden = true
                if (shouldAbort()) {
                    onIncomplete()
                    return@runSafely
                }
                val unhideCallOk = ops.unhideSelf()
                val stillHidden = SelfPackageHealingSupport.runSafelyValue { ops.isSelfHidden() }
                unhiddenOk = unhideCallOk && stillHidden == false
                val details = "trigger=$trigger, callOk=$unhideCallOk, stillHidden=${stillHidden ?: "unknown"}"
                if (unhiddenOk) {
                    SelfPackageHealingSupport.clearFailure("hidden")
                    ops.recordDiagnostic("SELF_HIDDEN_HEALED", true, details, null)
                } else {
                    onIncomplete()
                    SelfPackageHealingSupport.recordFailureDeduped(
                        ops, "hidden", "$unhideCallOk|$stillHidden", nowMs,
                        "SELF_HIDDEN_HEAL_FAILED", details,
                        "Host package remained hidden or could not be verified after DPM unhide attempt"
                    )
                }
            }
        }
        return wasHidden to unhiddenOk
    }

    private fun healEnabledStateStep(
        ops: HealingOperations, stepName: String, failureKey: String, healedAction: String, failedAction: String,
        failedMessage: String, trigger: String, shouldAbort: () -> Boolean, nowMs: Long, onIncomplete: () -> Unit,
        readState: () -> Int?, restoreState: () -> Boolean
    ): Boolean {
        if (shouldAbort()) return false
        var restored = false
        SelfPackageHealingSupport.runSafely(stepName) {
            val state = SelfPackageHealingSupport.runSafelyValue { readState() }
            if (state == null) {
                if (failureKey == "launcher") onIncomplete()
            } else if (SelfPackageStateInspector.isDisabledState(state)) {
                if (shouldAbort()) {
                    onIncomplete()
                    return@runSafely
                }
                val writeOk = restoreState()
                val stateAfter = SelfPackageHealingSupport.runSafelyValue { readState() }
                val verified = writeOk && stateAfter != null && !SelfPackageStateInspector.isDisabledState(stateAfter)
                val details = "trigger=$trigger, previousState=$state, writeOk=$writeOk, stateAfter=${stateAfter ?: "unknown"}"
                if (verified) {
                    restored = true
                    SelfPackageHealingSupport.clearFailure(failureKey)
                    ops.recordDiagnostic(healedAction, true, details, null)
                } else {
                    onIncomplete()
                    SelfPackageHealingSupport.recordFailureDeduped(
                        ops, failureKey, "$writeOk|$stateAfter", nowMs, failedAction, details, failedMessage
                    )
                }
            }
        }
        return restored
    }

    private fun clearOrphanedRestrictionsStep(
        ops: HealingOperations,
        apiLevel: Int,
        trigger: String,
        shouldAbort: () -> Boolean,
        nowMs: Long,
        onIncomplete: () -> Unit
    ): List<String> {
        val clearedRestrictions = mutableListOf<String>()
        if (shouldAbort()) return clearedRestrictions
        SelfPackageHealingSupport.runSafely("clearOrphanedInstallRestrictions") {
            val activeRestrictions = SelfPackageHealingSupport.runSafelyValue { ops.getActiveUserRestrictions() }
            if (activeRestrictions == null) {
                onIncomplete()
                SelfPackageHealingSupport.recordFailureDeduped(
                    ops, "restrictions_read", "read_null", nowMs,
                    "SELF_RESTRICTIONS_READ_FAILED", "trigger=$trigger",
                    "Unable to read active DPM user restrictions"
                )
                return@runSafely
            }
            SelfPackageHealingSupport.clearFailure("restrictions_read")
            for (key in resolveDisallowedInstallRestrictions(apiLevel)) {
                if (shouldAbort()) {
                    onIncomplete()
                    break
                }
                if (key in activeRestrictions) {
                    val cleared = SelfPackageHealingSupport.runSafelyValue { ops.clearUserRestriction(key) } ?: false
                    val details = "trigger=$trigger, restriction=$key"
                    if (cleared) {
                        clearedRestrictions.add(key)
                        SelfPackageHealingSupport.clearFailure("restriction:$key")
                        ops.recordDiagnostic("ORPHAN_INSTALL_RESTRICTION_CLEARED", true, details, null)
                    } else {
                        onIncomplete()
                        SelfPackageHealingSupport.recordFailureDeduped(
                            ops, "restriction:$key", "clear_failed", nowMs,
                            "ORPHAN_INSTALL_RESTRICTION_CLEAR_FAILED", details,
                            "Failed clearing restriction $key"
                        )
                    }
                }
            }
        }
        return clearedRestrictions
    }
}
