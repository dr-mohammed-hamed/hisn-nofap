package com.drmohammed.antiporn.ai.overlay

import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel

/**
 * Pure state machine governing the precautionary curtain for [AiProtectionLevel.MAXIMUM].
 * Never covers the sole capture source before holding a valid snapshot; binds timeouts to [TimeoutToken].
 */
class PrecautionaryCoverController(
    private val maxBudgetMs: Long = DEFAULT_MAX_BUDGET_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scheduleTimeout: (delayMs: Long, token: TimeoutToken, onTimeout: () -> Unit) -> Unit = { _, _, _ -> },
    private val cancelTimeout: (token: TimeoutToken) -> Unit = {}
) {
    init { require(maxBudgetMs > 0L) { "maxBudgetMs must be > 0, got $maxBudgetMs" } }

    enum class CaptureMode { CLEAN_WINDOW, MEDIA_PROJECTION, NONE_OR_UNVERIFIED }

    data class CoverRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun isValid(): Boolean =
            left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() && right > left && bottom > top
    }

    data class TimeoutToken(val coverId: Long, val sceneGenerationId: Long)

    data class RuntimeProtectionStatus(
        val configuredLevel: AiProtectionLevel, val effectiveLevel: AiProtectionLevel,
        val fallbackReason: AiProtectionFallbackReason, val isScannerRunning: Boolean,
        val isOverlayAvailable: Boolean, val isCurtainActive: Boolean,
        val curtainActiveDurationMs: Long, val totalObservedDurationMs: Long, val curtainActiveRatio: Float
    )

    data class CoverHandoffCommand(
        val sceneGenerationId: Long, val coverId: Long,
        val curtainRects: List<CoverRect>, val boxRects: List<CoverRect>,
        val isAtomicSwap: Boolean, val shouldClearAll: Boolean,
        val statusChanged: Boolean = false, val runtimeStatus: RuntimeProtectionStatus
    )

    private val lock = Any()
    private var nextCoverId = 1L; private var activeCoverId = 0L; private var activeTimeoutToken: TimeoutToken? = null
    private var configuredLevel = AiProtectionLevel.BALANCED; private var effectiveLevel = AiProtectionLevel.BALANCED
    private var fallbackReason = AiProtectionFallbackReason.NONE; private var captureMode = CaptureMode.NONE_OR_UNVERIFIED
    private var isCleanWindowVerified = false; private var isScannerRunning = false
    private var isOverlayAvailable = true; private var isTouchPassthroughRestricted = false
    private var activeSceneGenerationId = -1L; private var isCurtainActive = false
    private var activeCurtainRects: List<CoverRect> = emptyList(); private var lastKnownBoxes: List<CoverRect> = emptyList()
    private var awaitingOwnedSnapshotForScene = -1L; private var pendingSnapshotTargetBounds: List<CoverRect> = emptyList()
    private var cycleUsedForScene = -1L; private var timedOutSceneId = -1L
    private var budgetStartMs = -1L; private var budgetStartSceneId = -1L
    private var observationStartedMs = -1L; private var curtainStartedMs = -1L
    private var accumulatedCurtainMs = 0L; private var lastPublishedStatusKey = ""

    fun onSceneTransition(
        sceneGenerationId: Long, targetBounds: List<CoverRect>, configuredLevel: AiProtectionLevel,
        captureMode: CaptureMode, isCleanWindowVerified: Boolean, isScannerRunning: Boolean,
        isOverlayAvailable: Boolean, isTouchPassthroughRestricted: Boolean = false
    ): CoverHandoffCommand {
        val validBounds = targetBounds.filter { it.isValid() }
        var tokenToCancel: TimeoutToken? = null
        var tokenToSchedule: Pair<Long, TimeoutToken>? = null
        val command: CoverHandoffCommand

        synchronized(lock) {
            val now = ensureClockStartedLocked()
            if (sceneGenerationId < activeSceneGenerationId) {
                return buildCommandLocked(
                    activeSceneGenerationId, activeCurtainRects, lastKnownBoxes,
                    false, activeCurtainRects.isEmpty() && lastKnownBoxes.isEmpty(), now
                )
            }
            if (sceneGenerationId != activeSceneGenerationId) {
                closeCurtainLocked(now)
                tokenToCancel = activeTimeoutToken
                activeTimeoutToken = null
                activeSceneGenerationId = sceneGenerationId
                lastKnownBoxes = emptyList()
                awaitingOwnedSnapshotForScene = -1L
                pendingSnapshotTargetBounds = emptyList()
                timedOutSceneId = -1L
                budgetStartMs = -1L
                budgetStartSceneId = -1L
            }
            this.configuredLevel = configuredLevel
            this.captureMode = captureMode
            this.isCleanWindowVerified = isCleanWindowVerified
            this.isScannerRunning = isScannerRunning
            this.isOverlayAvailable = isOverlayAvailable
            this.isTouchPassthroughRestricted = isTouchPassthroughRestricted

            val hardFailure = resolveHardFailureReasonLocked()
            if (hardFailure != null) {
                effectiveLevel = configuredLevel
                fallbackReason = hardFailure
                closeCurtainLocked(now)
                tokenToCancel = tokenToCancel ?: activeTimeoutToken
                activeTimeoutToken = null
                awaitingOwnedSnapshotForScene = -1L
                pendingSnapshotTargetBounds = emptyList()
                command = buildCommandLocked(sceneGenerationId, emptyList(), emptyList(), true, true, now)
            } else if (configuredLevel != AiProtectionLevel.MAXIMUM) {
                effectiveLevel = configuredLevel
                fallbackReason = AiProtectionFallbackReason.NONE
                closeCurtainLocked(now)
                tokenToCancel = tokenToCancel ?: activeTimeoutToken
                activeTimeoutToken = null
                awaitingOwnedSnapshotForScene = -1L
                command = buildCommandLocked(sceneGenerationId, emptyList(), lastKnownBoxes, false, lastKnownBoxes.isEmpty(), now)
            } else {
                val previousToken = activeTimeoutToken
                val result = evaluateMaximumTransitionLocked(sceneGenerationId, validBounds, now)
                if (result.schedule != null) {
                    tokenToCancel = tokenToCancel ?: previousToken
                    tokenToSchedule = result.schedule
                }
                command = result.command
            }
        }
        tokenToCancel?.let(cancelTimeout)
        tokenToSchedule?.let { (delayMs, token) -> scheduleTimeout(delayMs, token) { onTimeoutFired(token) } }
        return command
    }

    fun onOwnedSnapshotCaptured(
        sceneGenerationId: Long,
        targetBounds: List<CoverRect> = emptyList()
    ): CoverHandoffCommand? {
        var tokenToCancel: TimeoutToken? = null
        var tokenToSchedule: Pair<Long, TimeoutToken>? = null
        val command: CoverHandoffCommand

        synchronized(lock) {
            if (sceneGenerationId != activeSceneGenerationId || configuredLevel != AiProtectionLevel.MAXIMUM ||
                resolveHardFailureReasonLocked() != null || captureMode != CaptureMode.MEDIA_PROJECTION ||
                cycleUsedForScene == sceneGenerationId
            ) return null
            val bounds = targetBounds.filter { it.isValid() }.ifEmpty { pendingSnapshotTargetBounds }
            if (bounds.isEmpty()) return null
            awaitingOwnedSnapshotForScene = -1L
            pendingSnapshotTargetBounds = emptyList()

            val now = ensureClockStartedLocked()
            val remaining = startOrCheckBudgetLocked(sceneGenerationId, now)
            if (remaining <= 0L) {
                cycleUsedForScene = sceneGenerationId
                timedOutSceneId = sceneGenerationId
                degradeMaximumToStrictLocked()
                return buildCommandLocked(sceneGenerationId, emptyList(), lastKnownBoxes, true, lastKnownBoxes.isEmpty(), now)
            }
            tokenToCancel = activeTimeoutToken
            val token = raiseCurtainLocked(sceneGenerationId, bounds, now)
            tokenToSchedule = remaining to token
            command = buildCommandLocked(sceneGenerationId, activeCurtainRects, lastKnownBoxes, false, false, now)
        }
        tokenToCancel?.let(cancelTimeout)
        tokenToSchedule?.let { (delayMs, token) -> scheduleTimeout(delayMs, token) { onTimeoutFired(token) } }
        return command
    }

    /**
     * Updates the latest valid boxes discovered while a precautionary curtain is still active
     * (e.g. after stage 0 or motion compensation) WITHOUT lifting the curtain or extending its timeout.
     * Guarantees that timeout handoff replaces the curtain atomically with known boxes (zero reveal gap).
     */
    fun onPartialBoxesUpdated(sceneGenerationId: Long, knownBoxes: List<CoverRect>) {
        synchronized(lock) {
            if (sceneGenerationId != activeSceneGenerationId) return
            lastKnownBoxes = knownBoxes.filter { it.isValid() }
        }
    }

    fun onScanCompleted(sceneGenerationId: Long, finalBoxes: List<CoverRect>): CoverHandoffCommand? {
        var tokenToCancel: TimeoutToken? = null
        val command: CoverHandoffCommand
        synchronized(lock) {
            if (sceneGenerationId != activeSceneGenerationId) return null
            val now = ensureClockStartedLocked()
            val validBoxes = finalBoxes.filter { it.isValid() }
            lastKnownBoxes = validBoxes
            val wasCurtainActive = isCurtainActive
            closeCurtainLocked(now)
            if (activeTimeoutToken != null) {
                tokenToCancel = activeTimeoutToken
                activeTimeoutToken = null
            }
            awaitingOwnedSnapshotForScene = -1L
            pendingSnapshotTargetBounds = emptyList()
            if (configuredLevel == AiProtectionLevel.MAXIMUM && resolveHardFailureReasonLocked() == null && isMaximumSourceHealthyLocked()) {
                timedOutSceneId = -1L
                effectiveLevel = AiProtectionLevel.MAXIMUM
                fallbackReason = AiProtectionFallbackReason.NONE
            }
            command = buildCommandLocked(sceneGenerationId, emptyList(), validBoxes, wasCurtainActive, validBoxes.isEmpty(), now)
        }
        tokenToCancel?.let(cancelTimeout)
        return command
    }

    fun onTimeoutFired(token: TimeoutToken): CoverHandoffCommand? = synchronized(lock) {
        if (!isCurtainActive || token.coverId != activeCoverId || token.sceneGenerationId != activeSceneGenerationId) {
            return@synchronized null
        }
        val now = ensureClockStartedLocked()
        closeCurtainLocked(now)
        activeTimeoutToken = null
        cycleUsedForScene = token.sceneGenerationId
        timedOutSceneId = token.sceneGenerationId
        if (configuredLevel == AiProtectionLevel.MAXIMUM && resolveHardFailureReasonLocked() == null) {
            degradeMaximumToStrictLocked()
        }
        buildCommandLocked(token.sceneGenerationId, emptyList(), lastKnownBoxes, true, lastKnownBoxes.isEmpty(), now)
    }

    fun onCancel(clearBoxes: Boolean = true, isScannerStopped: Boolean = false): CoverHandoffCommand {
        var tokenToCancel: TimeoutToken? = null
        val command: CoverHandoffCommand
        synchronized(lock) {
            val now = ensureClockStartedLocked()
            closeCurtainLocked(now)
            tokenToCancel = activeTimeoutToken
            activeTimeoutToken = null
            awaitingOwnedSnapshotForScene = -1L
            pendingSnapshotTargetBounds = emptyList()
            if (clearBoxes) lastKnownBoxes = emptyList()
            if (isScannerStopped) {
                isScannerRunning = false
                effectiveLevel = configuredLevel
                fallbackReason = AiProtectionFallbackReason.SCANNER_STOPPED
            }
            val boxes = if (clearBoxes) emptyList() else lastKnownBoxes
            command = buildCommandLocked(activeSceneGenerationId, emptyList(), boxes, true, boxes.isEmpty(), now)
        }
        tokenToCancel?.let(cancelTimeout)
        return command
    }

    fun onCapabilitiesChanged(
        isScannerRunning: Boolean = this.isScannerRunning, isOverlayAvailable: Boolean = this.isOverlayAvailable,
        isTouchPassthroughRestricted: Boolean = this.isTouchPassthroughRestricted,
        captureMode: CaptureMode = this.captureMode, isCleanWindowVerified: Boolean = this.isCleanWindowVerified,
        configuredLevel: AiProtectionLevel = this.configuredLevel
    ): Pair<Boolean, RuntimeProtectionStatus> {
        var tokenToCancel: TimeoutToken? = null
        val result: Pair<Boolean, RuntimeProtectionStatus>
        synchronized(lock) {
            val now = ensureClockStartedLocked()
            this.configuredLevel = configuredLevel
            this.isScannerRunning = isScannerRunning
            this.isOverlayAvailable = isOverlayAvailable
            this.isTouchPassthroughRestricted = isTouchPassthroughRestricted
            this.captureMode = captureMode
            this.isCleanWindowVerified = isCleanWindowVerified
            val hardFailure = resolveHardFailureReasonLocked()
            when {
                hardFailure != null -> {
                    closeCurtainLocked(now)
                    tokenToCancel = activeTimeoutToken
                    activeTimeoutToken = null
                    effectiveLevel = configuredLevel
                    fallbackReason = hardFailure
                }
                configuredLevel == AiProtectionLevel.MAXIMUM && isMaximumSourceHealthyLocked() -> {
                    timedOutSceneId = -1L
                    effectiveLevel = AiProtectionLevel.MAXIMUM
                    fallbackReason = AiProtectionFallbackReason.NONE
                }
                configuredLevel == AiProtectionLevel.MAXIMUM -> {
                    closeCurtainLocked(now)
                    tokenToCancel = activeTimeoutToken
                    activeTimeoutToken = null
                    degradeMaximumToStrictLocked()
                }
                else -> {
                    closeCurtainLocked(now)
                    tokenToCancel = activeTimeoutToken
                    activeTimeoutToken = null
                    effectiveLevel = configuredLevel
                    fallbackReason = AiProtectionFallbackReason.NONE
                }
            }
            val status = snapshotStatusLocked(now)
            val key = "${status.configuredLevel}|${status.effectiveLevel}|${status.fallbackReason}|${status.isScannerRunning}|${status.isOverlayAvailable}"
            val changed = key != lastPublishedStatusKey; lastPublishedStatusKey = key
            result = changed to status
        }
        tokenToCancel?.let(cancelTimeout)
        return result
    }

    fun getRuntimeStatus(): RuntimeProtectionStatus = synchronized(lock) { snapshotStatusLocked(ensureClockStartedLocked()) }

    fun resetTelemetry() = synchronized(lock) {
        val now = clockMs()
        observationStartedMs = now
        accumulatedCurtainMs = 0L
        curtainStartedMs = if (isCurtainActive) now else -1L
    }

    private data class TransitionResult(val command: CoverHandoffCommand, val schedule: Pair<Long, TimeoutToken>?)

    private fun evaluateMaximumTransitionLocked(sceneId: Long, validBounds: List<CoverRect>, now: Long): TransitionResult {
        if (validBounds.isEmpty() || cycleUsedForScene == sceneId) {
            if (timedOutSceneId == sceneId || !isMaximumSourceHealthyLocked()) degradeMaximumToStrictLocked()
            else { effectiveLevel = AiProtectionLevel.MAXIMUM; fallbackReason = AiProtectionFallbackReason.NONE }
            return TransitionResult(
                buildCommandLocked(sceneId, activeCurtainRects, lastKnownBoxes, false, activeCurtainRects.isEmpty() && lastKnownBoxes.isEmpty(), now),
                null
            )
        }
        if (captureMode == CaptureMode.MEDIA_PROJECTION) {
            effectiveLevel = AiProtectionLevel.MAXIMUM
            fallbackReason = AiProtectionFallbackReason.NONE
            awaitingOwnedSnapshotForScene = sceneId
            pendingSnapshotTargetBounds = validBounds
            return TransitionResult(buildCommandLocked(sceneId, emptyList(), lastKnownBoxes, false, lastKnownBoxes.isEmpty(), now), null)
        }
        val remaining = startOrCheckBudgetLocked(sceneId, now)
        if (remaining <= 0L) {
            cycleUsedForScene = sceneId
            timedOutSceneId = sceneId
            degradeMaximumToStrictLocked()
            return TransitionResult(buildCommandLocked(sceneId, emptyList(), lastKnownBoxes, true, lastKnownBoxes.isEmpty(), now), null)
        }
        if (captureMode == CaptureMode.CLEAN_WINDOW && isCleanWindowVerified) {
            effectiveLevel = AiProtectionLevel.MAXIMUM
            fallbackReason = AiProtectionFallbackReason.NONE
        } else {
            degradeMaximumToStrictLocked()
            return TransitionResult(
                buildCommandLocked(sceneId, emptyList(), lastKnownBoxes, false, lastKnownBoxes.isEmpty(), now),
                null
            )
        }
        val token = raiseCurtainLocked(sceneId, validBounds, now)
        return TransitionResult(buildCommandLocked(sceneId, activeCurtainRects, lastKnownBoxes, false, false, now), remaining to token)
    }

    private fun raiseCurtainLocked(sceneId: Long, bounds: List<CoverRect>, now: Long): TimeoutToken {
        val coverId = nextCoverId++
        activeCoverId = coverId
        activeCurtainRects = bounds
        if (!isCurtainActive) {
            isCurtainActive = true
            curtainStartedMs = now
        }
        cycleUsedForScene = sceneId
        return TimeoutToken(coverId, sceneId).also { activeTimeoutToken = it }
    }

    private fun closeCurtainLocked(now: Long) {
        if (!isCurtainActive) return
        if (curtainStartedMs >= 0L) {
            accumulatedCurtainMs += (now - curtainStartedMs).coerceAtLeast(0L)
            curtainStartedMs = -1L
        }
        isCurtainActive = false; activeCurtainRects = emptyList()
    }

    private fun startOrCheckBudgetLocked(sceneId: Long, now: Long): Long {
        if (budgetStartSceneId != sceneId || budgetStartMs < 0L) {
            budgetStartSceneId = sceneId
            budgetStartMs = now
        }
        return (maxBudgetMs - (now - budgetStartMs).coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    private fun resolveHardFailureReasonLocked(): AiProtectionFallbackReason? = when {
        !isScannerRunning -> AiProtectionFallbackReason.SCANNER_STOPPED
        isTouchPassthroughRestricted -> AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED
        !isOverlayAvailable -> AiProtectionFallbackReason.OVERLAY_UNAVAILABLE
        else -> null
    }

    private fun isMaximumSourceHealthyLocked(): Boolean = when (captureMode) {
        CaptureMode.CLEAN_WINDOW -> isCleanWindowVerified
        CaptureMode.MEDIA_PROJECTION -> true
        CaptureMode.NONE_OR_UNVERIFIED -> false
    }

    private fun degradeMaximumToStrictLocked() {
        effectiveLevel = AiProtectionLevel.STRICT
        fallbackReason = if (captureMode == CaptureMode.MEDIA_PROJECTION) AiProtectionFallbackReason.PROJECTION_CAPTURE_DEGRADED
        else AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE
    }

    private fun ensureClockStartedLocked(): Long = clockMs().also { if (observationStartedMs < 0L) observationStartedMs = it }

    private fun snapshotStatusLocked(now: Long): RuntimeProtectionStatus {
        val totalMs = if (observationStartedMs >= 0L) (now - observationStartedMs).coerceAtLeast(0L) else 0L
        val liveMs = if (isCurtainActive && curtainStartedMs >= 0L) (now - curtainStartedMs).coerceAtLeast(0L) else 0L
        val curtainMs = accumulatedCurtainMs + liveMs
        val ratio = if (totalMs > 0L) (curtainMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f) else 0f
        return RuntimeProtectionStatus(
            configuredLevel, effectiveLevel, fallbackReason, isScannerRunning,
            isOverlayAvailable, isCurtainActive, curtainMs, totalMs, ratio
        )
    }

    private fun buildCommandLocked(
        sceneId: Long, curtainRects: List<CoverRect>, boxRects: List<CoverRect>,
        isAtomicSwap: Boolean, shouldClearAll: Boolean, now: Long
    ): CoverHandoffCommand {
        val status = snapshotStatusLocked(now)
        val key = "${status.configuredLevel}|${status.effectiveLevel}|${status.fallbackReason}|${status.isScannerRunning}|${status.isOverlayAvailable}"
        val changed = key != lastPublishedStatusKey; lastPublishedStatusKey = key
        return CoverHandoffCommand(sceneId, activeCoverId, curtainRects, boxRects, isAtomicSwap, shouldClearAll, changed, status)
    }

    companion object { const val DEFAULT_MAX_BUDGET_MS = 800L }
}
