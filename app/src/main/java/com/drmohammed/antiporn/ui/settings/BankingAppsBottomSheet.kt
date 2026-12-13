package com.drmohammed.antiporn.ui.settings

import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.banking.BankingShortcutHelper
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.databinding.BottomSheetBankingAppsBinding
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

        val ctx = requireContext()
        val appCtx = ctx.applicationContext

        val adapter = BankingAppsAdapter(
            onLaunchClick = { app ->
                val currentTime = SystemClock.elapsedRealtime()
                if (currentTime - lastBankingLaunchClickTime < 1000L) return@BankingAppsAdapter
                lastBankingLaunchClickTime = currentTime
                val currentContext = context ?: return@BankingAppsAdapter
                dismiss()
                BankingCloakManager.launchSafely(
                    context = currentContext,
                    targetPackage = app.packageName,
                    settlingDelayMs = BankingCloakManager.DEFAULT_SETTLING_DELAY_MS
                )
            },
            onPinShortcutClick = { app ->
                val currentTime = SystemClock.elapsedRealtime()
                if (currentTime - lastPinShortcutClickTime < 1000L) return@BankingAppsAdapter
                lastPinShortcutClickTime = currentTime
                val currentContext = context ?: return@BankingAppsAdapter
                BankingShortcutHelper.pinBankingShortcut(currentContext, app.packageName, app.appName)
            }
        )

        binding.rvBankingApps.isNestedScrollingEnabled = false
        binding.rvBankingApps.layoutManager = LinearLayoutManager(ctx)
        binding.rvBankingApps.adapter = adapter

        binding.btnDisableDevOptions.setOnClickListener {
            val currentCtx = context ?: return@setOnClickListener
            val currentAppCtx = currentCtx.applicationContext ?: currentCtx
            binding.btnDisableDevOptions.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val silentOutcome = withContext(Dispatchers.IO) {
                        DeveloperOptionsDisabler.tryDisableSilently(currentAppCtx)
                    }
                    val stillEnabled = withContext(Dispatchers.IO) {
                        BankingCloakManager.isDeveloperOptionsEnabled(currentAppCtx)
                    }
                    if (!isAdded || _binding == null) return@launch
                    val hostCtx = context ?: return@launch
                    binding.cardBankingDevOptsWarning.visibility = if (stillEnabled) View.VISIBLE else View.GONE
                    if (!stillEnabled || silentOutcome == DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY) {
                        Toast.makeText(hostCtx, R.string.toast_dev_options_disabled_success, Toast.LENGTH_SHORT).show()
                    } else {
                        val opened = DeveloperOptionsDisabler.openDeveloperSettings(hostCtx)
                        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordBanking(
                            currentAppCtx,
                            "DEV_OPTIONS_FALLBACK_SETTINGS",
                            isSuccess = opened,
                            details = "opened=$opened"
                        )
                    }
                } finally {
                    if (isAdded && _binding != null) {
                        binding.btnDisableDevOptions.isEnabled = true
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val isA11yActiveOrEnabled = HisnAccessibilityService.instance != null ||
                    AccessibilitySelfActivator.isServiceEnabledInSettings(appCtx)
                val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(appCtx)
                val installedApps = BankingAppRegistry.getInstalledBankingApps(appCtx)
                val devOptsEnabled = BankingCloakManager.isDeveloperOptionsEnabled(appCtx)
                Pair(Triple(isA11yActiveOrEnabled, canWriteSecure, installedApps), devOptsEnabled)
            }
            if (!isAdded || _binding == null) return@launch

            val (isA11yActiveOrEnabled, canWriteSecure, installedApps) = loaded.first
            val devOptsEnabled = loaded.second
            binding.cardBankingDevOptsWarning.visibility = if (devOptsEnabled) View.VISIBLE else View.GONE
            bindBankingModeHint(isA11yActiveOrEnabled, canWriteSecure)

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

    override fun onResume() {
        super.onResume()
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) {
                val devOptsEnabled = BankingCloakManager.isDeveloperOptionsEnabled(appCtx)
                val isA11yActiveOrEnabled = HisnAccessibilityService.instance != null ||
                    AccessibilitySelfActivator.isServiceEnabledInSettings(appCtx)
                val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(appCtx)
                Triple(devOptsEnabled, isA11yActiveOrEnabled, canWriteSecure)
            }
            if (!isAdded || _binding == null) return@launch
            val (devOptsEnabled, isA11yActiveOrEnabled, canWriteSecure) = status
            binding.cardBankingDevOptsWarning.visibility = if (devOptsEnabled) View.VISIBLE else View.GONE
            bindBankingModeHint(isA11yActiveOrEnabled, canWriteSecure)
        }
    }

    private fun bindBankingModeHint(isA11yActiveOrEnabled: Boolean, canWriteSecure: Boolean) {
        val ctx = context ?: return
        val isVisionAiRunning = HisnAccessibilityService.isStandaloneAiActive || ScreenAiProjectionService.isRunning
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

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "BankingAppsSheet"

        fun newInstance(): BankingAppsBottomSheet = BankingAppsBottomSheet()
    }
}
