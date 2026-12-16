package com.drmohammed.antiporn.core.network

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.network.dns.WifiRecoveryNotice
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Single Source of Truth state machine for diagnosing client-side network / UID blocking
 * conditions (post-update UID lockout, external VPN conflict, Data Saver, OEM firewall,
 * and uncertain DNS state) using real OS capability callbacks and socket failure evidence.
 */
object AppNetworkHealthMonitor {

    private const val TAG = "AntiPorn_NetHealth"
    private const val PREFS_NAME = "hisn_network_health_prefs"
    private const val KEY_LAST_OTA_BOOT_COUNT = "last_ota_boot_count"
    private const val KEY_LAST_OTA_TIMESTAMP_MS = "last_ota_timestamp_ms"
    private const val POST_UPDATE_WINDOW_MS = 24L * 60L * 60L * 1000L
    private const val FAST_REFUSAL_WINDOW_MS = 60_000L
    private const val MAX_TRACKED_HOSTS = 32

    /**
     * Ordered strictly by diagnostic priority (highest priority first).
     */
    enum class NetworkHealthIssue {
        POST_UPDATE_UID_LOCKOUT,
        EXTERNAL_VPN_CONFLICT,
        DATA_SAVER_BLOCKED,
        OEM_FIREWALL_BLOCKED,
        DNS_UNCERTAIN
    }

    data class NetworkHealthSnapshot(
        val activeIssue: NetworkHealthIssue? = null,
        val transport: String? = null,
        val isMetered: Boolean = false,
        val isBlockedByOs: Boolean = false,
        val hasExternalVpn: Boolean = false,
        val isPostUpdateSameBoot: Boolean = false,
        val lastFailureSource: String? = null,
        val lastErrno: String? = null,
        val updatedAtElapsedMs: Long = 0L
    )

    data class PostUpdateBootState(
        val lastOtaBootCount: Int,
        val lastOtaTimestampMs: Long,
        val currentBootCount: Int
    )

    private val lock = Any()
    private val _state = MutableStateFlow(NetworkHealthSnapshot())
    val state: StateFlow<NetworkHealthSnapshot> = _state.asStateFlow()

    @Volatile
    private var lastAppContext: Context? = null

    private var isValidated: Boolean = false
    private var isCaptivePortal: Boolean = false
    private var isMetered: Boolean = false
    private var isBlockedByOs: Boolean = false
    private var hasExternalVpn: Boolean = false
    private var currentTransport: String? = null
    private var lastNonNullTransport: String? = null

    private var hasExplicitPermissionDenial: Boolean = false
    private var hasObservedOutboundFailure: Boolean = false
    private var lastFailureSource: String? = null
    private var lastErrno: String? = null
    private val recentFastRefusalHosts = linkedMapOf<String, Long>()

    @VisibleForTesting
    @Volatile
    internal var elapsedClockMs: () -> Long = {
        try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }
    }

    @VisibleForTesting
    @Volatile
    internal var wallClockMs: () -> Long = { System.currentTimeMillis() }

    @VisibleForTesting
    @Volatile
    internal var postUpdateBootStateProvider: ((Context) -> PostUpdateBootState)? = null

    @VisibleForTesting
    @Volatile
    internal var isHisnVpnActiveProvider: (Context) -> Boolean = {
        CurfewBlackholeVpnService.isServiceOrTunnelActive()
    }

    @VisibleForTesting
    @Volatile
    internal var wifiRecoveryIssueProvider: () -> WifiRecoveryNotice.Issue? = {
        WifiRecoveryNotice.state.value
    }

    fun onNetworkStateChanged(
        validated: Boolean,
        captive: Boolean,
        metered: Boolean,
        blocked: Boolean,
        externalVpn: Boolean,
        transport: String?,
        context: Context? = null
    ): NetworkHealthSnapshot {
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null) {
            lastAppContext = appCtx
        }
        synchronized(lock) {
            if (lastNonNullTransport != null && transport != null && lastNonNullTransport != transport) {
                hasExplicitPermissionDenial = false
                hasObservedOutboundFailure = false
                recentFastRefusalHosts.clear()
                lastFailureSource = null
                lastErrno = null
            }
            if (transport != null) {
                lastNonNullTransport = transport
            }
            isValidated = validated
            isCaptivePortal = captive
            isMetered = metered
            isBlockedByOs = blocked
            hasExternalVpn = externalVpn
            currentTransport = transport
            return evaluateLocked(appCtx ?: lastAppContext)
        }
    }

    fun onOsBlockedChanged(
        blocked: Boolean,
        transport: String? = null,
        context: Context? = null
    ): NetworkHealthSnapshot {
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null) {
            lastAppContext = appCtx
        }
        synchronized(lock) {
            isBlockedByOs = blocked
            if (transport != null) {
                currentTransport = transport
            }
            return evaluateLocked(appCtx ?: lastAppContext)
        }
    }

    fun reportOutboundFailure(
        context: Context,
        source: String,
        error: Throwable,
        elapsedMs: Long,
        host: String? = null
    ): NetworkHealthSnapshot {
        val kind = SocketBlockClassifier.classify(error)
        val errno = SocketBlockClassifier.extractErrnoLabel(error)
        val fastRefusal = SocketBlockClassifier.isFastLocalRefusal(error, elapsedMs)
        val appCtx = context.applicationContext ?: context
        lastAppContext = appCtx

        synchronized(lock) {
            val now = elapsedClockMs()
            hasObservedOutboundFailure = true
            lastFailureSource = source
            lastErrno = errno

            if (kind == SocketBlockClassifier.SocketFailureKind.PERMISSION_DENIED) {
                hasExplicitPermissionDenial = true
            }
            if (fastRefusal && isValidated && !isCaptivePortal) {
                pruneFastRefusalHostsLocked(now)
                val hostKey = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: source
                recentFastRefusalHosts[hostKey] = now
                while (recentFastRefusalHosts.size > MAX_TRACKED_HOSTS) {
                    val eldest = recentFastRefusalHosts.entries.firstOrNull()?.key ?: break
                    recentFastRefusalHosts.remove(eldest)
                }
            }
            return evaluateLocked(appCtx)
        }
    }

    fun reportOutboundSuccess(source: String, context: Context? = null): NetworkHealthSnapshot {
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null) {
            lastAppContext = appCtx
        }
        synchronized(lock) {
            hasExplicitPermissionDenial = false
            hasObservedOutboundFailure = false
            isBlockedByOs = false
            recentFastRefusalHosts.clear()
            lastFailureSource = null
            lastErrno = null
            return evaluateLocked(appCtx ?: lastAppContext)
        }
    }

    fun evaluate(context: Context): NetworkHealthSnapshot {
        val appCtx = context.applicationContext ?: context
        lastAppContext = appCtx
        synchronized(lock) {
            return evaluateLocked(appCtx)
        }
    }

    fun describeForTelemetry(context: Context): String {
        val snap = evaluate(context)
        return "issue=${snap.activeIssue ?: "NONE"}, transport=${snap.transport ?: "NONE"}, " +
            "metered=${snap.isMetered}, osBlocked=${snap.isBlockedByOs}, " +
            "externalVpn=${snap.hasExternalVpn}, postUpdateSameBoot=${snap.isPostUpdateSameBoot}, " +
            "src=${snap.lastFailureSource ?: "-"}, errno=${snap.lastErrno ?: "-"}"
    }

    fun recordOtaInstallBootMarker(context: Context) {
        val appCtx = context.applicationContext ?: context
        try {
            val bootCount = readCurrentBootCount(appCtx)
            val nowWall = wallClockMs()
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putInt(KEY_LAST_OTA_BOOT_COUNT, bootCount)
                .putLong(KEY_LAST_OTA_TIMESTAMP_MS, nowWall)
                .commit()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed recording OTA boot marker")
        }
    }

    private fun evaluateLocked(context: Context?): NetworkHealthSnapshot {
        val now = elapsedClockMs()
        pruneFastRefusalHostsLocked(now)

        val postUpdateSameBoot = if (context != null) computePostUpdateSameBoot(context) else false
        val dataSaverBlocked = if (context != null) DataSaverGuard.isAppBlockedByDataSaver(context) else false
        val hisnVpnInactive = if (context != null) !isHisnVpnActiveProvider(context) else true
        val fastRefusalCount = recentFastRefusalHosts.size

        val issue = when {
            isValidated &&
                !isCaptivePortal &&
                !hasExternalVpn &&
                postUpdateSameBoot &&
                (hasExplicitPermissionDenial || fastRefusalCount >= 2) ->
                NetworkHealthIssue.POST_UPDATE_UID_LOCKOUT

            hasExternalVpn &&
                hisnVpnInactive &&
                (hasObservedOutboundFailure || isBlockedByOs) ->
                NetworkHealthIssue.EXTERNAL_VPN_CONFLICT

            dataSaverBlocked ->
                NetworkHealthIssue.DATA_SAVER_BLOCKED

            isValidated &&
                !isCaptivePortal &&
                (isBlockedByOs || hasExplicitPermissionDenial) ->
                NetworkHealthIssue.OEM_FIREWALL_BLOCKED

            wifiRecoveryIssueProvider() == WifiRecoveryNotice.Issue.UNCERTAIN ->
                NetworkHealthIssue.DNS_UNCERTAIN

            else -> null
        }

        val snapshot = NetworkHealthSnapshot(
            activeIssue = issue,
            transport = currentTransport,
            isMetered = isMetered,
            isBlockedByOs = isBlockedByOs,
            hasExternalVpn = hasExternalVpn,
            isPostUpdateSameBoot = postUpdateSameBoot,
            lastFailureSource = lastFailureSource,
            lastErrno = lastErrno,
            updatedAtElapsedMs = now
        )
        _state.value = snapshot
        return snapshot
    }

    fun getPostUpdateBootState(context: Context): PostUpdateBootState {
        val appCtx = context.applicationContext ?: context
        return postUpdateBootStateProvider?.invoke(appCtx) ?: readDefaultPostUpdateBootState(appCtx)
    }

    private fun computePostUpdateSameBoot(context: Context): Boolean {
        val bootState = getPostUpdateBootState(context)
        if (bootState.lastOtaTimestampMs <= 0L) return false
        if (bootState.currentBootCount < 0 || bootState.lastOtaBootCount < 0) return false
        val elapsedSinceOta = wallClockMs() - bootState.lastOtaTimestampMs
        if (elapsedSinceOta < 0L || elapsedSinceOta > POST_UPDATE_WINDOW_MS) return false
        return bootState.currentBootCount == bootState.lastOtaBootCount
    }

    private fun readDefaultPostUpdateBootState(context: Context): PostUpdateBootState {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastBoot = prefs.getInt(KEY_LAST_OTA_BOOT_COUNT, -1)
            val lastTs = prefs.getLong(KEY_LAST_OTA_TIMESTAMP_MS, 0L)
            val currentBoot = readCurrentBootCount(context)
            PostUpdateBootState(lastBoot, lastTs, currentBoot)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading post-update boot state")
            PostUpdateBootState(-1, 0L, -1)
        }
    }

    private fun readCurrentBootCount(context: Context): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading Settings.Global.BOOT_COUNT")
            -1
        }
    }

    private fun pruneFastRefusalHostsLocked(nowElapsedMs: Long) {
        val iterator = recentFastRefusalHosts.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val age = nowElapsedMs - entry.value
            if (age < 0L || age > FAST_REFUSAL_WINDOW_MS) {
                iterator.remove()
            }
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        synchronized(lock) {
            lastAppContext = null
            isValidated = false
            isCaptivePortal = false
            isMetered = false
            isBlockedByOs = false
            hasExternalVpn = false
            currentTransport = null
            lastNonNullTransport = null
            hasExplicitPermissionDenial = false
            hasObservedOutboundFailure = false
            lastFailureSource = null
            lastErrno = null
            recentFastRefusalHosts.clear()
            elapsedClockMs = {
                try {
                    SystemClock.elapsedRealtime()
                } catch (_: RuntimeException) {
                    System.nanoTime() / 1_000_000L
                }
            }
            wallClockMs = { System.currentTimeMillis() }
            postUpdateBootStateProvider = null
            isHisnVpnActiveProvider = { CurfewBlackholeVpnService.isServiceOrTunnelActive() }
            wifiRecoveryIssueProvider = { WifiRecoveryNotice.state.value }
            _state.value = NetworkHealthSnapshot()
        }
    }
}
