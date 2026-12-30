package com.drmohammed.antiporn.ui.settings

import android.content.DialogInterface
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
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
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.BottomSheetBankingAppsBinding
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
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
                        Toast.makeText(appCtx, R.string.toast_open_app_failed, Toast.LENGTH_SHORT).show()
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
                        val stillEnabled = BankingCloakManager.isDeveloperOptionsEnabled(currentAppCtx)
                        val isA11yActiveOrEnabled = HisnAccessibilityService.instance != null ||
                            AccessibilitySelfActivator.isServiceEnabledInSettings(currentAppCtx)
                        val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(currentAppCtx)
                        val isSilentEligible = SilentActivationEligibility.isEligible(currentAppCtx)
                        val isVisionAiRunning = isVisionAiActiveOrStandby(currentAppCtx)
                        Pair(silentOutcome, listOf(stillEnabled, isA11yActiveOrEnabled, canWriteSecure, isSilentEligible, isVisionAiRunning))
                    }
                    if (!isAdded || _binding == null) return@launch
                    val hostCtx = context ?: return@launch
                    val (silentOutcome, status) = result
                    val stillEnabled = status[0]
                    val isA11yActiveOrEnabled = status[1]
                    val canWriteSecure = status[2]
                    val isSilentEligible = status[3]
                    val isVisionAiRunning = status[4]
                    updateWarningBanners(stillEnabled, isA11yActiveOrEnabled, canWriteSecure, isSilentEligible, isVisionAiRunning)
                    if (!stillEnabled || silentOutcome == DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY) {
                        Toast.makeText(currentAppCtx, R.string.toast_dev_options_disabled_success, Toast.LENGTH_SHORT).show()
                    } else {
                        val opened = DeveloperOptionsDisabler.openDeveloperSettings(hostCtx)
                        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordBanking(
                            currentAppCtx,
                            "DEV_OPTIONS_FALLBACK_SETTINGS",
                            isSuccess = opened,
                            details = "opened=$opened"
                        )
                        if (!opened) {
                            Toast.makeText(currentAppCtx, R.string.toast_open_app_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed disabling Developer Options")
                    if (isAdded) {
                        Toast.makeText(currentAppCtx, R.string.toast_open_app_failed, Toast.LENGTH_SHORT).show()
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

    private fun refreshWarningBanners(appCtx: android.content.Context) {
        bannerRefreshJob?.cancel()
        bannerRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
            val status = try {
                withContext(Dispatchers.IO) {
                    val devOptsEnabled = BankingCloakManager.isDeveloperOptionsEnabled(appCtx)
                    val isA11yActiveOrEnabled = HisnAccessibilityService.instance != null ||
                        AccessibilitySelfActivator.isServiceEnabledInSettings(appCtx)
                    val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(appCtx)
                    val isSilentEligible = SilentActivationEligibility.isEligible(appCtx)
                    val isVisionAiRunning = isVisionAiActiveOrStandby(appCtx)
                    listOf(devOptsEnabled, isA11yActiveOrEnabled, canWriteSecure, isSilentEligible, isVisionAiRunning)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed refreshing banking warning banners")
                return@launch
            }
            if (!isAdded || _binding == null) return@launch
            updateWarningBanners(
                devOptsEnabled = status[0],
                isA11yActiveOrEnabled = status[1],
                canWriteSecure = status[2],
                isSilentEligible = status[3],
                isVisionAiRunning = status[4]
            )
        }
    }

    private fun isVisionAiActiveOrStandby(appCtx: android.content.Context): Boolean {
        if (HisnAccessibilityService.isStandaloneAiActive || ScreenAiProjectionService.isRunning) {
            return true
        }
        val policy = runCatching { PolicyRepository.getInstance(appCtx).getCurrentPolicy() }.getOrNull()
        return policy?.isScreenAiEnabledGlobally == true && OnDemandA11yController.isStandbyHealthy(appCtx)
    }

    private fun updateWarningBanners(
        devOptsEnabled: Boolean,
        isA11yActiveOrEnabled: Boolean,
        canWriteSecure: Boolean,
        isSilentEligible: Boolean,
        isVisionAiRunning: Boolean
    ) {
        binding.cardBankingDevOptsWarning.visibility = if (devOptsEnabled) View.VISIBLE else View.GONE
        val suppressContradictoryHomeHint = devOptsEnabled && !isVisionAiRunning && !isA11yActiveOrEnabled
        if (suppressContradictoryHomeHint) {
            binding.cardBankingModeHint.visibility = View.GONE
        } else {
            binding.cardBankingModeHint.visibility = View.VISIBLE
            bindBankingModeHint(isA11yActiveOrEnabled, canWriteSecure, isSilentEligible, isVisionAiRunning)
        }
    }

    private fun bindBankingModeHint(
        isA11yActiveOrEnabled: Boolean,
        canWriteSecure: Boolean,
        isSilentEligible: Boolean,
        isVisionAiRunning: Boolean
    ) {
        val ctx = context ?: return
        val showUpgradeBtn = !isVisionAiRunning && !canWriteSecure && isSilentEligible
        binding.btnUpgradeSilentBanking.visibility = if (showUpgradeBtn) View.VISIBLE else View.GONE
        when {
            isVisionAiRunning -> {
                val amber = ContextCompat.getColor(ctx, R.color.status_orange)
                val amberBg = ContextCompat.getColor(ctx, R.color.status_orange_bg)
                binding.tvBankingModeHint.setText(R.string.banking_mode_hint_vision_ai_active)
                binding.tvBankingModeHint.setTextColor(amber)
                binding.cardBankingModeHint.setCardBackgroundColor(amberBg)
                binding.cardBankingModeHint.strokeColor = amber
            }
            !isA11yActiveOrEnabled -> {
                val green = ContextCompat.getColor(ctx, R.color.status_green)
                val greenBg = ContextCompat.getColor(ctx, R.color.status_green_bg)
                binding.tvBankingModeHint.setText(R.string.banking_mode_hint_a11y_off)
                binding.tvBankingModeHint.setTextColor(green)
                binding.cardBankingModeHint.setCardBackgroundColor(greenBg)
                binding.cardBankingModeHint.strokeColor = green
            }
            canWriteSecure -> {
                val onSecondaryContainer = MaterialColors.getColor(
                    binding.root,
                    com.google.android.material.R.attr.colorOnSecondaryContainer
                )
                val containerBg = MaterialColors.getColor(
                    binding.root,
                    com.google.android.material.R.attr.colorSecondaryContainer
                )
                val outline = MaterialColors.getColor(
                    binding.root,
                    com.google.android.material.R.attr.colorOutlineVariant
                )
                binding.tvBankingModeHint.setText(R.string.banking_mode_hint_a11y_on_adb)
                binding.tvBankingModeHint.setTextColor(onSecondaryContainer)
                binding.cardBankingModeHint.setCardBackgroundColor(containerBg)
                binding.cardBankingModeHint.strokeColor = outline
            }
            else -> {
                val onSurface = MaterialColors.getColor(
                    binding.root,
                    com.google.android.material.R.attr.colorOnSurface
                )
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
