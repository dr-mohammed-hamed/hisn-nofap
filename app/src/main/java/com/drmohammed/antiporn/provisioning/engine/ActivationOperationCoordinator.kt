package com.drmohammed.antiporn.provisioning.engine

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Single process-wide coordinator for Wireless ADB activation, silent permission upgrades,
 * and freeze-recovery healing operations.
 *
 * Guarantees:
 * - One exclusive lock ([operationMutex]) across both UIs, the pairing notification service,
 *   and freeze recovery — zero parallel locks.
 * - Read-only [StateFlow] of non-sensitive [ActivationOperationState] keyed by monotonic `operationId`.
 * - Concurrent losers receive [ExclusiveRunResult.RejectedBusy] without ever clearing or mutating
 *   the active winner's state or recovery store.
 * - Atomic cancellation-vs-system-mutation arbitration via [OperationHandle.tryEnterSystemMutation]:
 *   either cancellation wins before any device-mutating command starts, or system mutation wins
 *   and cancellation is blocked so verification/recovery finishes safely.
 * - Coordinated finalization: recovery persistence ([onBeforeUnlock]) and owner-conditional terminal
 *   state publication execute BEFORE releasing [operationMutex], leaving zero race window for
 *   duplicate clicks or stale owners.
 *
 * Note: Intentionally process-local to the main app process. `:boot_recovery` runs in a separate
 * process and never depends on this coordinator or Koin initialization.
 */
class ActivationOperationCoordinator {

    sealed class ExclusiveRunResult<out T> {
        data class Completed<T>(val operationId: Long, val value: T) : ExclusiveRunResult<T>()
        data class RejectedBusy(val activeState: ActivationOperationState) : ExclusiveRunResult<Nothing>()
    }

    interface OperationHandle {
        val operationId: Long
        fun transitionStage(newStage: ActivationOperationStage)
        fun tryEnterSystemMutation(): Boolean
        fun isCancellationRequested(): Boolean
    }

    private val operationMutex = Mutex()
    private val stateLock = Any()
    private val operationSeq = AtomicLong(0L)

    private var activeOperationId: Long = 0L
    private var activeJob: Job? = null
    private var activeCancellationRequested: Boolean = false

    private val _state = MutableStateFlow(ActivationOperationState())
    val state: StateFlow<ActivationOperationState> = _state.asStateFlow()

    val isOperationActive: Boolean
        get() = _state.value.isActive || operationMutex.isLocked

    /**
     * Attempts to acquire exclusive ownership of the activation lock and run [block].
     *
     * @param onBeforeUnlock Invoked under [NonCancellable] BEFORE releasing [operationMutex] and
     *   BEFORE publishing the terminal state, allowing callers to persist recovery state
     *   atomically with lock ownership. Receives the completed value (or `null` if cancelled/threw)
     *   and [ActivationCancellationKind] distinguishing explicit user cancellation from scope death.
     * @param outcomeClassifier Maps a completed [T] into its terminal stage, failure reason, and
     *   discovery resolution reason for [state].
     */
    suspend fun <T> runExclusive(
        flowMode: WirelessAdbFlowMode,
        owner: ActivationOperationOwner,
        kind: ActivationOperationKind,
        outcomeClassifier: (T) -> TerminalClassification = {
            TerminalClassification(ActivationOperationStage.COMPLETED, null, null)
        },
        onBeforeUnlock: suspend (value: T?, cancellationKind: ActivationCancellationKind) -> Unit = { _, _ -> },
        block: suspend (OperationHandle) -> T
    ): ExclusiveRunResult<T> {
        currentCoroutineContext().ensureActive()
        val callerJob = currentCoroutineContext()[Job]
        val opId: Long
        synchronized(stateLock) {
            if (!operationMutex.tryLock()) {
                return ExclusiveRunResult.RejectedBusy(_state.value)
            }
            opId = operationSeq.incrementAndGet()
            activeOperationId = opId
            activeJob = callerJob
            activeCancellationRequested = false
            _state.update { prev ->
                ActivationOperationState(
                    operationId = opId,
                    flowMode = flowMode,
                    owner = owner,
                    kind = kind,
                    stage = ActivationOperationStage.PREPARING,
                    pairingDiscoveryStopReason = prev.pairingDiscoveryStopReason,
                    connectDiscoveryStopReason = prev.connectDiscoveryStopReason,
                    blockReason = ActivationBlockReason.NONE,
                    isCancellable = true,
                    cancellationRequested = false,
                    lastOutcomeReason = null,
                    lastDiscoveryResolutionReason = null
                )
            }
        }

        val handle = object : OperationHandle {
            override val operationId: Long = opId

            override fun transitionStage(newStage: ActivationOperationStage) {
                synchronized(stateLock) {
                    if (activeOperationId != opId) return
                    val current = _state.value
                    // Never downgrade out of system mutation back to a cancellable stage.
                    if (current.stage.isSystemMutationOrBeyond() && newStage.isCancellableStage()) return
                    _state.value = current.copy(
                        stage = newStage,
                        isCancellable = newStage.isCancellableStage() && !activeCancellationRequested
                    )
                }
            }

            override fun tryEnterSystemMutation(): Boolean = synchronized(stateLock) {
                if (activeOperationId != opId) return@synchronized false
                if (activeCancellationRequested) return@synchronized false
                if (activeJob?.isActive == false) return@synchronized false
                val current = _state.value
                _state.value = current.copy(
                    stage = ActivationOperationStage.MUTATING_SYSTEM,
                    isCancellable = false,
                    cancellationRequested = false
                )
                true
            }

            override fun isCancellationRequested(): Boolean = synchronized(stateLock) {
                activeOperationId == opId && activeCancellationRequested
            }
        }

        var completedValue: T? = null
        var hasCompletedValue = false
        var cancellationKind = ActivationCancellationKind.NONE
        var terminalClassification = TerminalClassification(ActivationOperationStage.FAILED, null, null)

        return try {
            val value = block(handle)
            val cancelledBeforeMutation = synchronized(stateLock) {
                activeOperationId == opId &&
                    activeCancellationRequested &&
                    !_state.value.stage.isSystemMutationOrBeyond()
            }
            if (cancelledBeforeMutation) {
                throw CancellationException("Activation operation cancelled by owner")
            }
            completedValue = value
            hasCompletedValue = true
            terminalClassification = outcomeClassifier(value)
            ExclusiveRunResult.Completed(opId, value)
        } catch (ce: CancellationException) {
            cancellationKind = synchronized(stateLock) {
                if (activeOperationId == opId && activeCancellationRequested) {
                    ActivationCancellationKind.EXPLICIT_USER_CANCEL
                } else {
                    ActivationCancellationKind.SCOPE_INTERRUPTED
                }
            }
            terminalClassification = TerminalClassification(ActivationOperationStage.CANCELLED, null, null)
            throw ce
        } catch (t: Throwable) {
            terminalClassification = TerminalClassification(ActivationOperationStage.FAILED, PromotionFailureReason.OTHER, null)
            throw t
        } finally {
            try {
                withContext(NonCancellable) {
                    runCatching {
                        onBeforeUnlock(if (hasCompletedValue) completedValue else null, cancellationKind)
                    }
                }
            } finally {
                // Release operationMutex and publish terminal state together under stateLock so any
                // observer seeing stage.isActive == false also sees an unlocked mutex immediately,
                // while onBeforeUnlock has already completed exclusively.
                synchronized(stateLock) {
                    if (activeOperationId == opId) {
                        val prev = _state.value
                        val outcomeBlockReason = terminalClassification.failureReason?.let { reason ->
                            ActivationFailureRouter.toBlockReason(
                                reason,
                                terminalClassification.discoveryResolutionReason
                            )
                        } ?: computeDiscoveryBlockReason(
                            pairingReason = prev.pairingDiscoveryStopReason,
                            connectReason = prev.connectDiscoveryStopReason
                        )
                        val terminalState = prev.copy(
                            operationId = opId,
                            stage = terminalClassification.stage,
                            blockReason = outcomeBlockReason,
                            isCancellable = false,
                            cancellationRequested = cancellationKind == ActivationCancellationKind.EXPLICIT_USER_CANCEL,
                            lastOutcomeReason = terminalClassification.failureReason,
                            lastDiscoveryResolutionReason = terminalClassification.discoveryResolutionReason
                        )
                        activeOperationId = 0L
                        activeJob = null
                        activeCancellationRequested = false
                        operationMutex.unlock()
                        _state.value = terminalState
                    } else {
                        if (operationMutex.isLocked) runCatching { operationMutex.unlock() }
                    }
                }
            }
        }
    }

    /**
     * Requests cancellation of the currently active operation if it is still in a cancellable stage
     * (before [ActivationOperationStage.MUTATING_SYSTEM]).
     *
     * Stale callers passing an outdated [expectedOperationId] cannot cancel a newer owner.
     */
    fun requestCancellation(
        expectedOperationId: Long? = null,
        requesterOwner: ActivationOperationOwner? = null
    ): CancelRequestResult {
        val jobToCancel: Job?
        val result: CancelRequestResult
        synchronized(stateLock) {
            val current = _state.value
            if (activeOperationId == 0L || !current.isActive) {
                return CancelRequestResult.NoActiveOperation
            }
            if (expectedOperationId != null && expectedOperationId != activeOperationId) {
                return CancelRequestResult.StaleOperationId(activeOperationId)
            }
            if (requesterOwner != null &&
                requesterOwner != ActivationOperationOwner.NONE &&
                current.owner != ActivationOperationOwner.UNKNOWN &&
                current.owner != requesterOwner
            ) {
                return CancelRequestResult.StaleOperationId(activeOperationId)
            }
            if (current.stage.isSystemMutationOrBeyond()) {
                return CancelRequestResult.PastCancellationPoint(activeOperationId, current.stage)
            }
            activeCancellationRequested = true
            _state.value = current.copy(
                isCancellable = false,
                cancellationRequested = true
            )
            jobToCancel = activeJob
            result = CancelRequestResult.Cancelled(activeOperationId)
        }
        jobToCancel?.cancel(CancellationException("Activation operation cancelled by owner"))
        return result
    }

    private fun computeDiscoveryBlockReason(
        pairingReason: DiscoveryStopReason,
        connectReason: DiscoveryStopReason
    ): ActivationBlockReason {
        val pairingTerminal = DiscoveryAccessPolicy.isTerminalStopReason(pairingReason)
        val connectTerminal = DiscoveryAccessPolicy.isTerminalStopReason(connectReason)
        if (!pairingTerminal || !connectTerminal) {
            return ActivationBlockReason.NONE
        }
        return if (DiscoveryAccessPolicy.isDeniedStopReason(pairingReason) ||
            DiscoveryAccessPolicy.isDeniedStopReason(connectReason)
        ) {
            ActivationBlockReason.DISCOVERY_DENIED
        } else {
            ActivationBlockReason.DISCOVERY_UNAVAILABLE
        }
    }

    private fun isDiscoveryOnlyBlockReason(reason: ActivationBlockReason): Boolean =
        reason == ActivationBlockReason.NONE ||
            reason == ActivationBlockReason.DISCOVERY_DENIED ||
            reason == ActivationBlockReason.DISCOVERY_UNAVAILABLE

    fun updateDiscoveryStopReason(isPairing: Boolean, reason: DiscoveryStopReason) {
        synchronized(stateLock) {
            val current = _state.value
            val updated = if (isPairing) {
                current.copy(pairingDiscoveryStopReason = reason)
            } else {
                current.copy(connectDiscoveryStopReason = reason)
            }
            val recomputedBlockReason = when {
                updated.isActive -> updated.blockReason
                !isDiscoveryOnlyBlockReason(updated.blockReason) -> updated.blockReason
                else -> computeDiscoveryBlockReason(
                    pairingReason = updated.pairingDiscoveryStopReason,
                    connectReason = updated.connectDiscoveryStopReason
                )
            }
            _state.value = updated.copy(blockReason = recomputedBlockReason)
        }
    }

    fun resetDiscoveryStopReasons() {
        synchronized(stateLock) {
            val current = _state.value
            _state.value = current.copy(
                pairingDiscoveryStopReason = DiscoveryStopReason.NONE,
                connectDiscoveryStopReason = DiscoveryStopReason.NONE,
                blockReason = if (isDiscoveryOnlyBlockReason(current.blockReason)) {
                    ActivationBlockReason.NONE
                } else {
                    current.blockReason
                }
            )
        }
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        synchronized(stateLock) {
            if (operationMutex.isLocked) {
                runCatching { operationMutex.unlock() }
            }
            activeOperationId = 0L
            activeJob = null
            activeCancellationRequested = false
            _state.value = ActivationOperationState()
        }
    }

    data class TerminalClassification(
        val stage: ActivationOperationStage,
        val failureReason: PromotionFailureReason?,
        val discoveryResolutionReason: ConnectDiscoveryResolutionReason?
    )

    companion object {
        private val sharedInstance: ActivationOperationCoordinator = ActivationOperationCoordinator()

        /**
         * Single stable process-wide coordinator shared by Koin, [DeviceOwnerPromoter],
         * and `AdbPairingNotificationService` for the entire lifetime of the main app process.
         */
        fun defaultInstance(): ActivationOperationCoordinator = sharedInstance

        internal fun classifyPromotionResult(result: PromotionResult): TerminalClassification = when (result) {
            is PromotionResult.Success,
            is PromotionResult.PartialSuccess -> TerminalClassification(
                stage = ActivationOperationStage.COMPLETED,
                failureReason = null,
                discoveryResolutionReason = null
            )
            is PromotionResult.SecondaryUsersBlocking,
            is PromotionResult.OemPermissionRequired,
            is PromotionResult.AccountsBlocking -> TerminalClassification(
                stage = ActivationOperationStage.FAILED,
                failureReason = PromotionFailureReason.OTHER,
                discoveryResolutionReason = null
            )
            is PromotionResult.Failure -> TerminalClassification(
                stage = ActivationOperationStage.FAILED,
                failureReason = result.reason,
                discoveryResolutionReason = result.discoveryResolutionReason
            )
        }

        internal fun classifyHealingOutcome(outcome: HealingOutcome): TerminalClassification = when (outcome) {
            is HealingOutcome.Healed,
            is HealingOutcome.NothingToHeal -> TerminalClassification(
                stage = ActivationOperationStage.COMPLETED,
                failureReason = null,
                discoveryResolutionReason = null
            )
            is HealingOutcome.NotPaired -> TerminalClassification(
                stage = ActivationOperationStage.FAILED,
                failureReason = PromotionFailureReason.NOT_PAIRED,
                discoveryResolutionReason = null
            )
            is HealingOutcome.Failed -> TerminalClassification(
                stage = ActivationOperationStage.FAILED,
                failureReason = PromotionFailureReason.OTHER,
                discoveryResolutionReason = null
            )
        }
    }
}
