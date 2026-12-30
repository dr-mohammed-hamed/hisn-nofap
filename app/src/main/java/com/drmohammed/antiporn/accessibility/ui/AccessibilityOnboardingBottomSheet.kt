package com.drmohammed.antiporn.accessibility.ui

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.databinding.BottomSheetAccessibilityOnboardingBinding
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * نافذة سفلية إرشادية (Material 3) لمساعدة المستخدمين غير التقنيين (خصوصاً في أجهزة QR OOBE)
 * على تفعيل خدمة إمكانية الوصول في 3 خطوات واضحة، مع إرشاد شرطي لإعدادات أندرويد 13+ المقيدة.
 */
class AccessibilityOnboardingBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetAccessibilityOnboardingBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")
    private var resumeCheckJob: Job? = null
    private var activationJob: Job? = null
    private var isActivationBusy: Boolean = false
    private var eligibilityCheckJob: Job? = null
    private var lastGuideClickTime: Long = 0L
    private var allowDirectEnable: Boolean = false
    private var requestKey: String? = null
    private var hasDeliveredActionResult: Boolean = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val silentUpgradeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            if (requestKey == null) {
                requestKey = arguments?.getString(ARG_REQUEST_KEY)
            }
            val ctx = context ?: return@registerForActivityResult
            val appCtx = ctx.applicationContext ?: ctx
            val postOutcome = result.data?.getStringExtra(SilentActivationUpgradeActivity.EXTRA_POST_UPGRADE_OUTCOME)
            lifecycleScope.launch {
                // W06: Account for Android's async Accessibility binding (100-800ms); treat enabled-in-settings
                // as enabled-and-binding rather than falsely failing while instance is still null.
                val isProtectedOrBinding = try {
                    withContext(Dispatchers.IO) {
                        AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(appCtx) ||
                            AccessibilitySelfActivator.isServiceEnabledInSettings(appCtx)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed checking protection status after silent upgrade")
                    false
                }
                if (!isAdded) return@launch
                if (isProtectedOrBinding) {
                    deliverResult(RESULT_UPGRADED)
                    Toast.makeText(
                        appCtx,
                        R.string.a11y_onboarding_enabled_success_toast,
                        Toast.LENGTH_SHORT
                    ).show()
                    dismissGuard?.markCompletedAndDismiss() ?: dismissAllowingStateLoss()
                } else {
                    // W06: Do NOT deliver RESULT_UPGRADED or dismiss blindly when manual activation is still required.
                    Timber.tag(TAG).i("Silent upgrade returned OK but manual A11y activation still required (outcome=%s)", postOutcome)
                    val hasWssNow = withContext(Dispatchers.IO) {
                        AccessibilitySelfActivator.canWriteSecureSettings(appCtx)
                    }
                    if (!isAdded) return@launch
                    _binding?.let { b ->
                        if (hasWssNow) {
                            b.cardSilentUpgradePrimary.visibility = View.GONE
                            b.layoutLegacyHeader.visibility = View.GONE
                        }
                        b.layoutLegacyManualContent.visibility = View.VISIBLE
                        b.ivLegacyChevron.rotation = chevronRotation(expanded = true)
                    }
                    if (postOutcome != AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION.name) {
                        Toast.makeText(
                            appCtx,
                            R.string.silent_upgrade_partial_success_manual_a11y,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        allowDirectEnable = arguments?.getBoolean(ARG_ALLOW_DIRECT_ENABLE, false) ?: false
        requestKey = arguments?.getString(ARG_REQUEST_KEY)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAccessibilityOnboardingBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
            isBusy = { isActivationBusy || activationJob?.isActive == true }
        ).also { it.attach() }

        val reason = arguments?.getString(ARG_REASON).orEmpty()
        val isFromGuardian = arguments?.getBoolean(ARG_IS_FROM_GUARDIAN, false) ?: false
        allowDirectEnable = arguments?.getBoolean(ARG_ALLOW_DIRECT_ENABLE, false) ?: false
        val offerMediaProjectionFallback = arguments?.getBoolean(ARG_OFFER_MP_FALLBACK, false) ?: false
        requestKey = arguments?.getString(ARG_REQUEST_KEY)

        if (!isFromGuardian && reason == REASON_RECENTS_LOCK_GUARD) {
            binding.tvOnboardingTitle.text = getString(R.string.a11y_onboarding_recents_lock_guard_title)
        }
        binding.tvOnboardingReason.text = resolveReasonText(reason, isFromGuardian)

        binding.btnStartSilentUpgrade.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            silentUpgradeLauncher.launch(
                SilentActivationUpgradeActivity.createIntent(
                    context = ctx,
                    allowDirectEnable = allowDirectEnable
                )
            )
        }

        binding.layoutLegacyHeader.setOnClickListener {
            val shouldExpand = !binding.layoutLegacyManualContent.isVisible
            binding.layoutLegacyManualContent.visibility = if (shouldExpand) View.VISIBLE else View.GONE
            binding.ivLegacyChevron.rotation = chevronRotation(shouldExpand)
        }

        binding.btnUseScreenCaptureFallback.visibility =
            if (offerMediaProjectionFallback) View.VISIBLE else View.GONE
        binding.btnUseScreenCaptureFallback.setOnClickListener {
            deliverResult(RESULT_MEDIA_PROJECTION_FALLBACK)
            dismissGuard?.markCompletedAndDismiss()
        }

        val ctx = context
        val appCtx = ctx?.applicationContext ?: ctx
        if (appCtx != null) {
            eligibilityCheckJob?.cancel()
            eligibilityCheckJob = viewLifecycleOwner.lifecycleScope.launch {
                val isEligible = try {
                    withContext(Dispatchers.IO) {
                        SilentActivationEligibility.isEligible(appCtx)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed checking silent activation eligibility")
                    false
                }
                if (!isAdded || _binding == null) return@launch
                if (isEligible) {
                    binding.cardSilentUpgradePrimary.visibility = View.VISIBLE
                    binding.layoutLegacyHeader.visibility = View.VISIBLE
                    binding.layoutLegacyManualContent.visibility = View.GONE
                    binding.ivLegacyChevron.rotation = chevronRotation(expanded = false)
                } else {
                    binding.cardSilentUpgradePrimary.visibility = View.GONE
                    binding.layoutLegacyHeader.visibility = View.GONE
                    binding.layoutLegacyManualContent.visibility = View.VISIBLE
                }
            }
        }

        binding.btnOpenAccessibilitySettings.setOnClickListener {
            handleOpenAccessibilitySettingsClick()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.cardRestrictedSettingsHelper.visibility = View.VISIBLE
            binding.btnOpenAppInfo.setOnClickListener {
                openAppInfoSettings()
            }
            binding.btnRestrictedSettingsGuide.setOnClickListener {
                if (!isAdded || _binding == null) return@setOnClickListener
                val now = SystemClock.elapsedRealtime()
                if (now - lastGuideClickTime < 500L) return@setOnClickListener
                lastGuideClickTime = now
                childFragmentManager.showSafely("tag_guide_restricted_settings") {
                    FeatureGuideBottomSheet.newInstance(
                        guideId = FeatureGuideId.ANDROID13_RESTRICTED_SETTINGS,
                        mode = FeatureGuideMode.PREVIEW
                    )
                }
            }
        } else {
            binding.cardRestrictedSettingsHelper.visibility = View.GONE
        }

        binding.btnOnboardingLater.setOnClickListener {
            dismissGuard?.markCompletedAndDismiss()
        }
    }

    override fun onResume() {
        super.onResume()
        if (activationJob?.isActive == true) return
        val ctx = context ?: return
        val appCtx = ctx.applicationContext ?: ctx
        resumeCheckJob?.cancel()
        resumeCheckJob = viewLifecycleOwner.lifecycleScope.launch {
            val isNowProtected = try {
                withContext(Dispatchers.IO) {
                    AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(appCtx)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed checking accessibility protection status on resume")
                false
            }
            if (isNowProtected &&
                isAdded &&
                _binding != null &&
                viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                deliverResult(RESULT_UPGRADED)
                dismissGuard?.markCompletedAndDismiss()
            }
        }
    }

    private fun resolveReasonText(reason: String, isFromGuardian: Boolean): String {
        if (isFromGuardian || reason == REASON_GUARDIAN) {
            return getString(R.string.a11y_onboarding_reason_guardian)
        }
        return when (reason) {
            REASON_PAGE_SHIELD -> getString(R.string.a11y_onboarding_reason_page_shield)
            REASON_WAQFA_INSTANT -> getString(R.string.a11y_onboarding_reason_waqfa)
            REASON_APP_TIMER -> getString(R.string.a11y_onboarding_reason_app_timer)
            REASON_VISION_AI -> getString(R.string.a11y_onboarding_reason_vision_ai)
            REASON_WORD_SHIELD -> getString(R.string.a11y_onboarding_reason_word_shield)
            REASON_HIDDEN_BROWSER_SHIELD -> getString(R.string.a11y_onboarding_reason_hidden_browser_shield)
            REASON_UNMANAGED_BROWSER_GUARD -> getString(R.string.a11y_onboarding_reason_unmanaged_browser_guard)
            REASON_CUSTOM_SHIELD -> getString(R.string.a11y_onboarding_reason_custom_shield)
            REASON_RECENTS_LOCK_GUARD -> getString(R.string.a11y_onboarding_recents_lock_guard_desc)
            else -> getString(R.string.a11y_onboarding_reason_general)
        }
    }

    private fun handleOpenAccessibilitySettingsClick() {
        if (isActivationBusy || activationJob?.isActive == true) return
        val ctx = context ?: return
        val appCtx = ctx.applicationContext ?: ctx
        resumeCheckJob?.cancel()
        binding.btnOpenAccessibilitySettings.isEnabled = false
        isActivationBusy = true
        dismissGuard?.syncState()
        activationJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    AccessibilityActivationGate.ensureActivatedOrRequireManual(
                        context = appCtx,
                        allowDirectEnableWhenPolicyNotRequired = allowDirectEnable,
                        source = "onboarding_sheet"
                    )
                }
                if (!isAdded || _binding == null) return@launch
                when (outcome) {
                    AccessibilityActivationOutcome.ENABLED_SILENTLY -> {
                        deliverResult(RESULT_UPGRADED)
                        Toast.makeText(
                            appCtx,
                            R.string.a11y_onboarding_enabled_success_toast,
                            Toast.LENGTH_SHORT
                        ).show()
                        dismissGuard?.markCompletedAndDismiss()
                    }
                    AccessibilityActivationOutcome.ALREADY_PROTECTED -> {
                        deliverResult(RESULT_UPGRADED)
                        dismissGuard?.markCompletedAndDismiss()
                    }
                    AccessibilityActivationOutcome.NOT_REQUIRED,
                    AccessibilityActivationOutcome.CLOAKED -> {
                        dismissGuard?.markCompletedAndDismiss()
                    }
                    AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION -> {
                        openAccessibilitySettings()
                    }
                }
            } finally {
                isActivationBusy = false
                activationJob = null
                dismissGuard?.syncState()
                if (isAdded && _binding != null) {
                    binding.btnOpenAccessibilitySettings.isEnabled = true
                }
            }
        }
    }

    private fun chevronRotation(expanded: Boolean): Float {
        val isRtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return if (expanded) {
            if (isRtl) 90f else 270f
        } else {
            if (isRtl) 270f else 90f
        }
    }

    private fun openAccessibilitySettings() {
        val ctx = context ?: return
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Direct accessibility settings intent failed, falling back to general settings")
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (e2: Exception) {
                Timber.tag(TAG).e(e2, "Could not open system settings")
                Toast.makeText(ctx, R.string.waqfa_could_not_open_settings, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openAppInfoSettings() {
        val ctx = context ?: return
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", ctx.packageName, null)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening app info settings for restricted settings unlock")
            Toast.makeText(ctx, R.string.waqfa_could_not_open_settings, Toast.LENGTH_SHORT).show()
        }
    }

    private fun deliverResult(action: String) {
        if (hasDeliveredActionResult) return
        hasDeliveredActionResult = true
        val key = requestKey?.takeIf { it.isNotBlank() } ?: return
        if (!isAdded) return
        parentFragmentManager.setFragmentResult(key, bundleOf(RESULT_ACTION to action))
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (!hasDeliveredActionResult && activity?.isChangingConfigurations != true) {
            deliverResult(RESULT_DISMISSED)
        }
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        resumeCheckJob?.cancel()
        resumeCheckJob = null
        activationJob?.cancel()
        activationJob = null
        eligibilityCheckJob?.cancel()
        eligibilityCheckJob = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "A11yOnboardingSheet"
        const val REASON_PAGE_SHIELD = "PAGE_SHIELD"
        const val REASON_WAQFA_INSTANT = "WAQFA_INSTANT"
        const val REASON_APP_TIMER = "APP_TIMER"
        const val REASON_VISION_AI = "VISION_AI"
        const val REASON_WORD_SHIELD = "WORD_SHIELD"
        const val REASON_HIDDEN_BROWSER_SHIELD = "HIDDEN_BROWSER_SHIELD"
        const val REASON_UNMANAGED_BROWSER_GUARD = "UNMANAGED_BROWSER_GUARD"
        const val REASON_CUSTOM_SHIELD = "CUSTOM_SHIELD"
        const val REASON_RECENTS_LOCK_GUARD = "RECENTS_LOCK_GUARD"
        const val REASON_GUARDIAN = "GUARDIAN"
        const val REASON_GENERAL = "GENERAL"

        const val RESULT_ACTION = "result_action"
        const val RESULT_UPGRADED = "result_upgraded"
        const val RESULT_MEDIA_PROJECTION_FALLBACK = "result_media_projection_fallback"
        const val RESULT_DISMISSED = "result_dismissed"

        private const val ARG_REASON = "arg_reason"
        private const val ARG_IS_FROM_GUARDIAN = "arg_is_from_guardian"
        private const val ARG_ALLOW_DIRECT_ENABLE = "arg_allow_direct_enable"
        private const val ARG_OFFER_MP_FALLBACK = "arg_offer_mp_fallback"
        private const val ARG_REQUEST_KEY = "arg_request_key"

        fun newInstance(
            reason: String,
            isFromGuardian: Boolean = false,
            allowDirectEnable: Boolean = false,
            offerMediaProjectionFallback: Boolean = false,
            requestKey: String? = null
        ): AccessibilityOnboardingBottomSheet {
            return AccessibilityOnboardingBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_REASON, reason)
                    putBoolean(ARG_IS_FROM_GUARDIAN, isFromGuardian)
                    putBoolean(ARG_ALLOW_DIRECT_ENABLE, allowDirectEnable)
                    putBoolean(ARG_OFFER_MP_FALLBACK, offerMediaProjectionFallback)
                    if (!requestKey.isNullOrBlank()) {
                        putString(ARG_REQUEST_KEY, requestKey)
                    }
                }
            }
        }

        fun reasonFromSet(
            reasons: Set<AccessibilityRequirementReason>,
            isFromGuardian: Boolean = false
        ): String {
            if (isFromGuardian) return REASON_GUARDIAN
            return when {
                reasons.contains(AccessibilityRequirementReason.PAGE_SHIELD) -> REASON_PAGE_SHIELD
                reasons.contains(AccessibilityRequirementReason.WAQFA_INSTANT) -> REASON_WAQFA_INSTANT
                reasons.contains(AccessibilityRequirementReason.APP_TIMER) -> REASON_APP_TIMER
                reasons.contains(AccessibilityRequirementReason.VISION_AI) -> REASON_VISION_AI
                reasons.contains(AccessibilityRequirementReason.WORD_SHIELD) -> REASON_WORD_SHIELD
                reasons.contains(AccessibilityRequirementReason.HIDDEN_BROWSER_SHIELD) -> REASON_HIDDEN_BROWSER_SHIELD
                reasons.contains(AccessibilityRequirementReason.UNMANAGED_BROWSER_GUARD) -> REASON_UNMANAGED_BROWSER_GUARD
                reasons.contains(AccessibilityRequirementReason.CUSTOM_SHIELD) -> REASON_CUSTOM_SHIELD
                reasons.contains(AccessibilityRequirementReason.RECENTS_LOCK_GUARD) -> REASON_RECENTS_LOCK_GUARD
                else -> REASON_GENERAL
            }
        }

        /**
         * يعرض النافذة بأمان مع منع التكرار أو انهيار تغيّر الحالة بعد حفظها.
         */
        fun showIfNotShowing(
            fragmentManager: FragmentManager,
            reason: String,
            isFromGuardian: Boolean = false,
            allowDirectEnable: Boolean = false,
            offerMediaProjectionFallback: Boolean = false,
            requestKey: String? = null
        ): Boolean {
            return try {
                fragmentManager.showSafely(TAG) {
                    newInstance(
                        reason = reason,
                        isFromGuardian = isFromGuardian,
                        allowDirectEnable = allowDirectEnable,
                        offerMediaProjectionFallback = offerMediaProjectionFallback,
                        requestKey = requestKey
                    )
                }
            } catch (e: Throwable) {
                Timber.tag(TAG).w(e, "Could not show AccessibilityOnboardingBottomSheet")
                false
            }
        }
    }
}
