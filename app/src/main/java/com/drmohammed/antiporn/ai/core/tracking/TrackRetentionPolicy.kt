package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel

/**
 * Pure, testable track evidence, candidate-vs-confirmed lifecycle, and retention/eviction policy.
 *
 * Enforces:
 * - Separate `CANDIDATE` vs `CONFIRMED` states with identical rules on clean and projection sources.
 * - Independent corroboration required for borderline candidates (different slice OR subsequent capture);
 *   never double-votes the exact same detector output.
 * - Protection level semantics:
 *   - `BALANCED`: wait for confirmation (do NOT cover unconfirmed candidate); 1 confirmed clean absence evicts.
 *   - `STRICT` / `MAXIMUM`: temporarily cover accepted candidates while confirming (with safe content-bounds
 *     expansion); require 2 independent confirmed clean absences (keyed by snapshotId) to evict.
 * - Static/occluded screen protection: absence of frames or TTL timeout alone NEVER drops a confirmed track.
 *   Pixels behind opaque masks in projection mode are classified as `UNKNOWN_OCCLUDED` (not clean negative).
 * - Expiry of an unconfirmed candidate NEVER drops an already-confirmed track.
 */
class TrackRetentionPolicy(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxCandidates: Int = KltOpticalFlowTracker.MAX_TRACKS,
    private val candidateTtlMs: Long = KltOpticalFlowTracker.PENDING_CANDIDATE_TTL_MS,
    private val maxCandidateAttempts: Int = DEFAULT_MAX_CANDIDATE_ATTEMPTS,
    private val confirmIouThreshold: Float = KltOpticalFlowTracker.PENDING_CONFIRM_IOU_THRESHOLD,
    private val cleanCoverageThreshold: Float = DEFAULT_CLEAN_COVERAGE_THRESHOLD
) {
    enum class TrackLifecycleState { CANDIDATE, CONFIRMED }
    enum class PixelEvidenceState { VISIBLE_STABLE, VISIBLE_CHANGED, UNKNOWN_OCCLUDED }
    enum class CandidateOutcome { PROMOTED_CONFIRMED, DEFERRED_CANDIDATE, REJECTED }
    enum class MissedCoverageDecision { KEEP, RENEW_STABLE, EVICT }

    data class PendingTrackCandidate(
        val id: Int,
        val box: RectF,
        var detectionConfidence: Float,
        val firstSeenMs: Long,
        var lastSeenMs: Long,
        var confirmationAttempts: Int = 1,
        val seenSnapshotIds: MutableSet<Long> = mutableSetOf(),
        val seenSliceKeys: MutableSet<String> = mutableSetOf(),
        var contentBoundsNorm: RectF? = null
    )

    @Volatile
    var protectionLevel: AiProtectionLevel = AiProtectionLevel.BALANCED

    @Volatile
    var candidateThreshold: Float = DEFAULT_CANDIDATE_THRESHOLD

    @Volatile
    var instantThreshold: Float = KltOpticalFlowTracker.DEFAULT_INSTANT_CONFIDENCE_THRESHOLD

    @Volatile
    var enableEntryHysteresis: Boolean = true

    private val pendingCandidates = ArrayList<PendingTrackCandidate>(maxCandidates)
    private var nextCandidateId: Int = 1

    @Volatile
    var inconclusiveCandidateCount: Int = 0
        private set

    fun clear() {
        pendingCandidates.clear()
        inconclusiveCandidateCount = 0
    }

    fun hasPendingCandidates(): Boolean = pendingCandidates.isNotEmpty()

    fun getPendingCandidateCount(): Int = pendingCandidates.size

    fun getPendingCandidatesSnapshot(): List<PendingTrackCandidate> {
        val copy = ArrayList<PendingTrackCandidate>(pendingCandidates.size)
        for (i in pendingCandidates.indices) {
            val c = pendingCandidates[i]
            copy.add(
                c.copy(
                    box = TrackedModestyBox.createRectF(c.box.left, c.box.top, c.box.right, c.box.bottom),
                    seenSnapshotIds = c.seenSnapshotIds.toMutableSet(),
                    seenSliceKeys = c.seenSliceKeys.toMutableSet()
                )
            )
        }
        return copy
    }

    /**
     * Returns `true` when [level] temporarily covers accepted candidates awaiting confirmation.
     * In `BALANCED`, only confirmed tracks are covered.
     */
    fun shouldTemporarilyCoverCandidates(level: AiProtectionLevel = protectionLevel): Boolean =
        level == AiProtectionLevel.STRICT || level == AiProtectionLevel.MAXIMUM

    /**
     * Returns padded candidate boxes for overlay rendering when [protectionLevel] covers candidates.
     * Returns an empty list in `BALANCED`.
     */
    fun getProtectedCandidateBoxes(
        paddingRatio: Float = TrackedModestyBox.DEFAULT_SAFETY_PADDING_RATIO
    ): List<RectF> {
        if (!shouldTemporarilyCoverCandidates(protectionLevel) || pendingCandidates.isEmpty()) {
            return emptyList()
        }
        val effectivePad = if (protectionLevel == AiProtectionLevel.BALANCED) {
            paddingRatio
        } else {
            maxOf(paddingRatio, STRICT_CANDIDATE_SAFETY_PADDING)
        }
        val result = ArrayList<RectF>(pendingCandidates.size)
        for (i in pendingCandidates.indices) {
            val cand = pendingCandidates[i]
            val box = cand.box
            val w = maxOf(0f, box.right - box.left)
            val h = maxOf(0f, box.bottom - box.top)
            val padX = w * effectivePad
            val padY = h * effectivePad
            val minL = (cand.contentBoundsNorm?.left ?: 0f).coerceIn(0f, 1f)
            val minT = (cand.contentBoundsNorm?.top ?: 0f).coerceIn(0f, 1f)
            val maxR = (cand.contentBoundsNorm?.right ?: 1f).coerceIn(minL, 1f)
            val maxB = (cand.contentBoundsNorm?.bottom ?: 1f).coerceIn(minT, 1f)
            val l = (box.left - padX).coerceIn(minL, maxR)
            val t = (box.top - padY).coerceIn(minT, maxB)
            val r = (box.right + padX).coerceIn(l, maxR)
            val b = (box.bottom + padY).coerceIn(t, maxB)
            result.add(TrackedModestyBox.createRectF(l, t, r, b))
        }
        return result
    }

    /**
     * Prunes expired unconfirmed candidates and records inconclusive outcomes.
     * Never affects any already-confirmed track.
     */
    fun pruneExpiredCandidates(currentTimestampMs: Long = clock()): Int {
        var expiredCount = 0
        var writeIdx = 0
        for (i in pendingCandidates.indices) {
            val cand = pendingCandidates[i]
            val elapsed = currentTimestampMs - cand.firstSeenMs
            val isLive = elapsed in 0L..candidateTtlMs && cand.confirmationAttempts <= maxCandidateAttempts
            if (isLive) {
                pendingCandidates[writeIdx++] = cand
            } else {
                expiredCount++
            }
        }
        while (pendingCandidates.size > writeIdx) {
            pendingCandidates.removeAt(pendingCandidates.size - 1)
        }
        if (expiredCount > 0) {
            inconclusiveCandidateCount += expiredCount
        }
        return expiredCount
    }

    /**
     * Evaluates an unmatched detection uniformly across BOTH clean-window and projection sources.
     *
     * @param snapshotId Monotonic snapshot/frame identifier; prevents double-voting the same capture.
     * @param sliceKey Optional slice identifier (e.g. `"0,254,416,670"`); a *different* slice covering
     *                 the same region provides independent corroboration.
     */
    fun evaluateNewDetection(
        detBox: RectF,
        detConfidence: Float,
        timestampMs: Long = clock(),
        snapshotId: Long = UNSPECIFIED_SNAPSHOT_ID,
        sliceKey: String = "",
        contentBoundsNorm: RectF? = null
    ): CandidateOutcome {
        if (detConfidence < candidateThreshold) {
            return CandidateOutcome.REJECTED
        }

        val isInstant = !enableEntryHysteresis || detConfidence >= instantThreshold
        if (isInstant) {
            removeMatchingCandidates(detBox)
            return CandidateOutcome.PROMOTED_CONFIRMED
        }

        val matchedIdx = findBestCandidateIndex(detBox)
        if (matchedIdx >= 0) {
            val cand = pendingCandidates[matchedIdx]
            cand.lastSeenMs = timestampMs
            cand.detectionConfidence = maxOf(cand.detectionConfidence, detConfidence)

            val isSameSnapshot = snapshotId != UNSPECIFIED_SNAPSHOT_ID && snapshotId in cand.seenSnapshotIds
            val isDifferentSlice = sliceKey.isNotBlank() && sliceKey !in cand.seenSliceKeys
            val isNewSnapshot = snapshotId == UNSPECIFIED_SNAPSHOT_ID || !isSameSnapshot

            // Never double-vote the exact same detector output (same snapshot AND same slice).
            if (!isNewSnapshot && !isDifferentSlice) {
                return CandidateOutcome.DEFERRED_CANDIDATE
            }

            cand.confirmationAttempts++
            if (snapshotId != UNSPECIFIED_SNAPSHOT_ID) {
                cand.seenSnapshotIds.add(snapshotId)
            }
            if (sliceKey.isNotBlank()) {
                cand.seenSliceKeys.add(sliceKey)
            }
            pendingCandidates.removeAt(matchedIdx)
            return CandidateOutcome.PROMOTED_CONFIRMED
        }

        if (pendingCandidates.size < maxCandidates) {
            val newCand = PendingTrackCandidate(
                id = nextCandidateId++,
                box = TrackedModestyBox.createRectF(detBox.left, detBox.top, detBox.right, detBox.bottom),
                detectionConfidence = detConfidence,
                firstSeenMs = timestampMs,
                lastSeenMs = timestampMs,
                confirmationAttempts = 1,
                contentBoundsNorm = contentBoundsNorm?.let {
                    TrackedModestyBox.createRectF(it.left, it.top, it.right, it.bottom)
                }
            )
            if (snapshotId != UNSPECIFIED_SNAPSHOT_ID) {
                newCand.seenSnapshotIds.add(snapshotId)
            }
            if (sliceKey.isNotBlank()) {
                newCand.seenSliceKeys.add(sliceKey)
            }
            pendingCandidates.add(newCand)
        }
        return CandidateOutcome.DEFERRED_CANDIDATE
    }

    /**
     * Translates pending candidates inside [clipNormBounds], evicting any that completely exit bounds.
     */
    fun translateCandidatesInNormBounds(dxNorm: Float, dyNorm: Float, clipNormBounds: RectF?) {
        var writeIdx = 0
        for (i in pendingCandidates.indices) {
            val cand = pendingCandidates[i]
            val keep = if (MotionResolver.isCenterInsideNormBounds(cand.box, clipNormBounds)) {
                MotionResolver.shiftAndClampOrEvict(cand.box, dxNorm, dyNorm, clipNormBounds)
            } else {
                true
            }
            if (keep) {
                pendingCandidates[writeIdx++] = cand
            }
        }
        while (pendingCandidates.size > writeIdx) {
            pendingCandidates.removeAt(pendingCandidates.size - 1)
        }
    }

    /**
     * Returns the number of independent confirmed clean absences required to evict a confirmed track
     * on a clean window source (`isCleanSource == true`).
     */
    fun requiredCleanAbsences(level: AiProtectionLevel = protectionLevel): Int =
        if (level == AiProtectionLevel.BALANCED) 1 else 2

    /**
     * Evaluates a confirmed track that was NOT matched in an inspected region.
     *
     * Rules:
     * - Coverage `< 80%` never counts as an absence vote (`KEEP`).
     * - On clean source (`isCleanSource == true`):
     *   - Only valid, completed clean negatives reach here (never partial crop / error / skipped scan).
     *   - Keyed by [snapshotId] so multiple slices of the same snapshot NEVER double-vote.
     *   - Evicts after 1 independent absence in `BALANCED`, or 2 in `STRICT`/`MAXIMUM`.
     * - On projection source (`isCleanSource == false`):
     *   - Opaque/occluded cover (`UNKNOWN_OCCLUDED`) or stable outer ring (`< 0.20`) renews the track
     *     instead of dropping it.
     *   - Sustained scene change increments aging and evicts only when genuinely lost.
     */
    fun evaluateMissedCoverage(
        track: TrackedModestyBox,
        coverage: Float,
        isCleanSource: Boolean,
        timestampMs: Long = clock(),
        snapshotId: Long = UNSPECIFIED_SNAPSHOT_ID,
        ringChangeRatio: Float = 0f,
        generalSceneChangeRatio: Float = 0f,
        pixelState: PixelEvidenceState = classifyProjectionPixelState(ringChangeRatio, isOccluded = false)
    ): MissedCoverageDecision {
        if (coverage < cleanCoverageThreshold) {
            return MissedCoverageDecision.KEEP
        }

        if (isCleanSource) {
            val effectiveSnapshotId = if (snapshotId != UNSPECIFIED_SNAPSHOT_ID) snapshotId else timestampMs
            track.cleanAbsenceSnapshotIds.add(effectiveSnapshotId)
            val needed = requiredCleanAbsences(protectionLevel)
            if (track.cleanAbsenceSnapshotIds.size >= needed) {
                track.trackingQuality = 0f
                track.confidence = 0f
                return MissedCoverageDecision.EVICT
            }
            return MissedCoverageDecision.KEEP
        }

        // Projection mode: occluded interior pixels are NEVER clean negatives,
        // but unoccluded outer-ring samples may still confirm a genuine scene change.
        if (pixelState == PixelEvidenceState.UNKNOWN_OCCLUDED || pixelState == PixelEvidenceState.VISIBLE_STABLE) {
            track.lastVerifiedStabilityMs = timestampMs
            track.lastAnchorTimestampMs = timestampMs
            track.missedAnchorVotes = 0
            return MissedCoverageDecision.RENEW_STABLE
        }

        if (ringChangeRatio >= SCENE_CHANGE_RING_THRESHOLD && generalSceneChangeRatio >= SCENE_CHANGE_GENERAL_THRESHOLD) {
            track.missedAnchorVotes += 2
        } else {
            track.missedAnchorVotes += 1
        }

        return if (track.missedAnchorVotes >= PROJECTION_MAX_MISSED_VOTES) {
            track.trackingQuality = 0f
            track.confidence = 0f
            MissedCoverageDecision.EVICT
        } else {
            MissedCoverageDecision.KEEP
        }
    }

    /**
     * Separates evidence validity age from visible box TTL:
     * A confirmed track on a static or occluded screen must NEVER be dropped purely because
     * `currentTimestampMs - lastAnchorTimestampMs > maxTtlMs`.
     */
    fun shouldEvictConfirmedTrackOnTimeout(
        track: TrackedModestyBox,
        hasConfirmedCleanNegative: Boolean,
        hasConfirmedSceneExit: Boolean
    ): Boolean {
        if (track.lifecycleState == TrackLifecycleState.CANDIDATE) return false
        return hasConfirmedCleanNegative || hasConfirmedSceneExit
    }

    private fun findBestCandidateIndex(detBox: RectF): Int {
        var bestIdx = -1
        var bestIou = confirmIouThreshold
        for (i in pendingCandidates.indices) {
            val iou = KltMathHelper.calculateIoU(pendingCandidates[i].box, detBox)
            if (iou >= bestIou) {
                bestIou = iou
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun removeMatchingCandidates(detBox: RectF) {
        var writeIdx = 0
        for (i in pendingCandidates.indices) {
            val cand = pendingCandidates[i]
            if (KltMathHelper.calculateIoU(cand.box, detBox) < confirmIouThreshold) {
                pendingCandidates[writeIdx++] = cand
            }
        }
        while (pendingCandidates.size > writeIdx) {
            pendingCandidates.removeAt(pendingCandidates.size - 1)
        }
    }

    companion object {
        const val DEFAULT_CANDIDATE_THRESHOLD = 0.35f
        const val DEFAULT_MAX_CANDIDATE_ATTEMPTS = 3
        const val DEFAULT_CLEAN_COVERAGE_THRESHOLD = 0.80f
        const val STRICT_CANDIDATE_SAFETY_PADDING = 0.16f
        const val UNSPECIFIED_SNAPSHOT_ID = -1L
        const val STABLE_RING_THRESHOLD = 0.20f
        const val SCENE_CHANGE_RING_THRESHOLD = 0.40f
        const val SCENE_CHANGE_GENERAL_THRESHOLD = 0.45f
        const val PROJECTION_MAX_MISSED_VOTES = 8

        fun classifyProjectionPixelState(
            ringChangeRatio: Float,
            isOccluded: Boolean
        ): PixelEvidenceState = when {
            // No unoccluded outer-ring samples available (< 0f sentinel) -> strictly UNKNOWN_OCCLUDED.
            ringChangeRatio < 0f -> PixelEvidenceState.UNKNOWN_OCCLUDED
            // Unoccluded outer-ring samples show genuine scene change even if interior is covered.
            ringChangeRatio >= STABLE_RING_THRESHOLD -> PixelEvidenceState.VISIBLE_CHANGED
            isOccluded -> PixelEvidenceState.UNKNOWN_OCCLUDED
            else -> PixelEvidenceState.VISIBLE_STABLE
        }
    }
}
