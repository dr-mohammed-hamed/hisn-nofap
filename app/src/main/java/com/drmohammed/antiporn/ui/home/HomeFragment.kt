package com.drmohammed.antiporn.ui.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.core.network.AppConnectivityProbe
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor.NetworkHealthIssue
import com.drmohammed.antiporn.core.network.OemNetworkSettingsRouter
import com.drmohammed.antiporn.core.network.dns.WifiRecoveryNotice
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.curfew.CurfewForegroundWatcher
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.FragmentHomeBinding
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import com.drmohammed.antiporn.ota.installer.PreOtaVpnSafeShutdownCoordinator
import com.drmohammed.antiporn.plus.domain.HomePlusPromptState
import com.drmohammed.antiporn.plus.ui.HisnPlusActivity
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.ui.common.FloatingNavInsets
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.SecondaryProfileResolutionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.AppGuideActivity
import com.drmohammed.antiporn.ui.notification.NotificationCenterActivity
import com.drmohammed.antiporn.ui.shields.ActiveShieldsBottomSheet
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Modern Hero Dashboard Fragment presenting the radiant shield emblem,
 * Emergency Fortress & custom Fortresses controls, and system setup banners.
 */
class HomeFragment : Fragment() {

    interface HomeActionListener {
        fun onEnforceRequested()
    }

    private var actionListener: HomeActionListener? = null
    private var _binding: FragmentHomeBinding? = null
    private val binding: FragmentHomeBinding
        get() = _binding ?: throw IllegalStateException("HomeFragment binding accessed outside view lifecycle")

    private val homeViewModel: HomeViewModel by viewModel()
    private val notificationRepo: NotificationRepository by inject()

    private var fortressesViewBinder: HomeFortressesViewBinder? = null
    private var protectionRenderer: HomeProtectionRenderer? = null
    private var networkHealthRenderer: HomeNetworkHealthRenderer? = null
    private var screenTimeViewBinder: HomeScreenTimeViewBinder? = null
    private var headerScrollEffect: HomeHeaderScrollEffect? = null

    private var lastShieldClickTime = 0L
    private var lastEnforceClickTime = 0L
    private var lastNoticeClickTime = 0L
    private var lastBellClickTime = 0L
    private var lastGuideClickTime = 0L
    private var lastProvisioningClickTime = 0L
    private var lastBatteryFixClickTime = 0L
    private var lastDhikrCardClickTime = 0L
    private var wasStopped = false
    private var a11yBannerJob: Job? = null
    private var a11yClickJob: Job? = null
    private var usageAccessJob: Job? = null
    private var batteryExemptionResultJob: Job? = null
    private var lastBannerProtectionState: Any? = null

    private val batteryExemptionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (!isAdded || _binding == null || view == null) return@registerForActivityResult
        val ctx = context ?: return@registerForActivityResult
        val appCtx = ctx.applicationContext ?: ctx
        batteryExemptionResultJob?.cancel()
        batteryExemptionResultJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(300L)
            if (!isAdded || _binding == null) return@launch
            val isExempt = withContext(Dispatchers.IO) {
                val exempt = BatteryExemptionHelper.isIgnoringBatteryOptimizations(appCtx)
                if (exempt) BatteryManualGuidanceHelper.clearSuppressionSafely(appCtx)
                exempt
            }
            if (!isAdded || _binding == null) return@launch
            if (isExempt) {
                val currentState = homeViewModel.uiState.value
                protectionRenderer?.render(currentState.protectionState, currentState.isApplying, force = true)
            } else {
                val (isSupervised, shouldShowGuidance) = withContext(Dispatchers.IO) {
                    val supervised = BatteryManualGuidanceHelper.readIsSupervisedSafely(appCtx)
                    val shouldShow = BatteryManualGuidanceHelper.recordNoOpAttemptSafely(appCtx)
                    supervised to shouldShow
                }
                if (shouldShowGuidance && isAdded && _binding != null && !childFragmentManager.isStateSaved) {
                    BatteryManualGuidanceHelper.show(this@HomeFragment, isSupervised)
                }
            }
        }
    }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val ctx = context ?: return@registerForActivityResult
        val appCtx = ctx.applicationContext
        if (result.resultCode == Activity.RESULT_OK) {
            if (!isAdded || view == null || _binding == null) return@registerForActivityResult
            viewLifecycleOwner.lifecycleScope.launch {
                val (resilienceAwaiting, fallbackActivated) = withContext(Dispatchers.IO) {
                    val exhausted = com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
                        .isExhaustedDotOnNetwork(appCtx) &&
                        com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
                            .isLocalVpnFallbackEnabled(appCtx)
                    val activated = if (exhausted) {
                        com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
                            .triggerImmediateEvaluationForActiveNetworkAndAwait(appCtx)
                    } else false
                    exhausted to activated
                }
                if (!isAdded || _binding == null) return@launch
                homeViewModel.toggleProtection { success, errorMsg ->
                    if (isAdded && _binding != null) {
                        val message = when {
                            resilienceAwaiting && fallbackActivated && success ->
                                getString(R.string.toast_dns_fallback_enabled)
                            success ->
                                getString(R.string.toast_enforce_success, DnsShield.getEffectiveDnsHost(appCtx))
                            else ->
                                errorMsg ?: getString(R.string.status_need_enforce_desc)
                        }
                        Toast.makeText(appCtx, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        } else if (isAdded) {
            Toast.makeText(appCtx, R.string.toast_emergency_vpn_consent_denied, Toast.LENGTH_LONG).show()
        }
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        if (context is HomeActionListener) actionListener = context
    }

    override fun onDetach() {
        super.onDetach()
        actionListener = null
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        FloatingNavInsets.bindScrollClearance(this, binding.scrollHome)
        headerScrollEffect = HomeHeaderScrollEffect.attach(
            scrollView = binding.scrollHome,
            appBar = binding.appBarHome,
            divider = binding.dividerAppBarHome
        )
        protectionRenderer = HomeProtectionRenderer(
            lifecycleOwner = viewLifecycleOwner,
            isAddedProvider = { isAdded },
            contextProvider = { context },
            bindingProvider = { _binding },
            onFixDataSaverClick = {
                context?.let { OemNetworkSettingsRouter.openDataSaverOrAppSettings(it) }
            },
            onFixBatteryClick = {
                handleFixBatteryClick()
            },
            onManageSecondaryProfilesClick = {
                openSecondaryProfileResolutionDialog()
            }
        )
        networkHealthRenderer = HomeNetworkHealthRenderer(
            fragment = this,
            card = binding.homeCards.wifiNotice,
            isBindingAlive = { _binding != null },
            onAfterRender = {
                val current = homeViewModel.uiState.value
                protectionRenderer?.render(current.protectionState, current.isApplying, force = true)
            }
        )
        fortressesViewBinder = HomeFortressesViewBinder(
            contextProvider = { context },
            bindingProvider = { _binding },
            onStartFortress = { profile, onDone -> homeViewModel.startFortress(profile, onDone) },
            onExtendFortress = { onDone -> homeViewModel.extendActiveFortress(onDone) },
            onExtendCurfew = { onDone -> homeViewModel.extendActiveCurfew(onDone) }
        ).also { it.setupListeners() }
        screenTimeViewBinder = HomeScreenTimeViewBinder { _binding }.also { it.setupClickListener() }

        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
    }

    /** dev's rotation-safe profile dialog result handling (replaces main's embedded dialog). */
    private fun setupFragmentResultListeners() {
        childFragmentManager.setFragmentResultListener(
            SecondaryProfileResolutionDialogFragment.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val ctx = context ?: return@setFragmentResultListener
            when (bundle.getString(SecondaryProfileResolutionDialogFragment.RESULT_ACTION)) {
                SecondaryProfileResolutionDialogFragment.ACTION_OPEN_SETTINGS -> {
                    try {
                        startActivity(SecondaryProfileDetector.resolveCloneSettingsIntent(ctx))
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Unable to open clone settings")
                        Toast.makeText(ctx.applicationContext, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
                    }
                }
                SecondaryProfileResolutionDialogFragment.ACTION_CONFIRM_REMOVE -> {
                    val selectedProfile = SecondaryProfileResolutionDialogFragment.extractConfirmedProfile(bundle)
                        ?: return@setFragmentResultListener
                    val appCtx = ctx.applicationContext
                    homeViewModel.removeSecondaryProfile(selectedProfile) { removedTarget, allCleared ->
                        if (isAdded && _binding != null) {
                            val msgRes = when {
                                allCleared -> R.string.msg_cloned_app_removed_success
                                removedTarget -> R.string.msg_profile_removed_more_remaining
                                else -> R.string.msg_cloned_app_remove_failed
                            }
                            Toast.makeText(appCtx, msgRes, Toast.LENGTH_LONG).show()
                            if (removedTarget) {
                                val currentState = homeViewModel.uiState.value
                                protectionRenderer?.render(currentState.protectionState, currentState.isApplying, force = true)
                            }
                        }
                    }
                }
            }
        }
        childFragmentManager.setFragmentResultListener(
            BatteryManualGuidanceHelper.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val appCtx = context?.applicationContext ?: return@setFragmentResultListener
            val isSupervised = BatteryManualGuidanceHelper.extractConfirmedSupervised(bundle)
            if (isSupervised != null) {
                val fallbackIntent = BatteryExemptionHelper.buildScopedBatteryFallbackIntent(appCtx)
                if (fallbackIntent == null) {
                    Toast.makeText(appCtx, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
                    return@setFragmentResultListener
                }
                try {
                    batteryExemptionLauncher.launch(fallbackIntent)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Unable to launch scoped battery settings")
                    Toast.makeText(appCtx, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
                }
            } else {
                val cancelledSupervised = BatteryManualGuidanceHelper.extractIsSupervised(bundle)
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        BatteryManualGuidanceHelper.markAcknowledgedSafely(
                            appCtx,
                            isSupervised = cancelledSupervised
                        )
                    }
                    if (!isAdded || _binding == null) return@launch
                    val currentState = homeViewModel.uiState.value
                    protectionRenderer?.render(currentState.protectionState, currentState.isApplying, force = true)
                }
            }
        }
        childFragmentManager.setFragmentResultListener(
            NetworkManualGuidanceHelper.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val useDataSaverRouter = NetworkManualGuidanceHelper.extractConfirmedUseDataSaverRouter(bundle)
                ?: return@setFragmentResultListener
            val ctx = context ?: return@setFragmentResultListener
            val opened = if (useDataSaverRouter) {
                OemNetworkSettingsRouter.openDataSaverOrAppSettings(ctx)
            } else {
                OemNetworkSettingsRouter.openOemFirewallOrAppSettings(ctx)
            }
            if (!opened && isAdded) {
                Toast.makeText(ctx.applicationContext, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val forceRefresh = wasStopped
        wasStopped = false
        homeViewModel.refreshProtectionState(isEnforcing = false, force = forceRefresh)
        homeViewModel.refreshScreenTimeSummary()
        homeViewModel.refreshDhikrSummary()
        homeViewModel.tickNap()
        context?.applicationContext?.let { appCtx ->
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                PreOtaVpnSafeShutdownCoordinator.restoreIfStaleTimeoutElapsed(appCtx)
                val activeIssue = AppNetworkHealthMonitor.state.value.activeIssue
                if (activeIssue == NetworkHealthIssue.POST_UPDATE_UID_LOCKOUT ||
                    activeIssue == NetworkHealthIssue.OEM_FIREWALL_BLOCKED ||
                    activeIssue == NetworkHealthIssue.EXTERNAL_VPN_CONFLICT
                ) {
                    AppConnectivityProbe.probeAndUpdateHealth(appCtx)
                }
                AppNetworkHealthMonitor.evaluate(appCtx)
            }
        }
        val currentState = homeViewModel.uiState.value
        lastBannerProtectionState = currentState.protectionState
        updateSmartBanners()
        protectionRenderer?.render(currentState.protectionState, currentState.isApplying, force = true)
    }

    override fun onStop() {
        wasStopped = true
        super.onStop()
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    homeViewModel.uiState.collect { state -> render(state) }
                }
                launch {
                    combine(AppNetworkHealthMonitor.state, WifiRecoveryNotice.incident) { health, incident ->
                        health to incident
                    }.collect { (health, incident) ->
                        networkHealthRenderer?.render(health, incident)
                    }
                }
                launch {
                    homeViewModel.homeScreenTimeState.collect { screenTimeViewBinder?.render(it) }
                }
                launch {
                    notificationRepo.importantUnreadCountFlow.collect { count ->
                        if (count > 0) {
                            binding.tvNotificationBadge.visibility = View.VISIBLE
                            binding.tvNotificationBadge.text = HisnNumberFormatter.formatBadgeCount(
                                binding.root.context,
                                count
                            )
                        } else {
                            binding.tvNotificationBadge.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    private fun render(state: HomeUiState) {
        if (_binding == null) return
        val plusUi = state.plusHomePresentation
        binding.tvHomePlusRibbon.isVisible = plusUi.showRibbon
        binding.tvHeaderAyah.text = plusUi.customPledge ?: getString(R.string.header_subtitle_slogan)
        val promptState = state.homePlusPromptState
        val showPromoCard = promptState != HomePlusPromptState.HIDDEN
        binding.homeCards.cardHomePlusPromo.isVisible = showPromoCard
        if (showPromoCard) {
            if (state.isPlusTrialEligible) {
                binding.homeCards.tvHomePlusPromoTitle.setText(R.string.plus_home_card_title_trial)
                binding.homeCards.tvHomePlusPromoDesc.setText(R.string.plus_home_card_desc_trial)
                binding.homeCards.btnExploreHomePlus.setText(R.string.plus_home_card_cta_trial)
            } else {
                binding.homeCards.tvHomePlusPromoTitle.setText(R.string.plus_home_card_title)
                val descRes = if (promptState == HomePlusPromptState.SHOW_FRIDAY) {
                    R.string.plus_home_card_desc_friday
                } else {
                    R.string.plus_home_card_desc_initial
                }
                binding.homeCards.tvHomePlusPromoDesc.setText(descRes)
                binding.homeCards.btnExploreHomePlus.setText(R.string.plus_home_card_cta)
            }
        }
        protectionRenderer?.render(state.protectionState, state.isApplying)
        protectionRenderer?.applyHeroStyle(plusUi.heroStyle)
        fortressesViewBinder?.render(state)
        val dhikr = state.dhikrSummary
        binding.homeCards.cardHomeWaqfaDhikr.isVisible = dhikr.isVisible
        if (dhikr.isVisible) {
            val ctx = binding.root.context
            binding.homeCards.tvHomeDhikrTodayValue.text = HisnNumberFormatter.formatInteger(ctx, dhikr.todayCount)
            binding.homeCards.tvHomeDhikrTotalValue.text = HisnNumberFormatter.formatInteger(ctx, dhikr.totalCount)
            binding.homeCards.cardHomeWaqfaDhikr.contentDescription = HisnNumberFormatter.localizeDigits(
                ctx,
                getString(
                    R.string.home_dhikr_card_cd,
                    dhikr.todayCount,
                    dhikr.totalCount
                )
            )
        }
        if (lastBannerProtectionState != state.protectionState) {
            lastBannerProtectionState = state.protectionState
            updateSmartBanners()
        }
    }

    private fun setupListeners() {
        binding.homeCards.wifiNotice.reportButton.setOnClickListener { button ->
            val appContext = button.context.applicationContext
            button.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val file = withContext(Dispatchers.IO) {
                        AiTelemetryReporter.exportReportToFile(appContext)
                    }
                    if (isAdded && isResumed) {
                        startActivity(AiTelemetryReporter.createShareFileIntent(appContext, file))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Could not share network diagnostic report")
                    if (isAdded && _binding != null && activity?.isFinishing != true && activity?.isDestroyed != true) {
                        Toast.makeText(appContext, R.string.error_share_report_failed, Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    if (isAdded && _binding != null && activity?.isFinishing != true && activity?.isDestroyed != true) {
                        button.isEnabled = true
                    }
                }
            }
        }
        binding.btnAppGuide.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastGuideClickTime < 500L) return@setOnClickListener
            lastGuideClickTime = now
            val ctx = context ?: return@setOnClickListener
            if (!isAdded || activity?.isFinishing == true || activity?.isDestroyed == true) return@setOnClickListener
            try {
                startActivity(Intent(ctx, AppGuideActivity::class.java))
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Unable to launch AppGuideActivity")
            }
        }

        binding.btnNotificationBell.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastBellClickTime < 500L) return@setOnClickListener
            lastBellClickTime = now
            val ctx = context ?: return@setOnClickListener
            if (!isAdded || activity?.isFinishing == true || activity?.isDestroyed == true) return@setOnClickListener
            try {
                startActivity(Intent(ctx, NotificationCenterActivity::class.java))
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Unable to launch NotificationCenterActivity")
            }
        }

        binding.homeCards.cardHomeWaqfaDhikr.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastDhikrCardClickTime < 500L) return@setOnClickListener
            lastDhikrCardClickTime = now
            val ctx = context ?: return@setOnClickListener
            if (!isAdded || activity?.isFinishing == true || activity?.isDestroyed == true) return@setOnClickListener
            HisnHaptics.toggle(it)
            try {
                startActivity(Intent(ctx, WaqfaSettingsActivity::class.java))
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Unable to launch WaqfaSettingsActivity")
            }
        }

        binding.tvHomePlusRibbon.setOnClickListener {
            openHisnPlus()
        }

        binding.homeCards.cardHomePlusPromo.setOnClickListener {
            openHisnPlus()
        }

        binding.homeCards.btnExploreHomePlus.setOnClickListener {
            openHisnPlus()
        }

        binding.homeCards.btnDismissHomePlusPromo.setOnClickListener {
            HisnHaptics.toggle(it)
            homeViewModel.dismissHomePlusPrompt()
        }

        binding.layoutHeroShield.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastShieldClickTime >= 600L) {
                lastShieldClickTime = now
                context?.let { ctx -> ActiveShieldsBottomSheet.show(ctx) }
            }
        }

        binding.homeCards.btnEnforceNow.setOnClickListener { handleEnforceClick() }

        binding.homeCards.btnGrantUsageAccess.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Unable to open Usage Access Settings")
                Toast.makeText(ctx.applicationContext, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
            }
        }

        binding.homeCards.btnCompleteA11ySetup.setOnClickListener {
            if (a11yClickJob?.isActive == true) return@setOnClickListener
            val ctx = context ?: return@setOnClickListener
            if (!isAdded) return@setOnClickListener
            val appCtx = ctx.applicationContext ?: ctx
            a11yBannerJob?.cancel()
            binding.homeCards.btnCompleteA11ySetup.isEnabled = false
            a11yClickJob = viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val (outcome, policy) = withContext(Dispatchers.IO) {
                        val currentPolicy = try {
                            PolicyRepository.getInstance(appCtx).getCurrentPolicy()
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Failed reading current policy on A11y banner click")
                            null
                        }
                        val result = AccessibilityActivationGate.ensureActivatedOrRequireManual(
                            context = appCtx,
                            policy = currentPolicy,
                            allowDirectEnableWhenPolicyNotRequired = false,
                            source = "home_banner_click"
                        )
                        result to currentPolicy
                    }
                    if (!isAdded || _binding == null) return@launch
                    when (outcome) {
                        AccessibilityActivationOutcome.ENABLED_SILENTLY -> {
                            binding.homeCards.cardA11yRequired.visibility = View.GONE
                            Toast.makeText(
                                appCtx,
                                R.string.a11y_onboarding_enabled_success_toast,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        AccessibilityActivationOutcome.ALREADY_PROTECTED,
                        AccessibilityActivationOutcome.NOT_REQUIRED,
                        AccessibilityActivationOutcome.CLOAKED -> {
                            binding.homeCards.cardA11yRequired.visibility = View.GONE
                        }
                        AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION -> {
                            if (parentFragmentManager.isStateSaved) return@launch
                            val reasons = policy?.let { AccessibilityPolicyCoordinator.getRequiredReasons(it) } ?: emptySet()
                            val isSupervised = policy?.isSupervised == true
                            val reason = AccessibilityOnboardingBottomSheet.reasonFromSet(
                                reasons,
                                isFromGuardian = isSupervised
                            )
                            AccessibilityOnboardingBottomSheet.showIfNotShowing(
                                fragmentManager = parentFragmentManager,
                                reason = reason,
                                isFromGuardian = isSupervised
                            )
                        }
                    }
                } finally {
                    a11yClickJob = null
                    if (isAdded && _binding != null) {
                        binding.homeCards.btnCompleteA11ySetup.isEnabled = true
                    }
                }
            }
        }
    }

    private fun openHisnPlus() {
        val ctx = context ?: return
        if (!isAdded || activity?.isFinishing == true || activity?.isDestroyed == true) return
        startActivity(Intent(ctx, HisnPlusActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
    }

    private fun handleEnforceClick() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastEnforceClickTime < 1000L) return
        lastEnforceClickTime = now

        val ctx = context ?: return
        if (!ProtectionEngine.isDeviceOwner(ctx)) {
            launchProvisioningWizard()
            return
        }

        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val needsManualConsent = withContext(Dispatchers.IO) {
                CurfewVpnDnsBridge.needsManualEmergencyVpnConsent(appCtx)
            }
            if (!isAdded || _binding == null) return@launch
            if (needsManualConsent) {
                val uiCtx = context ?: return@launch
                val shouldWaitForConsent = try {
                    val prepareIntent = VpnService.prepare(uiCtx)
                    if (prepareIntent != null) {
                        vpnConsentLauncher.launch(prepareIntent)
                        true
                    } else {
                        false
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Unable to prepare or launch VpnService consent intent")
                    Toast.makeText(appCtx, R.string.toast_emergency_vpn_consent_denied, Toast.LENGTH_LONG).show()
                    true
                }
                if (shouldWaitForConsent) return@launch
            }

            homeViewModel.toggleProtection { success, errorMsg ->
                if (isAdded && _binding != null) {
                    val message = if (success) {
                        getString(R.string.toast_enforce_success, DnsShield.getEffectiveDnsHost(appCtx))
                    } else {
                        errorMsg ?: getString(R.string.status_need_enforce_desc)
                    }
                    Toast.makeText(appCtx, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchProvisioningWizard() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastProvisioningClickTime < 800L) return
        lastProvisioningClickTime = now
        val ctx = context ?: return
        startActivity(Intent(ctx, ProvisioningWizardActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
    }

    private fun updateSmartBanners() {
        checkAccessibilityBanner()
        checkUsageAccess()
    }

    private fun checkAccessibilityBanner() {
        if (a11yClickJob?.isActive == true) return
        val ctx = context ?: return
        val appCtx = ctx.applicationContext ?: ctx
        if (_binding == null) return
        a11yBannerJob?.cancel()
        a11yBannerJob = viewLifecycleOwner.lifecycleScope.launch {
            val (outcome, isSupervised, isSilentEligible) = withContext(Dispatchers.IO) {
                if (SafeDpmGateway.isDeviceOwnerOrNull(appCtx) == false) {
                    return@withContext Triple(AccessibilityActivationOutcome.NOT_REQUIRED, false, false)
                }
                val policy = try {
                    PolicyRepository.getInstance(appCtx).getCurrentPolicy()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading current policy for A11y banner check")
                    null
                } ?: return@withContext Triple(AccessibilityActivationOutcome.NOT_REQUIRED, false, false)
                val result = AccessibilityActivationGate.ensureActivatedOrRequireManual(
                    context = appCtx,
                    policy = policy,
                    allowDirectEnableWhenPolicyNotRequired = false,
                    source = "home_banner_check",
                    recordFallbackTelemetry = false
                )
                val silentEligible = !policy.isSupervised && SilentActivationEligibility.isEligible(appCtx)
                Triple(result, policy.isSupervised, silentEligible)
            }
            val b = _binding ?: return@launch
            if (!isAdded) return@launch
            if (outcome == AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION) {
                when {
                    isSupervised -> {
                        b.homeCards.tvA11yRequiredTitle.setText(R.string.home_a11y_required_title_guardian)
                        b.homeCards.tvA11yRequiredDesc.setText(R.string.home_a11y_required_desc_guardian)
                        b.homeCards.btnCompleteA11ySetup.setText(R.string.home_a11y_required_btn)
                    }
                    isSilentEligible -> {
                        b.homeCards.tvA11yRequiredTitle.setText(R.string.home_a11y_silent_upgrade_title)
                        b.homeCards.tvA11yRequiredDesc.setText(R.string.home_a11y_silent_upgrade_desc)
                        b.homeCards.btnCompleteA11ySetup.setText(R.string.home_a11y_silent_upgrade_btn)
                    }
                    else -> {
                        b.homeCards.tvA11yRequiredTitle.setText(R.string.home_a11y_required_title)
                        b.homeCards.tvA11yRequiredDesc.setText(R.string.home_a11y_required_desc)
                        b.homeCards.btnCompleteA11ySetup.setText(R.string.home_a11y_required_btn)
                    }
                }
                b.homeCards.cardA11yRequired.visibility = View.VISIBLE
            } else {
                b.homeCards.cardA11yRequired.visibility = View.GONE
            }
        }
    }

    private fun checkUsageAccess() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext ?: ctx
        if (_binding == null) return
        usageAccessJob?.cancel()
        usageAccessJob = viewLifecycleOwner.lifecycleScope.launch {
            val shouldShow = withContext(Dispatchers.IO) {
                if (SafeDpmGateway.isDeviceOwnerOrNull(appCtx) == false) return@withContext false
                val policy = runCatching {
                    PolicyRepository.getInstance(appCtx).getCurrentPolicy()
                }.getOrNull() ?: return@withContext false
                val isA11yActive = AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(appCtx)
                val isUsageRequired = AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive)
                if (!isUsageRequired) return@withContext false
                !CurfewForegroundWatcher.hasUsageStatsPermission(appCtx)
            }
            val b = _binding ?: return@launch
            if (!isAdded) return@launch
            b.homeCards.btnGrantUsageAccess.visibility = if (shouldShow) View.VISIBLE else View.GONE
        }
    }

    private fun openSecondaryProfileResolutionDialog() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNoticeClickTime < 1000L) return
        lastNoticeClickTime = now
        if (!isAdded || view == null) return
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            if (!ProtectionEngine.isDeviceOwner(appCtx)) return@launch
            val secondaries = SecondaryProfileDetector.getSecondaryProfiles(appCtx)
            withContext(Dispatchers.Main) {
                val uiCtx = context ?: return@withContext
                if (!isAdded || _binding == null || activity?.isFinishing == true || activity?.isDestroyed == true) {
                    return@withContext
                }
                if (secondaries.isNotEmpty()) {
                    showSelectiveProfileResolutionDialog(uiCtx, secondaries)
                } else {
                    runCatching {
                        startActivity(SecondaryProfileDetector.resolveCloneSettingsIntent(uiCtx))
                    }.onFailure { e ->
                        Timber.tag(TAG).w(e, "Unable to open secondary profile settings fallback")
                        Toast.makeText(appCtx, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showSelectiveProfileResolutionDialog(
        ctx: Context,
        secondaries: List<SecondaryProfileDetector.UnaffiliatedProfileInfo>
    ) {
        if (secondaries.isEmpty()) return
        // dev's rotation-safe DialogFragment; results are handled by setupFragmentResultListeners().
        childFragmentManager.showSafely(SecondaryProfileResolutionDialogFragment.TAG_SELECT) {
            SecondaryProfileResolutionDialogFragment.newSelectionInstance(secondaries)
        }
    }

    private fun handleFixBatteryClick() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBatteryFixClickTime < 800L) return
        lastBatteryFixClickTime = now
        if (batteryExemptionResultJob?.isActive == true) return

        val ctx = context ?: return
        val act = activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        val appCtx = ctx.applicationContext ?: ctx
        batteryExemptionResultJob = viewLifecycleOwner.lifecycleScope.launch {
            val isExempt = withContext(Dispatchers.IO) {
                val exempt = BatteryExemptionHelper.isIgnoringBatteryOptimizations(appCtx)
                if (exempt) BatteryManualGuidanceHelper.clearSuppressionSafely(appCtx)
                exempt
            }
            if (!isAdded || _binding == null) return@launch
            if (isExempt) {
                val currentState = homeViewModel.uiState.value
                protectionRenderer?.render(currentState.protectionState, currentState.isApplying, force = true)
                return@launch
            }
            val currentAct = activity
            if (currentAct != null && (currentAct.isFinishing || currentAct.isDestroyed)) return@launch
            BatteryExemptionHelper.launchExemptionOverride?.let { override ->
                if (currentAct != null && !override(currentAct)) {
                    showManualGuidanceAfterPolicyCheck(appCtx)
                }
                return@launch
            }
            if (BatteryExemptionHelper.isAggressiveOemRom()) {
                showManualGuidanceAfterPolicyCheck(appCtx)
                return@launch
            }
            val intent = BatteryExemptionHelper.buildExemptionIntent(appCtx)
            if (intent == null) {
                showManualGuidanceAfterPolicyCheck(appCtx)
                return@launch
            }
            try {
                batteryExemptionLauncher.launch(intent)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "batteryExemptionLauncher failed; showing manual battery guidance")
                showManualGuidanceAfterPolicyCheck(appCtx)
            }
        }
    }

    private suspend fun showManualGuidanceAfterPolicyCheck(appCtx: Context) {
        if (!isAdded || _binding == null || view == null) return
        val isSupervised = withContext(Dispatchers.IO) {
            BatteryManualGuidanceHelper.readIsSupervisedSafely(appCtx)
        }
        if (isAdded && _binding != null && !childFragmentManager.isStateSaved) {
            BatteryManualGuidanceHelper.show(this@HomeFragment, isSupervised)
        }
    }

    override fun onDestroyView() {
        batteryExemptionResultJob?.cancel()
        batteryExemptionResultJob = null
        a11yBannerJob?.cancel()
        a11yBannerJob = null
        a11yClickJob?.cancel()
        a11yClickJob = null
        usageAccessJob?.cancel()
        usageAccessJob = null
        lastBannerProtectionState = null
        protectionRenderer?.cancel()
        protectionRenderer = null
        networkHealthRenderer = null
        fortressesViewBinder?.dismiss()
        fortressesViewBinder = null
        screenTimeViewBinder = null
        headerScrollEffect?.detach()
        headerScrollEffect = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val TAG = "HomeFragment"
    }
}
