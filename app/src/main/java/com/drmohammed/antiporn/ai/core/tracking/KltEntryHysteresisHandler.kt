package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel

/**
 * Delegates candidate-vs-confirmed entry hysteresis and retention decisions to [TrackRetentionPolicy]
 * so projection and clean-window paths share identical borderline confirmation semantics.
 */
internal class KltEntryHysteresisHandler(
    maxTracks: Int = KltOpticalFlowTracker.MAX_TRACKS,
    candidateTtlMs: Long = KltOpticalFlowTracker.PENDING_CANDIDATE_TTL_MS,
    confirmIouThreshold: Float = KltOpticalFlowTracker.PENDING_CONFIRM_IOU_THRESHOLD
) {
    internal val retentionPolicy = TrackRetentionPolicy(
        maxCandidates = maxTracks,
        candidateTtlMs = candidateTtlMs,
        confirmIouThreshold = confirmIouThreshold
    )

    var protectionLevel: AiProtectionLevel
        get() = retentionPolicy.protectionLevel
        set(value) { retentionPolicy.protectionLevel = value }

    var candidateThreshold: Float
        get() = retentionPolicy.candidateThreshold
        set(value) { retentionPolicy.candidateThreshold = value }

    var instantThreshold: Float
        get() = retentionPolicy.instantThreshold
        set(value) { retentionPolicy.instantThreshold = value }

    var enableEntryHysteresis: Boolean
        get() = retentionPolicy.enableEntryHysteresis
        set(value) { retentionPolicy.enableEntryHysteresis = value }

    val inconclusiveCandidateCount: Int
        get() = retentionPolicy.inconclusiveCandidateCount

    fun hasPendingCandidates(): Boolean = retentionPolicy.hasPendingCandidates()

    fun getProtectedCandidateBoxes(paddingRatio: Float): List<RectF> =
        retentionPolicy.getProtectedCandidateBoxes(paddingRatio)

    fun clear() {
        retentionPolicy.clear()
    }

    fun pruneExpired(currentTimestampMs: Long) {
        retentionPolicy.pruneExpiredCandidates(currentTimestampMs)
    }

    /**
     * Evaluates a newly unmatched detection uniformly across clean-window and projection sources.
     * Returns `true` if a confirmed track should be spawned now, or `false` if deferred/rejected.
     */
    fun confirmOrDefer(
        detBox: RectF,
        detConfidence: Float,
        timestampMs: Long,
        snapshotId: Long = TrackRetentionPolicy.UNSPECIFIED_SNAPSHOT_ID,
        sliceKey: String = "",
        contentBoundsNorm: RectF? = null
    ): Boolean = retentionPolicy.evaluateNewDetection(
        detBox = detBox,
        detConfidence = detConfidence,
        timestampMs = timestampMs,
        snapshotId = snapshotId,
        sliceKey = sliceKey,
        contentBoundsNorm = contentBoundsNorm
    ) == TrackRetentionPolicy.CandidateOutcome.PROMOTED_CONFIRMED

    fun translateInNormBounds(dxNorm: Float, dyNorm: Float, clipNormBounds: RectF?) {
        retentionPolicy.translateCandidatesInNormBounds(dxNorm, dyNorm, clipNormBounds)
    }

    companion object {
        internal fun isCenterInsideNormBounds(box: RectF, clipNormBounds: RectF?): Boolean =
            MotionResolver.isCenterInsideNormBounds(box, clipNormBounds)

        internal fun shiftClampedInNormBounds(
            box: RectF,
            dxNorm: Float,
            dyNorm: Float,
            clipNormBounds: RectF?
        ): Boolean = MotionResolver.shiftAndClampOrEvict(box, dxNorm, dyNorm, clipNormBounds)
    }
}
