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
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.ui.ProtectionUiState
import com.google.android.material.color.MaterialColors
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

internal enum class HeroShieldVisualState {
    LOADING,
    ACTIVE,
    PARTIAL,
    INACTIVE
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
    private var defaultHeroStrokeWidth: Int? = null
    private var defaultHeroStrokeColor: Int? = null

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
                binding.homeCards.cardHomeNotice.visibility = View.GONE
                binding.homeCards.btnHomeNoticeAction.visibility = View.GONE
                binding.homeCards.btnHomeNoticeAction.setOnClickListener(null)
                binding.homeCards.btnEnforceNow.visibility = View.VISIBLE
                binding.homeCards.btnEnforceNow.isEnabled = false
                binding.homeCards.btnEnforceNow.setText(R.string.btn_enforcing)
                applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.NONE)
                hideSecondaryProfileRiskCard(binding)
                applyHeroShieldLoading(ctx, binding)
            }
            is ProtectionUiState.Error -> {
                binding.homeCards.btnEnforceNow.visibility = View.VISIBLE
                binding.homeCards.btnEnforceNow.isEnabled = !isApplying
                binding.homeCards.btnEnforceNow.setText(if (isApplying) R.string.btn_enforcing else R.string.btn_enforce_now)
                binding.homeCards.cardHomeNotice.visibility = View.VISIBLE
                binding.homeCards.btnHomeNoticeAction.visibility = View.GONE
                binding.homeCards.btnHomeNoticeAction.setOnClickListener(null)
                binding.homeCards.tvHomeNoticeTitle.text = ctx.getString(R.string.status_need_enforce_title)
                binding.homeCards.tvHomeNoticeDesc.text = state.message
                applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.ERROR)
                hideSecondaryProfileRiskCard(binding)
                applyHeroShieldInactive(ctx, binding, isPartial = false)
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
        binding.homeCards.btnEnforceNow.isEnabled = canEnforce
        binding.homeCards.btnEnforceNow.setText(if (canEnforce) R.string.btn_enforce_now else R.string.btn_enforcing)

        if (!state.isDeviceOwner) {
            binding.homeCards.cardHomeNotice.visibility = View.VISIBLE
            binding.homeCards.btnEnforceNow.visibility = View.VISIBLE
            binding.homeCards.btnHomeNoticeAction.visibility = View.GONE
            binding.homeCards.btnHomeNoticeAction.setOnClickListener(null)
            binding.homeCards.tvHomeNoticeTitle.text = ctx.getString(R.string.status_no_device_owner_title)
            binding.homeCards.tvHomeNoticeDesc.text = ctx.getString(R.string.status_no_device_owner_desc)
            binding.homeCards.btnEnforceNow.setText(if (canEnforce) R.string.btn_activate_device_owner_now else R.string.btn_enforcing)
            applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.NOT_DEVICE_OWNER)
            hideSecondaryProfileRiskCard(binding)
            applyHeroShieldInactive(ctx, binding, isPartial = false)
            return
        }
        val isHealthy: (ShieldStatus?) -> Boolean = { status ->
            status is ShieldStatus.Active || status is ShieldStatus.Unsupported
        }
        val visualState = resolveHeroShieldVisualState(state)
        val allActive = visualState == HeroShieldVisualState.ACTIVE
        val appCtx = ctx.applicationContext

        if (allActive) {
            binding.tvHeroShieldStatus.text = ctx.getString(R.string.home_shield_active)
            binding.tvHeroShieldStatus.setTextColor(
                MaterialColors.getColor(
                    binding.tvHeroShieldStatus,
                    R.attr.colorSuccess,
                    ContextCompat.getColor(ctx, R.color.status_green)
                )
            )
            setBackgroundResourcePreservingPadding(binding.tvHeroShieldStatus, R.drawable.bg_shield_status_badge)
            binding.layoutHeroShield.contentDescription = buildString {
                append(ctx.getString(R.string.home_shield_active))
                append(". ")
                append(ctx.getString(R.string.home_shield_active_summary))
            }
            binding.frameHeroShieldGlow.setBackgroundResource(R.drawable.bg_hero_shield_glow)
            binding.frameHeroShieldGlow.alpha = 1f
        } else {
            binding.homeCards.cardHomeNotice.visibility = View.VISIBLE
            binding.homeCards.btnEnforceNow.visibility = View.VISIBLE
            binding.homeCards.btnHomeNoticeAction.visibility = View.GONE
            binding.homeCards.btnHomeNoticeAction.setOnClickListener(null)
            val failingShield = ProtectionEngine.shields.firstOrNull { !isHealthy(state.shields[it.id]) }
            val failingStatus = failingShield?.let { state.shields[it.id] }
            val shieldTitle = failingShield?.let { ctx.getString(it.titleResId) }
            binding.homeCards.tvHomeNoticeTitle.text = if (shieldTitle != null) {
                ctx.getString(R.string.status_shield_need_enforce_format, shieldTitle)
            } else {
                ctx.getString(R.string.status_need_enforce_title)
            }
            binding.homeCards.tvHomeNoticeDesc.text = when (failingStatus) {
                is ShieldStatus.NeedsEnforcement -> failingStatus.reason
                is ShieldStatus.Disabled -> failingStatus.warning
                else -> ctx.getString(R.string.status_need_enforce_desc)
            }
            applyPrimaryNoticeCardClick(binding, ActiveHomeNoticeKind.SHIELD_NEEDS_ENFORCE)
            hideSecondaryProfileRiskCard(binding)
            applyHeroShieldInactive(ctx, binding, isPartial = visualState == HeroShieldVisualState.PARTIAL)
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
                    b.homeCards.btnEnforceNow.setText(R.string.btn_grant_emergency_vpn_consent)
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
                binding.homeCards.cardHomeNotice.visibility = View.VISIBLE
                binding.homeCards.btnEnforceNow.visibility = View.VISIBLE
                binding.homeCards.btnHomeNoticeAction.visibility = View.GONE
                binding.homeCards.btnHomeNoticeAction.setOnClickListener(null)
                if (noticeState == UnaffiliatedDnsNoticeState.EMERGENCY_VPN_ACTIVE) {
                    val resolvedSummary = cloneSummary ?: ctx.getString(R.string.profile_empty_container_hint)
                    binding.homeCards.tvHomeNoticeTitle.text = ctx.getString(R.string.dialog_cloned_app_resolution_title)
                    binding.homeCards.tvHomeNoticeDesc.text = ctx.getString(R.string.shield_dns_emergency_vpn_active_notice, resolvedSummary)
                } else {
                    val activeHost = currentGlobalHost?.takeIf { it.isNotBlank() } ?: DnsShield.DEFAULT_DNS_HOST
                    binding.homeCards.tvHomeNoticeTitle.text = ctx.getString(R.string.dialog_cloned_app_resolution_title)
                    binding.homeCards.tvHomeNoticeDesc.text = ctx.getString(R.string.shield_dns_unaffiliated_dot_locked_notice, activeHost)
                }
            }
            ActiveHomeNoticeKind.DATA_SAVER -> {
                binding.homeCards.cardHomeNotice.visibility = View.VISIBLE
                binding.homeCards.btnEnforceNow.visibility = View.GONE
                binding.homeCards.tvHomeNoticeTitle.text = ctx.getString(R.string.home_notice_data_saver_title)
                binding.homeCards.tvHomeNoticeDesc.text = ctx.getString(R.string.home_notice_data_saver_desc)
                binding.homeCards.btnHomeNoticeAction.visibility = View.VISIBLE
                binding.homeCards.btnHomeNoticeAction.setText(R.string.btn_fix_data_saver_now)
                binding.homeCards.btnHomeNoticeAction.setOnClickListener { onFixDataSaverClick() }
            }
            ActiveHomeNoticeKind.BATTERY -> {
                binding.homeCards.cardHomeNotice.visibility = View.VISIBLE
                binding.homeCards.btnEnforceNow.visibility = View.GONE
                binding.homeCards.tvHomeNoticeTitle.text = ctx.getString(R.string.home_notice_battery_title)
                binding.homeCards.tvHomeNoticeDesc.text = ctx.getString(R.string.home_notice_battery_desc)
                binding.homeCards.btnHomeNoticeAction.visibility = View.VISIBLE
                binding.homeCards.btnHomeNoticeAction.setText(R.string.btn_fix_battery_now)
                binding.homeCards.btnHomeNoticeAction.setOnClickListener { onFixBatteryClick() }
            }
            ActiveHomeNoticeKind.NONE,
            ActiveHomeNoticeKind.ERROR,
            ActiveHomeNoticeKind.NOT_DEVICE_OWNER,
            ActiveHomeNoticeKind.SHIELD_NEEDS_ENFORCE -> {
                binding.homeCards.cardHomeNotice.visibility = View.GONE
                binding.homeCards.btnEnforceNow.visibility = View.VISIBLE
                binding.homeCards.btnHomeNoticeAction.visibility = View.GONE
                binding.homeCards.btnHomeNoticeAction.setOnClickListener(null)
            }
        }
        applyPrimaryNoticeCardClick(binding, decision.primaryNoticeKind)

        if (decision.showSecondaryProfileRiskCard && profileRisk is SecondaryProfileRiskResult.HighRisk) {
            binding.homeCards.cardSecondaryProfileRisk.visibility = View.VISIBLE
            binding.homeCards.tvSecondaryProfileRiskTitle.text = ctx.getString(R.string.home_notice_risky_profile_title)
            binding.homeCards.tvSecondaryProfileRiskDesc.text = formatHighRiskProfileDesc(ctx, profileRisk)
            binding.homeCards.cardSecondaryProfileRisk.setOnClickListener { onManageSecondaryProfilesClick() }
            binding.homeCards.cardSecondaryProfileRisk.isClickable = true
            binding.homeCards.btnManageSecondaryProfile.setOnClickListener { onManageSecondaryProfilesClick() }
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
                binding.homeCards.cardHomeNotice.setOnClickListener { onManageSecondaryProfilesClick() }
                binding.homeCards.cardHomeNotice.isClickable = true
            }
            HomeNoticeClickTarget.FIX_DATA_SAVER -> {
                binding.homeCards.cardHomeNotice.setOnClickListener { onFixDataSaverClick() }
                binding.homeCards.cardHomeNotice.isClickable = true
            }
            HomeNoticeClickTarget.FIX_BATTERY -> {
                binding.homeCards.cardHomeNotice.setOnClickListener { onFixBatteryClick() }
                binding.homeCards.cardHomeNotice.isClickable = true
            }
            HomeNoticeClickTarget.NONE -> {
                binding.homeCards.cardHomeNotice.setOnClickListener(null)
                binding.homeCards.cardHomeNotice.isClickable = false
            }
        }
    }

    private fun hideSecondaryProfileRiskCard(binding: FragmentHomeBinding) {
        binding.homeCards.cardSecondaryProfileRisk.visibility = View.GONE
        binding.homeCards.cardSecondaryProfileRisk.setOnClickListener(null)
        binding.homeCards.cardSecondaryProfileRisk.isClickable = false
        binding.homeCards.btnManageSecondaryProfile.setOnClickListener(null)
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

    private fun setBackgroundResourcePreservingPadding(view: View, resId: Int) {
        val pStart = view.paddingStart
        val pTop = view.paddingTop
        val pEnd = view.paddingEnd
        val pBottom = view.paddingBottom
        view.setBackgroundResource(resId)
        view.setPaddingRelative(pStart, pTop, pEnd, pBottom)
    }

    private fun applyHeroShieldLoading(ctx: Context, binding: FragmentHomeBinding) {
        binding.tvHeroShieldStatus.text = ctx.getString(R.string.home_shield_checking)
        binding.tvHeroShieldStatus.setTextColor(
            MaterialColors.getColor(
                binding.tvHeroShieldStatus,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                ContextCompat.getColor(ctx, R.color.md_theme_light_onSurfaceVariant)
            )
        )
        setBackgroundResourcePreservingPadding(binding.tvHeroShieldStatus, R.drawable.bg_shield_status_badge_neutral)
        binding.layoutHeroShield.contentDescription = buildString {
            append(ctx.getString(R.string.home_shield_checking))
            append(". ")
            append(ctx.getString(R.string.home_shield_checking_hint))
        }
        binding.frameHeroShieldGlow.setBackgroundResource(R.drawable.bg_hero_shield_glow)
        binding.frameHeroShieldGlow.alpha = 0.7f
    }

    private fun applyHeroShieldInactive(
        ctx: Context,
        binding: FragmentHomeBinding,
        isPartial: Boolean
    ) {
        val statusText = ctx.getString(
            if (isPartial) R.string.home_shield_partial else R.string.home_shield_inactive
        )
        binding.tvHeroShieldStatus.text = statusText
        binding.layoutHeroShield.contentDescription = buildString {
            append(statusText)
            append(". ")
            append(ctx.getString(R.string.home_shield_tap_hint))
        }
        binding.tvHeroShieldStatus.setTextColor(
            MaterialColors.getColor(
                binding.tvHeroShieldStatus,
                R.attr.colorCaution,
                ContextCompat.getColor(ctx, R.color.shield_amber_calm)
            )
        )
        setBackgroundResourcePreservingPadding(binding.tvHeroShieldStatus, R.drawable.bg_shield_status_badge_amber)
        binding.frameHeroShieldGlow.setBackgroundResource(R.drawable.bg_hero_shield_inactive)
        binding.frameHeroShieldGlow.alpha = 1f
    }

    fun applyHeroStyle(style: PlusHeroStyleId) {
        val binding = bindingProvider() ?: return
        val dp = binding.root.resources.displayMetrics.density
        if (defaultHeroStrokeWidth == null) {
            defaultHeroStrokeWidth = binding.layoutHeroShield.strokeWidth
            defaultHeroStrokeColor = binding.layoutHeroShield.strokeColor
        }
        val baseGlowAlpha = if (lastRenderedKey?.first is ProtectionUiState.Loading) 0.7f else 1f
        when (style) {
            PlusHeroStyleId.CLASSIC -> {
                binding.ivHeroGeometricOverlay.visibility = View.GONE
                binding.layoutHeroShield.strokeWidth = defaultHeroStrokeWidth ?: 0
                defaultHeroStrokeColor?.let { binding.layoutHeroShield.strokeColor = it }
                binding.frameHeroShieldGlow.alpha = baseGlowAlpha
            }
            PlusHeroStyleId.GEOMETRIC -> {
                binding.ivHeroGeometricOverlay.visibility = View.VISIBLE
                binding.layoutHeroShield.strokeWidth = (1.5f * dp).toInt()
                binding.layoutHeroShield.strokeColor = MaterialColors.getColor(
                    binding.layoutHeroShield,
                    R.attr.colorPlusGold
                )
                binding.frameHeroShieldGlow.alpha = baseGlowAlpha
            }
            PlusHeroStyleId.MINIMAL -> {
                binding.ivHeroGeometricOverlay.visibility = View.GONE
                binding.layoutHeroShield.strokeWidth = 0
                binding.frameHeroShieldGlow.alpha = if (lastRenderedKey?.first is ProtectionUiState.Loading) 0.7f else 0.85f
            }
        }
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
        internal fun resolveHeroShieldVisualState(
            state: ProtectionUiState,
            requiredShieldIds: List<String> = ProtectionEngine.shields.map { it.id }
        ): HeroShieldVisualState {
            return when (state) {
                is ProtectionUiState.Loading -> HeroShieldVisualState.LOADING
                is ProtectionUiState.Error -> HeroShieldVisualState.INACTIVE
                is ProtectionUiState.Success -> {
                    if (!state.isDeviceOwner) {
                        HeroShieldVisualState.INACTIVE
                    } else {
                        val isHealthy: (ShieldStatus?) -> Boolean = { status ->
                            status is ShieldStatus.Active || status is ShieldStatus.Unsupported
                        }
                        when {
                            requiredShieldIds.all { isHealthy(state.shields[it]) } -> HeroShieldVisualState.ACTIVE
                            requiredShieldIds.any { state.shields[it] is ShieldStatus.Active } -> HeroShieldVisualState.PARTIAL
                            else -> HeroShieldVisualState.INACTIVE
                        }
                    }
                }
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
