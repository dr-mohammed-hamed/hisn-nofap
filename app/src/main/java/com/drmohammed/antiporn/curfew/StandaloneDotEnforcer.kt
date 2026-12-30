package com.drmohammed.antiporn.curfew

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
import com.drmohammed.antiporn.core.network.dns.DnsIpPolicy
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.core.network.dns.DnsResilienceProbeClient
import com.drmohammed.antiporn.core.network.dns.PhysicalDnsResolutionProbe
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Enforces standalone Strict Private DNS (DoT) via DevicePolicyManager with atomic
 * Settings.Global fallback, offline fail-closed pre-arming, post-DPM verification,
 * and unaffiliated user reprobe gating.
 */
internal object StandaloneDotEnforcer {

    private const val TAG = "AntiPorn_StandaloneDot"
    private const val UNAFFILIATED_REPROBE_INTERVAL_MS = 5 * 60 * 1_000L
    private const val TWO_STEP_FLUSH_DEADLINE_MS = 1_500L
    private const val TWO_STEP_FLUSH_POLL_MS = 150L
    private const val TWO_STEP_LOOKUP_TIMEOUT_MS = 600L

    private val lastUnaffiliatedDpmRetryElapsedMs = AtomicLong(0L)
    private val clockFallbackLogged = AtomicBoolean(false)
    private val twoStepSwitchInProgress = AtomicBoolean(false)
    private val flushLookupExecutor = java.util.concurrent.ThreadPoolExecutor(
        0,
        2,
        15L,
        java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue()
    ) { task ->
        Thread(task, "AntiPorn-TwoStepDnsFlush").apply { isDaemon = true }
    }

    fun resetUnaffiliatedRetryForTest() {
        lastUnaffiliatedDpmRetryElapsedMs.set(0L)
    }

    private fun safeElapsedRealtimeMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (e: RuntimeException) {
        if (clockFallbackLogged.compareAndSet(false, true)) {
            Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
        }
        System.nanoTime() / 1_000_000L
    }

    fun shouldAllowUnaffiliatedDpmReprobe(
        countReliable: Boolean,
        nowMs: Long,
        lastRetryMs: Long,
        intervalMs: Long = UNAFFILIATED_REPROBE_INTERVAL_MS
    ): Boolean = !countReliable && (lastRetryMs == 0L || (nowMs - lastRetryMs) >= intervalMs)

    fun preArmStandaloneDotFailClosed(
        context: Context,
        host: String = DnsShield.getEffectiveDnsHost(context)
    ): Boolean = DnsFastHealEngine.preArmStandaloneDotFailClosed(context, host)

    internal fun shouldSkipDpmForExhaustedNetwork(
        suppressResilienceNotify: Boolean,
        isExhaustedOnNetwork: Boolean
    ): Boolean = !suppressResilienceNotify && isExhaustedOnNetwork

    internal fun shouldNotifyResilienceOnHostNotServing(
        dnsSetResult: Int,
        isOffline: Boolean,
        suppressResilienceNotify: Boolean,
        isEvaluationInProgress: Boolean
    ): Boolean = dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING &&
        !isOffline &&
        !suppressResilienceNotify &&
        !isEvaluationInProgress

    @VisibleForTesting
    internal fun resolveDpmSetterForStandaloneDot(
        context: Context,
        isOffline: Boolean,
        onlineDpmSetter: (String) -> Pair<Boolean, Int> = { host ->
            invokeDpmSetGlobalPrivateDns(context, host)
        }
    ): (String) -> Pair<Boolean, Int> = if (isOffline) {
        { host ->
            Timber.tag(TAG).d(
                "Short-circuiting DPM Private DNS call for %s while device is offline; pre-arming Settings.Global",
                host
            )
            true to CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING
        }
    } else {
        onlineDpmSetter
    }

    @VisibleForTesting
    internal fun shouldAttemptTwoStepHostSwitch(
        dnsSetResult: Int,
        isOffline: Boolean,
        isEvaluationInProgress: Boolean,
        activeResilienceMode: DnsResilienceManager.DnsResilienceMode,
        currentHost: String?,
        targetHost: String,
        isDeviceOwner: Boolean,
        isTeardownInProgress: Boolean = ProtectionTransitionGuard.isTeardownInProgress
    ): Boolean {
        if (dnsSetResult != CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING) return false
        if (isOffline || isTeardownInProgress || !isDeviceOwner) return false
        if (currentHost.isNullOrBlank() || currentHost.equals(targetHost, ignoreCase = true)) return false
        if (isEvaluationInProgress && activeResilienceMode == DnsResilienceManager.DnsResilienceMode.FALLBACK_LOCAL_VPN_DOH) {
            return false
        }
        return true
    }

    @VisibleForTesting
    internal fun shouldProceedWithTwoStepAfterRouterProbe(
        status: PhysicalDnsResolutionProbe.ResolutionStatus
    ): Boolean = status != PhysicalDnsResolutionProbe.ResolutionStatus.UNRESOLVED

    @RequiresApi(Build.VERSION_CODES.Q)
    fun applyStandaloneDot(
        context: Context,
        targetHost: String,
        suppressResilienceNotify: Boolean = false
    ): Pair<Int, Boolean> {
        if (shouldSkipDpmForExhaustedNetwork(suppressResilienceNotify, DnsResilienceManager.isExhaustedDotOnNetwork(context))) {
            Timber.tag(TAG).d("Skipping DPM Private DNS call for $targetHost: DoT already exhausted on current network")
            return CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING to false
        }

        val currentMode = PrivateDnsSettingsBridge.readDpmPrivateDnsMode(context)
        val currentHost = PrivateDnsSettingsBridge.readDpmPrivateDnsHost(context)
        val globalMode = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_mode")
        val globalHost = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_specifier")
        val isOffline = PhysicalNetworkResolver.isDevicePhysicallyOffline(context)
        val setDpmPrivateDns = resolveDpmSetterForStandaloneDot(context, isOffline)

        var (dnsSetResult, usedFallback) = applyStandaloneDotInternal(
            targetHost = targetHost,
            currentDpmMode = currentMode,
            currentDpmHost = currentHost,
            globalMode = globalMode,
            globalHost = globalHost,
            isDeviceOwner = SafeDpmGateway.isDeviceOwner(context),
            markInternalMutation = { ProtectionTransitionGuard.markInternalDnsMutation() },
            writeGlobal = { key, value -> PrivateDnsSettingsBridge.writeGlobalSettingWithAtomicUnlock(context, key, value) },
            setDpmPrivateDns = setDpmPrivateDns,
            clearDnsRestorePending = {
                if (CurfewConfig.isDnsRestorePending(context)) CurfewConfig.setDnsRestorePending(context, false)
            },
            writePrivateDnsPair = { mode, specifier -> PrivateDnsSettingsBridge.writePrivateDnsAtomic(context, mode, specifier) },
            isDeviceOffline = isOffline,
            markPendingDpmSync = { pending -> CurfewConfig.setPendingDpmPrivateDnsSync(context, pending, targetHost) },
            readGlobalAfterDpm = {
                PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_mode") to
                    PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_specifier")
            }
        )

        val evalInProgress = DnsResilienceManager.isEvaluationInProgress()
        if (!currentHost.isNullOrBlank() &&
            shouldAttemptTwoStepHostSwitch(
                dnsSetResult = dnsSetResult,
                isOffline = isOffline,
                isEvaluationInProgress = evalInProgress,
                activeResilienceMode = DnsResilienceManager.getActiveMode(),
                currentHost = currentHost,
                targetHost = targetHost,
                isDeviceOwner = SafeDpmGateway.isDeviceOwner(context)
            )
        ) {
            val recoveredCode = tryTwoStepHostSwitchIfCurrentDnsBlocksTarget(context, currentHost, targetHost)
            if (recoveredCode == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR) {
                dnsSetResult = CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR
                usedFallback = false
            }
        }

        val offlinePreArmSucceeded = isOffline && usedFallback
        if (dnsSetResult != CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR &&
            !offlinePreArmSucceeded &&
            !PrivateDnsSettingsBridge.isPrivateDnsBlockedByUnaffiliatedUsers(context)
        ) {
            BlackBoxRecorder.recordShield(
                context = context,
                shieldId = DnsShield.id,
                isSuccess = false,
                details = "setGlobalPrivateDns returned error code=$dnsSetResult host=$targetHost offline=$isOffline usedFallback=$usedFallback"
            )
        }
        val shouldNotifyEvalInProgress = DnsResilienceManager.isEvaluationInProgress()
        if (shouldNotifyResilienceOnHostNotServing(dnsSetResult, isOffline, suppressResilienceNotify, shouldNotifyEvalInProgress)) {
            Timber.tag(TAG).w("applyStandaloneDot: host $targetHost NOT serving while online; notifying DnsResilienceManager")
            DnsResilienceManager.onDpmHostNotServing(context, targetHost)
        } else if (dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING && !isOffline) {
            Timber.tag(TAG).d(
                "applyStandaloneDot: skipping DnsResilienceManager notify (suppress=%b, evalInProgress=%b)",
                suppressResilienceNotify,
                shouldNotifyEvalInProgress
            )
        }
        return dnsSetResult to usedFallback
    }

    @VisibleForTesting
    internal fun executeTwoStepSwitchSequence(
        previousHost: String,
        targetHost: String,
        setOpportunistic: () -> Boolean,
        resolveTarget: () -> Boolean,
        applyDpmHost: (String) -> Pair<Boolean, Int>,
        onApplied: (String) -> Unit,
        onRollbackFailed: (Int) -> Unit = {},
        isTeardown: () -> Boolean = { ProtectionTransitionGuard.isTeardownInProgress },
        clockMs: () -> Long = ::safeElapsedRealtimeMs,
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
        markMutation: () -> Unit = { ProtectionTransitionGuard.markInternalDnsMutation() }
    ): Int? {
        if (!twoStepSwitchInProgress.compareAndSet(false, true)) {
            Timber.tag(TAG).d("Skipping concurrent 2-step Private DNS switch to %s", targetHost)
            return null
        }
        var wasInterrupted = false
        try {
            return ProtectionTransitionGuard.runInternalTransition {
                if (isTeardown()) {
                    return@runInternalTransition null
                }
                markMutation()
                if (!setOpportunistic()) {
                    return@runInternalTransition null
                }

                // Wait up to TWO_STEP_FLUSH_DEADLINE_MS wall-clock for Android's resolver cache to flush
                val deadlineMs = clockMs() + TWO_STEP_FLUSH_DEADLINE_MS
                var resolvedAfterFlush = false
                while (!isTeardown()) {
                    try {
                        if (resolveTarget()) {
                            resolvedAfterFlush = true
                            break
                        }
                        val remainingMs = deadlineMs - clockMs()
                        if (remainingMs <= 0L) break
                        sleepMs(remainingMs.coerceAtMost(TWO_STEP_FLUSH_POLL_MS))
                    } catch (_: InterruptedException) {
                        wasInterrupted = true
                        break
                    }
                }

                if (isTeardown()) {
                    return@runInternalTransition null
                }

                val secondCode = if (!resolvedAfterFlush) {
                    Timber.tag(TAG).w(
                        "2-step Private DNS switch to %s aborted before DPM: target remained unresolved after opportunistic flush; rolling back to %s",
                        targetHost,
                        previousHost
                    )
                    CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING
                } else {
                    val (dpmOk, code) = applyDpmHost(targetHost)
                    markMutation()
                    if (dpmOk && code == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR) {
                        onApplied(targetHost)
                        Timber.tag(TAG).i("2-step Private DNS switch succeeded: %s -> %s", previousHost, targetHost)
                        return@runInternalTransition CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR
                    }
                    code
                }

                // Immediate safe rollback to previousHost BEFORE restoring thread interrupt flag
                Timber.tag(TAG).w("2-step Private DNS switch to %s failed (code=%d); rolling back to %s", targetHost, secondCode, previousHost)
                val (rollbackOk, rollbackCode) = applyDpmHost(previousHost)
                markMutation()
                if (rollbackOk && rollbackCode == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR) {
                    onApplied(previousHost)
                } else {
                    Timber.tag(TAG).e("2-step rollback to %s failed (code=%d); marking pending DPM sync", previousHost, rollbackCode)
                    onRollbackFailed(rollbackCode)
                }
                secondCode
            }
        } finally {
            twoStepSwitchInProgress.set(false)
            if (wasInterrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun resolveTargetBounded(
        network: android.net.Network,
        targetHost: String,
        families: com.drmohammed.antiporn.core.network.dns.LinkIpFamilies,
        timeoutMs: Long
    ): Boolean {
        val knownBootstrap = DnsResilienceProbeClient.resolveBootstrapAddresses(targetHost, families).toSet()
        val future = try {
            flushLookupExecutor.submit<Boolean> {
                runCatching {
                    val addrs = network.getAllByName(targetHost).orEmpty().filterNotNull()
                        .filterNot { DnsIpPolicy.isNonPublicOrReservedIp(it) }
                    if (knownBootstrap.isNotEmpty()) {
                        addrs.any { it in knownBootstrap }
                    } else {
                        addrs.isNotEmpty()
                    }
                }.getOrDefault(false)
            }
        } catch (_: Exception) {
            return false
        }
        return try {
            future.get(timeoutMs.coerceAtLeast(50L), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            future.cancel(true)
            throw InterruptedException("2-step DNS flush lookup interrupted")
        } catch (_: Exception) {
            future.cancel(true)
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun tryTwoStepHostSwitchIfCurrentDnsBlocksTarget(
        context: Context,
        previousHost: String,
        targetHost: String
    ): Int? {
        val activeNetwork = PhysicalNetworkResolver.resolveActivePhysicalNetwork(context) ?: return null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val families = DnsResilienceProbeClient.detectLinkFamilies(cm, activeNetwork)
        val probe = DnsResilienceManager.dotProbeDetailedOverride?.invoke(activeNetwork, targetHost, false)
            ?: DnsResilienceProbeClient.probeDotHostDetailed(
                network = activeNetwork,
                host = targetHost,
                families = families,
                dotProbeOverride = DnsResilienceManager.dotProbeOverride
            )
        // Execute guarded transition only when targetHost works via Bootstrap while current DNS blocks it
        if (!probe.reachable || probe.systemDnsResolved || !probe.usedBootstrapFallback) {
            return null
        }

        val routerDnsProbe = PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(
            cm = cm,
            network = activeNetwork,
            host = targetHost,
            families = families
        )
        if (!shouldProceedWithTwoStepAfterRouterProbe(routerDnsProbe.status)) {
            Timber.tag(TAG).w(
                "Skipping 2-step Private DNS switch to %s: physical router DNS cannot resolve target (%s)",
                targetHost,
                routerDnsProbe.detail
            )
            BlackBoxRecorder.recordNetwork(
                context = context,
                action = "DNS_TWO_STEP_SKIPPED_ROUTER_DNS",
                isSuccess = false,
                details = "previous=$previousHost, target=$targetHost, detail=${routerDnsProbe.detail}"
            )
            return null
        }

        Timber.tag(TAG).w(
            "Current Private DNS (%s) appears to block resolution of %s; executing guarded 2-step transition",
            previousHost,
            targetHost
        )
        return executeTwoStepSwitchSequence(
            previousHost = previousHost,
            targetHost = targetHost,
            setOpportunistic = {
                SafeDpmGateway.setGlobalPrivateDnsOpportunisticBlocking(
                    context,
                    BlackBoxRecorder.TAG_SHIELD
                ).isSuccess
            },
            resolveTarget = {
                resolveTargetBounded(activeNetwork, targetHost, families, TWO_STEP_LOOKUP_TIMEOUT_MS)
            },
            applyDpmHost = { host -> invokeDpmSetGlobalPrivateDns(context, host) },
            onApplied = { host ->
                PrivateDnsSettingsBridge.writePrivateDnsAtomic(context, "hostname", host)
                CurfewConfig.setPendingDpmPrivateDnsSync(context, false, host)
                if (host == targetHost && CurfewConfig.isDnsRestorePending(context)) {
                    CurfewConfig.setDnsRestorePending(context, false)
                }
            },
            onRollbackFailed = { rollbackCode ->
                CurfewConfig.setPendingDpmPrivateDnsSync(context, true, previousHost)
                BlackBoxRecorder.recordShield(
                    context = context,
                    shieldId = DnsShield.id,
                    isSuccess = false,
                    details = "2-step Private DNS rollback failed previous=$previousHost target=$targetHost code=$rollbackCode"
                )
            }
        )
    }

    private fun invokeDpmSetGlobalPrivateDns(context: Context, host: String): Pair<Boolean, Int> {
        val unaffiliatedAlreadyBlocked = PrivateDnsSettingsBridge.isPrivateDnsBlockedByUnaffiliatedUsers(context)
        val countResult = SecondaryProfileDetector.countSecondaryUsersAndProfiles(context)
        val nowMs = safeElapsedRealtimeMs()
        val shouldRetryDpm = !unaffiliatedAlreadyBlocked || shouldAllowUnaffiliatedDpmReprobe(
            countReliable = countResult.reliable,
            nowMs = nowMs,
            lastRetryMs = lastUnaffiliatedDpmRetryElapsedMs.get()
        )
        if (!shouldRetryDpm) {
            Timber.tag(TAG).d("Skipping redundant DPM call in applyStandaloneDot: unaffiliated users present")
            return false to CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING
        }
        if (unaffiliatedAlreadyBlocked) {
            lastUnaffiliatedDpmRetryElapsedMs.set(nowMs)
            Timber.tag(TAG).d("Re-probing DPM setGlobalPrivateDns because secondary user count is unreliable")
        }
        val dpmRes = SafeDpmGateway.setGlobalPrivateDnsBlocking(context, host, BlackBoxRecorder.TAG_SHIELD)
        if (PrivateDnsSettingsBridge.isUnaffiliatedUsersException(dpmRes)) {
            PrivateDnsSettingsBridge.updatePrivateDnsBlockedByUnaffiliatedUsers(context, true)
            BlackBoxRecorder.recordShield(context, DnsShield.id, false, "setGlobalPrivateDnsBlocking blocked: unaffiliated users host=$host")
        } else if (dpmRes.isSuccess) {
            lastUnaffiliatedDpmRetryElapsedMs.set(0L)
            PrivateDnsSettingsBridge.updatePrivateDnsBlockedByUnaffiliatedUsers(context, false)
        }
        val resultCode = when (dpmRes) {
            is DpmExecutionResult.Success -> dpmRes.data
            is DpmExecutionResult.Failure -> CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING
        }
        return dpmRes.isSuccess to resultCode
    }

    fun applyStandaloneDotInternal(
        targetHost: String,
        currentDpmMode: Int,
        currentDpmHost: String?,
        globalMode: String?,
        globalHost: String?,
        isDeviceOwner: Boolean,
        markInternalMutation: () -> Unit,
        writeGlobal: (String, String) -> Boolean,
        setDpmPrivateDns: (String) -> Pair<Boolean, Int>,
        clearDnsRestorePending: () -> Unit = {},
        writePrivateDnsPair: ((mode: String, specifier: String) -> Boolean)? = null,
        isDeviceOffline: Boolean = false,
        markPendingDpmSync: (Boolean) -> Unit = {},
        readGlobalAfterDpm: (() -> Pair<String?, String?>)? = null
    ): Pair<Int, Boolean> {
        markInternalMutation()
        var dnsSetResult = CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR
        var usedFallback = false

        val dpmMatches = currentDpmMode == PrivateDnsSettingsBridge.privateDnsModeProviderHostname() &&
            currentDpmHost?.equals(targetHost, ignoreCase = true) == true
        val globalMatches = globalMode == "hostname" && globalHost?.equals(targetHost, ignoreCase = true) == true

        fun writePair(mode: String, spec: String): Boolean = if (writePrivateDnsPair != null) {
            writePrivateDnsPair(mode, spec)
        } else {
            val h = writeGlobal("private_dns_specifier", spec)
            val m = if (h) writeGlobal("private_dns_mode", mode) else false
            h && m
        }

        if (!dpmMatches || !globalMatches) {
            var dpmSucceeded = dpmMatches
            if (isDeviceOwner) {
                if (!dpmMatches) {
                    val (dpmOk, resultCode) = setDpmPrivateDns(targetHost)
                    dnsSetResult = resultCode
                    Timber.tag(TAG).i("setGlobalPrivateDnsBlocking to $targetHost, result: $dnsSetResult (ok=$dpmOk, offline=$isDeviceOffline)")
                    dpmSucceeded = dpmOk && dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR
                }
                if (dpmSucceeded) markPendingDpmSync(false)

                val globalMatchesAfterDpm = if (dpmSucceeded && readGlobalAfterDpm != null) {
                    val (postMode, postHost) = readGlobalAfterDpm()
                    postMode == "hostname" && postHost?.equals(targetHost, ignoreCase = true) == true
                } else {
                    globalMatches
                }

                if (dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING) {
                    if (isDeviceOffline && targetHost.isNotBlank()) {
                        val preArmedOk = if (globalMatchesAfterDpm) true else try {
                            writePair("hostname", targetHost).also { ok ->
                                if (ok) {
                                    PrivateDnsSettingsBridge.directGlobalWriteDenied = false
                                    Timber.tag(TAG).i("Pre-armed Private DNS Settings.Global offline to $targetHost pending DPM sync")
                                }
                            }
                        } catch (e: SecurityException) {
                            PrivateDnsSettingsBridge.directGlobalWriteDenied = true
                            Timber.tag(TAG).w(e, "SecurityException pre-arming Settings.Global offline")
                            false
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Could not pre-arm Settings.Global offline")
                            false
                        }
                        if (preArmedOk) {
                            markPendingDpmSync(true)
                            usedFallback = true
                        }
                    } else {
                        // CRITICAL INVARIANT: Online host is NOT serving on port 853; NEVER write to Settings.Global!
                        usedFallback = false
                    }
                } else if (!globalMatchesAfterDpm && (dpmSucceeded || dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING)) {
                    try {
                        if (writePair("hostname", targetHost)) {
                            Timber.tag(TAG).i("Enforced private DNS via Settings.Global for $targetHost (dpmSucceeded=$dpmSucceeded)")
                            PrivateDnsSettingsBridge.directGlobalWriteDenied = false
                            if (!dpmSucceeded) usedFallback = true
                        } else {
                            Timber.tag(TAG).w("Settings.Global.putString returned false for private DNS ($targetHost)")
                        }
                    } catch (e: SecurityException) {
                        PrivateDnsSettingsBridge.directGlobalWriteDenied = true
                        Timber.tag(TAG).w(e, "SecurityException writing Settings.Global; circuit breaker tripped")
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Could not write Settings.Global for private DNS")
                    }
                } else if (!dpmSucceeded && dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING && globalMatchesAfterDpm) {
                    // Settings.Global was already armed to targetHost when DPM returned OEM error 2
                    usedFallback = true
                } else if (!dpmSucceeded && !globalMatchesAfterDpm && dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR) {
                    dnsSetResult = CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING
                }
            } else {
                if (!globalMatches && !PrivateDnsSettingsBridge.directGlobalWriteDenied) {
                    try {
                        if (writePair("hostname", targetHost)) {
                            Timber.tag(TAG).i("Enforced private DNS via Settings.Global (non-DO) to $targetHost")
                            usedFallback = true
                        }
                    } catch (e: SecurityException) {
                        PrivateDnsSettingsBridge.directGlobalWriteDenied = true
                        Timber.tag(TAG).w(e, "SecurityException writing Settings.Global (non-DO)")
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Could not write Settings.Global (non-DO)")
                    }
                }
                dnsSetResult = CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING
            }
        } else {
            markPendingDpmSync(false)
            Timber.tag(TAG).d("Private DNS already set to $targetHost via both DPM and Settings.Global")
        }

        val isSuccess = (dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR && !usedFallback) ||
            (usedFallback && (dnsSetResult != CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING || isDeviceOffline)) ||
            (dpmMatches && globalMatches)
        if (isSuccess) clearDnsRestorePending()
        return dnsSetResult to usedFallback
    }
}
