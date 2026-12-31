package com.drmohammed.antiporn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.MessageQueue
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import kotlinx.coroutines.launch
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.banking.BankingShortcutHelper
import com.drmohammed.antiporn.core.device.LowRamDeviceProfile
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.notification.router.NotificationActionRouter
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.ActivityMainBinding
import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.drmohammed.antiporn.ota.repository.OtaRepository
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.CrashLoopGuard
import com.drmohammed.antiporn.ui.ProtectionUiState
import com.drmohammed.antiporn.assistant.ui.AssistantFragment
import com.drmohammed.antiporn.ui.accountability.AccountabilityFragment
import com.drmohammed.antiporn.ui.control.SelfControlFragment
import com.drmohammed.antiporn.ui.home.HomeFragment
import com.drmohammed.antiporn.ui.main.MainNavigationController
import com.drmohammed.antiporn.ui.main.MainViewModel
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.data.PlusEntitlementStore
import com.drmohammed.antiporn.plus.domain.PlusAppLockCoordinator
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.domain.PlusThemeApplier
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.ui.PlusWelcomeBottomSheet
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.settings.SettingsFragment
import com.drmohammed.antiporn.ui.splash.SplashAnimationController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Main application dashboard activity hosting the Material 3 Bottom Navigation Hub.
 * Coordinates system services and manages the 5 primary tabs via ViewPager2:
 * 1. Home (Hero Shield & 1-Hour Nap)
 * 2. Assistant (Hisn AI Assistant)
 * 3. Self Control (Policies, Curfew, Restrictions)
 * 4. Accountability (Partner Hub & Pairing)
 * 5. Settings (AI Detection, OTA Updates, Google Account)
 */
class MainActivity : AppCompatActivity(),
    HomeFragment.HomeActionListener,
    SettingsFragment.SettingsActionListener,
    AccountabilityFragment.AccountabilityNavigationListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var viewPager: ViewPager2
    private var navigationController: MainNavigationController? = null
    private val mainViewModel: MainViewModel by viewModel()
    private val plusEntitlementManager: PlusEntitlementManager by inject()
    private val plusAppearanceStore: PlusAppearanceStore by inject()
    private val plusAppLockCoordinator: PlusAppLockCoordinator by inject()
    private var appliedBackdropThemeId: com.drmohammed.antiporn.plus.model.PlusThemeId? = null
    private var hasRequestedThemeRecreate: Boolean = false
    private var hasAppliedInitialBackdropVeil = false

    private var splashController: SplashAnimationController? = null
    private var pendingOffscreenPageLimitRestore: Boolean = false
    private var offscreenPageLimitIdleHandler: MessageQueue.IdleHandler? = null
    private var offscreenPageLimitFallbackRunnable: Runnable? = null
    private var resumeSyncJob: kotlinx.coroutines.Job? = null
    private var colorOsGuidanceJob: kotlinx.coroutines.Job? = null
    private var startupHealthJob: kotlinx.coroutines.Job? = null
    @Volatile
    private var hasMarkedStartupHealthy: Boolean = false
    private var aiToggleJob: kotlinx.coroutines.Job? = null
    private var colorOsGuidanceDialog: androidx.appcompat.app.AlertDialog? = null
    private var lastAiToggleMs = 0L
    private var hasShownOtaPrompt = false
    private var hasLaunchedPendingOtaAction = false
    private var hasShownColorOsGuidance = false
    private var lastLaunchedActionIntent: Intent? = null

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (viewPager.currentItem != 0) {
                viewPager.setCurrentItem(0, true) // Smooth scroll back to Home tab
            }
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (isFinishing || isDestroyed) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenAiProjectionService::class.java).apply {
                action = ScreenAiProjectionService.ACTION_START
                putExtra(ScreenAiProjectionService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenAiProjectionService.EXTRA_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            Toast.makeText(this, R.string.ai_permission_denied, Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                revertScreenAiPolicyToDisabled()
                if (isFinishing || isDestroyed) return@launch
                refreshSettingsAiUi()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        navigationController?.takeIf { it.hasNavigationControl }?.let { controller ->
            outState.putInt(MainNavigationController.KEY_SELECTED_TAB, controller.currentSelectedTabId)
        }
        outState.putBoolean(KEY_HAS_SHOWN_OTA_PROMPT, hasShownOtaPrompt)
        outState.putBoolean(KEY_HAS_LAUNCHED_PENDING_OTA_ACTION, hasLaunchedPendingOtaAction)
        outState.putBoolean(KEY_HAS_SHOWN_COLOROS_GUIDANCE, hasShownColorOsGuidance)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        com.drmohammed.antiporn.plus.domain.PlusThemeApplier.applyAfterSplash(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        hasShownOtaPrompt = savedInstanceState?.getBoolean(KEY_HAS_SHOWN_OTA_PROMPT, false) ?: false
        hasLaunchedPendingOtaAction = savedInstanceState?.getBoolean(KEY_HAS_LAUNCHED_PENDING_OTA_ACTION, false) ?: false
        hasShownColorOsGuidance = savedInstanceState?.getBoolean(KEY_HAS_SHOWN_COLOROS_GUIDANCE, false) ?: false
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        viewPager = binding.viewPagerMain
        val navController = MainNavigationController(
            activity = this,
            binding = binding,
            viewPager = viewPager,
            mainViewModel = mainViewModel,
            backPressedCallback = backPressedCallback
        )
        if (!navController.hasNavigationControl) {
            throw IllegalStateException("Navigation control missing from activity_main layout")
        }
        navigationController = navController
        navController.applyWindowInsets()

        val isLowRam = LowRamDeviceProfile.isLowRamTier(this)
        viewPager.adapter = MainPagerAdapter(this)
        viewPager.offscreenPageLimit = ViewPager2.OFFSCREEN_PAGE_LIMIT_DEFAULT
        pendingOffscreenPageLimitRestore = !isLowRam
        viewPager.isUserInputEnabled = true

        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        supportFragmentManager.setFragmentResultListener(REQ_OTA_UPDATE_CONFIRM, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                val infoJson = bundle.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD)
                    ?.getString(KEY_OTA_INFO_JSON)
                    ?: return@setFragmentResultListener
                val info = runCatching { OtaVersionInfo.fromJson(infoJson) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed parsing OTA info JSON from dialog payload") }
                    .getOrNull()
                    ?: return@setFragmentResultListener
                val otaRepo = OtaRepository.getInstance(applicationContext)
                lifecycleScope.launch {
                    otaRepo.downloadAndInstall(applicationContext, info, showNotification = true)
                }
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_VISION_AI_A11Y, this) { _, bundle ->
            when (bundle.getString(AccessibilityOnboardingBottomSheet.RESULT_ACTION)) {
                AccessibilityOnboardingBottomSheet.RESULT_UPGRADED -> {
                    HisnAccessibilityService.instance?.syncStandaloneAiState(true)
                    refreshSettingsAiUi()
                }
                AccessibilityOnboardingBottomSheet.RESULT_MEDIA_PROJECTION_FALLBACK -> {
                    lifecycleScope.launch {
                        if (!isFinishing && !isDestroyed) {
                            launchMediaProjectionFlow()
                        }
                    }
                }
                else -> {
                    lifecycleScope.launch {
                        val isA11yActive = withContext(Dispatchers.IO) {
                            HisnAccessibilityService.instance != null &&
                                AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(applicationContext)
                        }
                        if (!isA11yActive && !isFinishing && !isDestroyed) {
                            revertScreenAiPolicyToDisabled()
                            if (!isFinishing && !isDestroyed) {
                                refreshSettingsAiUi()
                            }
                        }
                    }
                }
            }
        }

        navigationController?.setup(savedInstanceState)
        val initialBackdrop = PlusThemeApplier.resolveBackdropStyle(
            plusEntitlementManager.isPlusActiveNow(),
            plusAppearanceStore.currentPrefs().backdropStyleId
        )
        applyBottomNavDockScrim(initialBackdrop)
        observeThemeBackdrop()
        handleIntentNavigation(intent)
        setupOtaTracking()
        observePolicyForRecentsExclusion()
        lifecycleScope.launch(Dispatchers.IO) {
            BankingShortcutHelper.migrateLegacyPinnedShortcuts(applicationContext)
        }

        val isPlusActiveNow = plusEntitlementManager.isPlusActiveNow()
        val currentAppearancePrefs = plusAppearanceStore.currentPrefs()
        val isLauncherLaunch = intent?.action == Intent.ACTION_MAIN
        val isAppLockPending = plusAppLockCoordinator.isUnlockCurrentlyRequired(javaClass.name)
        splashController = SplashAnimationController(this).apply {
            showIfColdBoot(
                isLowRam = isLowRam,
                isPlusActive = isPlusActiveNow,
                activeIconId = currentAppearancePrefs.iconId,
                activeThemeId = currentAppearancePrefs.themeId,
                isRestoredState = savedInstanceState != null,
                isLauncherLaunch = isLauncherLaunch,
                isAppLockPending = isAppLockPending,
                onComplete = {
                    restoreOffscreenPageLimitIfNeeded()
                }
            )
        }
    }

    private class MainPagerAdapter(activity: AppCompatActivity) : FragmentStateAdapter(activity) {
        override fun getItemCount(): Int = 5

        override fun createFragment(position: Int): Fragment {
            return when (position) {
                0 -> HomeFragment()
                1 -> AssistantFragment()
                2 -> SelfControlFragment()
                3 -> AccountabilityFragment()
                4 -> SettingsFragment()
                else -> throw IllegalArgumentException("Invalid pager position: $position")
            }
        }
    }

    private fun positionToMenuId(position: Int): Int = MainViewModel.positionToMenuId(position)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentNavigation(intent)
    }

    private fun handleIntentNavigation(intent: Intent?) {
        if (intent == null) return
        if (intent.hasExtra(NotificationActionRouter.EXTRA_NAVIGATE_TAB)) {
            val tabPos = intent.getIntExtra(NotificationActionRouter.EXTRA_NAVIGATE_TAB, 0)
            intent.removeExtra(NotificationActionRouter.EXTRA_NAVIGATE_TAB)
            val menuId = positionToMenuId(tabPos)
            navigateToTab(menuId)
        }
        if (intent.hasExtra("EXTRA_REQUEST_AI_TOGGLE")) {
            val requested = intent.getBooleanExtra("EXTRA_REQUEST_AI_TOGGLE", false)
            val token = intent.getStringExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN)
            intent.removeExtra("EXTRA_REQUEST_AI_TOGGLE")
            if (requested) {
                if (BankingShortcutHelper.isValidLaunchToken(applicationContext, token)) {
                    onToggleAiRequested(true)
                } else {
                    Timber.tag(TAG).e("Rejected unauthorized EXTRA_REQUEST_AI_TOGGLE intent: invalid or missing launch token")
                }
            }
        }
        if (intent.hasExtra(EXTRA_OPEN_A11Y_ONBOARDING_REASON)) {
            val reason = intent.getStringExtra(EXTRA_OPEN_A11Y_ONBOARDING_REASON)
                ?: AccessibilityOnboardingBottomSheet.REASON_GENERAL
            val isGuardian = intent.getBooleanExtra(EXTRA_OPEN_A11Y_IS_GUARDIAN, false)
            val token = intent.getStringExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN)
            intent.removeExtra(EXTRA_OPEN_A11Y_ONBOARDING_REASON)
            intent.removeExtra(EXTRA_OPEN_A11Y_IS_GUARDIAN)
            if (!BankingShortcutHelper.isValidLaunchToken(applicationContext, token)) {
                Timber.tag(TAG).e("Rejected unauthorized EXTRA_OPEN_A11Y_ONBOARDING_REASON intent: invalid or missing launch token")
            } else if (supportFragmentManager.isStateSaved) {
                lifecycleScope.launch {
                    lifecycle.withStarted {
                        AccessibilityOnboardingBottomSheet.showIfNotShowing(
                            fragmentManager = supportFragmentManager,
                            reason = reason,
                            isFromGuardian = isGuardian
                        )
                    }
                }
            } else {
                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                    fragmentManager = supportFragmentManager,
                    reason = reason,
                    isFromGuardian = isGuardian
                )
            }
        }
        if (intent.hasExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN)) {
            intent.removeExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN)
        }
    }

    fun navigateToTab(tabId: Int) {
        navigationController?.navigateToTab(tabId)
    }

    override fun onNavigateToSelfControl() {
        navigateToTab(R.id.nav_self_control)
    }

    @Volatile
    private var lastPendingPlusRefreshElapsedMs = -10_000L
    @Volatile
    private var lastShownWelcomeKey: String? = null

    override fun onResume() {
        super.onResume()
        if (!hasMarkedStartupHealthy) {
            startupHealthJob?.cancel()
            startupHealthJob = lifecycleScope.launch(Dispatchers.IO) {
                delay(5_000L)
                CrashLoopGuard.markStartupHealthy(applicationContext.filesDir)
                hasMarkedStartupHealthy = true
            }
        }
        val isLockedAtResume = plusAppLockCoordinator.isUnlockCurrentlyRequired(javaClass.name)
        resumeSyncJob?.cancel()
        resumeSyncJob = lifecycleScope.launch(Dispatchers.IO) {
            val appCtx = applicationContext
            val isDeviceOwner = ProtectionEngine.isDeviceOwner(appCtx)
            if (isDeviceOwner) {
                PolicyRepository.getInstance(appCtx).retryPendingGuardianTeardownIfNeeded()
                val stillDeviceOwner = ProtectionEngine.isDeviceOwner(appCtx)
                val currentPolicy = PolicyRepository.getInstance(appCtx).getCurrentPolicy()
                val excludeFromRecents = com.drmohammed.antiporn.core.util.RecentsExclusionController
                    .shouldExcludeFromRecents(
                        isDeviceOwner = stillDeviceOwner,
                        isTeardownInProgress = com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress,
                        isBackgroundKeepAliveEnabled = currentPolicy.isBackgroundKeepAliveEnabled,
                        isRecentsLockGuardEnabled = currentPolicy.isRecentsLockGuardEnabled
                    )
                CurfewScheduler.scheduleNextAlarms(appCtx)
                CurfewEnforcer.syncBlockStateAsync(appCtx)
                com.drmohammed.antiporn.core.util.RecentsExclusionController
                    .syncTaskExclusionOffMain(appCtx, excludeFromRecents)
                if (!isLockedAtResume) {
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed && stillDeviceOwner && !plusAppLockCoordinator.isUnlockCurrentlyRequired(javaClass.name)) {
                            BatteryExemptionHelper.consumePendingRemotePromptIfNeeded(this@MainActivity)
                            checkAndShowColorOsOStopGuidanceIfNeeded()
                        }
                    }
                }
                if (!stillDeviceOwner) {
                    com.drmohammed.antiporn.core.engine.DeviceOwnerTeardownManager
                        .flushPendingCloudTeardownAckIfNeeded(appCtx)
                } else {
                    if (!ProtectionEngine.isSystemFullyProtected(appCtx)) {
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                triggerEnforcement(showToast = false)
                            }
                        }
                    } else if (!com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                        com.drmohammed.antiporn.watchdog.WatchdogOrchestrator.ensureActive(appCtx)
                    }
                    // Dispatch lightweight local housekeeping immediately (each manages its own async scope)
                    // so a quick onPause() during the low-RAM UI-stagger delay cannot skip reconciliation/healing.
                    com.drmohammed.antiporn.data.repository.ApprovalRepository.getInstance(appCtx).syncZeroTrustBaselineAndReconcileAsync()
                    com.drmohammed.antiporn.core.engine.SystemAppsHealingManager.healPreInstalledStoresAsync(appCtx)
                }
            } else {
                com.drmohammed.antiporn.core.util.RecentsExclusionController
                    .syncTaskExclusionOffMain(appCtx, false)
                com.drmohammed.antiporn.core.engine.DeviceOwnerTeardownManager
                    .flushPendingCloudTeardownAckIfNeeded(appCtx)
            }
            if (LowRamDeviceProfile.isLowRamTier(appCtx)) {
                delay(LOW_RAM_HOUSEKEEPING_DELAY_MS)
            }
            AppInventoryManager.getInstance(appCtx).syncInventoryToCloudAsync()
            if (!isLockedAtResume && !plusAppLockCoordinator.isUnlockCurrentlyRequired(javaClass.name)) {
                syncPendingPlusAndWelcomeIfNeeded()
            }
        }
    }

    private suspend fun syncPendingPlusAndWelcomeIfNeeded() {
        val manager = plusEntitlementManager
        if (manager.hasPendingPaymentRequest()) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastPendingPlusRefreshElapsedMs >= 10_000L) {
                try {
                    manager.refreshFromServer(force = false)
                    lastPendingPlusRefreshElapsedMs = android.os.SystemClock.elapsedRealtime()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Exception) {
                    lastPendingPlusRefreshElapsedMs = android.os.SystemClock.elapsedRealtime()
                    Timber.tag(TAG).d(t, "Background pending Plus refresh skipped")
                }
            }
        }
        val unwelcomed = manager.getUnwelcomedActivation() ?: return
        val welcomeKey = PlusEntitlementStore.activationWelcomeKey(
            unwelcomed.payload.licenseId,
            unwelcomed.payload.epoch
        )
        var shown = false
        withContext(Dispatchers.Main) {
            if (lastShownWelcomeKey != welcomeKey &&
                !isFinishing && !isDestroyed && !supportFragmentManager.isStateSaved
            ) {
                shown = supportFragmentManager.showSafely(PlusWelcomeBottomSheet.TAG) {
                    PlusWelcomeBottomSheet.newInstance(unwelcomed.daysRemaining)
                }
                if (shown) {
                    lastShownWelcomeKey = welcomeKey
                }
            }
        }
        if (shown) {
            val persisted = manager.markActivationWelcomed(
                unwelcomed.payload.licenseId,
                unwelcomed.payload.epoch
            )
            if (!persisted && lastShownWelcomeKey == welcomeKey) {
                lastShownWelcomeKey = null
            }
        }
    }

    private fun observeThemeBackdrop() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        plusAppearanceStore.prefsFlow,
                        plusEntitlementManager.snapshot
                    ) { prefs, account ->
                        val effectiveTheme = PlusThemeApplier.resolveTheme(account.isPlusActive, prefs.themeId)
                        val effectiveBackdrop = PlusThemeApplier.resolveBackdropStyle(account.isPlusActive, prefs.backdropStyleId)
                        effectiveTheme to effectiveBackdrop
                    }.collectLatest { (effectiveTheme, effectiveBackdrop) ->
                        val initialTheme = appliedBackdropThemeId
                        if (initialTheme == null) {
                            appliedBackdropThemeId = effectiveTheme
                        } else if (effectiveTheme != initialTheme) {
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                !isFinishing && !isDestroyed && !hasRequestedThemeRecreate
                            ) {
                                hasRequestedThemeRecreate = true
                                recreate()
                            }
                            return@collectLatest
                        }
                        binding.themeBackdropMain.configure(
                            effectiveTheme,
                            effectiveBackdrop,
                            isWaqfaMode = false
                        )
                        applyBottomNavDockScrim(effectiveBackdrop)
                    }
                }
                launch {
                    combine(
                        mainViewModel.selectedTabPosition,
                        mainViewModel.isAssistantChatActive
                    ) { tabPos, isChatActive ->
                        PlusThemeApplier.resolveTabVeilMultiplier(tabPos, isChatActive)
                    }.collectLatest { veil ->
                        val animate = hasAppliedInitialBackdropVeil
                        hasAppliedInitialBackdropVeil = true
                        binding.themeBackdropMain.setVeilMultiplier(veil, animate = animate)
                    }
                }
            }
        }
    }

    private fun applyBottomNavDockScrim(backdropStyle: PlusBackdropStyleId) {
        val dock = binding.bottomNavDock ?: return
        if (dock.background == null) {
            dock.setBackgroundResource(R.drawable.bg_bottom_nav_scrim)
        }
        dock.background?.alpha = if (backdropStyle != PlusBackdropStyleId.OFF) 160 else 255
    }

    private fun observePolicyForRecentsExclusion() {
        val appCtx = applicationContext
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PolicyRepository.getInstance(appCtx).currentPolicyFlow.collectLatest { policy ->
                    if (!isFinishing && !isDestroyed) {
                        withContext(Dispatchers.IO) {
                            val isOwner = ProtectionEngine.isDeviceOwner(appCtx)
                            val exclude = com.drmohammed.antiporn.core.util.RecentsExclusionController
                                .shouldExcludeFromRecents(
                                    isDeviceOwner = isOwner,
                                    isTeardownInProgress = com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress,
                                    isBackgroundKeepAliveEnabled = policy.isBackgroundKeepAliveEnabled,
                                    isRecentsLockGuardEnabled = policy.isRecentsLockGuardEnabled
                                )
                            com.drmohammed.antiporn.core.util.RecentsExclusionController
                                .syncTaskExclusionOffMain(appCtx, exclude)
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        startupHealthJob?.cancel()
        startupHealthJob = null
        super.onPause()
        resumeSyncJob?.cancel()
        resumeSyncJob = null
        colorOsGuidanceJob?.cancel()
        colorOsGuidanceJob = null
        splashController?.cancel()
        splashController = null
        if (!plusAppLockCoordinator.isUnlockCurrentlyRequired(javaClass.name)) {
            restoreOffscreenPageLimitIfNeeded()
        }
    }

    private fun restoreOffscreenPageLimitIfNeeded() {
        if (!pendingOffscreenPageLimitRestore) return
        pendingOffscreenPageLimitRestore = false
        if (isFinishing || isDestroyed || !::viewPager.isInitialized) return

        cancelPendingOffscreenPageLimitRestore()

        val applyLimit = Runnable {
            cancelPendingOffscreenPageLimitRestore()
            if (!isFinishing && !isDestroyed && ::viewPager.isInitialized) {
                viewPager.offscreenPageLimit = 1
            }
        }
        val idleHandler = MessageQueue.IdleHandler {
            applyLimit.run()
            false
        }
        offscreenPageLimitFallbackRunnable = applyLimit
        offscreenPageLimitIdleHandler = idleHandler
        Looper.myQueue().addIdleHandler(idleHandler)
        viewPager.postDelayed(applyLimit, OFFSCREEN_PAGE_LIMIT_FALLBACK_DELAY_MS)
    }

    private fun cancelPendingOffscreenPageLimitRestore() {
        offscreenPageLimitIdleHandler?.let { handler ->
            Looper.myQueue().removeIdleHandler(handler)
        }
        offscreenPageLimitIdleHandler = null
        offscreenPageLimitFallbackRunnable?.let { runnable ->
            if (::viewPager.isInitialized) {
                viewPager.removeCallbacks(runnable)
            }
        }
        offscreenPageLimitFallbackRunnable = null
    }

    override fun onDestroy() {
        cancelPendingOffscreenPageLimitRestore()
        navigationController?.dispose()
        navigationController = null
        if (::viewPager.isInitialized) {
            viewPager.adapter = null
        }
        colorOsGuidanceDialog?.dismiss()
        colorOsGuidanceDialog = null
        colorOsGuidanceJob?.cancel()
        colorOsGuidanceJob = null
        aiToggleJob?.cancel()
        aiToggleJob = null
        splashController?.cancel()
        splashController = null
        super.onDestroy()
    }

    override fun onEnforceRequested() {
        triggerEnforcement(showToast = true)
    }

    override fun onToggleAiRequested(enable: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAiToggleMs < 1000L) return
        lastAiToggleMs = now

        val appCtx = applicationContext
        aiToggleJob?.cancel()
        aiToggleJob = lifecycleScope.launch {
            val (policyRepo, currentPolicy) = withContext(Dispatchers.IO) {
                val repo = PolicyRepository.getInstance(appCtx)
                repo to repo.getCurrentPolicy()
            }
            if (isFinishing || isDestroyed) return@launch

            val isResumingAlreadyEnabledPolicy = enable && currentPolicy.isScreenAiEnabledGlobally
            if (currentPolicy.isSupervised && !currentPolicy.isSelfControlAllowed && !isResumingAlreadyEnabledPolicy) {
                Toast.makeText(this@MainActivity, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
                refreshSettingsAiUi()
                return@launch
            }

            val updatedPolicy = currentPolicy.copy(
                isScreenAiEnabledGlobally = enable,
                screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
            )

            if (enable) {
                val savedPolicy = if (isResumingAlreadyEnabledPolicy) {
                    currentPolicy
                } else {
                    policyRepo.mergeAndSaveSelfPolicyPatch(requireDeviceOwner = false) { latest ->
                        latest.copy(
                            isScreenAiEnabledGlobally = true,
                            screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
                        )
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                if (savedPolicy == null) {
                    Toast.makeText(this@MainActivity, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
                    refreshSettingsAiUi()
                    return@launch
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val reconcileResult = withContext(Dispatchers.IO) {
                        if (AccessibilityPolicyCoordinator.isAccessibilityRequired(savedPolicy)) {
                            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                                .clearStandbyState(appCtx)
                        }
                        AccessibilityPolicyCoordinator.reconcile(appCtx, savedPolicy)
                    }
                    if (isFinishing || isDestroyed) return@launch
                    when (reconcileResult) {
                        is AccessibilityReconcileResult.AlreadyActive,
                        is AccessibilityReconcileResult.EnabledSilently -> {
                            if (ScreenAiProjectionService.isRunning) {
                                stopService(Intent(this@MainActivity, ScreenAiProjectionService::class.java))
                                withTimeoutOrNull(2_000L) {
                                    ScreenAiProjectionService.isRunningFlow.first { !it }
                                }
                            }
                            if (isFinishing || isDestroyed) return@launch
                            HisnAccessibilityService.instance?.syncStandaloneAiState(true)
                            refreshSettingsAiUi()
                            return@launch
                        }
                        else -> {
                            val isEligible = withContext(Dispatchers.IO) {
                                SilentActivationEligibility.isEligible(appCtx)
                            }
                            if (isFinishing || isDestroyed) return@launch
                            if (isEligible) {
                                val showSheet = {
                                    AccessibilityOnboardingBottomSheet.showIfNotShowing(
                                        fragmentManager = supportFragmentManager,
                                        reason = AccessibilityOnboardingBottomSheet.REASON_VISION_AI,
                                        allowDirectEnable = true,
                                        offerMediaProjectionFallback = true,
                                        requestKey = REQ_VISION_AI_A11Y
                                    )
                                }
                                if (supportFragmentManager.isStateSaved) {
                                    lifecycleScope.launch {
                                        lifecycle.withStarted {
                                            if (!isFinishing && !isDestroyed) {
                                                showSheet()
                                            }
                                        }
                                    }
                                } else {
                                    showSheet()
                                }
                            } else {
                                // Fall back to MediaProjection flow when not eligible for Silent Upgrade
                                launchMediaProjectionFlow()
                            }
                        }
                    }
                } else {
                    launchMediaProjectionFlow()
                }
            } else {
                stopService(Intent(this@MainActivity, ScreenAiProjectionService::class.java))
                val savedPolicy = policyRepo.mergeAndSaveSelfPolicyPatch(requireDeviceOwner = false) { latest ->
                    latest.copy(
                        isScreenAiEnabledGlobally = false,
                        screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
                    )
                } ?: updatedPolicy
                withContext(Dispatchers.IO) {
                    AccessibilityPolicyCoordinator.reconcile(appCtx, savedPolicy)
                }
                if (!isFinishing && !isDestroyed) {
                    refreshSettingsAiUi()
                }
            }
        }
    }

    private suspend fun launchMediaProjectionFlow() {
        if (!Settings.canDrawOverlays(this)) {
            revertScreenAiPolicyToDisabled()
            if (isFinishing || isDestroyed) return
            refreshSettingsAiUi()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                "package:$packageName".toUri()
            )
            startActivity(intent)
            Toast.makeText(this, R.string.overlay_permission_prompt, Toast.LENGTH_LONG).show()
            return
        }

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpManager != null) {
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mpManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mpManager.createScreenCaptureIntent()
            }
            projectionLauncher.launch(captureIntent)
        } else {
            revertScreenAiPolicyToDisabled()
            if (isFinishing || isDestroyed) return
            refreshSettingsAiUi()
            Toast.makeText(this, R.string.ai_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun revertScreenAiPolicyToDisabled() {
        val (policyRepo, current) = withContext(Dispatchers.IO) {
            val repo = PolicyRepository.getInstance(applicationContext)
            repo to repo.getCurrentPolicy()
        }
        if (current.isScreenAiEnabledGlobally) {
            val reverted = policyRepo.mergeAndSaveSelfPolicyPatch(requireDeviceOwner = false) { latest ->
                latest.copy(
                    isScreenAiEnabledGlobally = false,
                    screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
                )
            } ?: current.copy(
                isScreenAiEnabledGlobally = false,
                screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
            )
            val appCtx = applicationContext
            withContext(Dispatchers.IO) {
                AccessibilityPolicyCoordinator.reconcile(appCtx, reverted)
            }
        }
    }

    private fun refreshSettingsAiUi() {
        supportFragmentManager.fragments
            .filterIsInstance<SettingsFragment>()
            .forEach { it.updateAiUi() }
    }

    override fun onCheckOtaRequested() {
        val otaRepo = OtaRepository.getInstance(applicationContext)
        when (val currentState = otaRepo.updateState.value) {
            is OtaUpdateState.UpdateAvailable -> {
                showOtaUpdateDialog(currentState.info, otaRepo)
            }
            is OtaUpdateState.ReadyToInstall -> {
                lifecycleScope.launch {
                    otaRepo.downloadAndInstall(applicationContext, currentState.info, showNotification = true, forceRedownload = false)
                }
            }
            is OtaUpdateState.PendingUserAction -> {
                runCatching { startActivity(currentState.actionIntent) }
                    .onFailure {
                        Timber.tag(TAG).w(it, "Failed launching OTA confirmation intent")
                        Toast.makeText(this, R.string.ota_status_error_short, Toast.LENGTH_SHORT).show()
                    }
            }
            is OtaUpdateState.Downloading, is OtaUpdateState.Verifying, is OtaUpdateState.Installing, is OtaUpdateState.Checking -> {
                // In progress
            }
            is OtaUpdateState.Error -> {
                onForceCheckOtaRequested()
            }
            else -> {
                lifecycleScope.launch {
                    otaRepo.checkForUpdates(applicationContext)
                }
            }
        }
    }

    override fun onForceCheckOtaRequested() {
        val otaRepo = OtaRepository.getInstance(applicationContext)
        lifecycleScope.launch {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.clear(applicationContext)
            }
            otaRepo.checkForUpdates(applicationContext)
        }
    }

    override fun onInstallCachedOtaRequested() {
        val otaRepo = OtaRepository.getInstance(applicationContext)
        val targetInfo = (otaRepo.updateState.value as? OtaUpdateState.ReadyToInstall)?.info
            ?: otaRepo.getLastTargetVersionInfo()
        lifecycleScope.launch {
            if (targetInfo != null) {
                otaRepo.downloadAndInstall(applicationContext, targetInfo, showNotification = true, forceRedownload = false)
            } else {
                otaRepo.checkForUpdates(applicationContext)
            }
        }
    }

    override fun onForceRedownloadOtaRequested() {
        val otaRepo = OtaRepository.getInstance(applicationContext)
        val targetInfo = (otaRepo.updateState.value as? OtaUpdateState.ReadyToInstall)?.info
            ?: (otaRepo.updateState.value as? OtaUpdateState.UpdateAvailable)?.info
            ?: otaRepo.getLastTargetVersionInfo()
        lifecycleScope.launch {
            if (targetInfo != null) {
                otaRepo.downloadAndInstall(applicationContext, targetInfo, showNotification = true, forceRedownload = true)
            } else {
                otaRepo.checkForUpdates(applicationContext)
            }
        }
    }

    override fun onLinkGoogleRequested() {
        lifecycleScope.launch {
            val googleAuthManager = com.drmohammed.antiporn.cloud.auth.GoogleAuthManager.getInstance(applicationContext)
            val result = googleAuthManager.signInOrLinkWithGoogle(this@MainActivity)
            if (isFinishing || isDestroyed) return@launch
            result.fold(
                onSuccess = {
                    Toast.makeText(this@MainActivity, R.string.toast_account_secured_success, Toast.LENGTH_SHORT).show()
                },
                onFailure = { err ->
                    if (err !is androidx.credentials.exceptions.GetCredentialCancellationException) {
                        Toast.makeText(this@MainActivity, getString(R.string.toast_account_secured_failed, err.localizedMessage ?: ""), Toast.LENGTH_LONG).show()
                    }
                }
            )
        }
    }



    private fun getCurrentAppVersion(): Pair<String, Long> {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val code = PackageInfoCompat.getLongVersionCode(packageInfo)
            val name = packageInfo.versionName ?: "1.0"
            Pair(name, code)
        } catch (e: Exception) {
            Pair("1.0", 1L)
        }
    }

    private fun setupOtaTracking() {
        val otaRepo = OtaRepository.getInstance(applicationContext)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                otaRepo.updateState.collect { state ->
                    if (!isFinishing && !isDestroyed) {
                        if (state !is OtaUpdateState.PendingUserAction) {
                            hasLaunchedPendingOtaAction = false
                        }
                        if (state is OtaUpdateState.UpdateAvailable && !hasShownOtaPrompt && !supportFragmentManager.isStateSaved) {
                            hasShownOtaPrompt = true
                            showOtaUpdateDialog(state.info, otaRepo)
                        } else if (state is OtaUpdateState.PendingUserAction && !state.isFallbackAfterFailure && !hasLaunchedPendingOtaAction && lastLaunchedActionIntent !== state.actionIntent) {
                            hasLaunchedPendingOtaAction = true
                            lastLaunchedActionIntent = state.actionIntent
                            runCatching { startActivity(state.actionIntent) }
                                .onFailure { Timber.tag(TAG).w(it, "Failed auto-launching OTA confirmation intent") }
                        }
                    }
                }
            }
        }

        lifecycleScope.launch {
            delay(1200L)
            if (!isFinishing && !isDestroyed) {
                otaRepo.checkForUpdates(applicationContext)
            }
        }
    }

    private fun showOtaUpdateDialog(info: OtaVersionInfo, otaRepo: OtaRepository) {
        if (isFinishing || isDestroyed) return
        val message = getString(R.string.ota_update_available, info.versionName) +
            (if (!info.releaseNotes.isNullOrBlank()) "\n\n${info.releaseNotes}\n" else "") +
            "\n\n" + getString(R.string.ota_dialog_prompt)
        supportFragmentManager.showSafely(TAG_OTA_UPDATE_CONFIRM) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_OTA_UPDATE_CONFIRM,
                titleRes = R.string.card_ota_title,
                messageText = message,
                positiveRes = R.string.btn_download_update,
                negativeRes = android.R.string.cancel,
                payload = bundleOf(KEY_OTA_INFO_JSON to info.toJson())
            )
        }
    }

    private fun checkAndShowColorOsOStopGuidanceIfNeeded() {
        if (hasShownColorOsGuidance || colorOsGuidanceDialog?.isShowing == true) return
        val appCtx = applicationContext
        colorOsGuidanceJob?.cancel()
        colorOsGuidanceJob = lifecycleScope.launch(Dispatchers.IO) {
            val shouldShow = BatteryExemptionHelper.shouldShowColorOsOStopGuidance(appCtx)
            if (!shouldShow) return@launch
            val isBatteryExempt = BatteryExemptionHelper.isIgnoringBatteryOptimizations(appCtx)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed || hasShownColorOsGuidance || colorOsGuidanceDialog?.isShowing == true) {
                    return@withContext
                }
                showColorOsOStopGuidanceDialog(isBatteryExempt)
            }
        }
    }

    private fun showColorOsOStopGuidanceDialog(isBatteryExempt: Boolean) {
        if (isFinishing || isDestroyed) return
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.coloros_ostop_dialog_title)
            .setMessage(R.string.coloros_ostop_dialog_message)
            .setPositiveButton(R.string.coloros_ostop_btn_dismiss) { dialog, _ ->
                hasShownColorOsGuidance = true
                BatteryExemptionHelper.markColorOsOStopGuidanceDismissed(this)
                dialog.dismiss()
            }
        if (!isBatteryExempt) {
            builder.setNegativeButton(R.string.coloros_ostop_btn_exempt_battery) { dialog, _ ->
                hasShownColorOsGuidance = true
                BatteryExemptionHelper.requestExemptionIfNeeded(this)
                dialog.dismiss()
            }
        }
        colorOsGuidanceDialog = builder.create().also { dialog ->
            dialog.setOnCancelListener {
                hasShownColorOsGuidance = true
            }
            dialog.setOnDismissListener {
                if (colorOsGuidanceDialog === dialog) {
                    colorOsGuidanceDialog = null
                }
            }
            dialog.show()
        }
    }

    private fun triggerEnforcement(showToast: Boolean) {
        ProtectionEngine.applyAllAsync(this) { results ->
            if (!isFinishing && !isDestroyed) {
                val allSuccess = results.all { it.success }
                val message = if (allSuccess) {
                    getString(R.string.toast_enforce_success, DnsShield.getEffectiveDnsHost(this@MainActivity))
                } else {
                    results.firstOrNull { !it.success }?.message
                        ?: getString(R.string.status_need_enforce_desc)
                }

                if (showToast) {
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_A11Y_ONBOARDING_REASON = "extra_open_a11y_onboarding_reason"
        const val EXTRA_OPEN_A11Y_IS_GUARDIAN = "extra_open_a11y_is_guardian"
        private const val TAG = "AntiPorn_MainActivity"
        private const val KEY_HAS_SHOWN_OTA_PROMPT = "key_has_shown_ota_prompt"
        private const val KEY_HAS_LAUNCHED_PENDING_OTA_ACTION = "key_has_launched_pending_ota_action"
        private const val KEY_HAS_SHOWN_COLOROS_GUIDANCE = "key_has_shown_coloros_guidance"
        private const val REQ_OTA_UPDATE_CONFIRM = "req_ota_update_confirm"
        private const val REQ_VISION_AI_A11Y = "req_vision_ai_a11y"
        private const val TAG_OTA_UPDATE_CONFIRM = "tag_ota_update_confirm"
        private const val KEY_OTA_INFO_JSON = "key_ota_info_json"
        private const val LOW_RAM_HOUSEKEEPING_DELAY_MS = 450L
        private const val OFFSCREEN_PAGE_LIMIT_FALLBACK_DELAY_MS = 600L
    }
}
