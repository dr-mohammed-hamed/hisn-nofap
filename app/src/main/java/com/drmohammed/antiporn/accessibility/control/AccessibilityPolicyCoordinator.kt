package com.drmohammed.antiporn.accessibility.control

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import timber.log.Timber

/**
 * الأسباب السياساتية التي تستوجب تشغيل خدمة الوصول [HisnAccessibilityService].
 */
enum class AccessibilityRequirementReason {
    PAGE_SHIELD,
    WAQFA_INSTANT,
    APP_TIMER,
    VISION_AI,
    WORD_SHIELD,
    HIDDEN_BROWSER_SHIELD,
    UNMANAGED_BROWSER_GUARD,
    CUSTOM_SHIELD,
    RECENTS_LOCK_GUARD
}

/**
 * نتيجة مطابقة حالة خدمة الوصول مع السياسة النشطة الحالية.
 */
sealed class AccessibilityReconcileResult(val logTag: String) {
    override fun toString(): String = logTag

    object NotRequiredAlreadyOff : AccessibilityReconcileResult("NOT_REQUIRED_ALREADY_OFF")
    object DisabledCleanly : AccessibilityReconcileResult("DISABLED_CLEANLY")
    object AlreadyActive : AccessibilityReconcileResult("ALREADY_ACTIVE")
    object EnabledSilently : AccessibilityReconcileResult("ENABLED_SILENTLY")
    object SkippedCloaked : AccessibilityReconcileResult("SKIPPED_CLOAKED")
    data class NeedsManualActivation(
        val reasons: Set<AccessibilityRequirementReason>
    ) : AccessibilityReconcileResult("NEEDS_MANUAL_ACTIVATION") {
        override fun toString(): String =
            "$logTag(reasons=${reasons.joinToString(",") { it.name }})"
    }
}

/**
 * المنسق المركزي لسياسة خدمة الوصول (Accessibility Policy Coordinator).
 * يضمن مبدأ "صفر خدمة وصول عند عدم الحاجة" (Zero-Accessibility-When-Unused)،
 * ويطابق تشغيل وإيقاف الخدمة ومحرّك الذكاء الاصطناعي المستقل بدقة تامة وفقاً للسياسة النشطة.
 */
object AccessibilityPolicyCoordinator {

    private const val TAG = "AntiPorn_A11yCoord"

    /**
     * خطاف اختياري لمزامنة قدرات الجهاز وحالة التلاعب مع السحابة دون اعتماد دائري.
     * المعامل الثاني (recordTamper: Boolean) يكون true عند رصد تعطيل غير متوقع للخدمة تحت الإشراف.
     */
    @Volatile
    var onCapabilitiesChangedCallback: ((Context, Boolean) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var policyResolverOverride: ((Context) -> DevicePolicyBundle?)? = null

    @VisibleForTesting
    @Volatile
    internal var reconcileOverride: ((Context, DevicePolicyBundle) -> AccessibilityReconcileResult)? = null

    /**
     * يحسب مجموعة الأسباب التي تتطلب تفعيل خدمة الوصول بناءً على [policy] وإصدار أندرويد.
     */
    fun getRequiredReasons(
        policy: DevicePolicyBundle,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Set<AccessibilityRequirementReason> {
        val reasons = mutableSetOf<AccessibilityRequirementReason>()
        if (policy.pageShieldConfig.isEnabled && policy.pageShieldConfig.getTargetPackages().isNotEmpty()) {
            reasons.add(AccessibilityRequirementReason.PAGE_SHIELD)
        }
        if (policy.wordShieldConfig.isEffectivelyActive()) {
            reasons.add(AccessibilityRequirementReason.WORD_SHIELD)
        }
        if (policy.hiddenBrowserShieldConfig.isEffectivelyActive()) {
            reasons.add(AccessibilityRequirementReason.HIDDEN_BROWSER_SHIELD)
        }
        if (policy.waqfaConfig.isEnabled &&
            policy.waqfaConfig.targetPackages.isNotEmpty() &&
            policy.waqfaConfig.useInstantAccessibilityMode
        ) {
            reasons.add(AccessibilityRequirementReason.WAQFA_INSTANT)
        }
        if (policy.appTimerConfig.isEffectivelyActive()) {
            reasons.add(AccessibilityRequirementReason.APP_TIMER)
        }
        if (policy.isScreenAiEnabledGlobally && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            reasons.add(AccessibilityRequirementReason.VISION_AI)
        }
        if (policy.isRecentsLockGuardEnabled) {
            reasons.add(AccessibilityRequirementReason.RECENTS_LOCK_GUARD)
        }
        reasons.addAll(AccessibilityModuleRegistry.collectRequiredReasons(policy, sdkInt))
        return reasons
    }

    /**
     * هل تتطلب السياسة الممررة تشغيل خدمة الوصول؟
     */
    fun isAccessibilityRequired(
        policy: DevicePolicyBundle,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean = getRequiredReasons(policy, sdkInt).isNotEmpty()

    /**
     * هل تتطلب السياسة الحالية المخزنة في [PolicyRepository] تشغيل خدمة الوصول؟
     */
    fun isAccessibilityRequired(context: Context): Boolean {
        val policy = resolvePolicySafely(context) ?: return false
        return isAccessibilityRequired(policy)
    }

    /**
     * ترجع true إذا كانت الحماية عبر خدمة الوصول فعالة (سواء كانت الخدمة متصلة الآن،
     * أو مفعلة في إعدادات النظام، أو في وضع السبات الذكي السليم OnDemand Standby).
     */
    fun isEffectivelyProtectedByAccessibility(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return HisnAccessibilityService.instance != null ||
            AccessibilitySelfActivator.isServiceEnabledInSettings(appContext) ||
            OnDemandA11yController.isStandbyHealthy(appContext)
    }

    /**
     * هل تتطلب السياسة الحالية صلاحية الوصول لاستخدام التطبيقات (PACKAGE_USAGE_STATS)؟
     */
    fun isUsageAccessRequired(
        policy: DevicePolicyBundle,
        isA11yActive: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        val waqfaStandardNeedsUsage = policy.waqfaConfig.isEnabled &&
            policy.waqfaConfig.targetPackages.isNotEmpty() &&
            !policy.waqfaConfig.useInstantAccessibilityMode &&
            !isA11yActive &&
            !isAccessibilityRequired(policy, sdkInt)

        val visionAiLegacyNeedsUsage = policy.isScreenAiEnabledGlobally &&
            sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            !isA11yActive

        return waqfaStandardNeedsUsage || visionAiLegacyNeedsUsage
    }

    /**
     * يطابق حالة خدمة الوصول الفعلية مع متطلبات السياسة النشطة.
     */
    @Synchronized
    internal fun awaitIdleForTeardown() {
        // Acquiring and releasing the intrinsic monitor guarantees any in-flight @Synchronized reconcile() has finished
    }

    @Synchronized
    fun reconcile(
        context: Context,
        policy: DevicePolicyBundle? = null,
        forceUncloak: Boolean = false
    ): AccessibilityReconcileResult {
        if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).d("reconcile skipped: Device Owner teardown in progress")
            return AccessibilityReconcileResult.NotRequiredAlreadyOff
        }
        val appContext = context.applicationContext ?: context

        // 1. التأكد من أن مكون الخدمة غير معطل في PackageManager
        AccessibilitySelfActivator.ensureComponentVisibleInPackageManager(appContext)

        // 2. معالجة وضع التخفي البنكي المؤقت
        if (forceUncloak) {
            // A forced re-enable must not leave a stale "dormant but enabled" latch.
            OnDemandA11yController.clearStandbyState(appContext)
            AccessibilitySelfActivator.clearCloakState(appContext)
        } else if (AccessibilitySelfActivator.isCloaked(appContext)) {
            Timber.tag(TAG).d("reconcile skipped: Banking cloak is currently active")
            return AccessibilityReconcileResult.SkippedCloaked
        }

        // 3. استخلاص السياسة وحساب الأسباب المطلوبة
        val resolvedPolicy = policy ?: resolvePolicySafely(appContext) ?: DevicePolicyBundle.defaultPolicy()
        val reasons = getRequiredReasons(resolvedPolicy)

        if (!forceUncloak && reasons.isNotEmpty() && OnDemandA11yController.isStandbyHealthy(appContext)) {
            val currentFg = ForegroundAppEventBus.getInstance(appContext).activePackage.value
                ?.takeIf { it.isNotBlank() }
                ?: try {
                    WaqfaForegroundWatcher.getInstance(appContext).lastForegroundPackage.takeIf { it.isNotBlank() }
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading lastForegroundPackage from WaqfaForegroundWatcher")
                    null
                }
                ?: OnDemandA11yController.lastObservedForegroundOrNull()
            val recentsNeedsWake = resolvedPolicy.isRecentsLockGuardEnabled &&
                (currentFg.isNullOrBlank() || !BankingAppRegistry.isAllowed(currentFg))
            val fgRequiresNow = !currentFg.isNullOrBlank() &&
                OnDemandA11yController.requiresAccessibilityForPackage(appContext, resolvedPolicy, currentFg)
            if (!recentsNeedsWake && !fgRequiresNow) {
                Timber.tag(TAG).d("reconcile skipped: OnDemand standby is active for fg=%s", currentFg)
                return AccessibilityReconcileResult.SkippedCloaked
            }
            Timber.tag(TAG).i(
                "reconcile waking OnDemand standby: policy now requires A11y for fg=%s (recents=%b)",
                currentFg,
                recentsNeedsWake
            )
            if (!currentFg.isNullOrBlank()) {
                OnDemandA11yController.recordWakeTriggerForReconcile(currentFg)
            }
            OnDemandA11yController.clearStandbyState(appContext)
        }

        // 4. مزامنة حالة محرك الذكاء الاصطناعي المستقل داخل الخدمة إن كانت متصلة
        HisnAccessibilityService.instance?.syncStandaloneAiState(
            enabled = resolvedPolicy.isScreenAiEnabledGlobally,
            policy = resolvedPolicy
        )

        val isActiveOrEnabled = HisnAccessibilityService.instance != null ||
            AccessibilitySelfActivator.isServiceEnabledInSettings(appContext)

        // 5. إذا لم تعد الخدمة مطلوبة -> أطفئها بنظافة
        if (reasons.isEmpty()) {
            OnDemandA11yController.clearStandbyState(appContext)
            return if (isActiveOrEnabled) {
                val disabled = AccessibilitySelfActivator.disableCleanly(appContext, isTemporaryCloak = false)
                if (disabled) {
                    Timber.tag(TAG).i("reconcile: Accessibility not required by policy; disabled cleanly")
                    AccessibilityReconcileResult.DisabledCleanly
                } else {
                    Timber.tag(TAG).w("reconcile: Accessibility not required by policy, but disableCleanly failed")
                    AccessibilityReconcileResult.AlreadyActive
                }
            } else {
                AccessibilityReconcileResult.NotRequiredAlreadyOff
            }
        }

        // 6. الخدمة مطلوبة -> تحقق هل هي نشطة بالفعل أم تحتاج تفعيلاً صامتاً أو يدوياً
        if (isActiveOrEnabled) {
            return AccessibilityReconcileResult.AlreadyActive
        }

        if (!forceUncloak && policy == null && AccessibilitySelfActivator.isIntentionalDisableActive()) {
            Timber.tag(TAG).d("reconcile skipped enableSilently: intentional disable grace window is active")
            return AccessibilityReconcileResult.NotRequiredAlreadyOff
        }

        return if (AccessibilitySelfActivator.enableSilently(appContext, forceUncloak)) {
            Timber.tag(TAG).i("reconcile: Accessibility enabled silently for reasons=$reasons")
            AccessibilityReconcileResult.EnabledSilently
        } else {
            Timber.tag(TAG).i("reconcile: Accessibility requires manual activation for reasons=$reasons")
            AccessibilityReconcileResult.NeedsManualActivation(reasons)
        }
    }

    /**
     * Centralized post-policy-change reconciliation: clears any active OnDemand standby latch
     * when the updated policy requires Accessibility, runs [reconcile], and normalizes
     * [AccessibilityReconcileResult.AlreadyActive] to [AccessibilityReconcileResult.EnabledSilently]
     * when the device was not effectively protected prior to the policy change.
     */
    @Synchronized
    fun reconcileAfterPolicyChange(
        context: Context,
        policy: DevicePolicyBundle,
        wasProtectedBeforeChange: Boolean = true
    ): AccessibilityReconcileResult {
        val appContext = context.applicationContext ?: context
        if (isAccessibilityRequired(policy) &&
            !com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress &&
            !AccessibilitySelfActivator.isCloaked(appContext)
        ) {
            OnDemandA11yController.clearStandbyState(appContext)
        }
        val rawReconcile = reconcileOverride?.invoke(appContext, policy) ?: reconcile(appContext, policy)
        return if (!wasProtectedBeforeChange && rawReconcile is AccessibilityReconcileResult.AlreadyActive) {
            AccessibilityReconcileResult.EnabledSilently
        } else {
            rawReconcile
        }
    }

    /**
     * يُستدعى عند تغير قدرات الجهاز أو اتصال الخدمة لإبلاغ مستمع المزامنة المسجل.
     */
    fun notifyCapabilitiesChanged(context: Context, recordTamper: Boolean = false) {
        val appContext = context.applicationContext ?: context
        try {
            onCapabilitiesChangedCallback?.invoke(appContext, recordTamper)
        } catch (e: Throwable) {
            Timber.tag(TAG).w(e, "Error invoking onCapabilitiesChangedCallback")
        }
    }

    /**
     * يُستدعى عند انفصال [HisnAccessibilityService] من النظام (onUnbind / onDestroy)
     * للتمييز الدقيق بين الإيقاف المقصود/البنكي وبين تلاعب المستخدم تحت الإشراف.
     */
    fun onServiceDisconnected(context: Context) {
        val appContext = context.applicationContext ?: context
        if (AccessibilitySelfActivator.isIntentionalDisableActive() ||
            AccessibilitySelfActivator.isRebindToggleActive() ||
            AccessibilitySelfActivator.isCloaked(appContext) ||
            OnDemandA11yController.isStandbyHealthy(appContext)
        ) {
            Timber.tag(TAG).d("onServiceDisconnected: intentional disable, banking cloak or healthy OnDemand standby active; no tamper recorded")
            notifyCapabilitiesChanged(appContext, recordTamper = false)
            return
        }

        val policy = resolvePolicySafely(appContext)
        if (policy != null && isAccessibilityRequired(policy) && policy.isSupervised) {
            Timber.tag(TAG).w("onServiceDisconnected: Unexpected disconnect while required under guardian supervision!")
            try {
                BlackBoxRecorder.recordA11y(
                    context = appContext,
                    action = "UNEXPECTED_DISCONNECT_SUPERVISED",
                    isSuccess = false,
                    details = "Ward disabled required accessibility service"
                )
            } catch (e: Throwable) {
                Timber.tag(TAG).w(e, "Failed recording tamper event to BlackBoxRecorder")
            }
            notifyCapabilitiesChanged(appContext, recordTamper = true)
        } else {
            notifyCapabilitiesChanged(appContext, recordTamper = false)
        }
    }

    /**
     * يلغي إشعارات التفعيل اليدوي القديمة لخدمة الوصول فور عودة الخدمة أو تفعيلها بصمت.
     */
    fun cancelStaleManualActivationNotifications(context: Context) {
        val appContext = context.applicationContext ?: context
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            manager.cancel(NotificationRegistry.EVENT_REMOTE_A11Y_REQUIRED_ID)
            manager.cancel(NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID)
            manager.cancel(NotificationRegistry.EVENT_APP_TIMER_PAUSED_ID)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Could not cancel stale accessibility notifications")
        }
    }

    private fun resolvePolicySafely(context: Context): DevicePolicyBundle? {
        policyResolverOverride?.let { override ->
            return override(context)
        }
        return try {
            val appContext = context.applicationContext ?: context
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).d("Could not resolve policy from PolicyRepository (headless/init): ${e.message}")
            null
        }
    }
}
