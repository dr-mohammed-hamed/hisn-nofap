package com.drmohammed.antiporn.banking

import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.AlwaysOnVpnPolicyBridge
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.fortress.model.EffectiveRestrictionProfile
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Manages temporary per-app VPN bypass sessions for whitelisted banking apps so they do not
 * trip Android TRANSPORT_VPN checks while Local DNS VPN or Curfew Blackhole VPN is active.
 * Coordinates with [AlwaysOnVpnPolicyBridge] to update lockdownAllowlist on API 29+.
 */
object BankingVpnBypassManager {

    private const val TAG = "AntiPorn_BankVpnBypass"
    private const val PREFS_NAME = "hisn_banking_cloak_prefs"
    private const val KEY_BANKING_BYPASS_PACKAGE = "banking_vpn_bypass_package"
    private const val KEY_BANKING_BYPASS_EXPIRES_AT_MS = "banking_vpn_bypass_expires_at_ms"
    private const val KEY_BANKING_BYPASS_BOOT_COUNT = "banking_vpn_bypass_boot_count"

    private val reconcileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconcileMutex = Mutex()

    @Volatile
    private var activeBypassPackage: String? = null

    @Volatile
    private var bypassExpiresAtMs: Long = 0L

    @VisibleForTesting
    @Volatile
    internal var vpnReconcileAction: ((Context) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var wakeForegroundWatcherAction: ((Context) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var bootCountProvider: ((Context) -> Int)? = null

    @VisibleForTesting
    @Volatile
    internal var policyProvider: ((Context) -> DevicePolicyBundle)? = null

    @VisibleForTesting
    @Volatile
    internal var restrictionProfileProvider: ((Context, DevicePolicyBundle) -> EffectiveRestrictionProfile)? = null

    @VisibleForTesting
    @Volatile
    internal var clockMsProvider: ((Context) -> Long)? = null

    @Synchronized
    fun activate(
        context: Context,
        targetPackage: String,
        durationMs: Long = BankingCloakManager.CLOAK_TIMEOUT_MS
    ): Boolean {
        if (!BankingAppRegistry.isAllowed(targetPackage)) {
            Timber.tag(TAG).e("Rejecting banking VPN bypass for non-whitelisted package: $targetPackage")
            return false
        }
        val appContext = context.applicationContext ?: context
        val policy = try {
            policyProvider?.invoke(appContext) ?: PolicyRepository.getInstance(appContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed loading policy for banking VPN bypass; failing closed")
            return false
        }
        if (targetPackage in policy.customBlacklistPackages) {
            Timber.tag(TAG).w("Rejecting banking VPN bypass for blacklisted package: $targetPackage")
            return false
        }
        val profile = try {
            restrictionProfileProvider?.invoke(appContext, policy)
                ?: EffectiveRestrictionResolver.resolve(appContext, policy = policy)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed resolving EffectiveRestrictionProfile for banking VPN bypass; failing closed")
            return false
        }
        if (profile.activeFortress?.isEmergency == true) {
            Timber.tag(TAG).w("Rejecting banking VPN bypass while Emergency Fortress is active")
            return false
        }

        val expiresAt = currentTrustedNow(appContext) + durationMs.coerceAtLeast(1_000L)
        activeBypassPackage = targetPackage
        bypassExpiresAtMs = expiresAt
        persistState(appContext, targetPackage, expiresAt)
        Timber.tag(TAG).i("Activated temporary banking VPN bypass for $targetPackage (durationMs=$durationMs)")
        BlackBoxRecorder.recordBanking(
            context = appContext,
            action = "BANKING_VPN_BYPASS_ACTIVATED",
            isSuccess = true,
            details = "pkg=$targetPackage, durationMs=$durationMs"
        )

        triggerVpnReconcile(appContext)
        wakeForegroundWatcher(appContext)
        return true
    }

    @Synchronized
    fun refreshExpiry(
        context: Context,
        durationMs: Long = BankingCloakManager.CLOAK_TIMEOUT_MS
    ) {
        val pkg = getActiveBypassPackage(context) ?: return
        val appContext = context.applicationContext ?: context
        val expiresAt = currentTrustedNow(appContext) + durationMs.coerceAtLeast(1_000L)
        bypassExpiresAtMs = expiresAt
        persistState(appContext, pkg, expiresAt)
    }

    @Synchronized
    fun clear(context: Context, reconcileVpn: Boolean = true) {
        val appContext = context.applicationContext ?: context
        val wasActive = activeBypassPackage != null || readPersistedPackage(appContext) != null
        activeBypassPackage = null
        bypassExpiresAtMs = 0L
        clearPersistedState(appContext)
        if (wasActive) {
            Timber.tag(TAG).i("Cleared banking VPN bypass state (reconcileVpn=$reconcileVpn)")
            BlackBoxRecorder.recordBanking(
                context = appContext,
                action = "BANKING_VPN_BYPASS_CLEARED",
                isSuccess = true,
                details = "reconcileVpn=$reconcileVpn"
            )
        }
        if (reconcileVpn && wasActive) {
            triggerVpnReconcile(appContext)
        }
    }

    @Synchronized
    fun getActiveBypassPackage(context: Context): String? {
        val appContext = context.applicationContext ?: context
        val now = currentTrustedNow(appContext)

        val inMemoryPkg = activeBypassPackage
        if (inMemoryPkg != null) {
            if (bypassExpiresAtMs <= 0L || now >= bypassExpiresAtMs) {
                Timber.tag(TAG).i("Banking VPN bypass expired in memory for $inMemoryPkg; clearing")
                activeBypassPackage = null
                bypassExpiresAtMs = 0L
                clearPersistedState(appContext)
                triggerVpnReconcile(appContext)
                return null
            }
            return inMemoryPkg
        }

        val prefs = getPrefs(appContext) ?: return null
        val persistedPkg = prefs.getString(KEY_BANKING_BYPASS_PACKAGE, null)?.takeIf { it.isNotBlank() } ?: return null
        if (!BankingAppRegistry.isAllowed(persistedPkg)) {
            Timber.tag(TAG).w("Clearing invalid persisted banking VPN bypass package: $persistedPkg")
            clearPersistedState(appContext)
            triggerVpnReconcile(appContext)
            return null
        }
        val savedBoot = prefs.getInt(KEY_BANKING_BYPASS_BOOT_COUNT, -1)
        val currentBoot = readBootCount(appContext)
        if (savedBoot >= 0 && currentBoot >= 0 && savedBoot != currentBoot) {
            Timber.tag(TAG).i("Clearing stale banking VPN bypass after reboot (savedBoot=$savedBoot, currBoot=$currentBoot)")
            clearPersistedState(appContext)
            triggerVpnReconcile(appContext)
            return null
        }

        val persistedExpiry = prefs.getLong(KEY_BANKING_BYPASS_EXPIRES_AT_MS, 0L)
        if (persistedExpiry <= 0L || now >= persistedExpiry) {
            Timber.tag(TAG).i("Clearing expired persisted banking VPN bypass for $persistedPkg")
            clearPersistedState(appContext)
            triggerVpnReconcile(appContext)
            return null
        }

        activeBypassPackage = persistedPkg
        bypassExpiresAtMs = persistedExpiry
        return persistedPkg
    }

    fun isBypassActive(context: Context): Boolean = getActiveBypassPackage(context) != null

    fun getActiveBypassPackagesSet(context: Context): Set<String> {
        val pkg = getActiveBypassPackage(context) ?: return emptySet()
        return setOf(pkg)
    }

    @VisibleForTesting
    @Synchronized
    fun resetForTesting() {
        activeBypassPackage = null
        bypassExpiresAtMs = 0L
        vpnReconcileAction = null
        wakeForegroundWatcherAction = null
        bootCountProvider = null
        policyProvider = null
        restrictionProfileProvider = null
        clockMsProvider = null
    }

    private fun triggerVpnReconcile(appContext: Context) {
        val override = vpnReconcileAction
        if (override != null) {
            override.invoke(appContext)
            return
        }
        reconcileScope.launch {
            try {
                reconcileMutex.withLock {
                    ProtectionTransitionGuard.runInternalTransition {
                        if (CurfewBlackholeVpnService.currentMode == CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE) {
                            AlwaysOnVpnPolicyBridge.syncLockdownAllowlistForBankingBypass(appContext)
                            CurfewBlackholeVpnService.syncPolicy(appContext)
                        } else if (CurfewBlackholeVpnService.isServiceOrTunnelActive()) {
                            AlwaysOnVpnPolicyBridge.syncLockdownAllowlistForBankingBypass(appContext)
                            CurfewVpnDnsBridge.reconcileNonBlackholeVpnAndDns(appContext)
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed reconciling VPN/DNS for banking VPN bypass")
            }
        }
    }

    private fun wakeForegroundWatcher(appContext: Context) {
        val override = wakeForegroundWatcherAction
        if (override != null) {
            override.invoke(appContext)
            return
        }
        try {
            WaqfaForegroundWatcher.getInstance(appContext).notifyConfigChanged()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed notifying WaqfaForegroundWatcher of banking VPN bypass")
        }
    }

    private fun persistState(appContext: Context, targetPackage: String, expiresAtMs: Long) {
        try {
            val bootCount = readBootCount(appContext)
            getPrefs(appContext)?.edit()
                ?.putString(KEY_BANKING_BYPASS_PACKAGE, targetPackage)
                ?.putLong(KEY_BANKING_BYPASS_EXPIRES_AT_MS, expiresAtMs)
                ?.putInt(KEY_BANKING_BYPASS_BOOT_COUNT, bootCount)
                ?.apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed persisting banking VPN bypass state")
        }
    }

    private fun clearPersistedState(appContext: Context) {
        try {
            getPrefs(appContext)?.edit()
                ?.remove(KEY_BANKING_BYPASS_PACKAGE)
                ?.remove(KEY_BANKING_BYPASS_EXPIRES_AT_MS)
                ?.remove(KEY_BANKING_BYPASS_BOOT_COUNT)
                ?.apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed clearing persisted banking VPN bypass state")
        }
    }

    private fun readPersistedPackage(appContext: Context): String? {
        return try {
            getPrefs(appContext)?.getString(KEY_BANKING_BYPASS_PACKAGE, null)?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading persisted banking VPN bypass package")
            null
        }
    }

    private fun getPrefs(appContext: Context) = try {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "SharedPreferences unavailable in BankingVpnBypassManager")
        null
    }

    private fun readBootCount(appContext: Context): Int {
        bootCountProvider?.let { return it(appContext) }
        return try {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "BOOT_COUNT unavailable")
            -1
        }
    }

    private fun currentTrustedNow(appContext: Context): Long {
        clockMsProvider?.let { return it(appContext) }
        return try {
            TrustedTimeProvider.currentTimeMillis(appContext)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "TrustedTimeProvider unavailable in BankingVpnBypassManager; falling back to system clock")
            System.currentTimeMillis()
        }
    }
}
