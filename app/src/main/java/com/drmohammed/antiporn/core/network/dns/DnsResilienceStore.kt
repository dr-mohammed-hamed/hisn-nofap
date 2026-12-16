package com.drmohammed.antiporn.core.network.dns

import android.content.Context
import android.os.Build
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.StandaloneDotEnforcer
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Handles synchronous SharedPreferences persistence and startup hydration for [DnsResilienceManager].
 */
internal object DnsResilienceStore {

    private const val TAG = "AntiPorn_DnsResStore"
    private const val PREFS_NAME = "antiporn_dns_resilience_prefs"
    private const val KEY_ACTIVE_MODE = "active_mode"
    private const val KEY_RESTORE_PENDING = "restore_pending"
    private const val KEY_BOOT = "snapshot_boot"

    private fun boot(context: Context): Int = try {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    } catch (_: RuntimeException) { -1 }
    private const val KEY_OVERRIDE_DOT_HOST = "override_dot_host"
    private const val KEY_PROTECTED_NETWORK_ID = "protected_network_id"
    private const val KEY_PROTECTED_TRANSPORT = "protected_transport"
    private const val KEY_FAILOVER_TRIGGER_CLASS = "failover_trigger_class"
    private const val KEY_EXHAUSTED_NET_ID = "exhausted_net_id"
    private const val KEY_EXHAUSTED_ELAPSED_MS = "exhausted_elapsed_ms"
    private const val KEY_EXHAUSTED_BOOT = "exhausted_boot"

    fun loadSnapshot(context: Context): DnsResilienceManager.ResilienceRuntimeSnapshot? {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val modeStr = prefs.getString(KEY_ACTIVE_MODE, null)
            val parsedMode = modeStr?.let {
                runCatching { DnsResilienceManager.DnsResilienceMode.valueOf(it) }.getOrNull()
            } ?: DnsResilienceManager.DnsResilienceMode.PRIMARY_STRICT_DOT
            val loadedOverride = prefs.getString(KEY_OVERRIDE_DOT_HOST, null)?.takeIf { it.isNotBlank() }
            val loadedNetId = prefs.getString(KEY_PROTECTED_NETWORK_ID, null)?.takeIf { it.isNotBlank() }
            val loadedTransport = prefs.getString(KEY_PROTECTED_TRANSPORT, null)?.takeIf { it.isNotBlank() }
            val triggerStr = prefs.getString(KEY_FAILOVER_TRIGGER_CLASS, null)
            val parsedTrigger = triggerStr?.let {
                runCatching { DnsResilienceManager.FailoverTriggerClass.valueOf(it) }.getOrNull()
            }
            DnsResilienceManager.ResilienceRuntimeSnapshot(
                mode = parsedMode,
                overrideDotHost = loadedOverride,
                protectedNetworkId = loadedNetId,
                protectedTransport = loadedTransport,
                triggerClass = parsedTrigger,
                isRestoringPrimary = prefs.getBoolean(KEY_RESTORE_PENDING, false)
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to load persisted DNS resilience snapshot")
            null
        }
    }

    fun persistSnapshot(
        context: Context,
        snapshot: DnsResilienceManager.ResilienceRuntimeSnapshot
    ) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            if (snapshot.mode == DnsResilienceManager.DnsResilienceMode.PRIMARY_STRICT_DOT) {
                editor.clear()
            } else {
                editor.putString(KEY_ACTIVE_MODE, snapshot.mode.name)
                editor.putBoolean(KEY_RESTORE_PENDING, snapshot.isRestoringPrimary)
                editor.putInt(KEY_BOOT, boot(context))
                if (snapshot.overrideDotHost != null) {
                    editor.putString(KEY_OVERRIDE_DOT_HOST, snapshot.overrideDotHost)
                } else {
                    editor.remove(KEY_OVERRIDE_DOT_HOST)
                }
                if (snapshot.protectedNetworkId != null) {
                    editor.putString(KEY_PROTECTED_NETWORK_ID, snapshot.protectedNetworkId)
                } else {
                    editor.remove(KEY_PROTECTED_NETWORK_ID)
                }
                if (snapshot.protectedTransport != null) {
                    editor.putString(KEY_PROTECTED_TRANSPORT, snapshot.protectedTransport)
                } else {
                    editor.remove(KEY_PROTECTED_TRANSPORT)
                }
                if (snapshot.triggerClass != null) {
                    editor.putString(KEY_FAILOVER_TRIGGER_CLASS, snapshot.triggerClass.name)
                } else {
                    editor.remove(KEY_FAILOVER_TRIGGER_CLASS)
                }
            }
            if (!editor.commit()) {
                Timber.tag(TAG).w("SharedPreferences commit() returned false in persistSnapshot")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to persist DNS resilience snapshot")
        }
    }

    fun clearPersistedState(context: Context) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.edit().clear().commit()) {
                Timber.tag(TAG).w("SharedPreferences commit() returned false in clearPersistedState")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to clear persisted DNS resilience state")
        }
    }

    fun persistExhaustedConsent(context: Context, netId: String, elapsedMs: Long) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val ok = prefs.edit()
                .putString(KEY_EXHAUSTED_NET_ID, netId)
                .putLong(KEY_EXHAUSTED_ELAPSED_MS, elapsedMs)
                .putInt(KEY_EXHAUSTED_BOOT, boot(context))
                .commit()
            if (!ok) {
                Timber.tag(TAG).w("SharedPreferences commit() returned false in persistExhaustedConsent")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to persist exhausted consent state")
        }
    }

    fun loadExhaustedConsent(context: Context, nowElapsedMs: Long): Pair<String, Long>? {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val netId = prefs.getString(KEY_EXHAUSTED_NET_ID, null)?.takeIf { it.isNotBlank() } ?: return null
            val savedBoot = prefs.getInt(KEY_EXHAUSTED_BOOT, -1)
            if (savedBoot < 0 || savedBoot != boot(context)) return null
            val ts = prefs.getLong(KEY_EXHAUSTED_ELAPSED_MS, -1L)
            if (ts < 0L || (nowElapsedMs - ts) !in 0L until DnsResilienceNetworkRouter.EXHAUSTED_CONSENT_BACKOFF_MS) {
                return null
            }
            netId to ts
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to load persisted exhausted consent state")
            null
        }
    }

    fun clearExhaustedConsent(context: Context) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .remove(KEY_EXHAUSTED_NET_ID)
                .remove(KEY_EXHAUSTED_ELAPSED_MS)
                .remove(KEY_EXHAUSTED_BOOT)
                .commit()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to clear persisted exhausted consent state")
        }
    }

    fun reconcileStartup(
        context: Context,
        current: DnsResilienceManager.ResilienceRuntimeSnapshot,
        beginAndRestore: (String) -> Unit
    ) {
        val cm = DnsResilienceManager.getConnectivityManager(context)
        val targetId = current.protectedNetworkId
        val sameBoot = try {
            val saved = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_BOOT, -1)
            saved >= 0 && saved == boot(context)
        } catch (_: RuntimeException) { false }
        val stillExists = sameBoot && targetId != null &&
            DnsResilienceManager.getAllPhysicalNetworks(context, cm).any {
                DnsResilienceManager.resolveNetworkId(it) == targetId &&
                    DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, it) == current.protectedTransport &&
                    DnsResilienceManager.isTargetNetworkPrimaryOrSolePhysical(context, it)
            }
        if (stillExists) {
            Timber.tag(TAG).i("Startup reconciliation preserved ${current.mode} on net=$targetId")
            if (current.mode == DnsResilienceManager.DnsResilienceMode.FALLBACK_LOCAL_VPN_DOH &&
                !CurfewBlackholeVpnService.isTunnelHealthy(CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY)
            ) {
                ProtectionTransitionGuard.runInternalTransition {
                    CurfewVpnDnsBridge.reconcileNonBlackholeVpnAndDns(context)
                }
            }
        } else {
            Timber.tag(TAG).i("Startup reconciliation: protected net=$targetId gone; restoring PRIMARY_STRICT_DOT")
            beginAndRestore("startup_protected_net_gone")
        }
    }

    enum class RestoreResult { APPLIED, PENDING_SYNC, FAILED }

    fun executePrimaryRestore(context: Context, reason: String): RestoreResult {
        var result = RestoreResult.FAILED
        ProtectionTransitionGuard.runInternalTransition {
            try {
                if (CurfewVpnDnsBridge.reconcileNonBlackholeVpnAndDns(context)) {
                    result = if (com.drmohammed.antiporn.curfew.CurfewConfig.isPendingDpmPrivateDnsSync(context) ||
                        com.drmohammed.antiporn.curfew.CurfewConfig.isDnsRestorePending(context)
                    ) RestoreResult.PENDING_SYNC else RestoreResult.APPLIED
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error restoring PRIMARY_STRICT_DOT ($reason)")
            }
        }
        return result
    }

    fun applyDnsShieldSafely(context: Context, override: ((Context) -> Unit)?): Boolean {
        if (override != null) {
            override.invoke(context)
            return true
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                CurfewBlackholeVpnService.evaluateRequiredMode(context) == CurfewBlackholeVpnService.VpnMode.IDLE
            ) {
                val targetHost = DnsShield.getEffectiveDnsHost(context)
                val (dnsSetResult, usedFallback) = StandaloneDotEnforcer.applyStandaloneDot(
                    context = context,
                    targetHost = targetHost,
                    suppressResilienceNotify = true
                )
                dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR || usedFallback
            } else {
                val result = SafeDpmGateway.executeRawBlocking(
                    context,
                    BlackBoxRecorder.TAG_SHIELD,
                    "resilienceDnsShieldApply"
                ) { dpm, admin ->
                    DnsShield.apply(context, dpm, admin)
                }
                result.getOrNull()?.success == true
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed executing DnsShield.apply in resilience update")
            false
        }
    }

    fun recordNetworkSafe(context: Context, action: String, isSuccess: Boolean, details: String) {
        try {
            BlackBoxRecorder.recordNetwork(context, action, isSuccess = isSuccess, details = details)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "BlackBoxRecorder.recordNetwork skipped for $action")
        }
    }
}
