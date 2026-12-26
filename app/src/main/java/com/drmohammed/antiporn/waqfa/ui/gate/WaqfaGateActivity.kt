package com.drmohammed.antiporn.waqfa.ui.gate

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.transition.TransitionManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWaqfaGateBinding
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.domain.PlusHomeAndWaqfaResolver
import com.drmohammed.antiporn.plus.domain.PlusThemeApplier
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.waqfa.engine.WaqfaInterceptor
import com.drmohammed.antiporn.waqfa.engine.WaqfaReactionExecutor
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * شاشة الاعتراض الإجبارية لنظام «وَقْفَة» (Waqfa Mindful Intervention Gate).
 * صارمة وغير قابلة للتجاوز (Strict Non-Bypassable):
 * - زر الرجوع أو الإيماءات يخرج المستخدم فوراً إلى شاشة الهاتف الرئيسية (Home Screen).
 * - لا يمكن الدخول إلى التطبيق المستهدف إلا بإتمام بوابة الوعي وتحديد النية والمدة.
 */
class WaqfaGateActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWaqfaGateBinding
    private val viewModel: WaqfaGateViewModel by viewModel()
    private val breathingHelper = WaqfaBreathingAnimatorHelper()

    private var targetPackageName: String = ""
    private var appName: String = ""
    private var isPreviewMode: Boolean = false
    private var appliedWaqfaOverlayRes: Int? = null
    private var previewCompletionHandled: Boolean = false
    private var lastRenderedBreathingComplete: Boolean? = null
    private var lastRenderedDetailsRevealed: Boolean? = null
    private var lastRenderedPauseMode: WaqfaPauseMode? = null
    private var lastRenderedWarningToken: Int = 0
    private var lastRenderedDhikrProgress: Int = -1
    private var lastLoadedIconPackage: String? = null
    private var hasTriggeredRapidRetreat: Boolean = false
    private var rapidRetreatJob: kotlinx.coroutines.Job? = null
    private var isDhikrTapHintFading: Boolean = false
    private var dhikrPulseAnimator: ObjectAnimator? = null
    private var dhikrPhrasePulseAnimator: ObjectAnimator? = null
    private var dhikrShakeAnimator: ObjectAnimator? = null
    private var dhikrProgressAnimator: ObjectAnimator? = null
    private var dhikrWarningAlphaAnimator: ObjectAnimator? = null
    private var isSyncingReasonText = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val overlayRes = applyWaqfaVisualThemeOverlay()
        appliedWaqfaOverlayRes = overlayRes
        if (overlayRes == R.style.ThemeOverlay_Hisn_Waqfa_NightSerenity) {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
            )
        } else {
            enableEdgeToEdge()
        }
        super.onCreate(savedInstanceState)
        binding = ActivityWaqfaGateBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyRootInsets()

        isPreviewMode = intent.getBooleanExtra(EXTRA_PREVIEW_MODE, false)
        val previewConfig = if (isPreviewMode) parsePreviewConfig(intent) else null
        val rawPkg = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        val rawApp = intent.getStringExtra(EXTRA_APP_NAME)
        targetPackageName = if (isPreviewMode && rawPkg.isBlank()) PREVIEW_PACKAGE_FALLBACK else rawPkg
        appName = when {
            !rawApp.isNullOrBlank() -> rawApp
            isPreviewMode -> getString(R.string.waqfa_preview_sample_app_name)
            else -> targetPackageName
        }

        if (!isPreviewMode && (targetPackageName.isBlank() || isInMultiWindowMode)) {
            WaqfaReactionExecutor.kickToHomeScreen(this)
            finish()
            return
        }

        configureWaqfaBackdrop()
        setupAntiBypassBackGuard()
        setupFragmentResultListeners()
        setupViews()
        observeUiState()

        viewModel.init(
            packageName = targetPackageName,
            appName = appName,
            forceReset = false,
            previewMode = isPreviewMode,
            previewConfig = previewConfig
        )
    }

    private fun applyWaqfaVisualThemeOverlay(): Int? {
        val koin = GlobalContext.getOrNull()
        val isPlusActive = koin?.getOrNull<PlusEntitlementManager>()?.isPlusActiveNow() == true
        val prefs = koin?.getOrNull<PlusAppearanceStore>()?.currentPrefs() ?: PlusAppearancePrefs()
        val isPreview = intent?.getBooleanExtra(EXTRA_PREVIEW_MODE, false) == true
        val previewOverride = if (isPreview) {
            intent?.getStringExtra(EXTRA_PREVIEW_WAQFA_STYLE)?.let { PlusWaqfaStyleId.fromWire(it) }
        } else {
            null
        }
        val overlayRes = PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
            isPlusActive = isPlusActive,
            prefs = prefs,
            previewOverride = previewOverride
        )
        if (overlayRes != null) {
            theme.applyStyle(overlayRes, true)
        }
        return overlayRes
    }

    private fun configureWaqfaBackdrop() {
        val koin = GlobalContext.getOrNull()
        val isPlusActive = koin?.getOrNull<PlusEntitlementManager>()?.isPlusActiveNow() == true
        val prefs = koin?.getOrNull<PlusAppearanceStore>()?.currentPrefs() ?: PlusAppearancePrefs()
        val effectiveTheme = PlusThemeApplier.resolveTheme(isPlusActive, prefs.themeId)
        val previewOverride = if (isPreviewMode) {
            intent?.getStringExtra(EXTRA_PREVIEW_WAQFA_STYLE)?.let { PlusWaqfaStyleId.fromWire(it) }
        } else {
            null
        }
        val effectiveWaqfaStyle = previewOverride
            ?: if (isPlusActive) prefs.waqfaStyleId else PlusWaqfaStyleId.CLASSIC
        val resolvedOverlayRes = PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
            isPlusActive = isPlusActive,
            prefs = prefs,
            previewOverride = previewOverride
        )
        val effectiveBackdrop = if (effectiveWaqfaStyle == PlusWaqfaStyleId.PURE_MINIMAL) {
            com.drmohammed.antiporn.plus.model.PlusBackdropStyleId.OFF
        } else {
            PlusThemeApplier.resolveBackdropStyle(isPlusActive, prefs.backdropStyleId)
        }
        val isNightSerenity = effectiveWaqfaStyle == PlusWaqfaStyleId.NIGHT_SERENITY
        val backdropTheme = when (effectiveWaqfaStyle) {
            PlusWaqfaStyleId.WARM_PAPER -> PlusThemeId.WARM_PARCHMENT
            PlusWaqfaStyleId.PURE_MINIMAL -> PlusThemeId.MINIMAL_SLATE
            else -> effectiveTheme
        }
        val tokenContext = if (resolvedOverlayRes != appliedWaqfaOverlayRes) {
            android.view.ContextThemeWrapper(
                createConfigurationContext(resources.configuration),
                R.style.Theme_Antiporn
            ).apply {
                if (resolvedOverlayRes != null) {
                    theme.applyStyle(resolvedOverlayRes, true)
                }
            }
        } else {
            this
        }
        binding.themeBackdropWaqfa.configure(
            themeId = backdropTheme,
            styleId = effectiveBackdrop,
            isWaqfaMode = true,
            contextForTokens = tokenContext,
            forceNight = if (isNightSerenity) true else null
        )
    }

    private fun parsePreviewConfig(intent: Intent): WaqfaConfig? {
        val json = intent.getStringExtra(EXTRA_PREVIEW_CONFIG_JSON)
        if (json.isNullOrBlank()) return null
        return try {
            WaqfaConfig.fromJson(JSONObject(json))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed parsing preview config JSON")
            null
        }
    }

    private fun completePreviewSession() {
        if (previewCompletionHandled || isFinishing || isDestroyed) return
        previewCompletionHandled = true
        Toast.makeText(this, R.string.waqfa_preview_completed_toast, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_CUSTOM_DURATION, this) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null && mins in 1..180) {
                    viewModel.setCustomDuration(mins)
                }
            } else if (bundle.getBoolean(TextInputDialogFragment.RESULT_CANCELLED, false)) {
                if (viewModel.uiState.value.customDurationMinutes == null) {
                    lastRenderedDurationSignature = ""
                    renderUi(viewModel.uiState.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val newIsPreview = intent.getBooleanExtra(EXTRA_PREVIEW_MODE, false)
        val newPreviewConfig = if (newIsPreview) parsePreviewConfig(intent) else null
        val rawNewPkg = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        val rawNewApp = intent.getStringExtra(EXTRA_APP_NAME)
        val newPkg = if (newIsPreview && rawNewPkg.isBlank()) PREVIEW_PACKAGE_FALLBACK else rawNewPkg
        val newApp = when {
            !rawNewApp.isNullOrBlank() -> rawNewApp
            newIsPreview -> getString(R.string.waqfa_preview_sample_app_name)
            else -> newPkg
        }

        if (!newIsPreview && (newPkg.isBlank() || isInMultiWindowMode)) {
            WaqfaReactionExecutor.kickToHomeScreen(this)
            finish()
            return
        }

        if (newIsPreview && !isPreviewMode && !isFinishing && !isDestroyed) {
            Timber.tag(TAG).w("Ignoring preview intent while real gate is active")
            return
        }

        if (!newIsPreview && !isPreviewMode && newPkg == targetPackageName) {
            return
        }

        if (!isPreviewMode && targetPackageName.isNotBlank()) {
            WaqfaInterceptor.onGateHidden(targetPackageName)
        }
        isPreviewMode = newIsPreview
        targetPackageName = newPkg
        appName = newApp
        previewCompletionHandled = false
        configureWaqfaBackdrop()
        if (!isPreviewMode && targetPackageName.isNotBlank()) {
            WaqfaInterceptor.onGateVisible(targetPackageName)
        }
        breathingHelper.cancel()
        cancelDhikrAnimators()
        cancelPendingRapidRetreat()
        lastRenderedBreathingComplete = null
        lastRenderedDetailsRevealed = null
        lastRenderedPauseMode = null
        lastRenderedWarningToken = 0
        lastRenderedDhikrProgress = -1
        lastLoadedIconPackage = null
        hasTriggeredRapidRetreat = false
        lastRenderedDurationSignature = ""
        (supportFragmentManager.findFragmentByTag(TAG_CUSTOM_DURATION) as? androidx.fragment.app.DialogFragment)?.dismissAllowingStateLoss()
        isSyncingReasonText = true
        try {
            binding.etReason.setText("")
        } finally {
            isSyncingReasonText = false
        }
        binding.tvTargetApp.text = newApp
        binding.btnRetreatHome.setText(
            if (isPreviewMode) R.string.waqfa_preview_finish_button
            else R.string.waqfa_retreat_primary_button
        )
        viewModel.init(
            packageName = newPkg,
            appName = newApp,
            forceReset = true,
            previewMode = isPreviewMode,
            previewConfig = newPreviewConfig
        )
    }

    override fun onStart() {
        super.onStart()
        if (!isPreviewMode && targetPackageName.isNotBlank()) {
            WaqfaInterceptor.onGateVisible(targetPackageName)
        }
    }

    override fun onStop() {
        breathingHelper.cancel()
        cancelDhikrAnimators()
        if (!isChangingConfigurations) {
            cancelPendingRapidRetreat()
            viewModel.flushPendingDhikrStatsIfNeeded()
        }
        if (!isPreviewMode && (!isChangingConfigurations || isFinishing) && targetPackageName.isNotBlank()) {
            WaqfaInterceptor.onGateHidden(targetPackageName)
        }
        super.onStop()
    }

    override fun onDestroy() {
        breathingHelper.cancel()
        cancelDhikrAnimators()
        cancelPendingRapidRetreat()
        if (!isPreviewMode && (!isChangingConfigurations || isFinishing) && targetPackageName.isNotBlank()) {
            WaqfaInterceptor.onGateHidden(targetPackageName)
        }
        super.onDestroy()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (!isPreviewMode && isInMultiWindowMode && !isFinishing && !isDestroyed) {
            WaqfaReactionExecutor.kickToHomeScreen(this)
            finish()
        }
    }

    private fun applyRootInsets() {
        val target = binding.waqfaGateContent
        val baseL = target.paddingLeft
        val baseT = target.paddingTop
        val baseR = target.paddingRight
        val baseB = target.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(target) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(baseL + bars.left, baseT + bars.top, baseR + bars.right, baseB + bars.bottom)
            insets
        }
    }

    private fun setupAntiBypassBackGuard() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                retreatToHome()
            }
        })
    }

    private fun retreatToHome() {
        breathingHelper.cancel()
        cancelDhikrAnimators()
        cancelPendingRapidRetreat()
        HisnHaptics.confirm(binding.btnRetreatHome)
        viewModel.recordRetreatAndFinish {
            if (!isFinishing && !isDestroyed) {
                if (!isPreviewMode) {
                    WaqfaReactionExecutor.kickToHomeScreen(this@WaqfaGateActivity)
                }
                finish()
            }
        }
    }

    private fun cancelPendingRapidRetreat() {
        rapidRetreatJob?.cancel()
        rapidRetreatJob = null
    }

    private fun scheduleRapidRetreatIfNeeded(state: WaqfaGateUiState) {
        if (!state.pendingRapidTapRetreat || rapidRetreatJob?.isActive == true) return
        if (!hasTriggeredRapidRetreat) {
            hasTriggeredRapidRetreat = true
            val warningText = state.dhikrRapidTapMessage.ifBlank { getString(R.string.waqfa_dhikr_slow_down_warning) }
            if (state.dhikrHapticEnabled) {
                HisnHaptics.dhikrPaceWarning(binding.frameDhikrCircle)
            }
            playDhikrShake()
            Toast.makeText(this, warningText, Toast.LENGTH_SHORT).show()
        }
        val retreatPkg = targetPackageName
        rapidRetreatJob = lifecycleScope.launch {
            delay(450L)
            if (!isFinishing && !isDestroyed && targetPackageName == retreatPkg) {
                viewModel.recordRetreatAndFinish {
                    if (!isFinishing && !isDestroyed && targetPackageName == retreatPkg) {
                        if (!isPreviewMode) {
                            WaqfaReactionExecutor.kickToHomeScreen(this@WaqfaGateActivity)
                        }
                        finish()
                    }
                }
            }
        }
    }

    private fun handleDhikrTap() {
        val before = viewModel.uiState.value
        if (before.pauseMode != WaqfaPauseMode.DHIKR_COUNTER || before.isBreathingComplete || before.pendingRapidTapRetreat) return
        viewModel.onDhikrTap()
        val after = viewModel.uiState.value

        if (after.pendingRapidTapRetreat) {
            scheduleRapidRetreatIfNeeded(after)
            return
        }

        if (after.dhikrResetToken > before.dhikrResetToken || after.dhikrLastTapIgnored) {
            if (after.dhikrHapticEnabled) {
                HisnHaptics.dhikrPaceWarning(binding.frameDhikrCircle)
            }
            playDhikrShake()
            return
        }

        if (after.dhikrCurrentCount <= before.dhikrCurrentCount) return

        if (after.isBreathingComplete) {
            if (after.dhikrHapticEnabled) {
                HisnHaptics.dhikrComplete(binding.frameDhikrCircle)
            }
        } else if (after.dhikrWarningToken > before.dhikrWarningToken) {
            if (after.dhikrHapticEnabled) {
                HisnHaptics.dhikrPaceWarning(binding.frameDhikrCircle)
            }
            playDhikrShake()
        } else {
            if (after.dhikrHapticEnabled) {
                HisnHaptics.dhikrTick(binding.frameDhikrCircle)
            }
            playDhikrTapPulse()
        }
    }

    private fun playDhikrTapPulse() {
        if (!WaqfaBreathingAnimatorHelper.areSystemAnimatorsEnabled(this)) {
            binding.frameDhikrCircle.scaleX = 1f
            binding.frameDhikrCircle.scaleY = 1f
            binding.tvDhikrPhrase.scaleX = 1f
            binding.tvDhikrPhrase.scaleY = 1f
            return
        }
        dhikrPulseAnimator?.cancel()
        dhikrPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            binding.frameDhikrCircle,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 1.035f, 1.0f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 1.035f, 1.0f)
        ).apply {
            duration = DHIKR_PULSE_DURATION_MS
            interpolator = DecelerateInterpolator()
            start()
        }
        dhikrPhrasePulseAnimator?.cancel()
        dhikrPhrasePulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            binding.tvDhikrPhrase,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 1.06f, 1.0f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 1.06f, 1.0f)
        ).apply {
            duration = DHIKR_PULSE_DURATION_MS
            interpolator = DecelerateInterpolator()
            start()
        }
    }

    private fun playDhikrShake() {
        if (!WaqfaBreathingAnimatorHelper.areSystemAnimatorsEnabled(this)) {
            binding.frameDhikrCircle.translationX = 0f
            return
        }
        dhikrShakeAnimator?.cancel()
        dhikrShakeAnimator = ObjectAnimator.ofFloat(
            binding.frameDhikrCircle,
            View.TRANSLATION_X,
            0f, -10f, 10f, -6f, 6f, 0f
        ).apply {
            duration = 240L
            start()
        }
    }

    private fun cancelDhikrAnimators() {
        dhikrPulseAnimator?.cancel()
        dhikrPulseAnimator = null
        dhikrPhrasePulseAnimator?.cancel()
        dhikrPhrasePulseAnimator = null
        dhikrShakeAnimator?.cancel()
        dhikrShakeAnimator = null
        dhikrProgressAnimator?.cancel()
        dhikrProgressAnimator = null
        dhikrWarningAlphaAnimator?.cancel()
        dhikrWarningAlphaAnimator = null
        isDhikrTapHintFading = false
        if (::binding.isInitialized) {
            binding.tvDhikrTapHint.animate().cancel()
            binding.frameDhikrCircle.scaleX = 1f
            binding.frameDhikrCircle.scaleY = 1f
            binding.frameDhikrCircle.translationX = 0f
            binding.tvDhikrPhrase.scaleX = 1f
            binding.tvDhikrPhrase.scaleY = 1f
        }
    }

    private fun setupViews() {
        binding.tvTargetApp.text = appName

        val dhikrTapListener = View.OnClickListener {
            handleDhikrTap()
        }
        binding.layoutDhikrTapSurface.setOnClickListener(dhikrTapListener)
        binding.cardWaqfaGateMain.setOnClickListener(dhikrTapListener)
        binding.frameDhikrCircle.setOnClickListener(dhikrTapListener)
        ViewCompat.setAccessibilityDelegate(
            binding.frameDhikrCircle,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            }
        )
        binding.layoutDhikrTapSurface.isClickable = false
        binding.cardWaqfaGateMain.isClickable = false
        binding.frameDhikrCircle.isClickable = false

        binding.btnRetreatHome.setText(
            if (isPreviewMode) R.string.waqfa_preview_finish_button
            else R.string.waqfa_retreat_primary_button
        )
        binding.btnRetreatHome.setOnClickListener {
            retreatToHome()
        }

        binding.btnIntentPurposeful.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.setIntentType(WaqfaIntentType.PURPOSEFUL)
        }

        binding.btnIntentEscapism.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.setIntentType(WaqfaIntentType.ESCAPISM)
        }

        val currentReason = viewModel.uiState.value.reasonText
        if (currentReason.isNotEmpty() && binding.etReason.text?.toString() != currentReason) {
            isSyncingReasonText = true
            try {
                binding.etReason.setText(currentReason)
                binding.etReason.setSelection(binding.etReason.text?.length ?: 0)
            } finally {
                isSyncingReasonText = false
            }
        }

        binding.etReason.doAfterTextChanged {
            if (isSyncingReasonText) return@doAfterTextChanged
            val newText = it?.toString().orEmpty()
            if (newText != viewModel.uiState.value.reasonText) {
                viewModel.setReasonText(newText)
            }
        }

        binding.btnStartSession.setOnClickListener {
            viewModel.submitSession {
                if (isFinishing || isDestroyed) return@submitSession
                if (isPreviewMode) {
                    completePreviewSession()
                } else {
                    finish()
                }
            }
            if (viewModel.uiState.value.reasonError != null) {
                HisnHaptics.reject(it)
            } else {
                HisnHaptics.toggle(it)
            }
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    renderUi(state)
                }
            }
        }
    }

    private var lastRenderedDurationSignature = ""

    private fun renderUi(state: WaqfaGateUiState) {
        if (state.isRetreated && !isFinishing && !isDestroyed) {
            if (!state.isPreviewMode && !isPreviewMode) {
                WaqfaReactionExecutor.kickToHomeScreen(this)
            }
            finish()
            return
        }

        if (state.isSessionStarted && !isFinishing && !isDestroyed) {
            if (state.isPreviewMode || isPreviewMode) {
                completePreviewSession()
            } else {
                finish()
            }
            return
        }

        if (state.pendingRapidTapRetreat) {
            scheduleRapidRetreatIfNeeded(state)
        }

        binding.tvPreviewModeBadge.visibility = if (state.isPreviewMode) View.VISIBLE else View.GONE

        val resolvedAppName = state.appName.ifBlank { appName }
        binding.tvTargetApp.text = if (state.dailyOpenCount > 0) {
            getString(R.string.waqfa_gate_header_with_count, resolvedAppName, state.dailyOpenCount)
        } else {
            resolvedAppName
        }

        val pkg = state.packageName.ifBlank { targetPackageName }
        if (pkg != lastLoadedIconPackage) {
            lastLoadedIconPackage = pkg
            if (state.isPreviewMode || pkg.isBlank() || pkg == PREVIEW_PACKAGE_FALLBACK) {
                binding.ivGateAppIcon.setImageDrawable(null)
                binding.ivGateAppIcon.visibility = View.GONE
            } else {
                val icon = try {
                    packageManager.getApplicationIcon(pkg)
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    null
                } catch (e: Exception) {
                    timber.log.Timber.tag("WaqfaGateActivity").w(e, "Failed to load app icon for %s", pkg)
                    null
                }
                if (icon != null) {
                    binding.ivGateAppIcon.setImageDrawable(icon)
                    binding.ivGateAppIcon.visibility = View.VISIBLE
                } else {
                    binding.ivGateAppIcon.setImageDrawable(null)
                    binding.ivGateAppIcon.visibility = View.GONE
                }
            }
        }

        val prevBreathingComplete = lastRenderedBreathingComplete
        if ((lastRenderedBreathingComplete != state.isBreathingComplete ||
                lastRenderedDetailsRevealed != state.isDetailsRevealed ||
                lastRenderedPauseMode != state.pauseMode) &&
            lastRenderedBreathingComplete != null &&
            WaqfaBreathingAnimatorHelper.areSystemAnimatorsEnabled(this)
        ) {
            TransitionManager.beginDelayedTransition(binding.waqfaGateRoot)
        }
        lastRenderedBreathingComplete = state.isBreathingComplete
        lastRenderedDetailsRevealed = state.isDetailsRevealed
        lastRenderedPauseMode = state.pauseMode

        if (prevBreathingComplete == false &&
            state.isBreathingComplete &&
            state.pauseMode == WaqfaPauseMode.TIMED_BREATHING
        ) {
            HisnHaptics.dhikrComplete(binding.progressBreathing)
        }

        // Calm Phase-1 optional stats strip (shown ONLY when showGateStatsDuringPause is enabled)
        if (!state.isBreathingComplete && state.showGateStatsDuringPause) {
            val remMin = state.dailyRemainingMinutes
            val limitMin = state.dailyLimitMinutes
            val isQuotaExhausted = remMin != null && limitMin != null && remMin <= 0
            val parts = buildList {
                if (state.weeklyRetreatCount > 0) {
                    add(getString(R.string.waqfa_stats_summary_retreats, state.weeklyRetreatCount))
                }
                if (remMin != null && limitMin != null) {
                    if (remMin <= 0) {
                        add(getString(R.string.waqfa_daily_timer_exhausted_hint, limitMin))
                    } else {
                        add(getString(R.string.waqfa_daily_timer_remaining_hint, remMin, limitMin))
                    }
                }
            }
            if (parts.isNotEmpty()) {
                binding.tvGateStatsStrip.text = parts.joinToString(" · ")
                if (isQuotaExhausted) {
                    binding.tvGateStatsStrip.setBackgroundResource(R.drawable.bg_shield_status_badge_red)
                    binding.tvGateStatsStrip.setTextColor(ContextCompat.getColor(this, R.color.status_red))
                } else {
                    binding.tvGateStatsStrip.setBackgroundResource(R.drawable.bg_app_badge_neutral)
                    binding.tvGateStatsStrip.setTextColor(
                        MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    )
                }
                binding.tvGateStatsStrip.visibility = View.VISIBLE
            } else {
                binding.tvGateStatsStrip.visibility = View.GONE
            }
        } else {
            binding.tvGateStatsStrip.visibility = View.GONE
        }

        // Weekly retreat badge lives inside Phase 2 (Decision)
        if (state.isBreathingComplete && state.weeklyRetreatCount > 0) {
            binding.tvWeeklyRetreatBadge.visibility = View.VISIBLE
            binding.tvWeeklyRetreatBadge.text = getString(R.string.waqfa_weekly_retreat_badge, state.weeklyRetreatCount)
        } else {
            binding.tvWeeklyRetreatBadge.visibility = View.GONE
        }

        // Immersive full-surface Zen canvas in Phase 1, elevated card in Phase 2
        val density = resources.displayMetrics.density
        val surfaceContainerLow = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainerLow
        )
        val outlineVariantColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOutlineVariant
        )
        if (!state.isBreathingComplete) {
            binding.cardWaqfaGateMain.cardElevation = 0f
            binding.cardWaqfaGateMain.strokeWidth = 0
            binding.cardWaqfaGateMain.setCardBackgroundColor(Color.TRANSPARENT)
        } else {
            binding.cardWaqfaGateMain.cardElevation = 4f * density
            binding.cardWaqfaGateMain.strokeWidth = (1f * density).toInt().coerceAtLeast(1)
            binding.cardWaqfaGateMain.strokeColor = outlineVariantColor
            binding.cardWaqfaGateMain.setCardBackgroundColor(surfaceContainerLow)
        }

        val isDhikrTapActive = state.pauseMode == WaqfaPauseMode.DHIKR_COUNTER && !state.isBreathingComplete
        binding.layoutDhikrTapSurface.isClickable = isDhikrTapActive
        binding.layoutDhikrTapSurface.isFocusable = false
        binding.cardWaqfaGateMain.isClickable = isDhikrTapActive
        binding.cardWaqfaGateMain.isFocusable = false
        binding.frameDhikrCircle.isClickable = isDhikrTapActive
        binding.frameDhikrCircle.isFocusable = isDhikrTapActive

        if (!state.isBreathingComplete) {
            binding.layoutDecisionPhase.visibility = View.GONE
            binding.btnStartSession.visibility = View.GONE
            if (state.pauseMode == WaqfaPauseMode.DHIKR_COUNTER) {
                breathingHelper.cancel()
                binding.layoutBreathingPhase.visibility = View.GONE
                binding.layoutDhikrPhase.visibility = View.VISIBLE
                renderDhikrPhase(state)
            } else {
                cancelDhikrAnimators()
                lastRenderedDhikrProgress = -1
                lastRenderedWarningToken = state.dhikrWarningToken
                binding.layoutDhikrPhase.visibility = View.GONE
                binding.layoutBreathingPhase.visibility = View.VISIBLE
                if (state.isBreathingReady) {
                    binding.tvBreathingSeconds.text = state.breathingSecondsRemaining.toString()
                    breathingHelper.renderProgress(
                        binding.progressBreathing,
                        state.breathingSecondsRemaining,
                        state.breathingTotalSeconds
                    )
                } else {
                    breathingHelper.cancel()
                    binding.tvBreathingSeconds.text = ""
                    binding.progressBreathing.progress = 0
                }
            }
        } else {
            breathingHelper.cancel()
            cancelDhikrAnimators()
            lastRenderedDhikrProgress = -1
            lastRenderedWarningToken = state.dhikrWarningToken
            binding.tvDhikrSlowDownWarning.alpha = 0f
            binding.tvDhikrSlowDownWarning.visibility = View.INVISIBLE
            binding.layoutBreathingPhase.visibility = View.GONE
            binding.layoutDhikrPhase.visibility = View.GONE
            binding.layoutDecisionPhase.visibility = View.VISIBLE
            binding.layoutSessionDetailsGroup.visibility = if (state.isDetailsRevealed) View.VISIBLE else View.GONE
            binding.btnStartSession.visibility = if (state.isDetailsRevealed) View.VISIBLE else View.GONE
        }
        // 1. تلوين أزرار النية وفقاً لمعايير Material 3 الدلالية والوضع الفاتح/الداكن
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val primaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorPrimaryContainer)
        val onPrimaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnPrimaryContainer)
        val secondaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSecondaryContainer)
        val onSecondaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSecondaryContainer)
        val surfaceContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val defaultBorder = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val onSurfaceColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface)
        val onSurfaceVariant = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)

        if (state.intentType == WaqfaIntentType.PURPOSEFUL) {
            binding.btnIntentPurposeful.strokeColor = ColorStateList.valueOf(primaryColor)
            binding.btnIntentPurposeful.strokeWidth = 3
            binding.btnIntentPurposeful.backgroundTintList = ColorStateList.valueOf(primaryContainer)
            binding.btnIntentPurposeful.setTextColor(onPrimaryContainer)

            binding.btnIntentEscapism.strokeColor = ColorStateList.valueOf(defaultBorder)
            binding.btnIntentEscapism.strokeWidth = 1
            binding.btnIntentEscapism.backgroundTintList = ColorStateList.valueOf(surfaceContainer)
            binding.btnIntentEscapism.setTextColor(onSurfaceVariant)
            binding.tvReflectionPrompt.visibility = View.GONE
        } else {
            binding.btnIntentEscapism.strokeColor = ColorStateList.valueOf(primaryColor)
            binding.btnIntentEscapism.strokeWidth = 3
            binding.btnIntentEscapism.backgroundTintList = ColorStateList.valueOf(secondaryContainer)
            binding.btnIntentEscapism.setTextColor(onSecondaryContainer)

            binding.btnIntentPurposeful.strokeColor = ColorStateList.valueOf(defaultBorder)
            binding.btnIntentPurposeful.strokeWidth = 1
            binding.btnIntentPurposeful.backgroundTintList = ColorStateList.valueOf(surfaceContainer)
            binding.btnIntentPurposeful.setTextColor(onSurfaceVariant)
            binding.tvReflectionPrompt.visibility = View.VISIBLE
        }

        // 2. تحديث حقل السبب وخطئه دون مقاطعة الكتابة النشطة أو حلقة التدوير
        val currentEtText = binding.etReason.text?.toString().orEmpty()
        if (!binding.etReason.hasFocus() && currentEtText != state.reasonText) {
            isSyncingReasonText = true
            try {
                binding.etReason.setText(state.reasonText)
                binding.etReason.setSelection(binding.etReason.text?.length ?: 0)
            } finally {
                isSyncingReasonText = false
            }
        }
        binding.tilReason.error = state.reasonError

        // 3. بناء وتحديث شرائح المدد السريعة والمخصصة والمفتوحة بكفاءة
        val durationSignature = "${state.availableDurations.joinToString(",")}_${state.allowCustomDuration}_${state.allowOpenSession}_${state.selectedDurationMinutes}_${state.isOpenSession}_${state.customDurationMinutes}"
        if (durationSignature != lastRenderedDurationSignature) {
            lastRenderedDurationSignature = durationSignature
            WaqfaDurationChipsRenderer.render(
                chipGroup = binding.cgDurations,
                state = state,
                primaryColor = primaryColor,
                primaryContainer = primaryContainer,
                onPrimaryContainer = onPrimaryContainer,
                surfaceContainer = surfaceContainer,
                defaultBorder = defaultBorder,
                onSurfaceColor = onSurfaceColor,
                onSelectDuration = { viewModel.setDurationMinutes(it) },
                onSelectCustom = { showCustomDurationDialog() },
                onSelectOpen = { viewModel.setOpenSession() }
            )
        }

        // 4. حالة زر المتابعة ونصه الديناميكي
        binding.btnStartSession.isEnabled = state.isBreathingComplete && !state.isSubmitting
        binding.btnStartSession.text = if (state.isOpenSession) {
            getString(R.string.waqfa_start_session_open_button)
        } else {
            getString(R.string.waqfa_start_session_minutes_button, state.selectedDurationMinutes)
        }

        // 5. إظهار تلميح الحصة اليومية المتبقية في المرحلة الثانية فقط
        val limitMin = state.dailyLimitMinutes
        val remMin = state.dailyRemainingMinutes
        if (state.isBreathingComplete && limitMin != null && remMin != null) {
            binding.tvDailyTimerHint.visibility = View.VISIBLE
            if (remMin <= 0) {
                binding.tvDailyTimerHint.text = getString(R.string.waqfa_daily_timer_exhausted_hint, limitMin)
                binding.tvDailyTimerHint.setBackgroundResource(R.drawable.bg_shield_status_badge_red)
                binding.tvDailyTimerHint.setTextColor(ContextCompat.getColor(this, R.color.status_red))
            } else {
                binding.tvDailyTimerHint.text = getString(R.string.waqfa_daily_timer_remaining_hint, remMin, limitMin)
                binding.tvDailyTimerHint.setBackgroundResource(R.drawable.bg_app_badge_amber)
                binding.tvDailyTimerHint.setTextColor(ContextCompat.getColor(this, R.color.shield_amber_calm))
            }
        } else {
            binding.tvDailyTimerHint.visibility = View.GONE
        }
    }

    private fun renderDhikrPhase(state: WaqfaGateUiState) {
        val safeTarget = state.dhikrTargetCount.coerceAtLeast(1)
        val clampedCount = state.dhikrCurrentCount.coerceIn(0, safeTarget)
        binding.tvDhikrPhrase.text = state.dhikrPhrase
        binding.tvDhikrCount.text = clampedCount.toString()
        binding.tvDhikrTargetLabel.text = getString(R.string.waqfa_dhikr_target_label_format, safeTarget)
        binding.tvDhikrSlowDownWarning.text = state.dhikrRapidTapMessage.ifBlank {
            getString(R.string.waqfa_dhikr_slow_down_warning)
        }
        if (clampedCount >= 1) {
            if (binding.tvDhikrTapHint.visibility != View.INVISIBLE && !isDhikrTapHintFading) {
                if (WaqfaBreathingAnimatorHelper.areSystemAnimatorsEnabled(this)) {
                    isDhikrTapHintFading = true
                    binding.tvDhikrTapHint.animate().cancel()
                    binding.tvDhikrTapHint.animate().alpha(0f).setDuration(220L).withEndAction {
                        isDhikrTapHintFading = false
                        if (!isFinishing && !isDestroyed) {
                            binding.tvDhikrTapHint.visibility = View.INVISIBLE
                        }
                    }.start()
                } else {
                    binding.tvDhikrTapHint.animate().cancel()
                    binding.tvDhikrTapHint.alpha = 0f
                    binding.tvDhikrTapHint.visibility = View.INVISIBLE
                }
            }
        } else {
            isDhikrTapHintFading = false
            binding.tvDhikrTapHint.animate().cancel()
            binding.tvDhikrTapHint.alpha = 1f
            binding.tvDhikrTapHint.visibility = View.VISIBLE
        }
        binding.frameDhikrCircle.contentDescription = getString(
            R.string.waqfa_dhikr_circle_cd,
            clampedCount,
            safeTarget
        )

        val targetProgress = ((clampedCount.toFloat() / safeTarget.toFloat()) * DHIKR_PROGRESS_MAX).toInt()
        if (binding.progressDhikr.max != DHIKR_PROGRESS_MAX) {
            binding.progressDhikr.max = DHIKR_PROGRESS_MAX
        }
        if (targetProgress != lastRenderedDhikrProgress) {
            val shouldAnimate = lastRenderedDhikrProgress >= 0 &&
                targetProgress > lastRenderedDhikrProgress &&
                WaqfaBreathingAnimatorHelper.areSystemAnimatorsEnabled(this)
            lastRenderedDhikrProgress = targetProgress
            dhikrProgressAnimator?.cancel()
            if (shouldAnimate) {
                dhikrProgressAnimator = ObjectAnimator.ofInt(
                    binding.progressDhikr,
                    "progress",
                    binding.progressDhikr.progress,
                    targetProgress
                ).apply {
                    duration = DHIKR_PROGRESS_ANIM_DURATION_MS
                    interpolator = DecelerateInterpolator()
                    start()
                }
            } else {
                binding.progressDhikr.progress = targetProgress
            }
        }

        val warningTokenChanged = state.dhikrWarningToken != lastRenderedWarningToken
        lastRenderedWarningToken = state.dhikrWarningToken
        if (state.showDhikrSlowDownHint) {
            binding.tvDhikrSlowDownWarning.visibility = View.VISIBLE
            if (WaqfaBreathingAnimatorHelper.areSystemAnimatorsEnabled(this)) {
                if (warningTokenChanged || binding.tvDhikrSlowDownWarning.alpha < 1f) {
                    dhikrWarningAlphaAnimator?.cancel()
                    val startAlpha = if (warningTokenChanged && binding.tvDhikrSlowDownWarning.alpha > 0.8f) {
                        0.45f
                    } else {
                        binding.tvDhikrSlowDownWarning.alpha
                    }
                    dhikrWarningAlphaAnimator = ObjectAnimator.ofFloat(
                        binding.tvDhikrSlowDownWarning,
                        View.ALPHA,
                        startAlpha,
                        1f
                    ).apply {
                        duration = DHIKR_WARNING_FADE_DURATION_MS
                        start()
                    }
                }
            } else {
                binding.tvDhikrSlowDownWarning.alpha = 1f
            }
        } else {
            dhikrWarningAlphaAnimator?.cancel()
            binding.tvDhikrSlowDownWarning.alpha = 0f
            binding.tvDhikrSlowDownWarning.visibility = View.INVISIBLE
        }
    }

    private fun showCustomDurationDialog() {
        val currentMins = viewModel.uiState.value.customDurationMinutes
        supportFragmentManager.showSafely(TAG_CUSTOM_DURATION) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_CUSTOM_DURATION,
                titleRes = R.string.waqfa_dialog_custom_duration_title,
                hintRes = R.string.waqfa_dialog_custom_duration_hint,
                initialText = currentMins?.toString().orEmpty(),
                positiveRes = R.string.waqfa_btn_set,
                negativeRes = R.string.waqfa_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_180
            )
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaGate"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_PREVIEW_MODE = "extra_preview_mode"
        const val EXTRA_PREVIEW_CONFIG_JSON = "extra_preview_config_json"
        const val EXTRA_PREVIEW_WAQFA_STYLE = "extra_preview_waqfa_style"
        private const val PREVIEW_PACKAGE_FALLBACK = "preview"
        private const val REQ_CUSTOM_DURATION = "req_waqfa_custom_duration"
        private const val TAG_CUSTOM_DURATION = "tag_waqfa_custom_duration"
        private const val DHIKR_PROGRESS_MAX = 1000
        private const val DHIKR_PULSE_DURATION_MS = 140L
        private const val DHIKR_PROGRESS_ANIM_DURATION_MS = 160L
        private const val DHIKR_WARNING_FADE_DURATION_MS = 180L
    }
}
