package com.drmohammed.antiporn.assistant.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.core.content.pm.PackageInfoCompat
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusAppLockPolicy
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.model.PlusAccountSnapshot
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.provisioning.engine.ActivationBlockReason
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import timber.log.Timber
import java.util.Locale

object DeviceContextCollector {

    private const val TAG = "Hisn_DeviceContext"

    fun collect(
        context: Context,
        hasAnySelfControlLock: Boolean = false,
        selfControlLockStore: SelfControlLockStore? = null,
        plusEntitlementManager: PlusEntitlementManager? = null,
        plusAppearanceStore: PlusAppearanceStore? = null
    ): DeviceContextSnapshot {
        val appContext = context.applicationContext
        val (versionName, versionCode) = resolveVersionInfo(appContext)
        val policy = runCatching {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to read policy snapshot for device context")
        }.getOrDefault(DevicePolicyBundle.defaultPolicy())

        val isWordShieldActive = policy.wordShieldConfig.isEffectivelyActive()
        val isPageShieldActive = policy.pageShieldConfig.isEnabled &&
            policy.pageShieldConfig.appPolicies.values.any { it.enabledPageIds.isNotEmpty() }
        val isWaqfaActive = policy.waqfaConfig.isEnabled && policy.waqfaConfig.targetPackages.isNotEmpty()
        val isAppLimitsActive = policy.appTimerConfig.isEffectivelyActive() ||
            policy.appScheduleConfig.isEffectivelyActive()

        val plusSnapshot = runCatching { plusEntitlementManager?.snapshot?.value }
            .onFailure { Timber.tag(TAG).w(it, "Failed to read Plus entitlement snapshot") }
            .getOrNull()
        val plusStatus = mapPlusStatus(plusSnapshot)

        val appearancePrefs = runCatching { plusAppearanceStore?.currentPrefs() }
            .onFailure { Timber.tag(TAG).w(it, "Failed to read Plus appearance prefs") }
            .getOrNull()
        val isAppLockEnabled = appearancePrefs?.let {
            PlusAppLockPolicy.isLockFeatureActive(
                isPlusActive = plusSnapshot?.isPlusActive == true,
                isLockEnabled = it.appBiometricLockEnabled
            )
        } ?: false
        val isStealthIconActive = appearancePrefs?.let { it.iconId != PlusIconId.DEFAULT } ?: false

        val netSnapshot = runCatching { AppNetworkHealthMonitor.state.value }
            .onFailure { Timber.tag(TAG).w(it, "Failed to read network health state") }
            .getOrNull()
        val networkHealthStatus = mapNetworkHealthStatus(netSnapshot?.activeIssue)
        val isDataSaverActive = isDataSaverEnabled(appContext, netSnapshot?.activeIssue)

        val privateDnsActive = isPrivateDnsHostnameActive(appContext)
        val privateDnsHost = if (privateDnsActive) readEffectiveDnsHostForClassification(appContext, policy.dnsHost) else ""
        val dnsModeSummary = mapDnsModeSummary(privateDnsActive, privateDnsHost)
        val browserFilterMode = mapBrowserFilterMode(policy.browserFilterMode)

        val lockStats = runCatching {
            selfControlLockStore?.let { store ->
                val inspection = CoreProtectionWallSpec.inspectCoreWall(store)
                Triple(
                    inspection.totalTargets > 0 && inspection.unlockedCount == 0,
                    store.getAllLockedTargetIds().size.coerceAtLeast(0),
                    store.getActiveEmergencyRecoveryTypes().isNotEmpty()
                )
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to read lock store diagnostics")
        }.getOrNull()

        val lastActivationErrorCode = runCatching {
            val state = ActivationOperationCoordinator.defaultInstance().state.value
            state.lastOutcomeReason?.name
                ?: state.blockReason.takeIf { it != ActivationBlockReason.NONE }?.name
                ?: ""
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to read activation error code")
        }.getOrDefault("")

        val isBankingCloakConfigured = runCatching {
            BankingAppRegistry.getInstalledPureBankingPackages(appContext).isNotEmpty()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to check banking app presence")
        }.getOrDefault(false)

        return DeviceContextSnapshot(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            appVersionName = versionName,
            appVersionCode = versionCode,
            channel = runCatching { OtaChannelManager.getChannel(appContext).wireName }
                .onFailure { Timber.tag(TAG).w(it, "Failed to read OTA channel") }
                .getOrDefault("stable"),
            isDeviceOwner = runCatching { ProtectionEngine.isDeviceOwner(appContext) }
                .onFailure { Timber.tag(TAG).w(it, "Failed to check Device Owner") }
                .getOrDefault(false),
            isAccessibilityEnabled = runCatching {
                HisnAccessibilityService.instance != null ||
                    AccessibilitySelfActivator.isServiceEnabledInSettings(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check Accessibility state") }
                .getOrDefault(false),
            isAccessibilityRequired = runCatching {
                AccessibilityPolicyCoordinator.isAccessibilityRequired(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check Accessibility requirement") }
                .getOrDefault(false),
            hasWriteSecureSettings = runCatching {
                AccessibilitySelfActivator.canWriteSecureSettings(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check WRITE_SECURE_SETTINGS") }
                .getOrDefault(false),
            isPrivateDnsActive = privateDnsActive,
            isVpnActive = isVpnTransportActive(appContext),
            isIgnoringBatteryOptimizations = runCatching {
                BatteryExemptionHelper.isIgnoringBatteryOptimizations(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check battery exemption") }
                .getOrDefault(false),
            isCurfewActive = runCatching {
                CurfewEnforcer.isEffectiveCurfewActive(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check curfew state") }
                .getOrDefault(false),
            isFortressActive = runCatching {
                FortressSessionController.isFortressActive(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check fortress state") }
                .getOrDefault(false),
            language = Locale.getDefault().language.ifBlank { "ar" },
            isCurfewEnabled = policy.isCurfewEnabled || policy.isWeekendCurfewEnabled,
            isWaqfaEnabled = isWaqfaActive,
            isWordShieldEnabled = isWordShieldActive,
            isPageShieldEnabled = isPageShieldActive,
            isHiddenBrowserShieldEnabled = policy.hiddenBrowserShieldConfig.isEffectivelyActive(),
            isYouTubeRestrictedEnabled = policy.isYouTubeRestrictedModeEnabled,
            isNewInstallsLocked = policy.lockNewInstallsUntilApproved,
            isDateTimeLocked = policy.isDateTimeLocked,
            isClearAppDataBlocked = !policy.isClearAppDataAllowed,
            isSupervised = policy.isSupervised,
            hasSelfControlLocks = hasAnySelfControlLock,
            isAppLimitsEnabled = isAppLimitsActive,
            plusStatus = plusStatus,
            isAppLockEnabled = isAppLockEnabled,
            isStealthIconActive = isStealthIconActive,
            networkHealthStatus = networkHealthStatus,
            isDataSaverActive = isDataSaverActive,
            dnsModeSummary = dnsModeSummary,
            isFullSystemFilteringEnabled = policy.isFullSystemFilteringEnabled,
            isAdBlockingEnabled = policy.isAdBlockingEnabled,
            browserFilterMode = browserFilterMode,
            isCoreWallLocked = lockStats?.first ?: false,
            activeLockCount = lockStats?.second ?: 0,
            hasEmergencyRecoveryPending = lockStats?.third ?: false,
            isRecentsLockGuardEnabled = policy.isRecentsLockGuardEnabled,
            isBackgroundKeepAliveEnabled = policy.isBackgroundKeepAliveEnabled,
            lastActivationErrorCode = lastActivationErrorCode,
            isBankingCloakConfigured = isBankingCloakConfigured
        )
    }

    internal fun mapPlusStatus(snapshot: PlusAccountSnapshot?): String {
        if (snapshot == null) return "none"
        return when (val state = snapshot.state) {
            is PlusEntitlementState.Active -> when {
                state.isTrial -> "trial"
                state.isProvisionalPending -> "provisional"
                state.inGracePeriod -> "grace"
                else -> "active"
            }
            is PlusEntitlementState.PendingReview -> "pending_review"
            PlusEntitlementState.Free -> when {
                snapshot.trialJustExpired -> "expired"
                snapshot.latestRequest?.status.equals("REJECTED", ignoreCase = true) -> "rejected"
                snapshot.latestRequest?.status.equals("PENDING", ignoreCase = true) -> "pending_review"
                else -> "none"
            }
        }
    }

    internal fun mapNetworkHealthStatus(issue: AppNetworkHealthMonitor.NetworkHealthIssue?): String = when (issue) {
        null -> "healthy"
        AppNetworkHealthMonitor.NetworkHealthIssue.DNS_UNCERTAIN -> "degraded"
        AppNetworkHealthMonitor.NetworkHealthIssue.POST_UPDATE_UID_LOCKOUT,
        AppNetworkHealthMonitor.NetworkHealthIssue.EXTERNAL_VPN_CONFLICT,
        AppNetworkHealthMonitor.NetworkHealthIssue.DATA_SAVER_BLOCKED,
        AppNetworkHealthMonitor.NetworkHealthIssue.OEM_FIREWALL_BLOCKED -> "blocked"
    }

    internal fun mapDnsModeSummary(isPrivateDnsActive: Boolean, dnsHost: String): String {
        if (!isPrivateDnsActive) return "off"
        val normalized = dnsHost.trim().lowercase(Locale.ROOT)
        return when {
            normalized.isEmpty() -> "off"
            normalized.contains("cloudflare") -> "cloudflare_family"
            normalized.contains("adguard") -> "adguard_family"
            normalized.contains("controld") -> "controld"
            normalized.contains("cleanbrowsing") -> "cleanbrowsing"
            else -> "custom"
        }
    }

    internal fun mapBrowserFilterMode(mode: Int): String = when (mode) {
        DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST -> "blocklist"
        DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY -> "whitelist"
        else -> "off"
    }

    private fun readEffectiveDnsHostForClassification(context: Context, policyDnsHost: String): String {
        return runCatching {
            val specifier = Settings.Global.getString(context.contentResolver, "private_dns_specifier").orEmpty()
            if (specifier.isNotBlank()) return specifier
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNet = cm?.activeNetwork
                val lp = if (activeNet != null) cm.getLinkProperties(activeNet) else null
                val server = lp?.privateDnsServerName.orEmpty()
                if (server.isNotBlank()) return server
            }
            policyDnsHost
        }.getOrDefault(policyDnsHost)
    }

    private fun isDataSaverEnabled(
        context: Context,
        activeIssue: AppNetworkHealthMonitor.NetworkHealthIssue?
    ): Boolean {
        if (activeIssue == AppNetworkHealthMonitor.NetworkHealthIssue.DATA_SAVER_BLOCKED) return true
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
            } else {
                false
            }
        }.getOrDefault(false)
    }

    private fun isPrivateDnsHostnameActive(context: Context): Boolean {
        return runCatching {
            val mode = Settings.Global.getString(context.contentResolver, "private_dns_mode").orEmpty()
            val specifier = Settings.Global.getString(context.contentResolver, "private_dns_specifier").orEmpty()
            if (mode.equals("hostname", ignoreCase = true) && specifier.isNotBlank()) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNet = cm?.activeNetwork
                val lp = if (activeNet != null) cm.getLinkProperties(activeNet) else null
                if (lp != null && lp.isPrivateDnsActive && !lp.privateDnsServerName.isNullOrBlank()) {
                    return true
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun resolveVersionInfo(context: Context): Pair<String, Long> {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val name = info.versionName ?: "unknown"
            val code = PackageInfoCompat.getLongVersionCode(info)
            name to code
        }.getOrDefault("unknown" to 0L)
    }

    private fun isVpnTransportActive(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNet = cm.activeNetwork
            if (activeNet != null &&
                cm.getNetworkCapabilities(activeNet)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            ) {
                return true
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }
}
