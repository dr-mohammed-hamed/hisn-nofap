package com.drmohammed.antiporn.ai.service

import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorPolicyStore
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeResult
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.inference.isPermanentlyDecided
import com.drmohammed.antiporn.ai.core.inference.isTransientFailure
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import timber.log.Timber
import java.io.File

internal fun interface ProbeClock {
    fun nowMs(): Long
}

internal fun interface ProbeScheduledHandle {
    fun cancel()
}

internal fun interface ProbeScheduler {
    fun schedule(delayMs: Long, task: Runnable): ProbeScheduledHandle
}

internal interface ProbePolicyStorage {
    fun readDecision(): AiAcceleratorDecision
    fun saveDecision(decision: AiAcceleratorDecision)
    fun markProbing(): Boolean
    fun recordTransientFailure(reason: AiProbeReason): AiAcceleratorDecision
    fun prepareStagingCacheDir(deviceModelKey: String): File
    fun promoteStagingCacheToProduction(deviceModelKey: String): Boolean
    fun purgeAllGpuCaches()
}

internal interface ProbeTelemetrySink {
    fun recordVerified(result: AiProbeResult, deviceModelKey: String)
    fun recordFallback(result: AiProbeResult, deviceModelKey: String)
    fun recordTimeout(timeoutMs: Long, knownPid: Int, deviceModelKey: String)
    fun recordCrash(details: String, knownPid: Int, deviceModelKey: String)
    fun recordTransientBindFailure(decision: AiAcceleratorDecision)
}

internal class StoreBackedProbePolicyStorage(
    private val store: AiAcceleratorPolicyStore
) : ProbePolicyStorage {
    override fun readDecision(): AiAcceleratorDecision = store.readDecision()
    override fun saveDecision(decision: AiAcceleratorDecision) = store.saveDecision(decision)
    override fun markProbing(): Boolean = store.markProbing()
    override fun recordTransientFailure(reason: AiProbeReason): AiAcceleratorDecision =
        store.recordTransientFailure(reason)
    override fun prepareStagingCacheDir(deviceModelKey: String): File =
        store.prepareStagingCacheDir(deviceModelKey)
    override fun promoteStagingCacheToProduction(deviceModelKey: String): Boolean =
        store.promoteStagingCacheToProduction(deviceModelKey)
    override fun purgeAllGpuCaches() = store.purgeAllGpuCaches()
}

/**
 * Pure JVM-testable state machine driving isolated `:ai_probe` execution, single-flight
 * deduplication, stale-`PROBING` crash loop protection, strict timeout/crash reaping,
 * atomic staging cache promotion, and persistence.
 *
 * Lock discipline: `policyTransitionLock` serializes disk I/O and state transitions;
 * `stateLock` is held strictly for fast in-memory state mutations (never across disk I/O).
 */
internal class ProbeCoordinatorEngine(
    private val policyStorage: ProbePolicyStorage,
    private val gateway: ProbeProcessGateway,
    private val telemetry: ProbeTelemetrySink,
    private val scheduler: ProbeScheduler,
    private val clock: ProbeClock = ProbeClock { System.currentTimeMillis() },
    private val isTeardownInProgress: () -> Boolean = { ProtectionTransitionGuard.isTeardownInProgress },
    private val timeoutMs: Long = AiAcceleratorProbeCoordinator.DEFAULT_PROBE_TIMEOUT_MS,
    private val bindTimeoutMs: Long = AiAcceleratorProbeCoordinator.DEFAULT_BIND_TIMEOUT_MS
) {
    private val policyTransitionLock = Any()
    private val stateLock = Any()
    private val pendingListeners = mutableListOf<(AiAcceleratorDecision) -> Unit>()

    private var probeInFlight: Boolean = false
    private var probeGeneration: Long = 0L
    private var knownPid: Int = -1
    private var pidHandshakeReceived: Boolean = false
    private var bindingHandle: ProbeBindingHandle? = null
    private var timeoutHandle: ProbeScheduledHandle? = null

    fun isProbeInFlight(): Boolean = synchronized(stateLock) { probeInFlight }

    fun ensureProbedIfNeeded(onComplete: ((AiAcceleratorDecision) -> Unit)? = null) {
        synchronized(stateLock) {
            if (!isTeardownInProgress() && probeInFlight) {
                if (onComplete != null) {
                    pendingListeners.add(onComplete)
                }
                return
            }
        }

        if (isTeardownInProgress()) {
            if (onComplete != null) {
                val abortedDecision = synchronized(policyTransitionLock) {
                    safeReadDecisionOrFallback()
                }
                notifyListeners(listOf(onComplete), abortedDecision)
            }
            return
        }

        val prepared: PreparedLaunch
        synchronized(policyTransitionLock) {
            synchronized(stateLock) {
                if (!isTeardownInProgress() && probeInFlight) {
                    if (onComplete != null) {
                        pendingListeners.add(onComplete)
                    }
                    return
                }
            }
            prepared = prepareLaunchLocked(onComplete = onComplete, drainPendingOnImmediate = false)
        }

        prepared.immediateDecision?.let { decision ->
            notifyListeners(prepared.immediateListeners, decision)
            return
        }

        val spec = prepared.launchSpec ?: return
        executeLaunch(spec)
    }

    fun resetAndEnsureProbed(
        resetAction: () -> Unit,
        onComplete: ((AiAcceleratorDecision) -> Unit)? = null
    ) {
        val prepared: PreparedLaunch
        synchronized(policyTransitionLock) {
            var handleToUnbind: ProbeBindingHandle? = null
            var timeoutToCancel: ProbeScheduledHandle? = null
            var pidToKill = -1
            var wasInFlight = false

            synchronized(stateLock) {
                if (probeInFlight) {
                    wasInFlight = true
                    probeInFlight = false
                    probeGeneration++
                    handleToUnbind = bindingHandle
                    bindingHandle = null
                    timeoutToCancel = timeoutHandle
                    timeoutHandle = null
                    pidToKill = knownPid
                    knownPid = -1
                    pidHandshakeReceived = false
                }
            }

            if (wasInFlight) {
                timeoutToCancel?.cancel()
                safeUnbind(handleToUnbind)
                gateway.killRemoteProbeProcess(pidToKill)
            }

            var resetFailed = false
            try {
                resetAction()
            } catch (t: Throwable) {
                safeLogW("Failed resetting probe state for reprobe: ${t.message}")
                resetFailed = true
            }

            prepared = if (resetFailed) {
                val listeners = synchronized(stateLock) {
                    val drained = drainListenersLocked()
                    if (onComplete != null) drained + onComplete else drained
                }
                PreparedLaunch(
                    immediateDecision = fallbackErrorDecision(),
                    immediateListeners = listeners
                )
            } else {
                prepareLaunchLocked(onComplete = onComplete, drainPendingOnImmediate = true)
            }
        }

        prepared.immediateDecision?.let { decision ->
            notifyListeners(prepared.immediateListeners, decision)
            return
        }

        val spec = prepared.launchSpec ?: return
        executeLaunch(spec)
    }

    private fun prepareLaunchLocked(
        onComplete: ((AiAcceleratorDecision) -> Unit)?,
        drainPendingOnImmediate: Boolean
    ): PreparedLaunch {
        fun collectImmediateListeners(): List<(AiAcceleratorDecision) -> Unit> {
            val drained = if (drainPendingOnImmediate) {
                synchronized(stateLock) { drainListenersLocked() }
            } else {
                emptyList()
            }
            return if (onComplete != null) drained + onComplete else drained
        }

        if (isTeardownInProgress()) {
            return PreparedLaunch(
                immediateDecision = safeReadDecisionOrFallback(),
                immediateListeners = collectImmediateListeners()
            )
        }

        var resolvedDeviceModelKey = ""
        return try {
            // Perform all disk I/O outside stateLock so IPC callbacks never block on disk.
            var existing = policyStorage.readDecision()
            resolvedDeviceModelKey = existing.deviceModelKey
            if (existing.status == AiProbeStatus.PROBING) {
                // Prior process died or kernel-panicked mid-probe; count against retry cap to avoid infinite loops.
                safeLogW("Found stale PROBING state from interrupted prior run; recording transient crash")
                existing = policyStorage.recordTransientFailure(AiProbeReason.GPU_PROBE_CRASH)
                resolvedDeviceModelKey = existing.deviceModelKey
            }

            if (existing.status.isPermanentlyDecided() || isTeardownInProgress()) {
                PreparedLaunch(
                    immediateDecision = existing,
                    immediateListeners = collectImmediateListeners()
                )
            } else {
                val transitioned = policyStorage.markProbing()
                if (!transitioned) {
                    PreparedLaunch(
                        immediateDecision = policyStorage.readDecision(),
                        immediateListeners = collectImmediateListeners()
                    )
                } else if (isTeardownInProgress()) {
                    PreparedLaunch(
                        immediateDecision = policyStorage.readDecision(),
                        immediateListeners = collectImmediateListeners()
                    )
                } else {
                    val stagingDir = policyStorage.prepareStagingCacheDir(existing.deviceModelKey)
                    var spec: LaunchSpec? = null
                    var abortedDecision: AiAcceleratorDecision? = null
                    var abortedListeners: List<(AiAcceleratorDecision) -> Unit> = emptyList()
                    synchronized(stateLock) {
                        if (isTeardownInProgress()) {
                            abortedDecision = existing
                            abortedListeners = if (drainPendingOnImmediate) {
                                val drained = drainListenersLocked()
                                if (onComplete != null) drained + onComplete else drained
                            } else if (onComplete != null) {
                                listOf(onComplete)
                            } else {
                                emptyList()
                            }
                        } else {
                            probeInFlight = true
                            val generation = ++probeGeneration
                            knownPid = -1
                            pidHandshakeReceived = false
                            bindingHandle = null
                            if (onComplete != null) {
                                pendingListeners.add(onComplete)
                            }
                            timeoutHandle = scheduler.schedule(bindTimeoutMs) {
                                handleBindTimeout(generation, existing.deviceModelKey)
                            }
                            spec = LaunchSpec(
                                generation = generation,
                                deviceModelKey = existing.deviceModelKey,
                                stagingCacheDir = stagingDir.absolutePath
                            )
                        }
                    }
                    if (abortedDecision != null) {
                        PreparedLaunch(
                            immediateDecision = abortedDecision,
                            immediateListeners = abortedListeners
                        )
                    } else {
                        PreparedLaunch(launchSpec = spec)
                    }
                }
            }
        } catch (t: Throwable) {
            safeLogW("Probe preparation I/O failed; falling back to XNNPACK_ONLY: ${t.message}")
            val listeners = synchronized(stateLock) {
                if (probeInFlight) {
                    probeInFlight = false
                    probeGeneration++
                    timeoutHandle?.cancel()
                    timeoutHandle = null
                    knownPid = -1
                    pidHandshakeReceived = false
                }
                val drained = drainListenersLocked()
                if (onComplete != null) drained + onComplete else drained
            }
            PreparedLaunch(
                immediateDecision = fallbackErrorDecision(resolvedDeviceModelKey),
                immediateListeners = listeners
            )
        }
    }

    private fun executeLaunch(spec: LaunchSpec) {
        // Re-verify generation immediately before binding in case timeout already fired.
        val stillActiveBeforeBind = synchronized(stateLock) {
            probeInFlight && probeGeneration == spec.generation
        }
        if (!stillActiveBeforeBind) return

        val callbacks = object : ProbeGatewayCallbacks {
            override fun onPidReceived(pid: Int) {
                handlePidReceived(spec.generation, spec.deviceModelKey, pid)
            }

            override fun onResult(result: AiProbeResult) {
                handleResult(spec.generation, spec.deviceModelKey, result)
            }

            override fun onDisconnectedOrDied(reason: String) {
                handleDisconnectedOrDied(spec.generation, spec.deviceModelKey, reason)
            }
        }

        val handle = gateway.bindAndStartProbe(spec.deviceModelKey, spec.stagingCacheDir, callbacks)

        if (handle == null) {
            handleBindFailure(spec.generation)
            return
        }

        var handleToCleanUpLate: ProbeBindingHandle? = null
        synchronized(stateLock) {
            if (!probeInFlight || probeGeneration != spec.generation) {
                handleToCleanUpLate = handle
            } else {
                bindingHandle = handle
            }
        }

        if (handleToCleanUpLate != null) {
            synchronized(policyTransitionLock) {
                safeUnbind(handleToCleanUpLate)
                // NEVER purge production caches if handleResult() already succeeded and promoted a verified cache!
                val currentStatus = policyStorage.readDecision().status
                if (currentStatus != AiProbeStatus.GPU_FP16_VERIFIED &&
                    currentStatus != AiProbeStatus.GPU_FP32_VERIFIED
                ) {
                    gateway.killRemoteProbeProcess(-1)
                    policyStorage.purgeAllGpuCaches()
                }
            }
        }
    }

    private fun safeReadDecisionOrFallback(): AiAcceleratorDecision = try {
        policyStorage.readDecision()
    } catch (t: Throwable) {
        safeLogW("Failed reading policy decision; returning XNNPACK_ONLY fallback: ${t.message}")
        fallbackErrorDecision()
    }

    private fun fallbackErrorDecision(deviceModelKey: String = ""): AiAcceleratorDecision =
        AiAcceleratorDecision(
            status = AiProbeStatus.XNNPACK_ONLY,
            reason = AiProbeReason.GPU_INIT_ERROR,
            deviceModelKey = deviceModelKey,
            updatedAtMs = runCatching { clock.nowMs() }.getOrDefault(0L)
        )

    private fun handleBindFailure(generation: Long) {
        var bindFailureTimeoutToCancel: ProbeScheduledHandle? = null
        var bindFailureListeners: List<(AiAcceleratorDecision) -> Unit> = emptyList()
        var updatedOnBindFailure: AiAcceleratorDecision? = null

        synchronized(policyTransitionLock) {
            var didFailBind = false
            synchronized(stateLock) {
                if (probeInFlight && probeGeneration == generation) {
                    probeInFlight = false
                    probeGeneration++
                    bindFailureTimeoutToCancel = timeoutHandle
                    timeoutHandle = null
                    knownPid = -1
                    bindFailureListeners = drainListenersLocked()
                    didFailBind = true
                }
            }
            if (didFailBind) {
                val recorded = policyStorage.recordTransientFailure(AiProbeReason.TRANSIENT_BIND_FAILED)
                if (recorded.status.isPermanentlyDecided()) {
                    policyStorage.purgeAllGpuCaches()
                }
                updatedOnBindFailure = recorded
            }
        }

        bindFailureTimeoutToCancel?.cancel()
        updatedOnBindFailure?.let { updated ->
            telemetry.recordTransientBindFailure(updated)
            notifyListeners(bindFailureListeners, updated)
        }
    }

    private fun handlePidReceived(generation: Long, deviceModelKey: String, pid: Int) {
        var oldBindTimeout: ProbeScheduledHandle? = null
        synchronized(stateLock) {
            if (!probeInFlight || probeGeneration != generation) return
            if (pid > 0) {
                knownPid = pid
            }
            if (!pidHandshakeReceived) {
                pidHandshakeReceived = true
                oldBindTimeout = timeoutHandle
                timeoutHandle = scheduler.schedule(timeoutMs) {
                    handleTimeout(generation, deviceModelKey)
                }
            }
        }
        oldBindTimeout?.cancel()
    }

    private fun handleBindTimeout(generation: Long, deviceModelKey: String) {
        val listenersToNotify: List<(AiAcceleratorDecision) -> Unit>
        val pidToKill: Int
        val recorded: AiAcceleratorDecision

        synchronized(policyTransitionLock) {
            val handleToUnbind: ProbeBindingHandle?
            synchronized(stateLock) {
                if (!probeInFlight || probeGeneration != generation || pidHandshakeReceived) return
                probeInFlight = false
                probeGeneration++
                handleToUnbind = bindingHandle
                bindingHandle = null
                timeoutHandle = null
                pidToKill = knownPid
                knownPid = -1
                listenersToNotify = drainListenersLocked()
            }

            safeUnbind(handleToUnbind)
            gateway.killRemoteProbeProcess(pidToKill)
            recorded = policyStorage.recordTransientFailure(AiProbeReason.TRANSIENT_BIND_FAILED)
            if (recorded.status.isPermanentlyDecided()) {
                policyStorage.purgeAllGpuCaches()
            }
        }

        telemetry.recordTransientBindFailure(recorded)
        notifyListeners(listenersToNotify, recorded)
    }

    private fun handleTimeout(generation: Long, deviceModelKey: String) {
        val listenersToNotify: List<(AiAcceleratorDecision) -> Unit>
        val pidToKill: Int
        val decision: AiAcceleratorDecision

        synchronized(policyTransitionLock) {
            val handleToUnbind: ProbeBindingHandle?
            synchronized(stateLock) {
                if (!probeInFlight || probeGeneration != generation) return
                probeInFlight = false
                probeGeneration++
                handleToUnbind = bindingHandle
                bindingHandle = null
                timeoutHandle = null
                pidToKill = knownPid
                knownPid = -1
                listenersToNotify = drainListenersLocked()
            }

            safeUnbind(handleToUnbind)
            gateway.killRemoteProbeProcess(pidToKill)
            policyStorage.purgeAllGpuCaches()

            decision = AiAcceleratorDecision(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.GPU_PROBE_TIMEOUT,
                deviceModelKey = deviceModelKey,
                updatedAtMs = clock.nowMs()
            )
            policyStorage.saveDecision(decision)
        }

        telemetry.recordTimeout(timeoutMs, pidToKill, deviceModelKey)
        notifyListeners(listenersToNotify, decision)
    }

    private fun handleDisconnectedOrDied(generation: Long, deviceModelKey: String, reason: String) {
        val listenersToNotify: List<(AiAcceleratorDecision) -> Unit>
        val timeoutToCancel: ProbeScheduledHandle?
        val pidToKill: Int
        val decision: AiAcceleratorDecision

        synchronized(policyTransitionLock) {
            val handleToUnbind: ProbeBindingHandle?
            synchronized(stateLock) {
                if (!probeInFlight || probeGeneration != generation) return
                probeInFlight = false
                probeGeneration++
                handleToUnbind = bindingHandle
                bindingHandle = null
                timeoutToCancel = timeoutHandle
                timeoutHandle = null
                pidToKill = knownPid
                knownPid = -1
                listenersToNotify = drainListenersLocked()
            }

            timeoutToCancel?.cancel()
            safeUnbind(handleToUnbind)
            gateway.killRemoteProbeProcess(pidToKill)
            policyStorage.purgeAllGpuCaches()

            decision = AiAcceleratorDecision(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.GPU_PROBE_CRASH,
                deviceModelKey = deviceModelKey,
                updatedAtMs = clock.nowMs()
            )
            policyStorage.saveDecision(decision)
        }

        telemetry.recordCrash(reason, pidToKill, deviceModelKey)
        notifyListeners(listenersToNotify, decision)
    }

    private fun handleResult(generation: Long, deviceModelKey: String, result: AiProbeResult) {
        val listenersToNotify: List<(AiAcceleratorDecision) -> Unit>
        val timeoutToCancel: ProbeScheduledHandle?
        val isVerifiedGpu = result.status == AiProbeStatus.GPU_FP16_VERIFIED ||
            result.status == AiProbeStatus.GPU_FP32_VERIFIED
        val decision: AiAcceleratorDecision

        synchronized(policyTransitionLock) {
            val handleToUnbind: ProbeBindingHandle?
            synchronized(stateLock) {
                if (!probeInFlight || probeGeneration != generation) return
                probeInFlight = false
                probeGeneration++
                handleToUnbind = bindingHandle
                bindingHandle = null
                timeoutToCancel = timeoutHandle
                timeoutHandle = null
                knownPid = -1
                listenersToNotify = drainListenersLocked()
            }

            timeoutToCancel?.cancel()
            // Cleanly unbind without SIGKILL so `:ai_probe` exits via onUnbind()/exitProcess(0) (REASON_EXIT_SELF)
            // instead of polluting Android ApplicationExitInfo crash history with REASON_SIGNALED/SIGKILL.
            safeUnbind(handleToUnbind)

            decision = when {
                isVerifiedGpu -> {
                    val promoted = policyStorage.promoteStagingCacheToProduction(deviceModelKey)
                    if (!promoted) {
                        safeLogW("GPU staging cache promotion failed for $deviceModelKey; persisting verified GPU decision without stale cache")
                    }
                    AiAcceleratorDecision(
                        status = result.status,
                        reason = result.reason,
                        deviceModelKey = deviceModelKey,
                        gpuMedianMs = result.gpuMedianMs,
                        xnnpackMedianMs = result.xnnpackMedianMs,
                        transientFailures = 0,
                        updatedAtMs = clock.nowMs()
                    ).also { policyStorage.saveDecision(it) }
                }
                result.reason.isTransientFailure() -> {
                    policyStorage.purgeAllGpuCaches()
                    policyStorage.recordTransientFailure(result.reason)
                }
                else -> {
                    policyStorage.purgeAllGpuCaches()
                    AiAcceleratorDecision(
                        status = AiProbeStatus.XNNPACK_ONLY,
                        reason = result.reason,
                        deviceModelKey = deviceModelKey,
                        gpuMedianMs = result.gpuMedianMs,
                        xnnpackMedianMs = result.xnnpackMedianMs,
                        transientFailures = 0,
                        updatedAtMs = clock.nowMs()
                    ).also { policyStorage.saveDecision(it) }
                }
            }
        }

        if (isVerifiedGpu) {
            telemetry.recordVerified(result, deviceModelKey)
        } else {
            telemetry.recordFallback(result, deviceModelKey)
        }
        notifyListeners(listenersToNotify, decision)
    }

    private fun drainListenersLocked(): List<(AiAcceleratorDecision) -> Unit> {
        if (pendingListeners.isEmpty()) return emptyList()
        val snapshot = pendingListeners.toList()
        pendingListeners.clear()
        return snapshot
    }

    private fun safeUnbind(handle: ProbeBindingHandle?) {
        try {
            handle?.unbind()
        } catch (t: Throwable) {
            safeLogW("Error unbinding probe handle: ${t.message}")
        }
    }

    private fun notifyListeners(
        listeners: List<(AiAcceleratorDecision) -> Unit>,
        decision: AiAcceleratorDecision
    ) {
        for (listener in listeners) {
            try {
                listener(decision)
            } catch (t: Throwable) {
                safeLogW("Probe completion listener threw ${t::class.java.simpleName}: ${t.message}")
            }
        }
    }

    private fun safeLogW(msg: String) {
        try {
            Timber.tag(TAG).w(msg)
        } catch (_: RuntimeException) {
        } catch (_: LinkageError) {
        }
    }

    private data class PreparedLaunch(
        val launchSpec: LaunchSpec? = null,
        val immediateDecision: AiAcceleratorDecision? = null,
        val immediateListeners: List<(AiAcceleratorDecision) -> Unit> = emptyList()
    )

    private data class LaunchSpec(
        val generation: Long,
        val deviceModelKey: String,
        val stagingCacheDir: String
    )

    private companion object {
        private const val TAG = "ProbeCoordinatorEngine"
    }
}
