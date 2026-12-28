package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.RectF
import android.media.Image
import android.os.Handler
import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltMathHelper
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.MotionResolver
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates owned-snapshot projection sweeps via [ProjectionSweepScheduler] and [AiSceneSession].
 */
internal class MediaProjectionAnchorHandler(
    private val bitmapPool: InferenceBitmapPool,
    private val metricsTracker: VisionAiMetricsTracker,
    private val isHalalifyInferring: AtomicBoolean,
    private val sceneCommitLock: Any,
    private val isCoordinatorRunning: () -> Boolean,
    private val getInferenceHandler: () -> Handler?,
    private val getSceneGenerationId: () -> Long,
    private val getScrollDelta: () -> Pair<Float, Float>,
    private val getAdaptiveIntervalMs: () -> Long,
    private val setLastAnchorCheckTimeMs: (Long) -> Unit,
    private val getDetector: () -> HalalifyGenderDetector?,
    private val getKltTracker: () -> KltOpticalFlowTracker?,
    private val notifyDetectionUpdated: (List<HalalifyDetection>) -> Unit,
    private val onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit,
    private val renderOverlayAfterAnchor: (Long, Boolean) -> Unit,
    private val onInferenceAttemptStarted: (String) -> Unit = {},
    private val onInferenceAttemptFinished: () -> Unit = {},
    private val onInferenceAttemptSucceeded: () -> Unit = {},
    private val onInferenceAttemptError: (String, Throwable) -> Unit = { _, _ -> },
    private val onOwnedSnapshotCaptured: (sceneGenerationId: Long) -> Unit = {},
    private val sceneSession: AiSceneSession? = null,
    private val appContext: Context? = null,
    private val thermalBudgetProvider: () -> VisionThermalGovernor.ThermalBudget = {
        appContext?.let { VisionThermalGovernor.evaluate(it) }
            ?: VisionThermalGovernor.ThermalBudget(VisionThermalGovernor.ThermalTier.NORMAL, 1f, 2)
    },
    private val nowElapsedMsProvider: () -> Long = { safeElapsedMs() },
    private val postDrainToWorker: ((Runnable) -> Boolean)? = null,
    private val postDelayedDrainToWorker: ((Runnable, Long) -> Boolean)? = null,
    private val stageDetectorOverride: ((ProjectionSweepScheduler.SweepStage, InferenceBitmapPool.OwnedSnapshot) -> Pair<List<HalalifyDetection>, Long>)? = null
) {
    companion object {
        private const val TAG = "MediaProjectionAnchor"
        internal const val DEFAULT_MAX_ISOLATED_WORKERS = 2

        private fun safeElapsedMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        } catch (_: LinkageError) {
            System.nanoTime() / 1_000_000L
        }
    }

    /**
     * Independent per-generation worker ownership container.
     * Rotating to a new generation isolates a wedged worker completely without
     * resetting its flags or letting it corrupt the replacement worker's state.
     */
    internal class WorkerExecutionState(
        val workerId: Long,
        val sweepScheduler: ProjectionSweepScheduler<InferenceBitmapPool.OwnedSnapshot>
    ) {
        val isDrainingSweep = AtomicBoolean(false)
        val executionLock = Any()
        var inStageSnapshot: InferenceBitmapPool.OwnedSnapshot? = null
        val isIsolated = AtomicBoolean(false)
    }

    private val workerStateLock = Any()
    private val isolatedWorkers = LinkedHashMap<Long, WorkerExecutionState>()

    @Volatile
    private var maxIsolatedWorkers: Int = DEFAULT_MAX_ISOLATED_WORKERS

    @Volatile
    private var activeWorkerState: WorkerExecutionState = WorkerExecutionState(
        workerId = 1L,
        sweepScheduler = ProjectionSweepScheduler()
    )

    @Volatile
    var isRecoveryExhausted: Boolean = false
        private set

    @Volatile
    var useSingleStageLegacyOverview: Boolean = false

    internal val sweepScheduler: ProjectionSweepScheduler<InferenceBitmapPool.OwnedSnapshot>
        get() = activeWorkerState.sweepScheduler

    internal fun activeWorkerId(): Long = activeWorkerState.workerId

    internal fun isolatedWorkerCount(): Int = synchronized(workerStateLock) { isolatedWorkers.size }

    internal fun canIsolateAnotherWorker(): Boolean = synchronized(workerStateLock) {
        isolatedWorkers.size < maxIsolatedWorkers
    }

    internal fun setMaxIsolatedWorkersForTest(limit: Int) {
        synchronized(workerStateLock) {
            maxIsolatedWorkers = limit.coerceAtLeast(1)
        }
    }

    private fun isCurrentActiveWorker(state: WorkerExecutionState): Boolean =
        !state.isIsolated.get() && activeWorkerState === state

    /**
     * Isolates the current worker generation and swaps in a clean replacement generation.
     * Returns `false` when the bounded isolated-worker cap is reached (explicit degraded fallback).
     */
    fun isolateAndRotateWorker(expectedWorkerId: Long, nextWorkerId: Long): Boolean {
        var pendingToRelease: InferenceBitmapPool.OwnedSnapshot? = null
        var inFlightToRelease: InferenceBitmapPool.OwnedSnapshot? = null
        val rotated = synchronized(workerStateLock) {
            val oldState = activeWorkerState
            if (oldState.workerId != expectedWorkerId && oldState.isIsolated.get()) {
                return@synchronized false
            }
            if (isolatedWorkers.size >= maxIsolatedWorkers) {
                oldState.isIsolated.set(true)
                oldState.sweepScheduler.setWorkerIsolated(true)
                isRecoveryExhausted = true
                return@synchronized false
            }
            oldState.isIsolated.set(true)
            oldState.sweepScheduler.setWorkerIsolated(true)
            var shouldTrackAsIsolated = false
            synchronized(oldState.executionLock) {
                val released = oldState.sweepScheduler.resetForSceneChange()
                pendingToRelease = released.pending?.payload
                val activePayload = released.inFlight?.payload
                if (activePayload != null && activePayload !== oldState.inStageSnapshot) {
                    inFlightToRelease = activePayload
                }
                shouldTrackAsIsolated = oldState.inStageSnapshot != null
            }
            if (shouldTrackAsIsolated) {
                isolatedWorkers[oldState.workerId] = oldState
            }
            activeWorkerState = WorkerExecutionState(
                workerId = nextWorkerId,
                sweepScheduler = ProjectionSweepScheduler()
            )
            isRecoveryExhausted = false
            true
        }
        pendingToRelease?.release()
        inFlightToRelease?.release()
        return rotated
    }

    private inline fun runTimedDetectorAttempt(
        detector: HalalifyGenderDetector,
        block: () -> List<HalalifyDetection>
    ): Pair<List<HalalifyDetection>, Long> {
        val delegateName = detector.activeDelegateName
        onInferenceAttemptStarted(delegateName)
        return try {
            val startHalalify = nowElapsedMsProvider()
            val detections = block()
            val latency = (nowElapsedMsProvider() - startHalalify).coerceAtLeast(0L)
            onInferenceAttemptSucceeded()
            detections to latency
        } catch (t: Throwable) {
            onInferenceAttemptError(delegateName, t)
            throw t
        } finally {
            onInferenceAttemptFinished()
        }
    }

    fun onScrollMotionObserved(
        atMs: Long = nowElapsedMsProvider(),
        motionRevision: Long = sceneSession?.currentMotionRevision() ?: 0L
    ) {
        activeWorkerState.sweepScheduler.onScrollMotionObserved(atMs, motionRevision)
    }

    fun needsLatestSettleCapture(currentMotionRevision: Long): Boolean {
        val state = activeWorkerState
        if (state.isIsolated.get()) return false
        return state.sweepScheduler.needsSnapshotForMotionRevision(currentMotionRevision)
    }

    fun setWorkerIsolated(isolated: Boolean) {
        activeWorkerState.sweepScheduler.setWorkerIsolated(isolated)
        activeWorkerState.isIsolated.set(isolated)
    }

    fun hasIncompleteSweep(): Boolean {
        val state = activeWorkerState
        return !state.isIsolated.get() && (state.sweepScheduler.hasActiveSweep() || state.sweepScheduler.hasPendingSweep())
    }

    fun reset() {
        val state = activeWorkerState
        var pendingToRelease: InferenceBitmapPool.OwnedSnapshot? = null
        var inFlightToRelease: InferenceBitmapPool.OwnedSnapshot? = null
        synchronized(state.executionLock) {
            val released = state.sweepScheduler.resetForSceneChange()
            pendingToRelease = released.pending?.payload
            val activePayload = released.inFlight?.payload
            if (activePayload != null && activePayload !== state.inStageSnapshot) {
                inFlightToRelease = activePayload
            }
            if (state.inStageSnapshot == null && isCurrentActiveWorker(state)) {
                state.isDrainingSweep.set(false)
                isHalalifyInferring.set(false)
            }
        }
        pendingToRelease?.release()
        inFlightToRelease?.release()
    }

    fun continueDrainIfPending() {
        val state = activeWorkerState
        if (!isCoordinatorRunning() || !isCurrentActiveWorker(state)) return
        if (!state.sweepScheduler.hasActiveSweep() && !state.sweepScheduler.hasPendingSweep()) return
        scheduleDrainIfIdle(state)
    }

    fun dispatchAnchor(
        image: Image,
        width: Int,
        height: Int,
        now: Long,
        trigger: ProjectionSweepScheduler.SweepTrigger = ProjectionSweepScheduler.SweepTrigger.NEW_FRAME
    ) {
        dispatchOwnedSnapshot(width, height, now, trigger) { workerId ->
            bitmapPool.acquireOwnedSnapshot(image, workerId)
        }
    }

    internal fun dispatchOwnedSnapshot(
        width: Int,
        height: Int,
        now: Long,
        trigger: ProjectionSweepScheduler.SweepTrigger = ProjectionSweepScheduler.SweepTrigger.NEW_FRAME,
        acquireSnapshot: (workerId: Long) -> InferenceBitmapPool.OwnedSnapshot?
    ) {
        val state = activeWorkerState
        if (postDrainToWorker == null && getInferenceHandler() == null) {
            if (isCurrentActiveWorker(state) && !state.isDrainingSweep.get()) isHalalifyInferring.set(false)
            return
        }
        val token = buildToken(width, height, now, state.workerId) ?: run {
            if (isCurrentActiveWorker(state) && !state.isDrainingSweep.get()) isHalalifyInferring.set(false)
            return
        }
        val (captureScrollX, captureScrollY) = getScrollDelta()
        if (state.sweepScheduler.hasPendingSweep()) {
            state.sweepScheduler.evictPending()?.payload?.release()
        }
        val snapshot = acquireSnapshot(token.workerId) ?: run {
            metricsTracker.recordBitmapConversionFailure()
            metricsTracker.recordSkipReason("SNAPSHOT_ACQUIRE_FAILED")
            if (isCurrentActiveWorker(state) && !state.isDrainingSweep.get()) isHalalifyInferring.set(false)
            return
        }
        snapshot.captureScrollX = captureScrollX
        snapshot.captureScrollY = captureScrollY
        submitOwnedSnapshot(token, snapshot, now, trigger, state)
    }

    internal fun submitOwnedSnapshot(
        token: AiSceneSession.AiFrameRequestToken,
        snapshot: InferenceBitmapPool.OwnedSnapshot,
        now: Long,
        trigger: ProjectionSweepScheduler.SweepTrigger = ProjectionSweepScheduler.SweepTrigger.NEW_FRAME,
        targetState: WorkerExecutionState = activeWorkerState,
        deferStartDelayMs: Long = 0L
    ) {
        val thermalBudget = thermalBudgetProvider()
        val settleMatches = targetState.sweepScheduler.hasPendingScrollSettle() &&
            token.motionRevision >= targetState.sweepScheduler.pendingScrollSettleMotionRevision()
        val effectiveTrigger = if (settleMatches) {
            ProjectionSweepScheduler.SweepTrigger.SCROLL_SETTLE
        } else {
            trigger
        }
        val submitResult = targetState.sweepScheduler.submit(
            token = token,
            trigger = effectiveTrigger,
            snapshotWidth = snapshot.width,
            snapshotHeight = snapshot.height,
            payload = snapshot,
            thermalTier = thermalBudget.tier,
            includeOverview = !thermalBudget.dropOptionalSweepStages,
            tileSize = if (useSingleStageLegacyOverview) maxOf(snapshot.width, snapshot.height) else ProjectionSweepScheduler.DEFAULT_TILE_SIZE
        )
        submitResult.evictedPending?.payload?.release()
        if (!submitResult.startedNow && !submitResult.queuedAsPending) {
            snapshot.release()
            if (isCurrentActiveWorker(targetState)) {
                metricsTracker.recordSkipReason(submitResult.rejectedReason.name)
                if (!targetState.isDrainingSweep.get()) isHalalifyInferring.set(false)
            }
            return
        }
        // Only consume SCROLL_SETTLE after a matching snapshot is actually accepted.
        if (settleMatches) {
            targetState.sweepScheduler.markMotionRevisionAccepted(token.motionRevision)
        } else {
            targetState.sweepScheduler.consumeScrollSettle(now, acceptedMotionRevision = token.motionRevision)
        }
        if (isCurrentActiveWorker(targetState)) {
            setLastAnchorCheckTimeMs(now)
            onOwnedSnapshotCaptured(token.sceneGenerationId)
            scheduleDrainIfIdle(targetState, deferStartDelayMs)
        } else {
            snapshot.release()
        }
    }

    internal fun dispatchLatestSettleSnapshot(
        image: Image,
        width: Int,
        height: Int,
        now: Long,
        earliestDelayMs: Long
    ) {
        dispatchLatestSettleOwnedSnapshot(width, height, now, earliestDelayMs) { workerId ->
            bitmapPool.acquireOwnedSnapshot(image, workerId)
        }
    }

    internal fun dispatchLatestSettleOwnedSnapshot(
        width: Int,
        height: Int,
        now: Long,
        earliestDelayMs: Long,
        acquireSnapshot: (workerId: Long) -> InferenceBitmapPool.OwnedSnapshot?
    ) {
        val state = activeWorkerState
        if (!isCurrentActiveWorker(state)) return
        if (postDrainToWorker == null && postDelayedDrainToWorker == null && getInferenceHandler() == null) return
        val token = buildToken(width, height, now, state.workerId) ?: return
        val (captureScrollX, captureScrollY) = getScrollDelta()
        if (state.sweepScheduler.hasPendingSweep()) {
            state.sweepScheduler.evictPending()?.payload?.release()
        }
        val snapshot = acquireSnapshot(token.workerId) ?: run {
            metricsTracker.recordBitmapConversionFailure()
            metricsTracker.recordSkipReason("SNAPSHOT_ACQUIRE_FAILED")
            return
        }
        snapshot.captureScrollX = captureScrollX
        snapshot.captureScrollY = captureScrollY
        val delayMs = maxOf(
            earliestDelayMs.coerceAtLeast(0L),
            state.sweepScheduler.remainingScrollSettleDelayMs(now)
        )
        submitOwnedSnapshot(
            token = token,
            snapshot = snapshot,
            now = now,
            trigger = ProjectionSweepScheduler.SweepTrigger.SCROLL_SETTLE,
            targetState = state,
            deferStartDelayMs = delayMs
        )
    }

    private fun buildToken(
        width: Int,
        height: Int,
        nowMs: Long,
        workerId: Long = activeWorkerState.workerId
    ): AiSceneSession.AiFrameRequestToken? {
        val session = sceneSession
        if (session != null) {
            if (!session.isSceneActive()) return null
            return session.issueFrameToken(
                captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION,
                sourceWidth = width,
                sourceHeight = height,
                capturedAtMs = nowMs
            )
        }
        return AiSceneSession.AiFrameRequestToken(
            sessionId = 1L,
            sceneGenerationId = getSceneGenerationId(),
            frameId = nowMs,
            policyRevision = 0L,
            workerId = workerId,
            captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION,
            displayId = AiSceneSession.DEFAULT_DISPLAY_ID,
            windowId = AiSceneSession.UNKNOWN_WINDOW_ID,
            targetPackage = "",
            sourceWidth = width,
            sourceHeight = height,
            windowBounds = AiSceneSession.SceneWindowBounds(0, 0, width, height),
            rotation = 0,
            capturedAtMs = nowMs,
            motionRevision = 0L
        )
    }

    private fun isTokenValid(token: AiSceneSession.AiFrameRequestToken, state: WorkerExecutionState): Boolean {
        if (!isCoordinatorRunning() || !isCurrentActiveWorker(state)) return false
        return sceneSession?.isTokenCurrent(token) ?: (token.sceneGenerationId == getSceneGenerationId())
    }

    private fun postDrainTask(task: () -> Unit): Boolean {
        val runnable = Runnable(task)
        val customPost = postDrainToWorker
        if (customPost != null) return customPost(runnable)
        return getInferenceHandler()?.post(runnable) == true
    }

    private fun postDelayedDrainTask(delayMs: Long, task: () -> Unit): Boolean {
        if (delayMs <= 0L) return postDrainTask(task)
        val runnable = Runnable(task)
        val customDelayed = postDelayedDrainToWorker
        if (customDelayed != null) return customDelayed(runnable, delayMs)
        return getInferenceHandler()?.postDelayed(runnable, delayMs) == true
    }

    private fun scheduleDrainIfIdle(targetState: WorkerExecutionState = activeWorkerState, delayMs: Long = 0L) {
        if (!isCurrentActiveWorker(targetState)) return
        if (postDrainToWorker == null && postDelayedDrainToWorker == null && getInferenceHandler() == null) {
            if (!targetState.isDrainingSweep.get()) isHalalifyInferring.set(false)
            return
        }
        if (!targetState.isDrainingSweep.compareAndSet(false, true)) return
        val posted = if (delayMs > 0L) {
            postDelayedDrainTask(delayMs) { drainOneStage(targetState) }
        } else {
            postDrainTask { drainOneStage(targetState) }
        }
        if (!posted) {
            targetState.isDrainingSweep.set(false)
            if (isCurrentActiveWorker(targetState)) {
                isHalalifyInferring.set(false)
            }
        }
    }

    private fun abortActiveWithReason(
        targetState: WorkerExecutionState,
        reason: ProjectionSweepScheduler.SweepSkipReason,
        metricTag: String,
        expectedSweepId: Long? = null
    ) {
        val aborted = synchronized(targetState.executionLock) {
            if (expectedSweepId == null || targetState.sweepScheduler.currentActiveSweep()?.sweepId == expectedSweepId) {
                targetState.sweepScheduler.abortActiveSweep(reason)
            } else {
                null
            }
        }
        aborted?.payload?.release()
        if (isCurrentActiveWorker(targetState)) {
            metricsTracker.recordSweepIncomplete(metricTag)
        }
    }

    private fun mapStageDetections(
        detections: List<HalalifyDetection>,
        stage: ProjectionSweepScheduler.SweepStage,
        safeW: Float,
        safeH: Float,
        dtX: Float,
        dtY: Float
    ): Pair<List<RectF>, List<Float>> {
        val boxes = ArrayList<RectF>(detections.size)
        val confs = ArrayList<Float>(detections.size)
        for (det in detections) {
            val pxL = det.boundingBox.left * stage.width + stage.offsetX + dtX
            val pxT = det.boundingBox.top * stage.height + stage.offsetY + dtY
            val pxR = det.boundingBox.right * stage.width + stage.offsetX + dtX
            val pxB = det.boundingBox.bottom * stage.height + stage.offsetY + dtY
            if (!pxL.isFinite() || !pxT.isFinite() || !pxR.isFinite() || !pxB.isFinite()) continue
            if (pxR <= 0f || pxL >= safeW || pxB <= 0f || pxT >= safeH) continue
            val normL = (pxL / safeW).coerceIn(0f, 0.999f)
            val normT = (pxT / safeH).coerceIn(0f, 0.999f)
            val normR = (pxR / safeW).coerceIn(normL + 0.001f, 1f)
            val normB = (pxB / safeH).coerceIn(normT + 0.001f, 1f)
            boxes.add(TrackedModestyBox.createRectF(normL, normT, normR, normB))
            confs.add(det.confidence)
        }
        return boxes to confs
    }

    internal fun drainOneStage(targetState: WorkerExecutionState = activeWorkerState) {
        var fatalStageAbort = false
        var leasedSnapshot: InferenceBitmapPool.OwnedSnapshot? = null
        var leasedSweep: ProjectionSweepScheduler.PlannedSweep<InferenceBitmapPool.OwnedSnapshot>? = null
        try {
            val discardedDuringPoll = ArrayList<Pair<ProjectionSweepScheduler.PlannedSweep<InferenceBitmapPool.OwnedSnapshot>, ProjectionSweepScheduler.SweepSkipReason>>(2)
            val poll = synchronized(targetState.executionLock) {
                targetState.sweepScheduler.pollNextStage(
                    isTokenCurrent = { token -> isTokenValid(token, targetState) },
                    onDiscarded = { discarded, reason ->
                        discardedDuringPoll.add(discarded to reason)
                    }
                )?.also { polled ->
                    targetState.inStageSnapshot = polled.sweep.payload
                }
            }
            if (poll != null) {
                leasedSweep = poll.sweep
                leasedSnapshot = poll.sweep.payload
            }
            for ((discarded, reason) in discardedDuringPoll) {
                discarded.payload.release()
                if (isCurrentActiveWorker(targetState)) {
                    if (reason != ProjectionSweepScheduler.SweepSkipReason.NONE) {
                        metricsTracker.recordSweepIncomplete(reason.name)
                    } else {
                        metricsTracker.recordSweepCompleted(discarded.isThermalDegraded)
                    }
                }
            }
            if (poll == null) return

            val sweep = poll.sweep
            val stage = poll.stage
            val startScrollX = sweep.payload.captureScrollX
            val startScrollY = sweep.payload.captureScrollY

            val (detections, stageLatency) = if (stageDetectorOverride != null) {
                stageDetectorOverride.invoke(stage, sweep.payload)
            } else {
                val detector = getDetector()
                if (detector == null || !detector.isInitialized) {
                    Timber.tag(TAG).w("Halalify detector not ready, aborting active sweep")
                    fatalStageAbort = true
                    abortActiveWithReason(targetState, ProjectionSweepScheduler.SweepSkipReason.WORKER_ISOLATED, "DETECTOR_NOT_READY", sweep.sweepId)
                    return
                }
                val snapshotBitmap = sweep.payload.bitmap ?: run {
                    fatalStageAbort = true
                    abortActiveWithReason(targetState, ProjectionSweepScheduler.SweepSkipReason.NO_STAGES, "NULL_SNAPSHOT_BITMAP", sweep.sweepId)
                    return
                }
                runTimedDetectorAttempt(detector) {
                    if (stage.kind == ProjectionSweepScheduler.SweepStageKind.OVERVIEW_FULL) {
                        detector.detect(snapshotBitmap)
                    } else {
                        detector.detectRegion(
                            inputBitmap = snapshotBitmap,
                            cropLeft = stage.offsetX,
                            cropTop = stage.offsetY,
                            cropRight = stage.offsetX + stage.width,
                            cropBottom = stage.offsetY + stage.height
                        )
                    }
                }
            }
            // Isolated/rotated worker must never write metrics, boxes, overlay, or timestamps into the replacement worker.
            if (!isCurrentActiveWorker(targetState)) {
                fatalStageAbort = true
                return
            }
            metricsTracker.recordStageLatency(stageLatency)

            val femaleDetections = detections.filter { it.isFemale }
            val (curScrollX, curScrollY) = getScrollDelta()
            val safeW = sweep.snapshotWidth.coerceAtLeast(1).toFloat()
            val safeH = sweep.snapshotHeight.coerceAtLeast(1).toFloat()
            val (mappedBoxes, mappedConfidences) = mapStageDetections(
                detections = femaleDetections,
                stage = stage,
                safeW = safeW,
                safeH = safeH,
                dtX = MotionResolver.toPixelDelta(curScrollX - startScrollX, sweep.snapshotWidth),
                dtY = MotionResolver.toPixelDelta(curScrollY - startScrollY, sweep.snapshotHeight)
            )

            var staleDuringStage = false
            synchronized(sceneCommitLock) {
                if (!isTokenValid(sweep.token, targetState)) {
                    staleDuringStage = true
                } else {
                    metricsTracker.recordInferenceCompleted(stageLatency, nowElapsedMsProvider())
                    metricsTracker.setAdaptiveIntervalMs(getAdaptiveIntervalMs())
                    onMetricsUpdated(metricsTracker.snapshot())

                    val (mergedBoxes, mergedConfidences) = KltMathHelper.mergeBoxesSpatiallyWithConfidences(
                        boxes = mappedBoxes,
                        confidences = mappedConfidences,
                        maxGapNorm = 40f / safeH
                    )
                    val tileNormRect = TrackedModestyBox.createRectF(
                        stage.normLeft(sweep.snapshotWidth),
                        stage.normTop(sweep.snapshotHeight),
                        stage.normRight(sweep.snapshotWidth),
                        stage.normBottom(sweep.snapshotHeight)
                    )
                    val sliceKey = "${stage.kind.name}:${stage.offsetX},${stage.offsetY},${stage.width}x${stage.height}"
                    getKltTracker()?.updateAnchorsCrossTile(
                        detections = mergedBoxes,
                        tileNormRect = tileNormRect,
                        frameWidth = sweep.snapshotWidth,
                        frameHeight = sweep.snapshotHeight,
                        timestampMs = sweep.token.capturedAtMs,
                        isCleanSource = false,
                        confidences = mergedConfidences,
                        snapshotId = sweep.token.frameId,
                        sliceKey = sliceKey
                    )
                    if (femaleDetections.isNotEmpty() ||
                        stage.kind == ProjectionSweepScheduler.SweepStageKind.OVERVIEW_FULL ||
                        (stage.stageIndex == sweep.stages.lastIndex && getKltTracker()?.hasRenderableBoxes() != true)
                    ) {
                        notifyDetectionUpdated(detections)
                    }
                    val lastMandatoryIdx = sweep.stages.indexOfLast { !it.isOptional }.coerceAtLeast(0)
                    renderOverlayAfterAnchor(stageLatency, stage.stageIndex >= lastMandatoryIdx)
                }
            }

            if (staleDuringStage) {
                val abortedStale = synchronized(targetState.executionLock) {
                    if (targetState.sweepScheduler.currentActiveSweep()?.sweepId == sweep.sweepId) {
                        targetState.sweepScheduler.abortActiveSweep(ProjectionSweepScheduler.SweepSkipReason.STALE_TOKEN)
                    } else {
                        null
                    }
                }
                abortedStale?.payload?.release()
                if (isCurrentActiveWorker(targetState)) {
                    metricsTracker.recordSweepIncomplete(ProjectionSweepScheduler.SweepSkipReason.STALE_TOKEN.name)
                }
                return
            }

            val finished = synchronized(targetState.executionLock) {
                if (targetState.sweepScheduler.currentActiveSweep()?.sweepId == sweep.sweepId) {
                    targetState.sweepScheduler.completeCurrentStage(stageLatency)
                } else {
                    null
                }
            }
            finished?.let {
                it.payload.release()
                if (isCurrentActiveWorker(targetState)) {
                    metricsTracker.recordSweepCompleted(it.isThermalDegraded)
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error in ProjectionSweep stage inference")
            fatalStageAbort = true
            abortActiveWithReason(targetState, ProjectionSweepScheduler.SweepSkipReason.WORKER_ISOLATED, "STAGE_ERROR", leasedSweep?.sweepId)
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).e(oom, "OutOfMemoryError in ProjectionSweep stage inference")
            fatalStageAbort = true
            abortActiveWithReason(targetState, ProjectionSweepScheduler.SweepSkipReason.WORKER_ISOLATED, "STAGE_OOM", leasedSweep?.sweepId)
        } finally {
            var releaseDetachedSnapshot = false
            var shouldPostNext = false
            val isStillCurrent = isCurrentActiveWorker(targetState)
            synchronized(targetState.executionLock) {
                releaseDetachedSnapshot = leasedSweep != null &&
                    (targetState.isIsolated.get() || targetState.sweepScheduler.currentActiveSweep()?.sweepId != leasedSweep.sweepId)
                targetState.inStageSnapshot = null
                if (isStillCurrent && !fatalStageAbort &&
                    (targetState.sweepScheduler.hasActiveSweep() || targetState.sweepScheduler.hasPendingSweep()) &&
                    isCoordinatorRunning()
                ) {
                    shouldPostNext = true
                } else {
                    targetState.isDrainingSweep.set(false)
                    if (isStillCurrent) {
                        isHalalifyInferring.set(false)
                    }
                }
            }
            if (releaseDetachedSnapshot) {
                leasedSnapshot?.release()
            }
            if (targetState.isIsolated.get()) {
                synchronized(workerStateLock) {
                    isolatedWorkers.remove(targetState.workerId)
                }
            } else if (isStillCurrent) {
                setLastAnchorCheckTimeMs(nowElapsedMsProvider())
                if (shouldPostNext) {
                    if (!postDrainTask { drainOneStage(targetState) }) {
                        synchronized(targetState.executionLock) {
                            if (targetState.inStageSnapshot == null) {
                                targetState.isDrainingSweep.set(false)
                                if (isCurrentActiveWorker(targetState)) {
                                    isHalalifyInferring.set(false)
                                }
                            }
                        }
                    }
                } else if (!fatalStageAbort &&
                    (targetState.sweepScheduler.hasActiveSweep() || targetState.sweepScheduler.hasPendingSweep()) &&
                    isCoordinatorRunning()
                ) {
                    scheduleDrainIfIdle(targetState)
                }
            }
        }
    }
}
