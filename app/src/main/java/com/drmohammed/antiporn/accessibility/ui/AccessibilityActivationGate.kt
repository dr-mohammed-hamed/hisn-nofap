package com.drmohammed.antiporn.accessibility.ui

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber

/**
 * Outcome of attempting silent-first Accessibility activation before showing any manual Settings prompt.
 */
enum class AccessibilityActivationOutcome {
    /** Accessibility is already active, enabled in Settings, or in healthy OnDemand standby. */
    ALREADY_PROTECTED,
    /** Accessibility is not required by the current policy (or policy could not be resolved). */
    NOT_REQUIRED,
    /** Accessibility is intentionally paused for Banking Cloak; never prompt the user. */
    CLOAKED,
    /** Accessibility was silently self-enabled via WRITE_SECURE_SETTINGS without user intervention. */
    ENABLED_SILENTLY,
    /** Silent self-activation is unavailable or failed; manual user activation in Settings is genuinely required. */
    REQUIRES_MANUAL_ACTIVATION
}

@VisibleForTesting
internal data class AccessibilityActivationGateDeps(
    val isCloaked: ((Context) -> Boolean)? = null,
    val isEffectivelyProtected: ((Context) -> Boolean)? = null,
    val resolvePolicy: ((Context) -> DevicePolicyBundle?)? = null,
    val isAccessibilityRequired: ((DevicePolicyBundle) -> Boolean)? = null,
    val reconcile: ((Context, DevicePolicyBundle) -> AccessibilityReconcileResult)? = null,
    val canWriteSecureSettings: ((Context) -> Boolean)? = null,
    val clearStandbyState: ((Context) -> Unit)? = null,
    val enableSilently: ((Context) -> Boolean)? = null,
    val cancelStaleNotifications: ((Context) -> Unit)? = null,
    val recordTelemetry: ((Context, String, Boolean, String?) -> Unit)? = null,
    val elapsedRealtimeMs: (() -> Long)? = null
)

/**
 * Centralized silent-first gate for all UI entry points that need Accessibility enabled.
 * Always called from a background dispatcher (Dispatchers.IO).
 *
 * Guarantees that users on devices with WRITE_SECURE_SETTINGS are never redirected to
 * Android Accessibility Settings unless silent self-activation genuinely fails.
 */
object AccessibilityActivationGate {

    private const val TAG = "AntiPorn_A11yGate"
    private const val DIRECT_ENABLE_GRACE_MS = 60_000L

    @VisibleForTesting
    @Volatile
    internal var deps = AccessibilityActivationGateDeps()

    private val directEnableGraceUntilElapsedMs = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Returns `true` when the user recently triggered a pre-save direct silent enable
     * from a shield settings screen, preventing [com.drmohammed.antiporn.accessibility.HisnAccessibilityService]
     * from immediately calling `disableSelf()` before the user taps Save.
     */
    fun isWithinDirectEnableGraceWindow(): Boolean {
        val until = directEnableGraceUntilElapsedMs.get()
        if (until <= 0L) return false
        return safeElapsedRealtime(deps) < until
    }

    /**
     * Evaluates Accessibility state and attempts silent self-activation when possible.
     *
     * @param context Any Context (normalized to applicationContext).
     * @param policy Optional pre-loaded [DevicePolicyBundle] to avoid redundant policy reads.
     * @param allowDirectEnableWhenPolicyNotRequired Set to `true` when invoked from a shield settings screen
     *   before the user saves the new shield toggle, or from inside [AccessibilityOnboardingBottomSheet].
     * @param source Short identifier for telemetry diagnostics (e.g., "home_banner", "onboarding_sheet").
     */
    fun ensureActivatedOrRequireManual(
        context: Context,
        policy: DevicePolicyBundle? = null,
        allowDirectEnableWhenPolicyNotRequired: Boolean = false,
        source: String = "ui",
        recordFallbackTelemetry: Boolean = true
    ): AccessibilityActivationOutcome {
        val appCtx = context.applicationContext ?: context
        val currentDeps = deps

        return try {
            if (isCloaked(appCtx, currentDeps)) {
                return AccessibilityActivationOutcome.CLOAKED
            }

            if (isEffectivelyProtected(appCtx, currentDeps)) {
                cancelStaleNotifications(appCtx, currentDeps)
                return AccessibilityActivationOutcome.ALREADY_PROTECTED
            }

            if (!allowDirectEnableWhenPolicyNotRequired) {
                val resolvedPolicy = policy ?: resolvePolicySafely(appCtx, currentDeps)
                    ?: return AccessibilityActivationOutcome.NOT_REQUIRED

                if (!isAccessibilityRequired(resolvedPolicy, currentDeps)) {
                    return AccessibilityActivationOutcome.NOT_REQUIRED
                }

                return when (val result = reconcile(appCtx, resolvedPolicy, currentDeps)) {
                    is AccessibilityReconcileResult.AlreadyActive -> {
                        cancelStaleNotifications(appCtx, currentDeps)
                        AccessibilityActivationOutcome.ALREADY_PROTECTED
                    }
                    is AccessibilityReconcileResult.NotRequiredAlreadyOff,
                    is AccessibilityReconcileResult.DisabledCleanly -> {
                        AccessibilityActivationOutcome.NOT_REQUIRED
                    }
                    is AccessibilityReconcileResult.SkippedCloaked -> {
                        AccessibilityActivationOutcome.CLOAKED
                    }
                    is AccessibilityReconcileResult.EnabledSilently -> {
                        cancelStaleNotifications(appCtx, currentDeps)
                        record(appCtx, currentDeps, "UI_SILENT_A11Y_ACTIVATION", true, "source=$source; path=reconcile")
                        Timber.tag(TAG).i("Silently activated Accessibility via reconcile (source=$source)")
                        AccessibilityActivationOutcome.ENABLED_SILENTLY
                    }
                    is AccessibilityReconcileResult.NeedsManualActivation -> {
                        val canWrite = canWriteSecure(appCtx, currentDeps)
                        if (recordFallbackTelemetry) {
                            record(
                                appCtx,
                                currentDeps,
                                "UI_MANUAL_A11Y_FALLBACK",
                                false,
                                "source=$source; canWriteSecure=$canWrite; reasons=${result.reasons.joinToString(",")}"
                            )
                        }
                        Timber.tag(TAG).i("Manual Accessibility activation required (source=$source, canWriteSecure=$canWrite)")
                        AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
                    }
                }
            }

            // Direct-enable path (e.g., user tapped engine card before saving settings, or tapped button in BottomSheet)
            val canWrite = canWriteSecure(appCtx, currentDeps)
            if (canWrite) {
                clearStandby(appCtx, currentDeps)
                val myGraceUntil = safeElapsedRealtime(currentDeps) + DIRECT_ENABLE_GRACE_MS
                directEnableGraceUntilElapsedMs.set(myGraceUntil)
                val enabled = try {
                    enableSilently(appCtx, currentDeps)
                } catch (e: Exception) {
                    directEnableGraceUntilElapsedMs.compareAndSet(myGraceUntil, 0L)
                    throw e
                }
                if (enabled) {
                    cancelStaleNotifications(appCtx, currentDeps)
                    record(appCtx, currentDeps, "UI_SILENT_A11Y_ACTIVATION", true, "source=$source; path=direct")
                    Timber.tag(TAG).i("Silently activated Accessibility directly (source=$source)")
                    return AccessibilityActivationOutcome.ENABLED_SILENTLY
                }
                directEnableGraceUntilElapsedMs.compareAndSet(myGraceUntil, 0L)
                if (recordFallbackTelemetry) {
                    record(appCtx, currentDeps, "UI_MANUAL_A11Y_FALLBACK", false, "source=$source; canWriteSecure=true; directEnableFailed")
                }
                Timber.tag(TAG).w("Direct silent Accessibility activation failed despite WRITE_SECURE_SETTINGS (source=$source)")
            } else if (recordFallbackTelemetry) {
                record(appCtx, currentDeps, "UI_MANUAL_A11Y_FALLBACK", false, "source=$source; canWriteSecure=false")
            }

            AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "AccessibilityActivationGate failed unexpectedly (source=$source)")
            AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
        }
    }

    private fun isCloaked(c: Context, d: AccessibilityActivationGateDeps): Boolean =
        d.isCloaked?.invoke(c) ?: BankingCloakManager.isCloaked(c)

    private fun isEffectivelyProtected(c: Context, d: AccessibilityActivationGateDeps): Boolean =
        d.isEffectivelyProtected?.invoke(c)
            ?: AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(c)

    private fun resolvePolicySafely(c: Context, d: AccessibilityActivationGateDeps): DevicePolicyBundle? {
        d.resolvePolicy?.let { return it(c) }
        return try {
            PolicyRepository.getInstance(c).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to resolve current policy in AccessibilityActivationGate")
            null
        }
    }

    private fun isAccessibilityRequired(policy: DevicePolicyBundle, d: AccessibilityActivationGateDeps): Boolean =
        d.isAccessibilityRequired?.invoke(policy)
            ?: AccessibilityPolicyCoordinator.isAccessibilityRequired(policy)

    private fun reconcile(c: Context, policy: DevicePolicyBundle, d: AccessibilityActivationGateDeps): AccessibilityReconcileResult =
        d.reconcile?.invoke(c, policy)
            ?: AccessibilityPolicyCoordinator.reconcile(c, policy)

    private fun canWriteSecure(c: Context, d: AccessibilityActivationGateDeps): Boolean =
        d.canWriteSecureSettings?.invoke(c)
            ?: AccessibilitySelfActivator.canWriteSecureSettings(c)

    private fun clearStandby(c: Context, d: AccessibilityActivationGateDeps) {
        val override = d.clearStandbyState
        if (override != null) override(c) else OnDemandA11yController.clearStandbyState(c)
    }

    private fun enableSilently(c: Context, d: AccessibilityActivationGateDeps): Boolean =
        d.enableSilently?.invoke(c) ?: AccessibilitySelfActivator.enableSilently(c)

    private fun cancelStaleNotifications(c: Context, d: AccessibilityActivationGateDeps) {
        val override = d.cancelStaleNotifications
        if (override != null) {
            override(c)
        } else {
            AccessibilityPolicyCoordinator.cancelStaleManualActivationNotifications(c)
        }
    }

    private fun safeElapsedRealtime(d: AccessibilityActivationGateDeps): Long {
        d.elapsedRealtimeMs?.let { return it() }
        return try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            0L
        }
    }

    private fun record(c: Context, d: AccessibilityActivationGateDeps, action: String, ok: Boolean, details: String?) {
        val override = d.recordTelemetry
        if (override != null) {
            override(c, action, ok, details)
        } else {
            try {
                BlackBoxRecorder.recordA11y(c, action = action, isSuccess = ok, details = details)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Ignored telemetry recording error for $action")
            }
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        deps = AccessibilityActivationGateDeps()
        directEnableGraceUntilElapsedMs.set(0L)
    }
}
