package com.drmohammed.antiporn.ui.settings

import android.content.DialogInterface
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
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
import com.drmohammed.antiporn.core.settings.SafeSecureSettingsGateway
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

    private fun readBannerStatus(appCtx: android.content.Context): BankingBannerStatus {
        val policy = runCatching { PolicyRepository.getInstance(appCtx).getCurrentPolicy() }.getOrNull()
        return BankingBannerStatus(
            devOptsEnabled = BankingCloakManager.isDeveloperOptionsEnabled(appCtx),
            isA11yActiveOrEnabled = HisnAccessibilityService.instance != null ||
                AccessibilitySelfActivator.isServiceEnabledInSettings(appCtx),
            canWriteSecure = SafeSecureSettingsGateway.canWriteSecureSettings(appCtx),
            isSilentEligible = SilentActivationEligibility.isEligible(appCtx),
            isVisionAiRunning = isVisionAiActiveOrStandby(appCtx, policy),
            isWordShieldAllAppsActive = policy?.wordShieldConfig?.let {
                it.isEffectivelyActive() && it.scopeMode == WordShieldScopeMode.ALL_APPS
            } ?: false,
            isRecentsLockGuardEnabled = policy?.isRecentsLockGuardEnabled == true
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

    private fun updateWarningBanners(status: BankingBannerStatus) {
        binding.cardBankingDevOptsWarning.visibility = if (status.devOptsEnabled) View.VISIBLE else View.GONE
        if (BankingModeHintResolver.shouldSuppressModeHint(status)) {
            binding.cardBankingModeHint.visibility = View.GONE
        } else {
            binding.cardBankingModeHint.visibility = View.VISIBLE
            bindBankingModeHint(status)
        }
    }

    private fun bindBankingModeHint(status: BankingBannerStatus) {
        val presentation = BankingModeHintResolver.resolve(status)
        binding.btnUpgradeSilentBanking.visibility =
            if (presentation.showUpgradeSilentButton) View.VISIBLE else View.GONE

        val (textAttr, bgAttr, strokeAttr) = when (presentation.tone) {
            BankingHintTone.CAUTION -> Triple(
                R.attr.colorOnCautionContainer,
                R.attr.colorCautionContainer,
                R.attr.colorCaution
            )
            BankingHintTone.SUCCESS -> Triple(
                R.attr.colorOnSuccessContainer,
                R.attr.colorSuccessContainer,
                R.attr.colorSuccess
            )
            BankingHintTone.SECONDARY -> Triple(
                com.google.android.material.R.attr.colorOnSecondaryContainer,
                com.google.android.material.R.attr.colorSecondaryContainer,
                com.google.android.material.R.attr.colorOutlineVariant
            )
        }
        binding.tvBankingModeHint.setText(presentation.messageRes)
        binding.tvBankingModeHint.setTextColor(MaterialColors.getColor(binding.root, textAttr))
        binding.cardBankingModeHint.setCardBackgroundColor(MaterialColors.getColor(binding.root, bgAttr))
        binding.cardBankingModeHint.strokeColor = MaterialColors.getColor(binding.root, strokeAttr)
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
