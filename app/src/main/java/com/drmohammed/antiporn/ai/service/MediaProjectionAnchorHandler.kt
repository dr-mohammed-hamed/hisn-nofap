package com.drmohammed.antiporn.ai.service

import android.media.Image
import android.os.Handler
import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltMathHelper
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dispatches periodic MediaProjection FullFrame and 3-Tile Halalify anchors
 * for Android 10-13 (and API 34+ fallback when Accessibility clean capture is unavailable).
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
    private val renderOverlayAfterAnchor: (Long) -> Unit,
    private val onInferenceAttemptStarted: (String) -> Unit = {},
    private val onInferenceAttemptFinished: () -> Unit = {},
    private val onInferenceAttemptSucceeded: () -> Unit = {},
    private val onInferenceAttemptError: (String, Throwable) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "MediaProjectionAnchor"
    }

    private var tileStepIndex: Int = 0

    private inline fun runTimedDetectorAttempt(
        detector: HalalifyGenderDetector,
        block: () -> List<HalalifyDetection>
    ): Pair<List<HalalifyDetection>, Long> {
        val delegateName = detector.activeDelegateName
        onInferenceAttemptStarted(delegateName)
        return try {
            val startHalalify = SystemClock.elapsedRealtime()
            val detections = block()
            val latency = (SystemClock.elapsedRealtime() - startHalalify).coerceAtLeast(0L)
            onInferenceAttemptSucceeded()
            detections to latency
        } catch (t: Throwable) {
            onInferenceAttemptError(delegateName, t)
            throw t
        } finally {
            onInferenceAttemptFinished()
        }
    }

    fun reset() {
        tileStepIndex = 0
    }

    fun dispatchAnchor(
        image: Image,
        width: Int,
        height: Int,
        now: Long
    ) {
        val isPortrait = height >= width
        val stageIdx = (tileStepIndex++) % 4

        if (stageIdx == 0) {
            dispatchFullFrameAnchor(image, width, height, now)
        } else {
            dispatchTileAnchor(image, width, height, now, isPortrait, sliceIdx = stageIdx - 1)
        }
    }

    private fun dispatchFullFrameAnchor(image: Image, width: Int, height: Int, now: Long) {
        val fullBitmapInstance = bitmapPool.copyFrameToInferenceBitmap(image)
        if (fullBitmapInstance == null) {
            isHalalifyInferring.set(false)
            return
        }
        val captureGen = getSceneGenerationId()
        val (startScrollX, startScrollY) = getScrollDelta()
        val handler = getInferenceHandler()
        if (handler == null) {
            isHalalifyInferring.set(false)
            return
        }
        val posted = handler.post {
            try {
                if (!isCoordinatorRunning() || captureGen != getSceneGenerationId()) return@post
                val detector = getDetector()
                if (detector == null || !detector.isInitialized) {
                    Timber.tag(TAG).w("Halalify detector not ready, skipping full frame inference")
                    return@post
                }
                val (detections, halalifyLatency) = runTimedDetectorAttempt(detector) {
                    detector.detect(fullBitmapInstance)
                }
                val femaleDetections = detections.filter { it.isFemale }

                val (curScrollX, curScrollY) = getScrollDelta()
                val dtX = curScrollX - startScrollX
                val dtY = curScrollY - startScrollY
                val safeW = width.coerceAtLeast(1).toFloat()
                val safeH = height.coerceAtLeast(1).toFloat()

                val mappedFullBoxes = femaleDetections.map { det ->
                    val pxL = det.boundingBox.left * safeW + dtX
                    val pxT = det.boundingBox.top * safeH + dtY
                    val pxR = det.boundingBox.right * safeW + dtX
                    val pxB = det.boundingBox.bottom * safeH + dtY

                    val normL = (pxL / safeW).coerceIn(0f, 0.999f)
                    val normT = (pxT / safeH).coerceIn(0f, 0.999f)
                    val normR = (pxR / safeW).coerceIn(normL + 0.001f, 1f)
                    val normB = (pxB / safeH).coerceIn(normT + 0.001f, 1f)
                    TrackedModestyBox.createRectF(normL, normT, normR, normB)
                }

                synchronized(sceneCommitLock) {
                    if (!isCoordinatorRunning() || captureGen != getSceneGenerationId()) return@post
                    notifyDetectionUpdated(detections)
                    metricsTracker.recordInferenceCompleted(halalifyLatency, SystemClock.elapsedRealtime())
                    metricsTracker.setAdaptiveIntervalMs(getAdaptiveIntervalMs())
                    onMetricsUpdated(metricsTracker.snapshot())

                    val mergedBoxes = KltMathHelper.mergeBoxesSpatially(mappedFullBoxes, 40f / safeH)
                    val tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
                    getKltTracker()?.updateAnchorsCrossTile(
                        detections = mergedBoxes,
                        tileNormRect = tileNormRect,
                        frameWidth = width,
                        frameHeight = height,
                        timestampMs = now,
                        isCleanSource = false
                    )
                    renderOverlayAfterAnchor(halalifyLatency)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error in FullFrame AI inference")
            } catch (oom: OutOfMemoryError) {
                Timber.tag(TAG).e(oom, "OutOfMemoryError in FullFrame AI inference")
            } finally {
                setLastAnchorCheckTimeMs(SystemClock.elapsedRealtime())
                isHalalifyInferring.set(false)
            }
        }
        if (!posted) {
            isHalalifyInferring.set(false)
        }
    }

    private fun dispatchTileAnchor(
        image: Image,
        width: Int,
        height: Int,
        now: Long,
        isPortrait: Boolean,
        sliceIdx: Int
    ) {
        val tileW = 416.coerceAtMost(width)
        val tileH = 416.coerceAtMost(height)

        val tileOffsetX: Int
        val tileOffsetY: Int
        if (isPortrait) {
            tileOffsetX = 0
            val maxOffsetY = (height - tileH).coerceAtLeast(0)
            tileOffsetY = when (sliceIdx) {
                0 -> 0
                1 -> maxOffsetY / 2
                else -> maxOffsetY
            }
        } else {
            tileOffsetY = 0
            val maxOffsetX = (width - tileW).coerceAtLeast(0)
            tileOffsetX = when (sliceIdx) {
                0 -> 0
                1 -> maxOffsetX / 2
                else -> maxOffsetX
            }
        }

        val tileBitmapInstance = bitmapPool.copyTileToBitmap(image, tileOffsetX, tileOffsetY, tileW, tileH)
        if (tileBitmapInstance == null) {
            isHalalifyInferring.set(false)
            return
        }
        val captureGen = getSceneGenerationId()
        val (startScrollX, startScrollY) = getScrollDelta()
        val handler = getInferenceHandler()
        if (handler == null) {
            isHalalifyInferring.set(false)
            return
        }
        val posted = handler.post {
            try {
                if (!isCoordinatorRunning() || captureGen != getSceneGenerationId()) return@post
                val detector = getDetector()
                if (detector == null || !detector.isInitialized) {
                    Timber.tag(TAG).w("Halalify detector not ready, skipping tile inference")
                    return@post
                }
                val (detections, halalifyLatency) = runTimedDetectorAttempt(detector) {
                    detector.detect(tileBitmapInstance)
                }
                val femaleDetections = detections.filter { it.isFemale }

                val (curScrollX, curScrollY) = getScrollDelta()
                val dtX = curScrollX - startScrollX
                val dtY = curScrollY - startScrollY
                val safeW = width.coerceAtLeast(1).toFloat()
                val safeH = height.coerceAtLeast(1).toFloat()

                val mappedTileBoxes = femaleDetections.map { det ->
                    val pxL = det.boundingBox.left * tileW + tileOffsetX + dtX
                    val pxT = det.boundingBox.top * tileH + tileOffsetY + dtY
                    val pxR = det.boundingBox.right * tileW + tileOffsetX + dtX
                    val pxB = det.boundingBox.bottom * tileH + tileOffsetY + dtY

                    val normL = (pxL / safeW).coerceIn(0f, 0.999f)
                    val normT = (pxT / safeH).coerceIn(0f, 0.999f)
                    val normR = (pxR / safeW).coerceIn(normL + 0.001f, 1f)
                    val normB = (pxB / safeH).coerceIn(normT + 0.001f, 1f)
                    TrackedModestyBox.createRectF(normL, normT, normR, normB)
                }

                synchronized(sceneCommitLock) {
                    if (!isCoordinatorRunning() || captureGen != getSceneGenerationId()) return@post
                    notifyDetectionUpdated(detections)
                    metricsTracker.recordInferenceCompleted(halalifyLatency, SystemClock.elapsedRealtime())
                    metricsTracker.setAdaptiveIntervalMs(getAdaptiveIntervalMs())
                    onMetricsUpdated(metricsTracker.snapshot())

                    val mergedBoxes = KltMathHelper.mergeBoxesSpatially(mappedTileBoxes, 40f / safeH)
                    val tileNormRect = TrackedModestyBox.createRectF(
                        tileOffsetX.toFloat() / safeW,
                        tileOffsetY.toFloat() / safeH,
                        (tileOffsetX + tileW).toFloat() / safeW,
                        (tileOffsetY + tileH).toFloat() / safeH
                    )
                    getKltTracker()?.updateAnchorsCrossTile(
                        detections = mergedBoxes,
                        tileNormRect = tileNormRect,
                        frameWidth = width,
                        frameHeight = height,
                        timestampMs = now,
                        isCleanSource = false
                    )
                    renderOverlayAfterAnchor(halalifyLatency)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error in Tile AI inference")
            } catch (oom: OutOfMemoryError) {
                Timber.tag(TAG).e(oom, "OutOfMemoryError in Tile AI inference")
            } finally {
                setLastAnchorCheckTimeMs(SystemClock.elapsedRealtime())
                isHalalifyInferring.set(false)
            }
        }
        if (!posted) {
            isHalalifyInferring.set(false)
        }
    }
}
