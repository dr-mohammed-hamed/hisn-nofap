package com.drmohammed.antiporn.banking

import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Manages temporary per-app Local DNS VPN bypass sessions for zero-rated telecom apps
 * (e.g., Ana Vodafone) so they can connect via carrier DNS without internet/balance
 * while keeping all other device traffic filtered through Hisn's Local DNS VPN.
 */
object TelecomZeroRatedBypassManager {

    private const val TAG = "AntiPorn_ZeroRatedBypass"
    private const val PREFS_NAME = "hisn_banking_cloak_prefs"
    private const val KEY_BYPASS_PACKAGE = "zero_rated_bypass_package"
    private const val KEY_BYPASS_EXPIRES_AT_MS = "zero_rated_bypass_expires_at_ms"
    private const val KEY_BYPASS_BOOT_COUNT = "zero_rated_bypass_boot_count"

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

    @Synchronized
    fun activate(
        context: Context,
        targetPackage: String,
        durationMs: Long = BankingCloakManager.CLOAK_TIMEOUT_MS
    ): Boolean {
        if (!BankingAppRegistry.isZeroRatedTelecom(targetPackage)) {
            Timber.tag(TAG).e("Rejecting zero-rated bypass for non-telecom package: $targetPackage")
            return false
        }
        val appContext = context.applicationContext ?: context
        val expiresAt = currentTrustedNow(appContext) + durationMs.coerceAtLeast(1_000L)
        activeBypassPackage = targetPackage
        bypassExpiresAtMs = expiresAt
        persistState(appContext, targetPackage, expiresAt)
        Timber.tag(TAG).i("Activated temporary Local DNS zero-rated bypass for $targetPackage (durationMs=$durationMs)")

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
            Timber.tag(TAG).i("Cleared zero-rated bypass state (reconcileVpn=$reconcileVpn)")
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
                Timber.tag(TAG).i("Zero-rated bypass expired in memory for $inMemoryPkg; clearing")
                activeBypassPackage = null
                bypassExpiresAtMs = 0L
                clearPersistedState(appContext)
                triggerVpnReconcile(appContext)
                return null
            }
            return inMemoryPkg
        }

        val prefs = getPrefs(appContext) ?: return null
        val persistedPkg = prefs.getString(KEY_BYPASS_PACKAGE, null)?.takeIf { it.isNotBlank() } ?: return null
        if (!BankingAppRegistry.isZeroRatedTelecom(persistedPkg)) {
            Timber.tag(TAG).w("Clearing invalid persisted zero-rated bypass package: $persistedPkg")
            clearPersistedState(appContext)
            triggerVpnReconcile(appContext)
            return null
        }
        val savedBoot = prefs.getInt(KEY_BYPASS_BOOT_COUNT, -1)
        val currentBoot = readBootCount(appContext)
        if (savedBoot >= 0 && currentBoot >= 0 && savedBoot != currentBoot) {
            Timber.tag(TAG).i("Clearing stale zero-rated bypass after reboot (savedBoot=$savedBoot, currBoot=$currentBoot)")
            clearPersistedState(appContext)
            triggerVpnReconcile(appContext)
            return null
        }

        val persistedExpiry = prefs.getLong(KEY_BYPASS_EXPIRES_AT_MS, 0L)
        if (persistedExpiry <= 0L || now >= persistedExpiry) {
            Timber.tag(TAG).i("Clearing expired persisted zero-rated bypass for $persistedPkg")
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
                        CurfewVpnDnsBridge.reconcileNonBlackholeVpnAndDns(appContext)
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed reconciling VPN/DNS for zero-rated telecom bypass")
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
            Timber.tag(TAG).w(e, "Failed notifying WaqfaForegroundWatcher of zero-rated bypass")
        }
    }

    private fun persistState(appContext: Context, targetPackage: String, expiresAtMs: Long) {
        try {
            val bootCount = readBootCount(appContext)
            getPrefs(appContext)?.edit()
                ?.putString(KEY_BYPASS_PACKAGE, targetPackage)
                ?.putLong(KEY_BYPASS_EXPIRES_AT_MS, expiresAtMs)
                ?.putInt(KEY_BYPASS_BOOT_COUNT, bootCount)
                ?.apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed persisting zero-rated bypass state")
        }
    }

    private fun clearPersistedState(appContext: Context) {
        try {
            getPrefs(appContext)?.edit()
                ?.remove(KEY_BYPASS_PACKAGE)
                ?.remove(KEY_BYPASS_EXPIRES_AT_MS)
                ?.remove(KEY_BYPASS_BOOT_COUNT)
                ?.apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed clearing persisted zero-rated bypass state")
        }
    }

    private fun readPersistedPackage(appContext: Context): String? {
        return try {
            getPrefs(appContext)?.getString(KEY_BYPASS_PACKAGE, null)?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading persisted zero-rated bypass package")
            null
        }
    }

    private fun getPrefs(appContext: Context) = try {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "SharedPreferences unavailable in TelecomZeroRatedBypassManager")
        null
    }

    private fun readBootCount(appContext: Context): Int {
        bootCountProvider?.let { return it(appContext) }
        return try {
            val resolver = appContext.contentResolver ?: return -1
            Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading BOOT_COUNT in TelecomZeroRatedBypassManager")
            -1
        }
    }

    private fun currentTrustedNow(appContext: Context): Long {
        return try {
            TrustedTimeProvider.currentTimeMillis(appContext)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "TrustedTimeProvider.currentTimeMillis failed; falling back to elapsedRealtime")
            try {
                TrustedTimeProvider.elapsedRealtimeProvider()
            } catch (_: Exception) {
                TrustedTimeProvider.wallTimeProvider()
            }
        }
    }
}
