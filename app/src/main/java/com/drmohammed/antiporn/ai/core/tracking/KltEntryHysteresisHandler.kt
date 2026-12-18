package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF

/**
 * Manages 2-tier borderline entry hysteresis candidates for [KltOpticalFlowTracker]
 * (buffering, TTL pruning, confirmation matching, and scroll-bounds translation).
 */
internal class KltEntryHysteresisHandler(
    private val maxTracks: Int = KltOpticalFlowTracker.MAX_TRACKS,
    private val candidateTtlMs: Long = KltOpticalFlowTracker.PENDING_CANDIDATE_TTL_MS,
    private val confirmIouThreshold: Float = KltOpticalFlowTracker.PENDING_CONFIRM_IOU_THRESHOLD
) {
    private data class PendingCandidate(
        val box: RectF,
        var confidence: Float,
        var firstSeenMs: Long
    )

    private val pendingCandidates = ArrayList<PendingCandidate>(maxTracks)

    fun clear() {
        pendingCandidates.clear()
    }

    fun pruneExpired(currentTimestampMs: Long) {
        var writeIdx = 0
        for (i in pendingCandidates.indices) {
            val cand = pendingCandidates[i]
            val elapsed = currentTimestampMs - cand.firstSeenMs
            if (elapsed in 0L..candidateTtlMs) {
                pendingCandidates[writeIdx++] = cand
            }
        }
        while (pendingCandidates.size > writeIdx) {
            pendingCandidates.removeAt(pendingCandidates.size - 1)
        }
    }

    /**
     * Evaluates a newly unmatched detection against pending borderline candidates.
     * Returns `true` if a track should be spawned immediately (either confirmed or non-borderline),
     * or `false` if the detection was deferred into [pendingCandidates].
     */
    fun confirmOrDefer(
        detBox: RectF,
        detConfidence: Float,
        timestampMs: Long,
        isBorderline: Boolean
    ): Boolean {
        if (isBorderline) {
            val matchedCandidateIdx = findBestPendingCandidateIndex(detBox)
            if (matchedCandidateIdx >= 0) {
                pendingCandidates.removeAt(matchedCandidateIdx)
                return true
            }
            if (pendingCandidates.size < maxTracks) {
                pendingCandidates.add(
                    PendingCandidate(
                        box = TrackedModestyBox.createRectF(detBox.left, detBox.top, detBox.right, detBox.bottom),
                        confidence = detConfidence,
                        firstSeenMs = timestampMs
                    )
                )
            }
            return false
        }
        removeMatchingPendingCandidates(detBox)
        return true
    }

    fun translateInNormBounds(dxNorm: Float, dyNorm: Float, clipNormBounds: RectF?) {
        var candWrite = 0
        for (i in pendingCandidates.indices) {
            val cand = pendingCandidates[i]
            val box = cand.box
            val keep = if (isCenterInsideNormBounds(box, clipNormBounds)) {
                shiftClampedInNormBounds(box, dxNorm, dyNorm, clipNormBounds)
            } else {
                true
            }
            if (keep) {
                pendingCandidates[candWrite++] = cand
            }
        }
        while (pendingCandidates.size > candWrite) {
            pendingCandidates.removeAt(pendingCandidates.size - 1)
        }
    }

    private fun findBestPendingCandidateIndex(detBox: RectF): Int {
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

    private fun removeMatchingPendingCandidates(detBox: RectF) {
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
        internal fun isCenterInsideNormBounds(box: RectF, clipNormBounds: RectF?): Boolean {
            if (clipNormBounds == null) return true
            val cx = (box.left + box.right) * 0.5f
            val cy = (box.top + box.bottom) * 0.5f
            return cx >= clipNormBounds.left && cx <= clipNormBounds.right &&
                cy >= clipNormBounds.top && cy <= clipNormBounds.bottom
        }

        internal fun shiftClampedInNormBounds(
            box: RectF,
            dxNorm: Float,
            dyNorm: Float,
            clipNormBounds: RectF?
        ): Boolean {
            val minL = clipNormBounds?.left ?: 0f
            val minT = clipNormBounds?.top ?: 0f
            val maxR = clipNormBounds?.right ?: 1f
            val maxB = clipNormBounds?.bottom ?: 1f

            val clampedL = maxOf(box.left + dxNorm, minL).coerceIn(0f, 1f)
            val clampedT = maxOf(box.top + dyNorm, minT).coerceIn(0f, 1f)
            val clampedR = minOf(box.right + dxNorm, maxR).coerceIn(0f, 1f)
            val clampedB = minOf(box.bottom + dyNorm, maxB).coerceIn(0f, 1f)

            if (clampedR <= clampedL + 0.002f || clampedB <= clampedT + 0.002f) {
                return false
            }
            TrackedModestyBox.setRect(box, clampedL, clampedT, clampedR, clampedB)
            return true
        }
    }
}
