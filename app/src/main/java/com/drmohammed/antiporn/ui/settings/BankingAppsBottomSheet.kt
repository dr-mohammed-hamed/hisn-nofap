package com.drmohammed.antiporn.ui.settings

import android.content.DialogInterface
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.banking.BankingShortcutHelper
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.BottomSheetBankingAppsBinding
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Material 3 BottomSheet presenting installed banking apps with cloak-safe launch
 * and pinned home-screen shortcut creation.
 */
class BankingAppsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetBankingAppsBinding? = null
    private val binding: BottomSheetBankingAppsBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private var lastBankingLaunchClickTime = 0L
    private var lastPinShortcutClickTime = 0L
    private var actionJob: Job? = null
    private var isActionBusy: Boolean = false
    private var appsLoadJob: Job? = null
    private var bannerRefreshJob: Job? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val silentUpgradeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val appCtx = context?.applicationContext ?: return@registerForActivityResult
        if (isAdded && _binding != null) {
            refreshWarningBanners(appCtx)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetBankingAppsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.FREE_DISMISS,
            isBusy = { isActionBusy || actionJob?.isActive == true },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        val ctx = requireContext()
        val appCtx = ctx.applicationContext

        val adapter = BankingAppsAdapter(
            onLaunchClick = { app ->
                val currentTime = SystemClock.elapsedRealtime()
                if (currentTime - lastBankingLaunchClickTime < 1000L || isActionBusy || actionJob?.isActive == true) {
                    return@BankingAppsAdapter
                }
                lastBankingLaunchClickTime = currentTime
                isActionBusy = true
                dismissGuard?.syncState()
                actionJob = viewLifecycleOwner.lifecycleScope.launch {
                    val launchOutcome = try {
                        withContext(Dispatchers.IO) {
                            val isInstalled = runCatching {
                                appCtx.packageManager.getLaunchIntentForPackage(app.packageName) != null
                            }.getOrDefault(false)
                            val launched = BankingCloakManager.launchSafely(
                                context = appCtx,
                                targetPackage = app.packageName,
                                settlingDelayMs = BankingCloakManager.DEFAULT_SETTLING_DELAY_MS
                            )
                            launched to isInstalled
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Failed launching banking app %s", app.packageName)
                        false to true
                    } finally {
                        withContext(Dispatchers.Main + NonCancellable) {
                            isActionBusy = false
                            dismissGuard?.syncState()
                        }
                    }
                    if (!isAdded || _binding == null) return@launch
                    val (launched, wasInstalled) = launchOutcome
                    if (launched) {
                        dismissGuard?.markCompletedAndDismiss()
                    } else if (wasInstalled) {
                        HisnFeedback.show(binding.root, R.string.toast_open_app_failed, HisnFeedback.Severity.ERROR)
                    }
                }
            },
            onPinShortcutClick = { app ->
                val currentTime = SystemClock.elapsedRealtime()
                if (currentTime - lastPinShortcutClickTime < 1000L || isActionBusy || actionJob?.isActive == true) {
                    return@BankingAppsAdapter
                }
                lastPinShortcutClickTime = currentTime
                isActionBusy = true
                dismissGuard?.syncState()
                actionJob = viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            BankingShortcutHelper.pinBankingShortcut(appCtx, app.packageName, app.appName)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Failed pinning banking shortcut %s", app.packageName)
                    } finally {
                        withContext(Dispatchers.Main + NonCancellable) {
                            isActionBusy = false
                            dismissGuard?.syncState()
                        }
                    }
                }
            }
        )

        binding.rvBankingApps.isNestedScrollingEnabled = false
        binding.rvBankingApps.layoutManager = LinearLayoutManager(ctx)
        binding.rvBankingApps.adapter = adapter

        binding.btnUpgradeSilentBanking.setOnClickListener {
            val currentCtx = context ?: return@setOnClickListener
            silentUpgradeLauncher.launch(
                SilentActivationUpgradeActivity.createIntent(currentCtx, allowDirectEnable = false)
            )
        }

        binding.btnDisableDevOptions.setOnClickListener {
            val currentCtx = context ?: return@setOnClickListener
            val currentAppCtx = currentCtx.applicationContext ?: currentCtx
            binding.btnDisableDevOptions.isEnabled = false
            bannerRefreshJob?.cancel()
            bannerRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        val silentOutcome = DeveloperOptionsDisabler.tryDisableSilently(currentAppCtx)
                        val bannerStatus = readBannerStatus(currentAppCtx)
                        silentOutcome to bannerStatus
                    }
                    if (!isAdded || _binding == null) return@launch
                    val hostCtx = context ?: return@launch
                    val (silentOutcome, status) = result
                    updateWarningBanners(status)
                    if (!status.devOptsEnabled || silentOutcome == DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY) {
                        HisnFeedback.show(binding.root, R.string.toast_dev_options_disabled_success, HisnFeedback.Severity.SUCCESS)
                    } else {
                        val opened = DeveloperOptionsDisabler.openDeveloperSettings(hostCtx)
                        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordBanking(
                            currentAppCtx,
                            "DEV_OPTIONS_FALLBACK_SETTINGS",
                            isSuccess = opened,
                            details = "opened=$opened"
                        )
                        if (!opened) {
                            HisnFeedback.show(binding.root, R.string.toast_open_app_failed, HisnFeedback.Severity.ERROR)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed disabling Developer Options")
                    if (isAdded) {
                        _binding?.root?.let {
                            HisnFeedback.show(it, R.string.toast_open_app_failed, HisnFeedback.Severity.ERROR)
                        }
                    }
                } finally {
                    if (isAdded && _binding != null) {
                        binding.btnDisableDevOptions.isEnabled = true
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val appCtx = context?.applicationContext ?: return
        refreshWarningBanners(appCtx)
        val adapter = binding.rvBankingApps.adapter as? BankingAppsAdapter ?: return
        loadInstalledApps(appCtx, adapter)
    }

    private fun loadInstalledApps(appCtx: android.content.Context, adapter: BankingAppsAdapter) {
        appsLoadJob?.cancel()
        appsLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            val installedApps = try {
                withContext(Dispatchers.IO) {
                    BankingAppRegistry.getInstalledBankingApps(appCtx)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed loading installed banking apps")
                emptyList()
            }
            if (!isAdded || _binding == null) return@launch

            if (installedApps.isEmpty()) {
                binding.layoutEmptyState.visibility = View.VISIBLE
                binding.rvBankingApps.visibility = View.GONE
            } else {
                binding.layoutEmptyState.visibility = View.GONE
                binding.rvBankingApps.visibility = View.VISIBLE
                adapter.submitList(installedApps)
            }
        }
    }

    private data class BannerStatus(
        val devOptsEnabled: Boolean,
        val isA11yActiveOrEnabled: Boolean,
        val canWriteSecure: Boolean,
        val isSilentEligible: Boolean,
        val isVisionAiRunning: Boolean,
        val isWordShieldAllAppsActive: Boolean
    )

    private fun readBannerStatus(appCtx: android.content.Context): BannerStatus {
        val policy = runCatching { PolicyRepository.getInstance(appCtx).getCurrentPolicy() }.getOrNull()
        return BannerStatus(
            devOptsEnabled = BankingCloakManager.isDeveloperOptionsEnabled(appCtx),
            isA11yActiveOrEnabled = HisnAccessibilityService.instance != null ||
                AccessibilitySelfActivator.isServiceEnabledInSettings(appCtx),
            canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(appCtx),
            isSilentEligible = SilentActivationEligibility.isEligible(appCtx),
            isVisionAiRunning = isVisionAiActiveOrStandby(appCtx, policy),
            isWordShieldAllAppsActive = policy?.wordShieldConfig?.let {
                it.isEffectivelyActive() && it.scopeMode == WordShieldScopeMode.ALL_APPS
            } ?: false
        )
    }

    private fun refreshWarningBanners(appCtx: android.content.Context) {
        bannerRefreshJob?.cancel()
        bannerRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
            val status = try {
                withContext(Dispatchers.IO) { readBannerStatus(appCtx) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed refreshing banking warning banners")
                return@launch
            }
            if (!isAdded || _binding == null) return@launch
            updateWarningBanners(status)
        }
    }

    private fun isVisionAiActiveOrStandby(
        appCtx: android.content.Context,
        policy: DevicePolicyBundle?
    ): Boolean {
        if (HisnAccessibilityService.isStandaloneAiActive || ScreenAiProjectionService.isRunning) {
            return true
        }
        return policy?.isScreenAiEnabledGlobally == true && OnDemandA11yController.isStandbyHealthy(appCtx)
    }

    private fun updateWarningBanners(status: BannerStatus) {
        binding.cardBankingDevOptsWarning.visibility = if (status.devOptsEnabled) View.VISIBLE else View.GONE
        val suppressContradictoryHomeHint = status.devOptsEnabled &&
            !status.isVisionAiRunning &&
            !status.isA11yActiveOrEnabled
        if (suppressContradictoryHomeHint) {
            binding.cardBankingModeHint.visibility = View.GONE
        } else {
            binding.cardBankingModeHint.visibility = View.VISIBLE
            bindBankingModeHint(status)
        }
    }

    private fun bindBankingModeHint(status: BannerStatus) {
        val ctx = context ?: return
        val showUpgradeBtn = !status.isVisionAiRunning && !status.canWriteSecure && status.isSilentEligible
        binding.btnUpgradeSilentBanking.visibility = if (showUpgradeBtn) View.VISIBLE else View.GONE
        when {
            status.isVisionAiRunning -> {
                val amber = ContextCompat.getColor(ctx, R.color.status_orange)
                val amberBg = ContextCompat.getColor(ctx, R.color.status_orange_bg)
                binding.tvBankingModeHint.setText(R.string.banking_mode_hint_vision_ai_active)
                binding.tvBankingModeHint.setTextColor(amber)
                binding.cardBankingModeHint.setCardBackgroundColor(amberBg)
                binding.cardBankingModeHint.strokeColor = amber
            }
            status.isWordShieldAllAppsActive && status.isA11yActiveOrEnabled -> {
                val onCautionContainer = MaterialColors.getColor(binding.root, R.attr.colorOnCautionContainer)
                val cautionContainer = MaterialColors.getColor(binding.root, R.attr.colorCautionContainer)
                val caution = MaterialColors.getColor(binding.root, R.attr.colorCaution)
                val msgRes = if (status.canWriteSecure) {
                    R.string.banking_mode_hint_word_shield_all_apps
                } else {
                    R.string.banking_mode_hint_word_shield_all_apps_qr
                }
                binding.tvBankingModeHint.setText(msgRes)
                binding.tvBankingModeHint.setTextColor(onCautionContainer)
                binding.cardBankingModeHint.setCardBackgroundColor(cautionContainer)
                binding.cardBankingModeHint.strokeColor = caution
            }
            !status.isA11yActiveOrEnabled -> {
                val green = ContextCompat.getColor(ctx, R.color.status_green)
                val greenBg = ContextCompat.getColor(ctx, R.color.status_green_bg)
                binding.tvBankingModeHint.setText(R.string.banking_mode_hint_a11y_off)
                binding.tvBankingModeHint.setTextColor(green)
                binding.cardBankingModeHint.setCardBackgroundColor(greenBg)
                binding.cardBankingModeHint.strokeColor = green
            }
            status.canWriteSecure -> {
                val onSecondaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSecondaryContainer)
                val containerBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSecondaryContainer)
                val outline = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
                binding.tvBankingModeHint.setText(R.string.banking_mode_hint_a11y_on_adb)
                binding.tvBankingModeHint.setTextColor(onSecondaryContainer)
                binding.cardBankingModeHint.setCardBackgroundColor(containerBg)
                binding.cardBankingModeHint.strokeColor = outline
            }
            else -> {
                val onSurface = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface)
                val amber = ContextCompat.getColor(ctx, R.color.status_orange)
                val amberBg = ContextCompat.getColor(ctx, R.color.status_orange_bg)
                binding.tvBankingModeHint.setText(R.string.banking_mode_hint_a11y_on_qr)
                binding.tvBankingModeHint.setTextColor(onSurface)
                binding.cardBankingModeHint.setCardBackgroundColor(amberBg)
                binding.cardBankingModeHint.strokeColor = amber
            }
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "BankingAppsSheet"

        fun newInstance(): BankingAppsBottomSheet = BankingAppsBottomSheet()
    }
}
