package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure, testable motion & coordinate-delta resolver for Screen AI tracking.
 * Normalizes deltas to `[0..1]` within the target window and enforces single-reference fusion
 * (never summing raw A11y scroll pixels with raw KLT virtual pixels), container isolation,
 * off-screen eviction before clamping, and occluded mask exclusion.
 */
class MotionResolver(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxTimeAlignMs: Long = DEFAULT_MAX_TIME_ALIGN_MS,
    private val hugeJumpRatio: Float = DEFAULT_HUGE_JUMP_RATIO,
    private val disagreementThresholdNorm: Float = DEFAULT_DISAGREEMENT_THRESHOLD_NORM,
    private val minResidualConfidence: Float = DEFAULT_MIN_RESIDUAL_CONFIDENCE,
    private val residualWeight: Float = DEFAULT_RESIDUAL_WEIGHT,
    private val maxResidualCorrectionNorm: Float = DEFAULT_MAX_RESIDUAL_CORRECTION_NORM
) {
    /** Normalized rectangle in `[0..1]` coordinates (safe on pure JVM tests). */
    data class NormalizedRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun toRectF(): RectF = TrackedModestyBox.createRectF(left, top, right, bottom)
        fun containsPoint(xNorm: Float, yNorm: Float): Boolean = xNorm in left..right && yNorm in top..bottom
        fun isValid(): Boolean = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            right > left && bottom > top
    }

    /** Active drawn overlay mask in normalized `[0..1]` coordinates, tagged with its draw sequence. */
    data class MaskRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val drawSequence: Long = 0L
    ) {
        fun containsPoint(xNorm: Float, yNorm: Float, paddingNorm: Float = 0f): Boolean =
            xNorm >= (left - paddingNorm) && xNorm <= (right + paddingNorm) &&
                yNorm >= (top - paddingNorm) && yNorm <= (bottom + paddingNorm)
    }

    data class ScrollSample(
        val windowId: Int, val timestampMs: Long, val dxNorm: Float, val dyNorm: Float,
        val containerBoundsNorm: NormalizedRect?, val hasKnownContainer: Boolean
    )

    data class KltSample(
        val windowId: Int, val timestampMs: Long, val dxNorm: Float, val dyNorm: Float,
        val confidence: Float, val inlierCount: Int
    )

    enum class MotionSource { A11Y_CONTAINER, KLT_OPTICAL_FLOW, A11Y_PLUS_RESIDUAL }
    enum class RescanReason { HUGE_JUMP, UNKNOWN_CONTAINER, A11Y_KLT_DISAGREEMENT, STALE_SAMPLE, WINDOW_MISMATCH }

    sealed class MotionResolution {
        object NoMotion : MotionResolution()
        data class ApplyDelta(
            val dxNorm: Float, val dyNorm: Float, val clipContainerNorm: NormalizedRect?,
            val source: MotionSource, val fusedWithResidual: Boolean = false
        ) : MotionResolution()
        data class RequiresRescan(val reason: RescanReason) : MotionResolution()
    }

    private enum class EntrySource { A11Y, KLT }

    private data class LedgerEntry(
        val source: EntrySource,
        val windowId: Int,
        var timestampMs: Long,
        val rawDxNorm: Float,
        val rawDyNorm: Float,
        var remainingDxNorm: Float,
        var remainingDyNorm: Float,
        var appliedDxNorm: Float,
        var appliedDyNorm: Float,
        var lastFusedKltDxNorm: Float = 0f,
        var lastFusedKltDyNorm: Float = 0f,
        var hasFusedKlt: Boolean = false,
        var containerBoundsNorm: NormalizedRect? = null,
        var isMatched: Boolean = false
    )

    private val stateLock = Any()
    private val motionLedger = ArrayDeque<LedgerEntry>(MAX_LEDGER_ENTRIES)

    @Volatile
    private var activeMasks: List<MaskRect> = emptyList()

    fun setActiveMasks(masks: List<MaskRect>) { activeMasks = masks }
    fun getActiveMasks(): List<MaskRect> = activeMasks
    fun clear() {
        synchronized(stateLock) {
            motionLedger.clear()
            activeMasks = emptyList()
        }
    }

    private fun pruneLedgerLocked(nowMs: Long) {
        val maxAge = maxTimeAlignMs * 4L
        while (motionLedger.isNotEmpty() && abs(nowMs - motionLedger.first().timestampMs) > maxAge) {
            motionLedger.removeFirst()
        }
        while (motionLedger.size > MAX_LEDGER_ENTRIES) {
            motionLedger.removeFirst()
        }
    }

    private fun isSameDirection(ax: Float, ay: Float, bx: Float, by: Float): Boolean =
        (ax * bx + ay * by) > 0f

    private fun vectorMag(x: Float, y: Float): Float = hypot(x.toDouble(), y.toDouble()).toFloat()

    /**
     * Selects a subset of unmatched entries from [oppositeSource] (newest -> oldest) within
     * `maxTimeAlignMs` whose direction matches `(targetDx, targetDy)` and whose cumulative
     * sum moves strictly closer to the target displacement (handling multi-frame KLT splits
     * such as `120 + 120` matching a single `240` Accessibility scroll).
     */
    private fun selectMatchingOppositeEntriesLocked(
        oppositeSource: EntrySource,
        windowId: Int,
        timestampMs: Long,
        targetDx: Float,
        targetDy: Float
    ): List<LedgerEntry> {
        val candidates = ArrayList<LedgerEntry>()
        for (i in motionLedger.indices.reversed()) {
            val e = motionLedger[i]
            if (e.isMatched || e.source != oppositeSource) continue
            if (!windowsCompatible(e.windowId, windowId)) continue
            if (abs(e.timestampMs - timestampMs) > maxTimeAlignMs) continue
            if (!isSameDirection(e.remainingDxNorm, e.remainingDyNorm, targetDx, targetDy)) continue
            candidates.add(e)
        }
        if (candidates.isEmpty()) return emptyList()

        val selected = ArrayList<LedgerEntry>(candidates.size)
        var cumX = 0f
        var cumY = 0f
        var bestDist = vectorMag(targetDx, targetDy)
        for (e in candidates) {
            val nextX = cumX + e.remainingDxNorm
            val nextY = cumY + e.remainingDyNorm
            val nextDist = vectorMag(targetDx - nextX, targetDy - nextY)
            if (nextDist < bestDist - 1e-5f || selected.isEmpty()) {
                selected.add(e)
                cumX = nextX
                cumY = nextY
                bestDist = nextDist
            } else {
                break
            }
        }
        return selected
    }

    /**
     * Returns `true` when the normalized coordinate falls inside any active drawn overlay mask
     * (expanded by [paddingNorm]). KLT optical flow and perimeter checks must treat occluded pixels
     * as `UNKNOWN` and exclude them from motion/stability estimation.
     */
    fun isPointOccluded(xNorm: Float, yNorm: Float, paddingNorm: Float = 0f): Boolean {
        val masks = activeMasks
        for (i in masks.indices) {
            if (masks[i].containsPoint(xNorm, yNorm, paddingNorm)) {
                return true
            }
        }
        return false
    }

    fun recordA11yScroll(sample: ScrollSample): MotionResolution {
        return synchronized(stateLock) {
            if (!isFiniteDelta(sample.dxNorm, sample.dyNorm)) {
                return@synchronized MotionResolution.NoMotion
            }
            pruneLedgerLocked(sample.timestampMs)

            // Reject window mismatch against a recent unmatched KLT entry.
            val mismatchEntry = motionLedger.lastOrNull { entry ->
                !entry.isMatched && entry.source == EntrySource.KLT &&
                    !windowsCompatible(entry.windowId, sample.windowId) &&
                    abs(entry.timestampMs - sample.timestampMs) <= maxTimeAlignMs
            }
            if (mismatchEntry != null) {
                return@synchronized MotionResolution.RequiresRescan(RescanReason.WINDOW_MISMATCH)
            }

            if (!sample.hasKnownContainer || sample.containerBoundsNorm == null || !sample.containerBoundsNorm.isValid()) {
                return@synchronized MotionResolution.RequiresRescan(RescanReason.UNKNOWN_CONTAINER)
            }
            if (isHugeJump(sample.dxNorm, sample.dyNorm)) {
                return@synchronized MotionResolution.RequiresRescan(RescanReason.HUGE_JUMP)
            }
            if (sample.dxNorm == 0f && sample.dyNorm == 0f) {
                return@synchronized MotionResolution.NoMotion
            }

            val matchedKlt = selectMatchingOppositeEntriesLocked(
                oppositeSource = EntrySource.KLT,
                windowId = sample.windowId,
                timestampMs = sample.timestampMs,
                targetDx = sample.dxNorm,
                targetDy = sample.dyNorm
            )
            if (matchedKlt.isNotEmpty()) {
                var sumKltRemX = 0f
                var sumKltRemY = 0f
                var sumKltAppliedX = 0f
                var sumKltAppliedY = 0f
                for (e in matchedKlt) {
                    sumKltRemX += e.remainingDxNorm
                    sumKltRemY += e.remainingDyNorm
                    sumKltAppliedX += e.appliedDxNorm
                    sumKltAppliedY += e.appliedDyNorm
                }
                val diffMag = vectorMag(sumKltRemX - sample.dxNorm, sumKltRemY - sample.dyNorm)
                if (diffMag > disagreementThresholdNorm) {
                    return@synchronized MotionResolution.RequiresRescan(RescanReason.A11Y_KLT_DISAGREEMENT)
                }

                // Consume all matched KLT frames atomically (e.g., 120 + 120 = 240).
                for (e in matchedKlt) {
                    e.remainingDxNorm = 0f
                    e.remainingDyNorm = 0f
                    e.isMatched = true
                }

                val remainUnappliedX = sample.dxNorm - sumKltAppliedX
                val remainUnappliedY = sample.dyNorm - sumKltAppliedY
                val remainUnmatchedX = sample.dxNorm - sumKltRemX
                val remainUnmatchedY = sample.dyNorm - sumKltRemY
                val unappliedMag = vectorMag(remainUnappliedX, remainUnappliedY)

                val emitX = if (unappliedMag > RESIDUAL_DEADBAND_NORM) remainUnappliedX else 0f
                val emitY = if (unappliedMag > RESIDUAL_DEADBAND_NORM) remainUnappliedY else 0f

                // Keep any un-corroborated portion open for subsequent KLT frames (e.g., KLT(120) -> A11y(240) -> KLT(120)).
                val unmatchedMag = vectorMag(remainUnmatchedX, remainUnmatchedY)
                if (unmatchedMag > RESIDUAL_DEADBAND_NORM &&
                    isSameDirection(remainUnmatchedX, remainUnmatchedY, sample.dxNorm, sample.dyNorm)
                ) {
                    motionLedger.addLast(
                        LedgerEntry(
                            source = EntrySource.A11Y,
                            windowId = sample.windowId,
                            timestampMs = sample.timestampMs,
                            rawDxNorm = sample.dxNorm,
                            rawDyNorm = sample.dyNorm,
                            remainingDxNorm = remainUnmatchedX,
                            remainingDyNorm = remainUnmatchedY,
                            appliedDxNorm = emitX,
                            appliedDyNorm = emitY,
                            containerBoundsNorm = sample.containerBoundsNorm,
                            isMatched = false
                        )
                    )
                }

                if (emitX == 0f && emitY == 0f) {
                    return@synchronized MotionResolution.NoMotion
                }
                return@synchronized MotionResolution.ApplyDelta(
                    dxNorm = emitX,
                    dyNorm = emitY,
                    clipContainerNorm = sample.containerBoundsNorm,
                    source = MotionSource.A11Y_PLUS_RESIDUAL,
                    fusedWithResidual = true
                )
            }

            // Detect strong opposite-direction disagreement with a recent unmatched KLT entry.
            val oppositeKlt = motionLedger.lastOrNull { entry ->
                !entry.isMatched && entry.source == EntrySource.KLT &&
                    windowsCompatible(entry.windowId, sample.windowId) &&
                    abs(entry.timestampMs - sample.timestampMs) <= maxTimeAlignMs &&
                    !isSameDirection(entry.remainingDxNorm, entry.remainingDyNorm, sample.dxNorm, sample.dyNorm)
            }
            if (oppositeKlt != null &&
                vectorMag(oppositeKlt.remainingDxNorm - sample.dxNorm, oppositeKlt.remainingDyNorm - sample.dyNorm) > disagreementThresholdNorm
            ) {
                return@synchronized MotionResolution.RequiresRescan(RescanReason.A11Y_KLT_DISAGREEMENT)
            }

            // Independent scroll motion with no matching KLT frames.
            motionLedger.addLast(
                LedgerEntry(
                    source = EntrySource.A11Y,
                    windowId = sample.windowId,
                    timestampMs = sample.timestampMs,
                    rawDxNorm = sample.dxNorm,
                    rawDyNorm = sample.dyNorm,
                    remainingDxNorm = sample.dxNorm,
                    remainingDyNorm = sample.dyNorm,
                    appliedDxNorm = sample.dxNorm,
                    appliedDyNorm = sample.dyNorm,
                    containerBoundsNorm = sample.containerBoundsNorm,
                    isMatched = false
                )
            )
            MotionResolution.ApplyDelta(
                dxNorm = sample.dxNorm,
                dyNorm = sample.dyNorm,
                clipContainerNorm = sample.containerBoundsNorm,
                source = MotionSource.A11Y_CONTAINER,
                fusedWithResidual = false
            )
        }
    }

    fun recordKltFlow(sample: KltSample): MotionResolution {
        return synchronized(stateLock) {
            if (!isFiniteDelta(sample.dxNorm, sample.dyNorm)) {
                return@synchronized MotionResolution.NoMotion
            }
            pruneLedgerLocked(sample.timestampMs)

            val mismatchEntry = motionLedger.lastOrNull { entry ->
                !entry.isMatched && entry.source == EntrySource.A11Y &&
                    !windowsCompatible(entry.windowId, sample.windowId) &&
                    abs(entry.timestampMs - sample.timestampMs) <= maxTimeAlignMs
            }
            if (mismatchEntry != null) {
                return@synchronized MotionResolution.RequiresRescan(RescanReason.WINDOW_MISMATCH)
            }

            if (isHugeJump(sample.dxNorm, sample.dyNorm)) {
                return@synchronized MotionResolution.RequiresRescan(RescanReason.HUGE_JUMP)
            }
            if (sample.dxNorm == 0f && sample.dyNorm == 0f) {
                return@synchronized MotionResolution.NoMotion
            }
            val kltConfident = sample.confidence >= minResidualConfidence && sample.inlierCount >= MIN_KLT_INLIERS

            val matchedA11y = selectMatchingOppositeEntriesLocked(
                oppositeSource = EntrySource.A11Y,
                windowId = sample.windowId,
                timestampMs = sample.timestampMs,
                targetDx = sample.dxNorm,
                targetDy = sample.dyNorm
            )
            if (matchedA11y.isNotEmpty()) {
                if (!kltConfident) {
                    return@synchronized MotionResolution.NoMotion
                }
                val primary = matchedA11y.first()
                var sumRemX = 0f
                var sumRemY = 0f
                for (e in matchedA11y) {
                    sumRemX += e.remainingDxNorm
                    sumRemY += e.remainingDyNorm
                }
                val kltMag = vectorMag(sample.dxNorm, sample.dyNorm)
                val remMag = vectorMag(sumRemX, sumRemY)
                val diffX = sample.dxNorm - sumRemX
                val diffY = sample.dyNorm - sumRemY
                val diffMag = vectorMag(diffX, diffY)

                // Sub-frame KLT matching part or all of an already-applied A11y scroll (e.g., A11y(240) -> KLT(120) -> KLT(120)).
                if (kltMag <= remMag + RESIDUAL_DEADBAND_NORM) {
                    var toConsumeX = sample.dxNorm
                    var toConsumeY = sample.dyNorm
                    for (e in matchedA11y) {
                        val eMag = vectorMag(e.remainingDxNorm, e.remainingDyNorm)
                        val cMag = vectorMag(toConsumeX, toConsumeY)
                        if (cMag + RESIDUAL_DEADBAND_NORM >= eMag) {
                            toConsumeX -= e.remainingDxNorm
                            toConsumeY -= e.remainingDyNorm
                            e.remainingDxNorm = 0f
                            e.remainingDyNorm = 0f
                            e.lastFusedKltDxNorm = sample.dxNorm
                            e.lastFusedKltDyNorm = sample.dyNorm
                            e.hasFusedKlt = true
                            e.isMatched = true
                        } else {
                            e.remainingDxNorm -= toConsumeX
                            e.remainingDyNorm -= toConsumeY
                            e.lastFusedKltDxNorm = sample.dxNorm
                            e.lastFusedKltDyNorm = sample.dyNorm
                            e.hasFusedKlt = true
                            if (vectorMag(e.remainingDxNorm, e.remainingDyNorm) <= RESIDUAL_DEADBAND_NORM) {
                                e.remainingDxNorm = 0f
                                e.remainingDyNorm = 0f
                                e.isMatched = true
                            }
                            toConsumeX = 0f
                            toConsumeY = 0f
                            break
                        }
                    }
                    return@synchronized MotionResolution.NoMotion
                }

                if (diffMag > disagreementThresholdNorm) {
                    return@synchronized MotionResolution.RequiresRescan(RescanReason.A11Y_KLT_DISAGREEMENT)
                }

                // KLT slightly overshoots A11y remaining within disagreement tolerance: consume A11y & emit bounded residual only.
                for (e in matchedA11y) {
                    e.remainingDxNorm = 0f
                    e.remainingDyNorm = 0f
                    e.lastFusedKltDxNorm = sample.dxNorm
                    e.lastFusedKltDyNorm = sample.dyNorm
                    e.hasFusedKlt = true
                    e.isMatched = true
                }
                if (diffMag > RESIDUAL_DEADBAND_NORM) {
                    val resX = (diffX * residualWeight).coerceIn(-maxResidualCorrectionNorm, maxResidualCorrectionNorm)
                    val resY = (diffY * residualWeight).coerceIn(-maxResidualCorrectionNorm, maxResidualCorrectionNorm)
                    primary.appliedDxNorm += resX
                    primary.appliedDyNorm += resY
                    return@synchronized MotionResolution.ApplyDelta(
                        dxNorm = resX,
                        dyNorm = resY,
                        clipContainerNorm = primary.containerBoundsNorm,
                        source = MotionSource.A11Y_PLUS_RESIDUAL,
                        fusedWithResidual = true
                    )
                }
                return@synchronized MotionResolution.NoMotion
            }

            // Corroborated residual refinement on the most recent matched A11y entry (e.g., A11y(-0.10) -> KLT(-0.10) -> KLT(-0.14)).
            val lastEntry = motionLedger.lastOrNull()
            if (kltConfident && lastEntry != null && lastEntry.isMatched &&
                lastEntry.source == EntrySource.A11Y && lastEntry.hasFusedKlt &&
                windowsCompatible(lastEntry.windowId, sample.windowId) &&
                abs(lastEntry.timestampMs - sample.timestampMs) <= maxTimeAlignMs &&
                isSameDirection(lastEntry.rawDxNorm, lastEntry.rawDyNorm, sample.dxNorm, sample.dyNorm) &&
                vectorMag(sample.dxNorm, sample.dyNorm) > vectorMag(lastEntry.rawDxNorm, lastEntry.rawDyNorm) + RESIDUAL_DEADBAND_NORM &&
                vectorMag(sample.dxNorm - lastEntry.lastFusedKltDxNorm, sample.dyNorm - lastEntry.lastFusedKltDyNorm) > RESIDUAL_DEADBAND_NORM
            ) {
                val diffX = sample.dxNorm - lastEntry.rawDxNorm
                val diffY = sample.dyNorm - lastEntry.rawDyNorm
                val diffMag = vectorMag(diffX, diffY)
                if (diffMag > disagreementThresholdNorm) {
                    return@synchronized MotionResolution.RequiresRescan(RescanReason.A11Y_KLT_DISAGREEMENT)
                }
                val targetDx = lastEntry.rawDxNorm + (diffX * residualWeight).coerceIn(-maxResidualCorrectionNorm, maxResidualCorrectionNorm)
                val targetDy = lastEntry.rawDyNorm + (diffY * residualWeight).coerceIn(-maxResidualCorrectionNorm, maxResidualCorrectionNorm)
                val emitX = targetDx - lastEntry.appliedDxNorm
                val emitY = targetDy - lastEntry.appliedDyNorm
                lastEntry.lastFusedKltDxNorm = sample.dxNorm
                lastEntry.lastFusedKltDyNorm = sample.dyNorm
                lastEntry.appliedDxNorm += emitX
                lastEntry.appliedDyNorm += emitY
                if (vectorMag(emitX, emitY) > RESIDUAL_DEADBAND_NORM) {
                    return@synchronized MotionResolution.ApplyDelta(
                        dxNorm = emitX,
                        dyNorm = emitY,
                        clipContainerNorm = lastEntry.containerBoundsNorm,
                        source = MotionSource.A11Y_PLUS_RESIDUAL,
                        fusedWithResidual = true
                    )
                }
                return@synchronized MotionResolution.NoMotion
            }

            // Strong opposite-direction disagreement with a recent unmatched A11y entry.
            val oppositeA11y = motionLedger.lastOrNull { entry ->
                !entry.isMatched && entry.source == EntrySource.A11Y &&
                    windowsCompatible(entry.windowId, sample.windowId) &&
                    abs(entry.timestampMs - sample.timestampMs) <= maxTimeAlignMs &&
                    !isSameDirection(entry.remainingDxNorm, entry.remainingDyNorm, sample.dxNorm, sample.dyNorm)
            }
            if (kltConfident && oppositeA11y != null &&
                vectorMag(sample.dxNorm - oppositeA11y.remainingDxNorm, sample.dyNorm - oppositeA11y.remainingDyNorm) > disagreementThresholdNorm
            ) {
                return@synchronized MotionResolution.RequiresRescan(RescanReason.A11Y_KLT_DISAGREEMENT)
            }

            if (!kltConfident) {
                return@synchronized MotionResolution.NoMotion
            }
            motionLedger.addLast(
                LedgerEntry(
                    source = EntrySource.KLT,
                    windowId = sample.windowId,
                    timestampMs = sample.timestampMs,
                    rawDxNorm = sample.dxNorm,
                    rawDyNorm = sample.dyNorm,
                    remainingDxNorm = sample.dxNorm,
                    remainingDyNorm = sample.dyNorm,
                    appliedDxNorm = sample.dxNorm,
                    appliedDyNorm = sample.dyNorm,
                    isMatched = false
                )
            )
            MotionResolution.ApplyDelta(
                dxNorm = sample.dxNorm,
                dyNorm = sample.dyNorm,
                clipContainerNorm = null,
                source = MotionSource.KLT_OPTICAL_FLOW,
                fusedWithResidual = false
            )
        }
    }

    /**
     * Single-reference motion fusion between an optional Accessibility scroll sample and an optional
     * KLT optical flow sample.
     *
     * Never sums raw A11y displacement with raw KLT displacement.
     */
    fun resolve(
        a11y: ScrollSample?,
        klt: KltSample?,
        nowMs: Long = clock()
    ): MotionResolution {
        val validA11y = a11y?.takeIf { isFiniteDelta(it.dxNorm, it.dyNorm) }
        val validKlt = klt?.takeIf { isFiniteDelta(it.dxNorm, it.dyNorm) }

        if (validA11y == null && validKlt == null) {
            return MotionResolution.NoMotion
        }

        if (validA11y != null && validKlt != null && !windowsCompatible(validA11y.windowId, validKlt.windowId)) {
            return MotionResolution.RequiresRescan(RescanReason.WINDOW_MISMATCH)
        }

        val freshA11y = validA11y?.takeIf { abs(nowMs - it.timestampMs) <= maxTimeAlignMs * 2L }
        val freshKlt = validKlt?.takeIf { abs(nowMs - it.timestampMs) <= maxTimeAlignMs * 2L }

        if (freshA11y != null) {
            if (!freshA11y.hasKnownContainer || freshA11y.containerBoundsNorm == null || !freshA11y.containerBoundsNorm.isValid()) {
                return MotionResolution.RequiresRescan(RescanReason.UNKNOWN_CONTAINER)
            }
            if (isHugeJump(freshA11y.dxNorm, freshA11y.dyNorm)) {
                return MotionResolution.RequiresRescan(RescanReason.HUGE_JUMP)
            }
            if (freshA11y.dxNorm == 0f && freshA11y.dyNorm == 0f && freshKlt == null) {
                return MotionResolution.NoMotion
            }

            if (freshKlt != null && abs(freshKlt.timestampMs - freshA11y.timestampMs) <= maxTimeAlignMs) {
                val diffX = freshKlt.dxNorm - freshA11y.dxNorm
                val diffY = freshKlt.dyNorm - freshA11y.dyNorm
                val diffMag = hypot(diffX.toDouble(), diffY.toDouble()).toFloat()
                val kltConfident = freshKlt.confidence >= minResidualConfidence && freshKlt.inlierCount >= MIN_KLT_INLIERS

                if (kltConfident && diffMag > disagreementThresholdNorm) {
                    return MotionResolution.RequiresRescan(RescanReason.A11Y_KLT_DISAGREEMENT)
                }

                if (kltConfident && diffMag > RESIDUAL_DEADBAND_NORM) {
                    val resX = (diffX * residualWeight).coerceIn(-maxResidualCorrectionNorm, maxResidualCorrectionNorm)
                    val resY = (diffY * residualWeight).coerceIn(-maxResidualCorrectionNorm, maxResidualCorrectionNorm)
                    return MotionResolution.ApplyDelta(
                        dxNorm = freshA11y.dxNorm + resX,
                        dyNorm = freshA11y.dyNorm + resY,
                        clipContainerNorm = freshA11y.containerBoundsNorm,
                        source = MotionSource.A11Y_PLUS_RESIDUAL,
                        fusedWithResidual = true
                    )
                }
            }

            if (freshA11y.dxNorm == 0f && freshA11y.dyNorm == 0f) {
                return MotionResolution.NoMotion
            }

            return MotionResolution.ApplyDelta(
                dxNorm = freshA11y.dxNorm,
                dyNorm = freshA11y.dyNorm,
                clipContainerNorm = freshA11y.containerBoundsNorm,
                source = MotionSource.A11Y_CONTAINER,
                fusedWithResidual = false
            )
        }

        if (freshKlt != null) {
            if (isHugeJump(freshKlt.dxNorm, freshKlt.dyNorm)) {
                return MotionResolution.RequiresRescan(RescanReason.HUGE_JUMP)
            }
            if (freshKlt.dxNorm == 0f && freshKlt.dyNorm == 0f) {
                return MotionResolution.NoMotion
            }
            return MotionResolution.ApplyDelta(
                dxNorm = freshKlt.dxNorm,
                dyNorm = freshKlt.dyNorm,
                clipContainerNorm = null,
                source = MotionSource.KLT_OPTICAL_FLOW,
                fusedWithResidual = false
            )
        }

        return MotionResolution.RequiresRescan(RescanReason.STALE_SAMPLE)
    }

    private fun windowsCompatible(a: Int, b: Int): Boolean = a < 0 || b < 0 || a == b

    private fun isHugeJump(dxNorm: Float, dyNorm: Float): Boolean =
        abs(dxNorm) >= hugeJumpRatio || abs(dyNorm) >= hugeJumpRatio

    private fun isFiniteDelta(dxNorm: Float, dyNorm: Float): Boolean =
        dxNorm.isFinite() && dyNorm.isFinite()

    companion object {
        const val DEFAULT_MAX_TIME_ALIGN_MS = 120L
        const val DEFAULT_HUGE_JUMP_RATIO = 0.65f
        const val DEFAULT_DISAGREEMENT_THRESHOLD_NORM = 0.18f
        const val DEFAULT_MIN_RESIDUAL_CONFIDENCE = 0.50f
        const val DEFAULT_RESIDUAL_WEIGHT = 0.25f
        const val DEFAULT_MAX_RESIDUAL_CORRECTION_NORM = 0.03f
        private const val MIN_KLT_INLIERS = 4
        private const val MAX_LEDGER_ENTRIES = 32
        private const val RESIDUAL_DEADBAND_NORM = 0.002f
        private const val MIN_VISIBLE_SPAN_NORM = 0.002f

        /**
         * Converts physical-screen scroll deltas (`scrollDeltaX`, `scrollDeltaY` from
         * AccessibilityEvent) into normalized content-movement deltas.
         * Positive `scrollDeltaY` (scrolling down) moves content UP (negative `dyNorm`).
         */
        fun fromPixelScrollDelta(
            windowId: Int,
            timestampMs: Long,
            scrollDeltaX: Int,
            scrollDeltaY: Int,
            screenWidth: Int,
            screenHeight: Int,
            containerLeftPx: Int? = null,
            containerTopPx: Int? = null,
            containerRightPx: Int? = null,
            containerBottomPx: Int? = null
        ): ScrollSample {
            val sw = screenWidth.coerceAtLeast(1).toFloat()
            val sh = screenHeight.coerceAtLeast(1).toFloat()
            val safeDx = if (scrollDeltaX == Int.MIN_VALUE) 0 else scrollDeltaX
            val safeDy = if (scrollDeltaY == Int.MIN_VALUE) 0 else scrollDeltaY
            val dxNorm = -safeDx.toFloat() / sw
            val dyNorm = -safeDy.toFloat() / sh

            val hasContainer = containerLeftPx != null && containerTopPx != null &&
                containerRightPx != null && containerBottomPx != null &&
                containerRightPx > containerLeftPx && containerBottomPx > containerTopPx

            val containerNorm = if (hasContainer) {
                NormalizedRect(
                    left = (containerLeftPx / sw).coerceIn(0f, 1f),
                    top = (containerTopPx / sh).coerceIn(0f, 1f),
                    right = (containerRightPx / sw).coerceIn(0f, 1f),
                    bottom = (containerBottomPx / sh).coerceIn(0f, 1f)
                ).takeIf { it.isValid() }
            } else {
                null
            }

            return ScrollSample(
                windowId = windowId,
                timestampMs = timestampMs,
                dxNorm = dxNorm,
                dyNorm = dyNorm,
                containerBoundsNorm = containerNorm,
                hasKnownContainer = containerNorm != null
            )
        }

        /**
         * Converts a KLT displacement measured on the scaled virtual capture frame into
         * normalized `[0..1]` deltas.
         */
        fun fromVirtualPixelDelta(
            windowId: Int,
            timestampMs: Long,
            dxVirtualPx: Float,
            dyVirtualPx: Float,
            virtualWidth: Int,
            virtualHeight: Int,
            confidence: Float = 1f,
            inlierCount: Int = MIN_KLT_INLIERS
        ): KltSample {
            val vw = virtualWidth.coerceAtLeast(1).toFloat()
            val vh = virtualHeight.coerceAtLeast(1).toFloat()
            return KltSample(
                windowId = windowId,
                timestampMs = timestampMs,
                dxNorm = dxVirtualPx / vw,
                dyNorm = dyVirtualPx / vh,
                confidence = confidence.coerceIn(0f, 1f),
                inlierCount = inlierCount
            )
        }

        /**
         * Converts a normalized delta back to pixels for any target coordinate space (e.g., virtual or physical).
         */
        fun toPixelDelta(deltaNorm: Float, dimensionPx: Int): Float =
            deltaNorm * dimensionPx.coerceAtLeast(1).toFloat()

        /**
         * Returns `true` when [box]'s center lies inside [clipNormBounds] (or always `true` when null).
         */
        fun isCenterInsideNormBounds(box: RectF, clipNormBounds: RectF?): Boolean {
            if (clipNormBounds == null) return true
            val cx = (box.left + box.right) * 0.5f
            val cy = (box.top + box.bottom) * 0.5f
            return cx >= clipNormBounds.left && cx <= clipNormBounds.right &&
                cy >= clipNormBounds.top && cy <= clipNormBounds.bottom
        }

        /**
         * Shifts [box] by `(dxNorm, dyNorm)` and checks for complete exit BEFORE clamping.
         *
         * Returns `false` if the shifted box completely leaves `[minL..maxR, minT..maxB]`
         * (caller must evict the track instead of clamping it into a pinned bar strip).
         */
        fun shiftAndClampOrEvict(
            box: RectF,
            dxNorm: Float,
            dyNorm: Float,
            clipNormBounds: RectF?
        ): Boolean {
            if (!dxNorm.isFinite() || !dyNorm.isFinite()) return false
            val minL = clipNormBounds?.left ?: 0f
            val minT = clipNormBounds?.top ?: 0f
            val maxR = clipNormBounds?.right ?: 1f
            val maxB = clipNormBounds?.bottom ?: 1f

            val shiftedL = box.left + dxNorm
            val shiftedT = box.top + dyNorm
            val shiftedR = box.right + dxNorm
            val shiftedB = box.bottom + dyNorm

            // Reject completely off-screen/out-of-container boxes BEFORE clamping.
            if (shiftedR <= minL || shiftedL >= maxR || shiftedB <= minT || shiftedT >= maxB) {
                return false
            }

            val clampedL = maxOf(shiftedL, minL).coerceIn(0f, 1f)
            val clampedT = maxOf(shiftedT, minT).coerceIn(0f, 1f)
            val clampedR = minOf(shiftedR, maxR).coerceIn(0f, 1f)
            val clampedB = minOf(shiftedB, maxB).coerceIn(0f, 1f)

            if (clampedR <= clampedL + MIN_VISIBLE_SPAN_NORM || clampedB <= clampedT + MIN_VISIBLE_SPAN_NORM) {
                return false
            }

            TrackedModestyBox.setRect(box, clampedL, clampedT, clampedR, clampedB)
            return true
        }
    }
}
