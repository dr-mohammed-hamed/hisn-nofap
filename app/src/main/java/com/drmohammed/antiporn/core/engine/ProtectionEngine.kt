package com.drmohammed.antiporn.core.engine

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import com.drmohammed.antiporn.AdminReceiver
import com.drmohammed.antiporn.DnsWatchdogService
import com.drmohammed.antiporn.watchdog.WatchdogOrchestrator
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.contract.ProtectionShield
import com.drmohammed.antiporn.core.model.ShieldResult
import com.drmohammed.antiporn.core.model.ShieldStatus
import com.drmohammed.antiporn.shields.AppSuspensionShield
import com.drmohammed.antiporn.shields.BrowserShield
import com.drmohammed.antiporn.shields.CurfewShield
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.shields.SystemTamperShield
import com.drmohammed.antiporn.shields.VpnShield
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Central orchestrator engine coordinating all pluggable protection shields.
 * Manages background execution, thread-safe callback dispatch, and system status evaluation.
 */
object ProtectionEngine {

    private const val TAG = "AntiPorn_Engine"
    internal const val DNS_APPLY_BOUNDED_WAIT_MS = 4_000L

    private class DnsEnforcementWaiter(
        val onLateComplete: ((ShieldResult) -> Unit)? = null
    ) {
        val latch = CountDownLatch(1)
        val result = AtomicReference<ShieldResult?>(null)
        val timedOut = AtomicBoolean(false)
        private val lateCompleteDispatched = AtomicBoolean(false)

        fun complete(shieldResult: ShieldResult) {
            result.compareAndSet(null, shieldResult)
            latch.countDown()
            if (timedOut.get() && lateCompleteDispatched.compareAndSet(false, true)) {
                onLateComplete?.invoke(shieldResult)
            }
        }
    }

    val shields: List<ProtectionShield> = listOf(
        SystemTamperShield,
        VpnShield,
        CurfewShield,
        DnsShield,
        BrowserShield,
        AppSuspensionShield
    )

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingCallbacks = CopyOnWriteArrayList<(List<ShieldResult>) -> Unit>()
    private val isEnforcing = AtomicBoolean(false)
    private val activeSyncCount = AtomicInteger(0)
    @Volatile
    private var needsRerun: Boolean = false
    private val pendingDnsCallbacks = CopyOnWriteArrayList<(ShieldResult) -> Unit>()
    private val pendingDnsWaiters = CopyOnWriteArrayList<DnsEnforcementWaiter>()
    private val isDnsFastEnforcing = AtomicBoolean(false)
    @Volatile
    private var needsDnsFastRerun: Boolean = false
    private val lastRecordedShieldFailures = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val clockFallbackLogged = AtomicBoolean(false)
    private val stringFallbackLogged = AtomicBoolean(false)

    fun getAdminComponent(context: Context): ComponentName {
        return ComponentName(context, AdminReceiver::class.java)
    }

    private fun safeElapsedRealtimeMs(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (e: RuntimeException) {
        if (clockFallbackLogged.compareAndSet(false, true)) {
            Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
        }
        System.nanoTime() / 1_000_000L
    }

    private fun resolveString(context: Context, resId: Int, vararg formatArgs: Any): String = try {
        if (formatArgs.isEmpty()) context.getString(resId) else context.getString(resId, *formatArgs)
    } catch (e: RuntimeException) {
        if (stringFallbackLogged.compareAndSet(false, true)) {
            Timber.tag(TAG).d(e, "Context.getString failed; falling back to resources.getString")
        }
        val res = context.resources
        if (res != null) {
            if (formatArgs.isEmpty()) res.getString(resId) else res.getString(resId, *formatArgs)
        } else {
            ""
        }
    }

    /**
     * Waits up to [timeoutMs] for any in-flight async/sync enforcement pass (full or DNS fast-path)
     * to drain so Device Owner teardown cannot race with active DPM writes.
     */
    internal suspend fun awaitIdleForTeardown(timeoutMs: Long = 8_000L) {
        val deadline = safeElapsedRealtimeMs() + timeoutMs
        while ((isEnforcing.get() || isDnsFastEnforcing.get() || activeSyncCount.get() > 0) &&
            safeElapsedRealtimeMs() < deadline
        ) {
            kotlinx.coroutines.delay(25L)
        }
    }

    /**
     * Suspending version: Applies all registered security shields asynchronously on [Dispatchers.IO].
     */
    suspend fun applyAll(context: Context): List<ShieldResult> = withContext(Dispatchers.IO) {
        applyAllSync(context.applicationContext ?: context)
    }

    /**
     * Applies all registered security shields asynchronously on a background coroutine.
     * Prevents UI freezing and drops no callbacks by safely queuing concurrent requests.
     */
    fun applyAllAsync(context: Context, onComplete: ((List<ShieldResult>) -> Unit)? = null) {
        synchronized(pendingCallbacks) {
            if (onComplete != null) {
                pendingCallbacks.add(onComplete)
            }

            if (!isEnforcing.compareAndSet(false, true)) {
                needsRerun = true
                Timber.tag(TAG).i("Enforcement in progress, queued callback and scheduled rerun for completion notification")
                return
            }
            needsRerun = false
        }

        val appContext = context.applicationContext ?: context
        engineScope.launch {
            var released = false
            try {
                while (true) {
                    val results = try {
                        applyAllSync(appContext)
                    } catch (t: Throwable) {
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        Timber.tag(TAG).e(t, "Fatal error executing applyAllSync")
                        listOf(
                            ShieldResult(
                                shieldId = "engine",
                                success = false,
                                message = resolveString(appContext, R.string.toast_error_applying, t.localizedMessage ?: "")
                            )
                        )
                    }

                    val callbacksToNotify: List<(List<ShieldResult>) -> Unit>? = synchronized(pendingCallbacks) {
                        if (needsRerun) {
                            needsRerun = false
                            null
                        } else {
                            val copy = pendingCallbacks.toList()
                            pendingCallbacks.clear()
                            isEnforcing.set(false)
                            released = true
                            copy
                        }
                    }

                    if (callbacksToNotify != null) {
                        withContext(Dispatchers.Main) {
                            for (cb in callbacksToNotify) {
                                try {
                                    cb.invoke(results)
                                } catch (e: Exception) {
                                    Timber.tag(TAG).e(e, "Error invoking completion callback")
                                }
                            }
                        }
                        break
                    }
                }
            } finally {
                if (!released) {
                    synchronized(pendingCallbacks) {
                        if (!released) {
                            pendingCallbacks.clear()
                            needsRerun = false
                            isEnforcing.set(false)
                        }
                    }
                }
            }
        }
    }

    /**
     * Enforces ONLY DnsShield asynchronously on a dedicated background fast-path
     * without waiting behind the other 5 shields (SystemTamper, VPN, Curfew, Browser, AppSuspension).
     * Conflates rapid concurrent requests cleanly via AtomicBoolean + rerun flag.
     */
    fun applyDnsShieldFastAsync(context: Context, onComplete: ((ShieldResult) -> Unit)? = null) {
        enqueueDnsFastEnforcement(context, uiCallback = onComplete)
    }

    private fun enqueueDnsFastEnforcement(
        context: Context,
        uiCallback: ((ShieldResult) -> Unit)? = null,
        waiter: DnsEnforcementWaiter? = null,
        dnsApplyAction: (Context) -> ShieldResult = ::applyDnsShieldFastSync
    ) {
        synchronized(pendingDnsCallbacks) {
            if (uiCallback != null) {
                pendingDnsCallbacks.add(uiCallback)
            }
            if (waiter != null) {
                pendingDnsWaiters.add(waiter)
            }

            if (!isDnsFastEnforcing.compareAndSet(false, true)) {
                needsDnsFastRerun = true
                Timber.tag(TAG).d("DNS fast-path enforcement in progress, conflated request and scheduled rerun")
                return
            }
            needsDnsFastRerun = false
        }

        val appContext = context.applicationContext ?: context
        engineScope.launch {
            var released = false
            try {
                while (true) {
                    val result = try {
                        dnsApplyAction(appContext)
                    } catch (t: Throwable) {
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        Timber.tag(TAG).e(t, "Fatal error executing applyDnsShieldFastSync")
                        ShieldResult(
                            shieldId = DnsShield.id,
                            success = false,
                            message = resolveString(appContext, R.string.toast_error_applying, t.localizedMessage ?: "")
                        )
                    }

                    var waitersToNotify: List<DnsEnforcementWaiter> = emptyList()
                    val callbacksToNotify: List<(ShieldResult) -> Unit>? = synchronized(pendingDnsCallbacks) {
                        if (needsDnsFastRerun) {
                            needsDnsFastRerun = false
                            null
                        } else {
                            val copy = pendingDnsCallbacks.toList()
                            pendingDnsCallbacks.clear()
                            waitersToNotify = pendingDnsWaiters.toList()
                            pendingDnsWaiters.clear()
                            isDnsFastEnforcing.set(false)
                            released = true
                            copy
                        }
                    }

                    if (callbacksToNotify != null) {
                        for (pendingWaiter in waitersToNotify) {
                            pendingWaiter.complete(result)
                        }
                        if (callbacksToNotify.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                for (cb in callbacksToNotify) {
                                    try {
                                        cb.invoke(result)
                                    } catch (e: Exception) {
                                        Timber.tag(TAG).e(e, "Error invoking DNS fast-path completion callback")
                                    }
                                }
                            }
                        }
                        break
                    }
                }
            } finally {
                if (!released) {
                    val orphanedWaiters = synchronized(pendingDnsCallbacks) {
                        if (!released) {
                            pendingDnsCallbacks.clear()
                            needsDnsFastRerun = false
                            isDnsFastEnforcing.set(false)
                            pendingDnsWaiters.toList().also { pendingDnsWaiters.clear() }
                        } else {
                            emptyList()
                        }
                    }
                    if (orphanedWaiters.isNotEmpty()) {
                        val cancelledResult = ShieldResult(
                            shieldId = DnsShield.id,
                            success = false,
                            message = resolveString(appContext, R.string.card_dns_inactive)
                        )
                        for (pendingWaiter in orphanedWaiters) {
                            pendingWaiter.complete(cancelledResult)
                        }
                    }
                }
            }
        }
    }

    @VisibleForTesting
    internal fun shouldSkipDnsShieldFastPath(
        isEvaluationInProgress: Boolean,
        isRestoringPrimary: Boolean = false,
        isLocalVpnExpectedActive: Boolean,
        isLocalVpnDnsModeHealthy: Boolean,
        isTunnelHealthy: Boolean
    ): Boolean {
        if (isEvaluationInProgress || isRestoringPrimary) {
            return true
        }
        return isLocalVpnExpectedActive && isLocalVpnDnsModeHealthy && isTunnelHealthy
    }

    /**
     * Synchronously enforces ONLY [DnsShield] for standalone DoT reinforcement.
     * Deliberately does NOT hold a [ProtectionTransitionGuard.runInternalTransition] token during
     * potentially blocking (5-8s) DPM TLS probes, so repeated tamper attempts still get healed in
     * ~1-3ms by `tryFastHealGlobalPrivateDns`. `applyStandaloneDot` calls `markInternalDnsMutation()`
     * to keep the post-mutation settle window intact.
     * MUST be called from a background thread.
     */
    private fun applyDnsShieldFastSync(context: Context): ShieldResult {
        val appContext = context.applicationContext ?: context
        if (ProtectionTransitionGuard.hasActiveTransitions() && !ProtectionTransitionGuard.isTeardownInProgress) {
            val waitDeadline = safeElapsedRealtimeMs() + 1_500L
            while (ProtectionTransitionGuard.hasActiveTransitions() &&
                !ProtectionTransitionGuard.isTeardownInProgress &&
                safeElapsedRealtimeMs() < waitDeadline
            ) {
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ShieldResult(
                        shieldId = DnsShield.id,
                        success = false,
                        message = resolveString(appContext, R.string.card_dns_inactive)
                    )
                }
            }
        }
        if (ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).d("Skipping applyDnsShieldFastSync because teardown is in progress")
            return ShieldResult(
                shieldId = DnsShield.id,
                success = false,
                message = resolveString(appContext, R.string.card_dns_inactive)
            )
        }
        if (ProtectionTransitionGuard.hasActiveTransitions()) {
            Timber.tag(TAG).d("Skipping applyDnsShieldFastSync because an internal transition is still active")
            return ShieldResult(
                shieldId = DnsShield.id,
                success = false,
                message = resolveString(appContext, R.string.card_dns_inactive)
            )
        }
        val resilienceSnapshot = com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.getRuntimeSnapshot()
        val evalInProgress = com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.isEvaluationInProgress()
        val restoringPrimary = resilienceSnapshot.isRestoringPrimary
        val localVpnFallbackActive =
            resilienceSnapshot.mode == com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.DnsResilienceMode.FALLBACK_LOCAL_VPN_DOH &&
                !restoringPrimary
        val requiredVpnMode = if (evalInProgress || restoringPrimary) {
            com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE
        } else {
            com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.evaluateRequiredMode(appContext)
        }
        val localVpnExpected = !evalInProgress && !restoringPrimary &&
            requiredVpnMode != com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE &&
            com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge.isVpnConsentGranted(appContext)
        val tunnelHealthy = localVpnExpected &&
            com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.isTunnelHealthy(requiredVpnMode)
        val localVpnDnsHealthy = tunnelHealthy &&
            com.drmohammed.antiporn.curfew.DnsShieldPolicyEvaluator.isLocalVpnDnsModeHealthy(appContext)
        if (shouldSkipDnsShieldFastPath(
                isEvaluationInProgress = evalInProgress,
                isRestoringPrimary = restoringPrimary,
                isLocalVpnExpectedActive = localVpnExpected,
                isLocalVpnDnsModeHealthy = localVpnDnsHealthy,
                isTunnelHealthy = tunnelHealthy
            )
        ) {
            Timber.tag(TAG).d(
                "Skipping applyDnsShieldFastSync (evalInProgress=%s, restoringPrimary=%s, localVpnExpected=%s, tunnelHealthy=%s, dnsHealthy=%s)",
                evalInProgress,
                restoringPrimary,
                localVpnExpected,
                tunnelHealthy,
                localVpnDnsHealthy
            )
            val isDohResilience = evalInProgress || restoringPrimary || localVpnFallbackActive
            val msg = if (isDohResilience) {
                resolveString(appContext, R.string.shield_dns_resilience_doh_active)
            } else {
                resolveString(appContext, R.string.shield_dns_local_filter_active)
            }
            return ShieldResult(
                shieldId = DnsShield.id,
                success = true,
                message = msg
            )
        }
        if (!isDeviceOwner(appContext)) {
            Timber.tag(TAG).w("App is not Device Owner. Cannot run DNS fast-path enforcement.")
            return ShieldResult(
                shieldId = DnsShield.id,
                success = false,
                message = resolveString(appContext, R.string.toast_not_device_owner)
            )
        }

        // Re-check right before DPM call to narrow TOCTOU window with DNS resilience transitions
        if (com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.isEvaluationInProgress() ||
            com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.isRestoringPrimaryNow()
        ) {
            return ShieldResult(
                shieldId = DnsShield.id,
                success = true,
                message = resolveString(appContext, R.string.shield_dns_resilience_doh_active)
            )
        }

        val dpmResult = com.drmohammed.antiporn.telemetry.SafeDpmGateway.executeRawBlocking(
            context = appContext,
            tag = com.drmohammed.antiporn.telemetry.BlackBoxRecorder.TAG_SHIELD,
            actionName = "applyDnsShieldFast",
            requireDeviceOwner = true
        ) { dpm, admin ->
            DnsShield.apply(appContext, dpm, admin)
        }

        return dpmResult.getOrNull() ?: ShieldResult(
            shieldId = DnsShield.id,
            success = false,
            message = resolveString(appContext, R.string.toast_dpm_missing)
        )
    }

    /**
     * Synchronously applies all shields, isolating fast local shields inside
     * [ProtectionTransitionGuard.runInternalTransition] and applying [DnsShield] outside
     * the transition guard with a bounded wait so slow OS DoT probes cannot stall the engine.
     * MUST be called from a background thread.
     */
    fun applyAllSync(context: Context): List<ShieldResult> = applyAllSyncInternal(context)

    @VisibleForTesting
    internal fun applyAllSyncInternal(
        context: Context,
        isDeviceOwnerFn: (Context) -> Boolean = ::isDeviceOwner,
        applyLocalShieldsFn: (Context, List<ProtectionShield>) -> List<ShieldResult>? = ::applyLocalShieldsBlocking,
        applyDnsShieldBoundedFn: ((Context, Long, () -> Unit, (ShieldResult) -> Unit) -> ShieldResult)? = null,
        markInitialBaselineFn: (Context) -> Unit = { ProtectionTransitionGuard.markInitialEnforcementCompleted(it) },
        ensureWatchdogFn: (Context) -> Unit = { WatchdogOrchestrator.ensureActive(it) },
        dnsWaitTimeoutMs: Long = DNS_APPLY_BOUNDED_WAIT_MS,
        prepareSelfAndBrandingFn: (Context) -> Unit = ::prepareSelfAndBrandingBlocking
    ): List<ShieldResult> {
        val appContext = context.applicationContext ?: context
        if (ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).d("Skipping applyAllSync because Device Owner teardown is in progress")
            return emptyList()
        }

        activeSyncCount.incrementAndGet()
        try {
            // Run self-healing and branding BEFORE acquiring the 15s ProtectionTransitionGuard token
            // so waiting on healLock or branding Binder IPC cannot trip stuck-transition eviction.
            if (!ProtectionTransitionGuard.isTeardownInProgress &&
                !com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter.isPromotionActive &&
                isDeviceOwnerFn(appContext)
            ) {
                prepareSelfAndBrandingFn(appContext)
                runCatching {
                    com.drmohammed.antiporn.data.repository.PolicyRepository
                        .getInstance(appContext)
                        .enqueueWaqfaAutoSeedIfNeeded()
                }.onFailure { e ->
                    Timber.tag(TAG).w(e, "Non-fatal error scheduling one-time Waqfa auto-seed in applyAllSync")
                }
            }
            val localShields = shields.filter { it !== DnsShield }
            var notDeviceOwnerResult: List<ShieldResult>? = null
            val localResults = ProtectionTransitionGuard.runInternalTransition {
                if (!isDeviceOwnerFn(appContext)) {
                    Timber.tag(TAG).w("App is not Device Owner. Cannot apply shields.")
                    notDeviceOwnerResult = listOf(
                        ShieldResult(
                            shieldId = "engine",
                            success = false,
                            message = resolveString(appContext, R.string.toast_not_device_owner)
                        )
                    )
                    return@runInternalTransition null
                }
                applyLocalShieldsFn(appContext, localShields)
            }

            notDeviceOwnerResult?.let { return it }

            if (localResults == null) {
                return listOf(
                    ShieldResult(
                        shieldId = "engine",
                        success = false,
                        message = resolveString(appContext, R.string.toast_dpm_missing)
                    )
                )
            }

            if (ProtectionTransitionGuard.isTeardownInProgress) {
                return localResults
            }

            val localCriticalSuccess = localResults
                .filter { it.shieldId in listOf("system_tamper", "vpn") }
                .let { it.isNotEmpty() && it.all { res -> res.success } }
            val allLocalSuccess = localResults.isNotEmpty() && localResults.all { it.success }
            val dnsTimedOutDeferred = AtomicBoolean(false)

            val onTimeout: () -> Unit = { dnsTimedOutDeferred.set(true) }
            val onLateComplete: (ShieldResult) -> Unit = { deferredDnsResult ->
                if (deferredDnsResult.success &&
                    !ProtectionTransitionGuard.isTeardownInProgress &&
                    (localCriticalSuccess || allLocalSuccess)
                ) {
                    markInitialBaselineFn(appContext)
                }
            }

            // Apply DnsShield OUTSIDE ProtectionTransitionGuard.runInternalTransition with a bounded wait
            // so slow 30-48s OS DoT probes neither block local shields nor starve fast-heal tamper guards.
            val dnsResult = if (applyDnsShieldBoundedFn != null) {
                applyDnsShieldBoundedFn.invoke(appContext, dnsWaitTimeoutMs, onTimeout, onLateComplete)
            } else {
                applyDnsShieldWithBoundedWait(
                    appContext = appContext,
                    timeoutMs = dnsWaitTimeoutMs,
                    onTimeoutOccurred = onTimeout,
                    onBackgroundCompleteAfterTimeout = onLateComplete
                )
            }

            val localById = localResults.associateBy { it.shieldId }
            val results = shields.mapNotNull { shield ->
                if (shield === DnsShield) dnsResult else localById[shield.id]
            }

            // Only mark initial baseline synchronously when DnsShield completed within bounded wait;
            // if it timed out, onBackgroundCompleteAfterTimeout marks baseline once DNS actually succeeds.
            if (!dnsTimedOutDeferred.get()) {
                val criticalResults = results.filter { it.shieldId in listOf("system_tamper", "vpn", "dns") }
                val criticalShieldsSuccess = criticalResults.isNotEmpty() && criticalResults.all { it.success }
                if (!ProtectionTransitionGuard.isTeardownInProgress &&
                    (criticalShieldsSuccess || (results.isNotEmpty() && results.all { it.success }))
                ) {
                    markInitialBaselineFn(appContext)
                }
            }

            if (!ProtectionTransitionGuard.isTeardownInProgress) {
                try {
                    ensureWatchdogFn(appContext)
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed ensuring watchdog active in ProtectionEngine")
                }
            }

            return results
        } finally {
            activeSyncCount.decrementAndGet()
        }
    }

    private fun prepareSelfAndBrandingBlocking(appContext: Context) {
        try {
            SelfPackageHealingGuard.healSelfBlocking(
                context = appContext,
                trigger = "protection_engine",
                refreshBranding = true
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Non-fatal failure in SelfPackageHealingGuard before shield sync")
        }
    }

    private fun applyLocalShieldsBlocking(
        appContext: Context,
        localShields: List<ProtectionShield>
    ): List<ShieldResult>? {
        val totalStartMs = SystemClock.elapsedRealtime()
        val timings = ArrayList<String>(localShields.size)
        val dpmResult = com.drmohammed.antiporn.telemetry.SafeDpmGateway.executeRawBlocking(
            context = appContext,
            tag = com.drmohammed.antiporn.telemetry.BlackBoxRecorder.TAG_SHIELD,
            actionName = "applyAllShieldsSync",
            requireDeviceOwner = true
        ) { dpm, admin ->
            val results = mutableListOf<ShieldResult>()
            for (shield in localShields) {
                if (ProtectionTransitionGuard.isTeardownInProgress) {
                    Timber.tag(TAG).i("Aborting remaining shields mid-loop due to Device Owner teardown")
                    break
                }
                val shieldStartMs = SystemClock.elapsedRealtime()
                try {
                    val res = shield.apply(appContext, dpm, admin)
                    results.add(res)
                    val shieldElapsedMs = SystemClock.elapsedRealtime() - shieldStartMs
                    timings.add("${shield.id}=${shieldElapsedMs}ms")
                    Timber.tag(TAG).d("Applied shield [${shield.id}]: success=${res.success} (${shieldElapsedMs}ms)")
                } catch (e: Exception) {
                    val shieldElapsedMs = SystemClock.elapsedRealtime() - shieldStartMs
                    timings.add("${shield.id}=${shieldElapsedMs}ms(err)")
                    Timber.tag(TAG).e(e, "Exception applying shield [${shield.id}]")
                    results.add(
                        ShieldResult(
                            shieldId = shield.id,
                            success = false,
                            message = resolveString(appContext, R.string.toast_error_applying, e.localizedMessage ?: "")
                        )
                    )
                }
            }
            results
        }
        val totalElapsedMs = SystemClock.elapsedRealtime() - totalStartMs
        if (totalElapsedMs > 1500L) {
            Timber.tag(TAG).w(
                "Slow applyLocalShieldsBlocking: total=%dms [%s]",
                totalElapsedMs,
                timings.joinToString(", ")
            )
        }
        return dpmResult.getOrNull()
    }

    @VisibleForTesting
    internal fun applyDnsShieldWithBoundedWait(
        appContext: Context,
        timeoutMs: Long = DNS_APPLY_BOUNDED_WAIT_MS,
        dnsApplyAction: (Context) -> ShieldResult = ::applyDnsShieldFastSync,
        onTimeoutOccurred: (() -> Unit)? = null,
        onBackgroundCompleteAfterTimeout: ((ShieldResult) -> Unit)? = null
    ): ShieldResult {
        val waiter = DnsEnforcementWaiter(onLateComplete = onBackgroundCompleteAfterTimeout)
        enqueueDnsFastEnforcement(
            context = appContext,
            waiter = waiter,
            dnsApplyAction = dnsApplyAction
        )
        val completed = try {
            waiter.latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            pendingDnsWaiters.remove(waiter)
            Thread.currentThread().interrupt()
            return ShieldResult(
                shieldId = DnsShield.id,
                success = false,
                message = resolveString(appContext, R.string.card_dns_inactive)
            )
        }
        if (completed) {
            waiter.result.get()?.let { return it }
        }
        waiter.timedOut.set(true)
        // If background worker completed right between latch timeout and timedOut.set(true), fire callback now
        val alreadyFinished = waiter.result.get()
        if (alreadyFinished != null) {
            pendingDnsWaiters.remove(waiter)
            return alreadyFinished
        }
        onTimeoutOccurred?.invoke()
        Timber.tag(TAG).w(
            "DnsShield enforcement exceeded %dms bounded wait; continuing in background via applyDnsShieldFastAsync",
            timeoutMs
        )
        return ShieldResult(
            shieldId = DnsShield.id,
            success = true,
            message = resolveString(appContext, R.string.shield_dns_fallback_active)
        )
    }

    /**
     * Evaluates the active status of every registered shield.
     */
    fun evaluateSystemStatus(context: Context): Map<String, ShieldStatus> {
        val appContext = context.applicationContext ?: context
        if (!isDeviceOwner(appContext)) {
            return shields.associate { it.id to ShieldStatus.Disabled(resolveString(appContext, R.string.card_device_owner_inactive)) }
        }

        val dpmResult = com.drmohammed.antiporn.telemetry.SafeDpmGateway.executeRawBlocking(
            context = appContext,
            tag = com.drmohammed.antiporn.telemetry.BlackBoxRecorder.TAG_SHIELD,
            actionName = "evaluateSystemStatus",
            requireDeviceOwner = true,
            recordSuccess = false
        ) { dpm, admin ->
            val statusMap = mutableMapOf<String, ShieldStatus>()
            for (shield in shields) {
                val status = try {
                    shield.checkStatus(appContext, dpm, admin)
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error checking status for shield [${shield.id}]")
                    ShieldStatus.NeedsEnforcement(resolveString(appContext, R.string.card_device_owner_inactive))
                }
                statusMap[shield.id] = status

                if (status !is ShieldStatus.Active && status !is ShieldStatus.Unsupported) {
                    val failureKey = when (status) {
                        is ShieldStatus.NeedsEnforcement -> "NEEDS_ENFORCEMENT: ${status.reason}"
                        is ShieldStatus.Disabled -> "DISABLED: ${status.warning}"
                        else -> "INACTIVE"
                    }
                    if (lastRecordedShieldFailures.put(shield.id, failureKey) != failureKey) {
                        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordShield(
                            context = appContext,
                            shieldId = shield.id,
                            isSuccess = false,
                            details = failureKey
                        )
                    }
                } else if (status is ShieldStatus.Active) {
                    val previousFailure = lastRecordedShieldFailures.remove(shield.id)
                    if (previousFailure != null) {
                        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordShield(
                            context = appContext,
                            shieldId = shield.id,
                            isSuccess = true,
                            details = "RECOVERED"
                        )
                    }
                }
            }
            statusMap
        }

        val statusMap = dpmResult.getOrNull()
        if (statusMap != null) {
            val allHealthy = statusMap.isNotEmpty() && statusMap.values.all {
                it is ShieldStatus.Active || it is ShieldStatus.Unsupported
            }
            if (allHealthy) {
                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.markHealthyShieldCheck(appContext)
            }
            return statusMap
        }
        return shields.associate { it.id to ShieldStatus.Disabled(resolveString(appContext, R.string.toast_dpm_missing)) }
    }

    /**
     * Checks if the app is currently the active Device Owner.
     */
    fun isDeviceOwner(context: Context): Boolean {
        return com.drmohammed.antiporn.telemetry.SafeDpmGateway.isDeviceOwner(context)
    }

    /**
     * Determines whether all shields are actively protecting the device.
     */
    fun isSystemFullyProtected(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        val statuses = evaluateSystemStatus(context)
        return statuses.values.all { it is ShieldStatus.Active || it is ShieldStatus.Unsupported }
    }
}
