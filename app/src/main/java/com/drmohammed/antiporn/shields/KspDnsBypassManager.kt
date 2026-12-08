package com.drmohammed.antiporn.shields

import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Manages a short-lived per-app Local DNS VPN bypass session exclusively for Samsung Knox
 * license activation (both KSP and KLMS Agent) while keeping all other device traffic filtered.
 */
object KspDnsBypassManager {

    private const val TAG = "AntiPorn_KspDnsBypass"
    private const val PREFS_NAME = "hisn_ksp_dns_bypass_prefs"
    private const val KEY_EXPIRES_AT_MS = "ksp_dns_bypass_expires_at_ms"
    private const val KEY_BOOT_COUNT = "ksp_dns_bypass_boot_count"

    const val KLMS_AGENT_PACKAGE = "com.samsung.klmsagent"
    const val DEFAULT_BYPASS_DURATION_MS = 120_000L

    val KNOX_LICENSE_BYPASS_PACKAGES: Set<String> = setOf(
        SamsungGalaxyStoreHelper.KSP_PACKAGE,
        KLMS_AGENT_PACKAGE
    )

    private val reconcileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconcileMutex = Mutex()

    @Volatile
    private var bypassExpiresAtMs: Long = 0L

    @Volatile
    private var expiryJob: Job? = null

    @VisibleForTesting
    @Volatile
    internal var vpnReconcileAction: ((Context) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var bootCountProvider: ((Context) -> Int)? = null

    @VisibleForTesting
    @Volatile
    internal var scheduleAutoExpiry: Boolean = true

    @Synchronized
    fun activate(
        context: Context,
        durationMs: Long = DEFAULT_BYPASS_DURATION_MS
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val safeDuration = durationMs.coerceIn(10_000L, 180_000L)
        synchronized(this) {
            val expiresAt = currentMonotonicNow() + safeDuration
            bypassExpiresAtMs = expiresAt
            persistState(appContext, expiresAt)
            Timber.tag(TAG).i(
                "Activated temporary Knox DNS bypass for %s (durationMs=%d)",
                KNOX_LICENSE_BYPASS_PACKAGES,
                safeDuration
            )
            if (scheduleAutoExpiry) {
                expiryJob?.cancel()
                expiryJob = reconcileScope.launch {
                    delay(safeDuration + 500L)
                    clear(appContext, reconcileVpn = true)
                }
            }
        }
        triggerVpnReconcile(appContext)
        return true
    }

    fun clear(context: Context, reconcileVpn: Boolean = true) {
        val appContext = context.applicationContext ?: context
        val wasActive = synchronized(this) {
            val active = bypassExpiresAtMs > 0L || readPersistedExpiry(appContext) > 0L
            bypassExpiresAtMs = 0L
            expiryJob?.cancel()
            expiryJob = null
            clearPersistedState(appContext)
            if (active) {
                Timber.tag(TAG).i("Cleared temporary Knox DNS bypass (reconcileVpn=%s)", reconcileVpn)
            }
            active
        }
        if (reconcileVpn && wasActive) {
            triggerVpnReconcile(appContext)
        }
    }

    fun clearForTeardown(context: Context) {
        clear(context, reconcileVpn = false)
    }

    fun isBypassActive(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        var shouldReconcile = false
        val active = synchronized(this) {
            val now = currentMonotonicNow()

            if (bypassExpiresAtMs > 0L) {
                if (now >= bypassExpiresAtMs) {
                    bypassExpiresAtMs = 0L
                    expiryJob?.cancel()
                    expiryJob = null
                    clearPersistedState(appContext)
                    shouldReconcile = true
                    return@synchronized false
                }
                return@synchronized true
            }

            val prefs = getPrefs(appContext) ?: return@synchronized false
            val persistedExpiry = prefs.getLong(KEY_EXPIRES_AT_MS, 0L)
            if (persistedExpiry <= 0L) return@synchronized false

            val savedBoot = prefs.getInt(KEY_BOOT_COUNT, -1)
            val currentBoot = readBootCount(appContext)
            if (savedBoot < 0 || currentBoot < 0 || savedBoot != currentBoot || now >= persistedExpiry) {
                expiryJob?.cancel()
                expiryJob = null
                clearPersistedState(appContext)
                shouldReconcile = true
                return@synchronized false
            }

            bypassExpiresAtMs = persistedExpiry
            val remainingMs = (persistedExpiry - now).coerceAtLeast(0L)
            if (scheduleAutoExpiry && expiryJob?.isActive != true) {
                expiryJob = reconcileScope.launch {
                    delay(remainingMs + 500L)
                    clear(appContext, reconcileVpn = true)
                }
            }
            true
        }
        if (shouldReconcile) {
            triggerVpnReconcile(appContext)
        }
        return active
    }

    fun getActiveBypassPackagesSet(context: Context): Set<String> {
        return if (isBypassActive(context)) KNOX_LICENSE_BYPASS_PACKAGES else emptySet()
    }

    @VisibleForTesting
    @Synchronized
    fun resetForTesting() {
        bypassExpiresAtMs = 0L
        expiryJob?.cancel()
        expiryJob = null
        vpnReconcileAction = null
        bootCountProvider = null
        scheduleAutoExpiry = true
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
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed reconciling VPN/DNS for Knox DNS bypass")
            }
        }
    }

    private fun persistState(appContext: Context, expiresAtMs: Long) {
        try {
            val bootCount = readBootCount(appContext)
            getPrefs(appContext)?.edit()
                ?.putLong(KEY_EXPIRES_AT_MS, expiresAtMs)
                ?.putInt(KEY_BOOT_COUNT, bootCount)
                ?.apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed persisting Knox DNS bypass state")
        }
    }

    private fun clearPersistedState(appContext: Context) {
        try {
            getPrefs(appContext)?.edit()
                ?.remove(KEY_EXPIRES_AT_MS)
                ?.remove(KEY_BOOT_COUNT)
                ?.apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed clearing persisted Knox DNS bypass state")
        }
    }

    private fun readPersistedExpiry(appContext: Context): Long {
        return try {
            getPrefs(appContext)?.getLong(KEY_EXPIRES_AT_MS, 0L) ?: 0L
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading persisted Knox DNS bypass expiry")
            0L
        }
    }

    private fun getPrefs(appContext: Context) = try {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "SharedPreferences unavailable in KspDnsBypassManager")
        null
    }

    private fun readBootCount(appContext: Context): Int {
        bootCountProvider?.let { return it(appContext) }
        return try {
            val resolver = appContext.contentResolver ?: return -1
            Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading device BOOT_COUNT")
            -1
        }
    }

    private fun currentMonotonicNow(): Long = TrustedTimeProvider.elapsedRealtimeProvider()
}
