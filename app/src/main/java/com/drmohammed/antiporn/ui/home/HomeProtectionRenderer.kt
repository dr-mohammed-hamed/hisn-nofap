package com.drmohammed.antiporn.ui.home

import android.content.Context
import android.provider.Settings
import android.view.View
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.HighRiskReason
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.engine.SecondaryProfileRiskClassifier
import com.drmohammed.antiporn.core.engine.SecondaryProfileRiskResult
import com.drmohammed.antiporn.core.model.ShieldStatus
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.dns.WifiRecoveryNotice
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.UnaffiliatedDnsNoticeState
import com.drmohammed.antiporn.databinding.FragmentHomeBinding
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.ui.ProtectionUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ActiveHomeNoticeKind {
    NONE,
    ERROR,
    NOT_DEVICE_OWNER,
    SHIELD_NEEDS_ENFORCE,
    UNAFFILIATED_DNS,
    DATA_SAVER,
    BATTERY
}

internal enum class HomeNoticeClickTarget {
    NONE,
    MANAGE_SECONDARY_PROFILES,
    FIX_DATA_SAVER,
    FIX_BATTERY
}

internal data class HomeNoticeDecision(
    val primaryNoticeKind: ActiveHomeNoticeKind,
    val showSecondaryProfileRiskCard: Boolean,
    val primaryCardClickTarget: HomeNoticeClickTarget
)

/**
 * Renders the hero shield status badge, Device Owner setup notice, and DNS / secondary-profile
 * warning banners inside [HomeFragment].
 */
internal class HomeProtectionRenderer(
    private val lifecycleOwner: LifecycleOwner,
    private val isAddedProvider: () -> Boolean,
    private val contextProvider: () -> Context?,
    private val bindingProvider: () -> FragmentHomeBinding?,
    private val onFixDataSaverClick: () -> Unit = {},
    private val onFixBatteryClick: () -> Unit = {},
    private val onManageSecondaryProfilesClick: () -> Unit = {}
) {
    private var dnsStatusNoticeJob: Job? = null
    private var lastRenderedKey: Pair<ProtectionUiState, Boolean>? = null
    private var renderGeneration: Long = 0L

    fun render(state: ProtectionUiState, isApplying: Boolean, force: Boolean = false) {
        if (!isAddedProvider()) return
        val binding = bindingProvider() ?: return
        val ctx = contextProvider() ?: return
        val key = state to isApplying
        if (shouldSkipRender(lastRenderedKey, key, force)) return
        lastRenderedKey = key
        val myGen = ++renderGeneration

        dnsStatusNoticeJob?.cancel()
        dnsStatusNoticeJob = null

        when (state) {
            is ProtectionUiState.Loading -> {
                binding.btnEnforceNow.isEnabled = false
                binding.btnEnforceNow.setText(R.string.btn_enforcing)
                applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.NONE)
                hideSecondaryProfileRiskCard(binding)
            }
            is ProtectionUiState.Error -> {
                binding.btnEnforceNow.visibility = View.VISIBLE
                binding.btnEnforceNow.isEnabled = !isApplying
                binding.btnEnforceNow.setText(if (isApplying) R.string.btn_enforcing else R.string.btn_enforce_now)
                binding.cardHomeNotice.visibility = View.VISIBLE
                binding.btnHomeNoticeAction.visibility = View.GONE
                binding.btnHomeNoticeAction.setOnClickListener(null)
                binding.tvHomeNoticeTitle.text = ctx.getString(R.string.status_need_enforce_title)
                binding.tvHomeNoticeDesc.text = state.message
                applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.ERROR)
                hideSecondaryProfileRiskCard(binding)
                applyHeroShieldInactive(ctx, binding)
            }
            is ProtectionUiState.Success -> renderSuccess(ctx, binding, state, isApplying, myGen)
        }
    }

    private fun renderSuccess(
        ctx: Context,
        binding: FragmentHomeBinding,
        state: ProtectionUiState.Success,
        isApplying: Boolean,
        myGen: Long
    ) {
        val canEnforce = !isApplying && !state.isEnforcing
        binding.btnEnforceNow.isEnabled = canEnforce
        binding.btnEnforceNow.setText(if (canEnforce) R.string.btn_enforce_now else R.string.btn_enforcing)

        if (!state.isDeviceOwner) {
            binding.cardAdbHelp.visibility = View.VISIBLE
            binding.cardHomeNotice.visibility = View.VISIBLE
            binding.btnEnforceNow.visibility = View.VISIBLE
            binding.btnHomeNoticeAction.visibility = View.GONE
            binding.btnHomeNoticeAction.setOnClickListener(null)
            binding.tvHomeNoticeTitle.text = ctx.getString(R.string.status_no_device_owner_title)
            binding.tvHomeNoticeDesc.text = ctx.getString(R.string.status_no_device_owner_desc)
            binding.btnEnforceNow.setText(if (canEnforce) R.string.btn_activate_device_owner_now else R.string.btn_enforcing)
            applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.NOT_DEVICE_OWNER)
            hideSecondaryProfileRiskCard(binding)
            applyHeroShieldInactive(ctx, binding)
            return
        }

        binding.cardAdbHelp.visibility = View.GONE
        val isHealthy: (ShieldStatus?) -> Boolean = { status ->
            status is ShieldStatus.Active || status is ShieldStatus.Unsupported
        }
        val allActive = ProtectionEngine.shields.all { isHealthy(state.shields[it.id]) }
        val appCtx = ctx.applicationContext

        if (allActive) {
            binding.tvHeroShieldStatus.text = ctx.getString(R.string.home_shield_active)
            binding.tvHeroShieldStatus.setTextColor(ContextCompat.getColor(ctx, R.color.shield_emerald_radiant))
            binding.tvHeroShieldStatus.setBackgroundResource(R.drawable.bg_shield_status_badge)
            binding.frameHeroShieldGlow.setBackgroundResource(R.drawable.bg_hero_shield_glow)
        } else {
            binding.cardHomeNotice.visibility = View.VISIBLE
            binding.btnEnforceNow.visibility = View.VISIBLE
            binding.btnHomeNoticeAction.visibility = View.GONE
            binding.btnHomeNoticeAction.setOnClickListener(null)
            val failingShield = ProtectionEngine.shields.firstOrNull { !isHealthy(state.shields[it.id]) }
            val failingStatus = failingShield?.let { state.shields[it.id] }
            val shieldTitle = failingShield?.let { ctx.getString(it.titleResId) }
            binding.tvHomeNoticeTitle.text = if (shieldTitle != null) {
                ctx.getString(R.string.status_shield_need_enforce_format, shieldTitle)
            } else {
                ctx.getString(R.string.status_need_enforce_title)
            }
            binding.tvHomeNoticeDesc.text = when (failingStatus) {
                is ShieldStatus.NeedsEnforcement -> failingStatus.reason
                is ShieldStatus.Disabled -> failingStatus.warning
                else -> ctx.getString(R.string.status_need_enforce_desc)
            }
            applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.SHIELD_NEEDS_ENFORCE)
            hideSecondaryProfileRiskCard(binding)
            applyHeroShieldInactive(ctx, binding)
        }

        dnsStatusNoticeJob = lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val needsVpnConsent = if (canEnforce) CurfewVpnDnsBridge.needsManualEmergencyVpnConsent(appCtx) else false
            val noticeState = if (allActive) CurfewVpnDnsBridge.evaluateUnaffiliatedDnsNoticeState(appCtx) else UnaffiliatedDnsNoticeState.NONE
            val cloneSummary = if (noticeState == UnaffiliatedDnsNoticeState.EMERGENCY_VPN_ACTIVE) {
                SecondaryProfileDetector.formatClonedAppsSummary(appCtx)
            } else {
                null
            }
            val currentGlobalHost = if (noticeState == UnaffiliatedDnsNoticeState.DOT_LOCKED_NO_CUSTOMIZE) {
                Settings.Global.getString(appCtx.contentResolver, "private_dns_specifier")
            } else {
                null
            }
            val profileRisk = if (allActive && noticeState == UnaffiliatedDnsNoticeState.NONE) {
                SecondaryProfileRiskClassifier.classify(appCtx)
            } else {
                SecondaryProfileRiskResult.None
            }
            val hasUnifiedNetworkNotice = AppNetworkHealthMonitor.state.value.activeIssue != null ||
                WifiRecoveryNotice.incident.value != null ||
                WifiRecoveryNotice.state.value != null
            val isDataSaverBlocked = if (allActive && noticeState == UnaffiliatedDnsNoticeState.NONE && !hasUnifiedNetworkNotice) {
                com.drmohammed.antiporn.core.network.DataSaverGuard.isAppBlockedByDataSaver(appCtx)
            } else {
                false
            }
            val isBatteryUnexempt = if (allActive && noticeState == UnaffiliatedDnsNoticeState.NONE && !isDataSaverBlocked) {
                try {
                    val policy = com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appCtx).getCurrentPolicy()
                    val needsLocalVpn = policy.isFullSystemFilteringEnabled ||
                        policy.isLocalVpnFallbackEnabled ||
                        com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(
                            policy.isAdBlockingEnabled,
                            policy.dnsHost,
                            policy.isFullSystemFilteringEnabled
                        ) ||
                        com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.evaluateRequiredMode(appCtx) !=
                            com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE
                    val needsBackgroundExemption = policy.isBackgroundKeepAliveEnabled ||
                        policy.isCurfewEnabled ||
                        needsLocalVpn ||
                        com.drmohammed.antiporn.core.util.BatteryExemptionHelper.hasRecentOStopExit(appCtx)
                    com.drmohammed.antiporn.core.util.BatteryExemptionHelper.shouldShowHomeBatteryNotice(
                        appCtx,
                        needsBackgroundExemption = needsBackgroundExemption,
                        isSupervised = policy.isSupervised
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    timber.log.Timber.tag("HomeProtectionRenderer").w(e, "Failed to evaluate battery notice state")
                    false
                }
            } else {
                false
            }
            withContext(Dispatchers.Main) {
                if (myGen != renderGeneration) return@withContext
                val b = bindingProvider()
                val uiCtx = contextProvider()
                val hostActivity = uiCtx as? android.app.Activity
                if (!isAddedProvider() || b == null || uiCtx == null || hostActivity?.isFinishing == true || hostActivity?.isDestroyed == true) {
                    return@withContext
                }
                if (canEnforce && needsVpnConsent) {
                    b.btnEnforceNow.setText(R.string.btn_grant_emergency_vpn_consent)
                }
                if (allActive) {
                    applyNoticeState(
                        uiCtx,
                        b,
                        noticeState,
                        cloneSummary,
                        currentGlobalHost,
                        profileRisk,
                        hasUnifiedNetworkNotice,
                        isDataSaverBlocked,
                        isBatteryUnexempt
                    )
                }
            }
        }
    }

    private fun applyNoticeState(
        ctx: Context,
        binding: FragmentHomeBinding,
        noticeState: UnaffiliatedDnsNoticeState,
        cloneSummary: String?,
        currentGlobalHost: String?,
        profileRisk: SecondaryProfileRiskResult,
        hasUnifiedNetworkNotice: Boolean,
        isDataSaverBlocked: Boolean,
        isBatteryUnexempt: Boolean
    ) {
        val decision = resolveHomeNoticeDecision(
            noticeState = noticeState,
            profileRisk = profileRisk,
            hasUnifiedNetworkNotice = hasUnifiedNetworkNotice,
            isDataSaverBlocked = isDataSaverBlocked,
            isBatteryUnexempt = isBatteryUnexempt
        )

        when (decision.primaryNoticeKind) {
            ActiveHomeNoticeKind.UNAFFILIATED_DNS -> {
                binding.cardHomeNotice.visibility = View.VISIBLE
                binding.btnEnforceNow.visibility = View.VISIBLE
                binding.btnHomeNoticeAction.visibility = View.GONE
                binding.btnHomeNoticeAction.setOnClickListener(null)
                if (noticeState == UnaffiliatedDnsNoticeState.EMERGENCY_VPN_ACTIVE) {
                    val resolvedSummary = cloneSummary ?: ctx.getString(R.string.profile_empty_container_hint)
                    binding.tvHomeNoticeTitle.text = ctx.getString(R.string.dialog_cloned_app_resolution_title)
                    binding.tvHomeNoticeDesc.text = ctx.getString(R.string.shield_dns_emergency_vpn_active_notice, resolvedSummary)
                } else {
                    val activeHost = currentGlobalHost?.takeIf { it.isNotBlank() } ?: DnsShield.DEFAULT_DNS_HOST
                    binding.tvHomeNoticeTitle.text = ctx.getString(R.string.dialog_cloned_app_resolution_title)
                    binding.tvHomeNoticeDesc.text = ctx.getString(R.string.shield_dns_unaffiliated_dot_locked_notice, activeHost)
                }
            }
            ActiveHomeNoticeKind.DATA_SAVER -> {
                binding.cardHomeNotice.visibility = View.VISIBLE
                binding.btnEnforceNow.visibility = View.GONE
                binding.tvHomeNoticeTitle.text = ctx.getString(R.string.home_notice_data_saver_title)
                binding.tvHomeNoticeDesc.text = ctx.getString(R.string.home_notice_data_saver_desc)
                binding.btnHomeNoticeAction.visibility = View.VISIBLE
                binding.btnHomeNoticeAction.setText(R.string.btn_fix_data_saver_now)
                binding.btnHomeNoticeAction.setOnClickListener { onFixDataSaverClick() }
            }
            ActiveHomeNoticeKind.BATTERY -> {
                binding.cardHomeNotice.visibility = View.VISIBLE
                binding.btnEnforceNow.visibility = View.GONE
                binding.tvHomeNoticeTitle.text = ctx.getString(R.string.home_notice_battery_title)
                binding.tvHomeNoticeDesc.text = ctx.getString(R.string.home_notice_battery_desc)
                binding.btnHomeNoticeAction.visibility = View.VISIBLE
                binding.btnHomeNoticeAction.setText(R.string.btn_fix_battery_now)
                binding.btnHomeNoticeAction.setOnClickListener { onFixBatteryClick() }
            }
            ActiveHomeNoticeKind.NONE,
            ActiveHomeNoticeKind.ERROR,
            ActiveHomeNoticeKind.NOT_DEVICE_OWNER,
            ActiveHomeNoticeKind.SHIELD_NEEDS_ENFORCE -> {
                binding.cardHomeNotice.visibility = View.GONE
                binding.btnEnforceNow.visibility = View.VISIBLE
                binding.btnHomeNoticeAction.visibility = View.GONE
                binding.btnHomeNoticeAction.setOnClickListener(null)
            }
        }
        applyPrimaryNoticeCardClick(binding, decision.primaryNoticeKind)

        if (decision.showSecondaryProfileRiskCard && profileRisk is SecondaryProfileRiskResult.HighRisk) {
            binding.cardSecondaryProfileRisk.visibility = View.VISIBLE
            binding.tvSecondaryProfileRiskTitle.text = ctx.getString(R.string.home_notice_risky_profile_title)
            binding.tvSecondaryProfileRiskDesc.text = formatHighRiskProfileDesc(ctx, profileRisk)
            binding.cardSecondaryProfileRisk.setOnClickListener { onManageSecondaryProfilesClick() }
            binding.cardSecondaryProfileRisk.isClickable = true
            binding.btnManageSecondaryProfile.setOnClickListener { onManageSecondaryProfilesClick() }
        } else {
            hideSecondaryProfileRiskCard(binding)
        }
    }

    private fun applyPrimaryNoticeCardClick(
        binding: FragmentHomeBinding,
        kind: ActiveHomeNoticeKind
    ) {
        when (resolvePrimaryCardClickTarget(kind)) {
            HomeNoticeClickTarget.MANAGE_SECONDARY_PROFILES -> {
                binding.cardHomeNotice.setOnClickListener { onManageSecondaryProfilesClick() }
                binding.cardHomeNotice.isClickable = true
            }
            HomeNoticeClickTarget.FIX_DATA_SAVER -> {
                binding.cardHomeNotice.setOnClickListener { onFixDataSaverClick() }
                binding.cardHomeNotice.isClickable = true
            }
            HomeNoticeClickTarget.FIX_BATTERY -> {
                binding.cardHomeNotice.setOnClickListener { onFixBatteryClick() }
                binding.cardHomeNotice.isClickable = true
            }
            HomeNoticeClickTarget.NONE -> {
                binding.cardHomeNotice.setOnClickListener(null)
                binding.cardHomeNotice.isClickable = false
            }
        }
    }

    private fun hideSecondaryProfileRiskCard(binding: FragmentHomeBinding) {
        binding.cardSecondaryProfileRisk.visibility = View.GONE
        binding.cardSecondaryProfileRisk.setOnClickListener(null)
        binding.cardSecondaryProfileRisk.isClickable = false
        binding.btnManageSecondaryProfile.setOnClickListener(null)
    }

    private fun formatHighRiskProfileDesc(
        ctx: Context,
        profileRisk: SecondaryProfileRiskResult.HighRisk
    ): String {
        val separator = ctx.getString(R.string.home_list_separator)
        return when (profileRisk.reason) {
            HighRiskReason.RISKY_CLONED_APPS -> {
                val apps = profileRisk.riskyAppNames.joinToString(separator)
                ctx.getString(R.string.home_notice_risky_profile_apps_desc, apps)
            }
            HighRiskReason.NON_CLONE_PROFILE_PRESENT ->
                ctx.getString(R.string.home_notice_risky_profile_non_clone_desc)
            HighRiskReason.UNINSPECTABLE_EMPTY_CLONE,
            HighRiskReason.UNRELIABLE_PROFILE_COUNT,
            HighRiskReason.UNKNOWN_UNVERIFIABLE_CLONED_APPS -> {
                if (profileRisk.riskyAppNames.isNotEmpty()) {
                    val apps = profileRisk.riskyAppNames.joinToString(separator)
                    ctx.getString(R.string.home_notice_risky_profile_uninspectable_apps_desc, apps)
                } else {
                    ctx.getString(R.string.home_notice_risky_profile_uninspectable_desc)
                }
            }
        }
    }

    private fun applyHeroShieldInactive(ctx: Context, binding: FragmentHomeBinding) {
        binding.tvHeroShieldStatus.text = ctx.getString(R.string.home_shield_inactive)
        binding.tvHeroShieldStatus.setTextColor(ContextCompat.getColor(ctx, R.color.shield_amber_calm))
        binding.tvHeroShieldStatus.setBackgroundResource(R.drawable.bg_shield_status_badge_amber)
        binding.frameHeroShieldGlow.setBackgroundResource(R.drawable.bg_hero_shield_inactive)
    }

    fun cancel() {
        renderGeneration++
        dnsStatusNoticeJob?.cancel()
        dnsStatusNoticeJob = null
        lastRenderedKey = null
    }

    companion object {
        @VisibleForTesting
        internal fun resolveHomeNoticeDecision(
            noticeState: UnaffiliatedDnsNoticeState,
            profileRisk: SecondaryProfileRiskResult,
            hasUnifiedNetworkNotice: Boolean = false,
            isDataSaverBlocked: Boolean,
            isBatteryUnexempt: Boolean
        ): HomeNoticeDecision {
            val effectiveDataSaver = !hasUnifiedNetworkNotice && isDataSaverBlocked
            val primaryKind = when (noticeState) {
                UnaffiliatedDnsNoticeState.EMERGENCY_VPN_ACTIVE,
                UnaffiliatedDnsNoticeState.DOT_LOCKED_NO_CUSTOMIZE -> ActiveHomeNoticeKind.UNAFFILIATED_DNS
                UnaffiliatedDnsNoticeState.NONE -> when {
                    effectiveDataSaver -> ActiveHomeNoticeKind.DATA_SAVER
                    isBatteryUnexempt -> ActiveHomeNoticeKind.BATTERY
                    else -> ActiveHomeNoticeKind.NONE
                }
            }
            val showRiskCard = noticeState == UnaffiliatedDnsNoticeState.NONE &&
                profileRisk is SecondaryProfileRiskResult.HighRisk
            return HomeNoticeDecision(
                primaryNoticeKind = primaryKind,
                showSecondaryProfileRiskCard = showRiskCard,
                primaryCardClickTarget = resolvePrimaryCardClickTarget(primaryKind)
            )
        }

        @VisibleForTesting
        internal fun resolvePrimaryCardClickTarget(kind: ActiveHomeNoticeKind): HomeNoticeClickTarget {
            return when (kind) {
                ActiveHomeNoticeKind.UNAFFILIATED_DNS -> HomeNoticeClickTarget.MANAGE_SECONDARY_PROFILES
                ActiveHomeNoticeKind.DATA_SAVER -> HomeNoticeClickTarget.FIX_DATA_SAVER
                ActiveHomeNoticeKind.BATTERY -> HomeNoticeClickTarget.FIX_BATTERY
                ActiveHomeNoticeKind.NONE,
                ActiveHomeNoticeKind.ERROR,
                ActiveHomeNoticeKind.NOT_DEVICE_OWNER,
                ActiveHomeNoticeKind.SHIELD_NEEDS_ENFORCE -> HomeNoticeClickTarget.NONE
            }
        }

        @VisibleForTesting
        internal fun shouldSkipRender(
            lastKey: Pair<ProtectionUiState, Boolean>?,
            newKey: Pair<ProtectionUiState, Boolean>,
            force: Boolean
        ): Boolean = !force && newKey == lastKey
    }
}
