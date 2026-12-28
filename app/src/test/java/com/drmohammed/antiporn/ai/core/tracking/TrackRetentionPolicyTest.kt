package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackRetentionPolicyTest {

    private fun rectF(l: Float, t: Float, r: Float, b: Float): RectF =
        TrackedModestyBox.createRectF(l, t, r, b)

    private fun confirmedTrack(ts: Long = 1_000L): TrackedModestyBox = TrackedModestyBox(
        id = 1,
        boundingBox = rectF(0.2f, 0.2f, 0.6f, 0.6f),
        rawBoundingBox = rectF(80f, 180f, 240f, 550f),
        confidence = 1f,
        validInliers = 25,
        ageFrames = 0,
        lastAnchorTimestampMs = ts,
        detectionConfidence = 0.85f,
        trackingQuality = 1f,
        lifecycleState = TrackRetentionPolicy.TrackLifecycleState.CONFIRMED,
        lastVerifiedStabilityMs = ts
    )

    @Test
    fun candidateVsConfirmed_quietBalancedStrictSensitivity() {
        val policy = TrackRetentionPolicy(clock = { 1_000L })

        // QUIET: candidate >= 0.45, instant >= 0.60
        policy.candidateThreshold = 0.45f
        policy.instantThreshold = 0.60f
        assertEquals(
            TrackRetentionPolicy.CandidateOutcome.REJECTED,
            policy.evaluateNewDetection(rectF(0.1f, 0.1f, 0.3f, 0.3f), 0.40f, 1_000L, snapshotId = 1L)
        )
        assertEquals(
            TrackRetentionPolicy.CandidateOutcome.DEFERRED_CANDIDATE,
            policy.evaluateNewDetection(rectF(0.1f, 0.1f, 0.3f, 0.3f), 0.50f, 1_000L, snapshotId = 1L)
        )
        assertEquals(
            TrackRetentionPolicy.CandidateOutcome.PROMOTED_CONFIRMED,
            policy.evaluateNewDetection(rectF(0.5f, 0.5f, 0.8f, 0.8f), 0.62f, 1_000L, snapshotId = 1L)
        )

        // BALANCED: candidate >= 0.35, instant >= 0.55
        policy.clear()
        policy.candidateThreshold = 0.35f
        policy.instantThreshold = 0.55f
        assertEquals(
            TrackRetentionPolicy.CandidateOutcome.DEFERRED_CANDIDATE,
            policy.evaluateNewDetection(rectF(0.2f, 0.2f, 0.5f, 0.5f), 0.40f, 1_000L, snapshotId = 2L)
        )

        // STRICT: candidate >= 0.30, instant >= 0.30
        policy.clear()
        policy.candidateThreshold = 0.30f
        policy.instantThreshold = 0.30f
        assertEquals(
            TrackRetentionPolicy.CandidateOutcome.PROMOTED_CONFIRMED,
            policy.evaluateNewDetection(rectF(0.2f, 0.2f, 0.5f, 0.5f), 0.30f, 1_000L, snapshotId = 3L)
        )
    }

    @Test
    fun sameSnapshotSameSlice_neverDoubleVotesBorderlineCandidate() {
        val policy = TrackRetentionPolicy(clock = { 1_000L }).apply {
            candidateThreshold = 0.35f
            instantThreshold = 0.55f
        }
        val box = rectF(0.2f, 0.2f, 0.5f, 0.5f)

        val first = policy.evaluateNewDetection(box, 0.42f, 1_000L, snapshotId = 10L, sliceKey = "MID")
        val duplicate = policy.evaluateNewDetection(box, 0.42f, 1_005L, snapshotId = 10L, sliceKey = "MID")
        assertEquals(TrackRetentionPolicy.CandidateOutcome.DEFERRED_CANDIDATE, first)
        assertEquals(TrackRetentionPolicy.CandidateOutcome.DEFERRED_CANDIDATE, duplicate)

        // Different slice on the same snapshot IS independent corroboration.
        val otherSlice = policy.evaluateNewDetection(box, 0.42f, 1_010L, snapshotId = 10L, sliceKey = "TOP")
        assertEquals(TrackRetentionPolicy.CandidateOutcome.PROMOTED_CONFIRMED, otherSlice)
    }

    @Test
    fun protectionLevel_controlsTemporaryCandidateCover() {
        val policy = TrackRetentionPolicy(clock = { 1_000L }).apply {
            candidateThreshold = 0.35f
            instantThreshold = 0.55f
        }
        policy.evaluateNewDetection(rectF(0.2f, 0.2f, 0.5f, 0.5f), 0.42f, 1_000L, snapshotId = 1L)

        policy.protectionLevel = AiProtectionLevel.BALANCED
        assertFalse(policy.shouldTemporarilyCoverCandidates())
        assertTrue(policy.getProtectedCandidateBoxes().isEmpty())

        policy.protectionLevel = AiProtectionLevel.STRICT
        assertTrue(policy.shouldTemporarilyCoverCandidates())
        assertEquals(1, policy.getProtectedCandidateBoxes().size)

        policy.protectionLevel = AiProtectionLevel.MAXIMUM
        assertTrue(policy.shouldTemporarilyCoverCandidates())
        assertEquals(1, policy.getProtectedCandidateBoxes().size)
    }

    @Test
    fun candidateExpiry_recordsInconclusiveAndNeverDropsConfirmedTrack() {
        val policy = TrackRetentionPolicy(clock = { 1_000L }, candidateTtlMs = 500L)
        val confirmed = confirmedTrack(ts = 1_000L)
        policy.evaluateNewDetection(rectF(0.1f, 0.1f, 0.2f, 0.2f), 0.40f, 1_000L, snapshotId = 1L)
        assertEquals(1, policy.getPendingCandidateCount())

        val expired = policy.pruneExpiredCandidates(currentTimestampMs = 1_600L)
        assertEquals(1, expired)
        assertEquals(0, policy.getPendingCandidateCount())
        assertEquals(1, policy.inconclusiveCandidateCount)
        assertFalse(
            policy.shouldEvictConfirmedTrackOnTimeout(
                track = confirmed,
                hasConfirmedCleanNegative = false,
                hasConfirmedSceneExit = false
            )
        )
    }

    @Test
    fun opaqueCoverStability_renewsConfirmedTrackAt2500_5000_60000ms() {
        val policy = TrackRetentionPolicy(clock = { 1_000L })
        val track = confirmedTrack(ts = 1_000L)

        listOf(3_500L, 6_000L, 61_000L).forEach { ts ->
            val decision = policy.evaluateMissedCoverage(
                track = track,
                coverage = 1.0f,
                isCleanSource = false,
                timestampMs = ts,
                ringChangeRatio = 0.02f,
                generalSceneChangeRatio = 0.01f,
                pixelState = TrackRetentionPolicy.PixelEvidenceState.UNKNOWN_OCCLUDED
            )
            assertEquals(TrackRetentionPolicy.MissedCoverageDecision.RENEW_STABLE, decision)
            assertEquals(1f, track.trackingQuality, 0.001f)
            assertEquals(ts, track.lastVerifiedStabilityMs)
        }
    }

    @Test
    fun cleanSource_requires80PercentCoverage_andRespectsProtectionLevelAbsenceCount() {
        val policy = TrackRetentionPolicy(clock = { 1_000L })

        // BALANCED: 1 confirmed clean absence evicts; <80% coverage never votes.
        policy.protectionLevel = AiProtectionLevel.BALANCED
        val balancedTrack = confirmedTrack()
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.KEEP,
            policy.evaluateMissedCoverage(balancedTrack, coverage = 0.79f, isCleanSource = true, snapshotId = 1L)
        )
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.EVICT,
            policy.evaluateMissedCoverage(balancedTrack, coverage = 0.80f, isCleanSource = true, snapshotId = 2L)
        )

        // STRICT: requires 2 independent snapshots; same snapshot twice does NOT evict!
        policy.protectionLevel = AiProtectionLevel.STRICT
        val strictTrack = confirmedTrack()
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.KEEP,
            policy.evaluateMissedCoverage(strictTrack, coverage = 1.0f, isCleanSource = true, snapshotId = 10L)
        )
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.KEEP,
            policy.evaluateMissedCoverage(strictTrack, coverage = 1.0f, isCleanSource = true, snapshotId = 10L)
        )
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.EVICT,
            policy.evaluateMissedCoverage(strictTrack, coverage = 1.0f, isCleanSource = true, snapshotId = 11L)
        )

        // MAXIMUM: also requires 2 independent snapshots.
        policy.protectionLevel = AiProtectionLevel.MAXIMUM
        val maxTrack = confirmedTrack()
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.KEEP,
            policy.evaluateMissedCoverage(maxTrack, coverage = 0.90f, isCleanSource = true, snapshotId = 20L)
        )
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.EVICT,
            policy.evaluateMissedCoverage(maxTrack, coverage = 0.90f, isCleanSource = true, snapshotId = 21L)
        )
    }

    @Test
    fun kltMathHelper_doesNotMergeTwoAdjacentDistinctPeople() {
        val personLeft = rectF(0.10f, 0.25f, 0.42f, 0.70f)
        val personRight = rectF(0.45f, 0.25f, 0.77f, 0.70f)
        assertFalse(
            "Adjacent side-by-side people must not merge",
            KltMathHelper.canMergeSpatially(personLeft, personRight, maxGapNorm = 0.05f)
        )

        // Two distinct people with partial horizontal overlap (55%) must NOT merge either.
        val stackedA = rectF(0.10f, 0.15f, 0.45f, 0.40f)
        val stackedB = rectF(0.25f, 0.41f, 0.60f, 0.68f)
        assertFalse(
            "Close distinct people with modest horizontal overlap must not merge",
            KltMathHelper.canMergeSpatially(stackedA, stackedB, maxGapNorm = 0.05f)
        )

        // Same person split vertically across tile seam (high horizontal overlap & width match) SHOULD merge.
        val upperHalf = rectF(0.20f, 0.20f, 0.55f, 0.50f)
        val lowerHalf = rectF(0.22f, 0.51f, 0.54f, 0.80f)
        assertTrue(
            "Cross-tile vertical fragments of the same person should merge",
            KltMathHelper.canMergeSpatially(upperHalf, lowerHalf, maxGapNorm = 0.05f)
        )
    }

    @Test
    fun strictCandidatePadding_clampsInsideContentBounds_neverOverlapsFixedHeader() {
        val policy = TrackRetentionPolicy(clock = { 1_000L }).apply {
            protectionLevel = AiProtectionLevel.STRICT
            candidateThreshold = 0.35f
            instantThreshold = 0.55f
        }
        val contentBounds = rectF(0f, 0.12f, 1f, 0.95f)
        val nearHeaderBox = rectF(0.20f, 0.13f, 0.60f, 0.33f)
        policy.evaluateNewDetection(
            detBox = nearHeaderBox,
            detConfidence = 0.42f,
            timestampMs = 1_000L,
            snapshotId = 1L,
            contentBoundsNorm = contentBounds
        )
        val padded = policy.getProtectedCandidateBoxes()
        assertEquals(1, padded.size)
        assertTrue("Padding top must not spill onto fixed header above 0.12f", padded[0].top >= 0.12f)
    }

    @Test
    fun projectionOccludedTrack_renewsWhenRingOccluded_andEvictsOnGenuineOuterRingChange() {
        val policy = TrackRetentionPolicy(clock = { 1_000L })
        val track = confirmedTrack(ts = 1_000L).apply {
            isOccluded = true
            ageFrames = 600 // High 60Hz optical-flow ageFrames must NOT accelerate missed-anchor eviction.
        }

        // Zero unoccluded outer-ring samples (< 0f sentinel) -> UNKNOWN_OCCLUDED -> RENEW_STABLE.
        val occludedState = TrackRetentionPolicy.classifyProjectionPixelState(ringChangeRatio = -1f, isOccluded = true)
        assertEquals(TrackRetentionPolicy.PixelEvidenceState.UNKNOWN_OCCLUDED, occludedState)
        val renew = policy.evaluateMissedCoverage(
            track = track,
            coverage = 1.0f,
            isCleanSource = false,
            timestampMs = 4_000L,
            ringChangeRatio = -1f,
            pixelState = occludedState
        )
        assertEquals(TrackRetentionPolicy.MissedCoverageDecision.RENEW_STABLE, renew)
        assertEquals(0, track.missedAnchorVotes)

        // Genuine outer-ring scene change (>= 0.40) even with occluded interior -> EVICT after sustained votes.
        val changedState = TrackRetentionPolicy.classifyProjectionPixelState(ringChangeRatio = 0.55f, isOccluded = true)
        assertEquals(TrackRetentionPolicy.PixelEvidenceState.VISIBLE_CHANGED, changedState)
        assertEquals(
            TrackRetentionPolicy.MissedCoverageDecision.KEEP,
            policy.evaluateMissedCoverage(
                track = track,
                coverage = 1.0f,
                isCleanSource = false,
                timestampMs = 4_200L,
                ringChangeRatio = 0.55f,
                generalSceneChangeRatio = 0.60f,
                pixelState = changedState
            )
        )
        assertEquals(2, track.missedAnchorVotes)
        repeat(3) { idx ->
            policy.evaluateMissedCoverage(
                track = track,
                coverage = 1.0f,
                isCleanSource = false,
                timestampMs = 4_400L + idx * 200L,
                ringChangeRatio = 0.55f,
                generalSceneChangeRatio = 0.60f,
                pixelState = changedState
            )
        }
        assertEquals(0f, track.trackingQuality, 0.001f)
    }

    @Test
    fun cleanSourcePartialCropAndSameSnapshotMultipleCrops_neverFalselyEvictTrack() {
        val tracker = KltOpticalFlowTracker().apply {
            protectionLevel = AiProtectionLevel.STRICT
        }
        val full = rectF(0f, 0f, 1f, 1f)
        val upperTrack = rectF(0.20f, 0.10f, 0.60f, 0.30f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(upperTrack),
            tileNormRect = full,
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_000L,
            isCleanSource = true,
            snapshotId = 1L
        )
        assertEquals(1, tracker.getActiveTrackCount())

        // Partial ROI crop covering only the lower half must NOT evict upperTrack.
        val lowerCrop = rectF(0f, 0.50f, 1f, 1f)
        tracker.updateAnchorsCrossTile(
            detections = emptyList(),
            tileNormRect = full,
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_200L,
            isCleanSource = true,
            snapshotId = 2L,
            inspectedCropNormRects = listOf(lowerCrop)
        )
        assertEquals(1, tracker.getActiveTrackCount())

        // Multiple overlapping full crops from the SAME snapshotId (3L) count as only 1 absence in STRICT.
        tracker.updateAnchorsCrossTile(
            detections = emptyList(),
            tileNormRect = full,
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_400L,
            isCleanSource = true,
            snapshotId = 3L,
            inspectedCropNormRects = listOf(full, full)
        )
        assertEquals(1, tracker.getActiveTrackCount())
        tracker.updateAnchorsCrossTile(
            detections = emptyList(),
            tileNormRect = full,
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_450L,
            isCleanSource = true,
            snapshotId = 3L,
            inspectedCropNormRects = listOf(full)
        )
        assertEquals(1, tracker.getActiveTrackCount())

        // Second independent clean snapshotId (4L) evicts in STRICT.
        tracker.updateAnchorsCrossTile(
            detections = emptyList(),
            tileNormRect = full,
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_600L,
            isCleanSource = true,
            snapshotId = 4L,
            inspectedCropNormRects = listOf(full)
        )
        assertEquals(0, tracker.getActiveTrackCount())
    }
}
