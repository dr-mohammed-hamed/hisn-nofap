package com.drmohammed.antiporn.ai.core.tracking

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Zero-allocation per-frame optical-flow step helper extracted from [KltOpticalFlowTracker].
 * Performs background scroll estimation, local neighborhood motion resolution,
 * per-box 5x5 point tracking with median pairwise scale estimation, and spatial track merging.
 */
internal object KltOpticalFlowStepHelper {

    fun mergeActiveTracksSpatially(
        activeTracks: ArrayList<TrackedModestyBox>,
        safeHeight: Int,
        lastFrameWidth: Int,
        lastFrameHeight: Int,
        syncRawBoundingBox: (TrackedModestyBox, Float, Float) -> Unit
    ) {
        if (activeTracks.size <= 1) return
        val maxGapNorm = 40f / safeHeight
        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            var i = 0
            while (i < activeTracks.size) {
                var j = i + 1
                while (j < activeTracks.size) {
                    val a = activeTracks[i]
                    val b = activeTracks[j]
                    if (KltMathHelper.canMergeSpatially(a.boundingBox, b.boundingBox, maxGapNorm)) {
                        val newL = minOf(a.boundingBox.left, b.boundingBox.left)
                        val newT = minOf(a.boundingBox.top, b.boundingBox.top)
                        val newR = maxOf(a.boundingBox.right, b.boundingBox.right)
                        val newB = maxOf(a.boundingBox.bottom, b.boundingBox.bottom)
                        TrackedModestyBox.setRect(a.boundingBox, newL, newT, newR, newB)
                        val fw = if (lastFrameWidth > 0) lastFrameWidth.toFloat() else 1f
                        val fh = if (lastFrameHeight > 0) lastFrameHeight.toFloat() else 1f
                        syncRawBoundingBox(a, fw, fh)
                        a.confidence = maxOf(a.confidence, b.confidence)
                        a.validInliers = maxOf(a.validInliers, b.validInliers)
                        a.ageFrames = minOf(a.ageFrames, b.ageFrames)
                        a.wasMatchedInCurrentAnchor = (a.wasMatchedInCurrentAnchor || b.wasMatchedInCurrentAnchor)
                        activeTracks.removeAt(j)
                        mergedAny = true
                    } else {
                        j++
                    }
                }
                i++
            }
        }
    }

    fun collectBackgroundMotion(
        solver: KltSolver,
        prevPyramid: Array<ByteArray>,
        currPyramid: Array<ByteArray>,
        numPyramidLevels: Int,
        width: Int,
        height: Int,
        activeTracks: List<TrackedModestyBox>,
        activeMasks: List<MotionResolver.MaskRect>,
        scratchBgPointsX: FloatArray,
        scratchBgPointsY: FloatArray,
        scratchBgDeltasX: FloatArray,
        scratchBgDeltasY: FloatArray,
        scratchL0Delta: FloatArray
    ): Int {
        var bgValidCount = 0
        val topUiMargin = height * 0.10f
        val bottomUiMargin = height * 0.90f
        val leftUiMargin = width * 0.05f
        val rightUiMargin = width * 0.95f

        val stepX = (rightUiMargin - leftUiMargin) / (KltOpticalFlowTracker.BG_GRID_X + 1)
        val stepY = (bottomUiMargin - topUiMargin) / (KltOpticalFlowTracker.BG_GRID_Y + 1)

        for (gy in 1..KltOpticalFlowTracker.BG_GRID_Y) {
            val py = topUiMargin + gy * stepY
            for (gx in 1..KltOpticalFlowTracker.BG_GRID_X) {
                val px = leftUiMargin + gx * stepX

                var insideBox = false
                for (t in activeTracks) {
                    val box = t.rawBoundingBox
                    val padX = (box.right - box.left) * TrackedModestyBox.DEFAULT_SAFETY_PADDING_RATIO + 8f
                    val padY = (box.bottom - box.top) * TrackedModestyBox.DEFAULT_SAFETY_PADDING_RATIO + 8f
                    if (px >= (box.left - padX) && px <= (box.right + padX) &&
                        py >= (box.top - padY) && py <= (box.bottom + padY)
                    ) {
                        insideBox = true
                        break
                    }
                }
                if (!insideBox && activeMasks.isNotEmpty()) {
                    val pxNorm = px / width.toFloat()
                    val pyNorm = py / height.toFloat()
                    for (m in activeMasks.indices) {
                        if (activeMasks[m].containsPoint(pxNorm, pyNorm, 0.01f)) {
                            insideBox = true
                            break
                        }
                    }
                }
                if (insideBox) continue

                val tracked = solver.trackPointPyramidalMulti(
                    prevPyramid, currPyramid, px, py, width, height, scratchL0Delta, numPyramidLevels
                )
                if (tracked) {
                    scratchBgPointsX[bgValidCount] = px
                    scratchBgPointsY[bgValidCount] = py
                    scratchBgDeltasX[bgValidCount] = scratchL0Delta[0]
                    scratchBgDeltasY[bgValidCount] = scratchL0Delta[1]
                    bgValidCount++
                }
            }
        }
        return bgValidCount
    }

    fun resolveLocalTrackMotion(
        rawBox: android.graphics.RectF,
        width: Int,
        height: Int,
        bgValidCount: Int,
        globalDx: Float,
        globalDy: Float,
        hasGlobalScroll: Boolean,
        scratchBgPointsX: FloatArray,
        scratchBgPointsY: FloatArray,
        scratchBgDeltasX: FloatArray,
        scratchBgDeltasY: FloatArray,
        scratchLocalDeltasX: FloatArray,
        scratchLocalDeltasY: FloatArray,
        outDelta: FloatArray
    ) {
        val trackCenterY = (rawBox.top + rawBox.bottom) * 0.5f
        val boxH = rawBox.bottom - rawBox.top
        val localBandY = minOf(height * 0.15f, maxOf(boxH * 1.0f, height * 0.08f))
        val localBandX = width * 0.25f

        var localBgCount = 0
        for (k in 0 until bgValidCount) {
            val px = scratchBgPointsX[k]
            val py = scratchBgPointsY[k]
            if (abs(py - trackCenterY) <= localBandY &&
                px >= (rawBox.left - localBandX) && px <= (rawBox.right + localBandX)
            ) {
                scratchLocalDeltasX[localBgCount] = scratchBgDeltasX[k]
                scratchLocalDeltasY[localBgCount] = scratchBgDeltasY[k]
                localBgCount++
            }
        }

        if (localBgCount >= 3) {
            KltMathHelper.insertionSortFloats(scratchLocalDeltasX, localBgCount)
            KltMathHelper.insertionSortFloats(scratchLocalDeltasY, localBgCount)
            val rawLocDx = scratchLocalDeltasX[localBgCount / 2]
            val rawLocDy = scratchLocalDeltasY[localBgCount / 2]
            outDelta[0] = if (abs(rawLocDx) >= 0.5f) rawLocDx else 0f
            outDelta[1] = if (abs(rawLocDy) >= 0.5f) rawLocDy else 0f
        } else if (hasGlobalScroll && trackCenterY >= height * 0.12f && trackCenterY <= height * 0.90f) {
            // Never project global content scroll onto a stationary top/bottom chrome region lacking local evidence.
            outDelta[0] = globalDx
            outDelta[1] = globalDy
        } else {
            outDelta[0] = 0f
            outDelta[1] = 0f
        }
    }

    fun trackBoxLocalPoints(
        track: TrackedModestyBox,
        solver: KltSolver,
        prevPyramid: Array<ByteArray>,
        currPyramid: Array<ByteArray>,
        numPyramidLevels: Int,
        width: Int,
        height: Int,
        masks: List<MotionResolver.MaskRect>,
        minInliers: Int,
        scaleMinClamp: Float,
        scaleMaxClamp: Float,
        scratchPrevPointsX: FloatArray,
        scratchPrevPointsY: FloatArray,
        scratchCurrPointsX: FloatArray,
        scratchCurrPointsY: FloatArray,
        scratchPointValid: BooleanArray,
        scratchDeltasX: FloatArray,
        scratchDeltasY: FloatArray,
        scratchScales: FloatArray,
        scratchL0Delta: FloatArray
    ) {
        val rawBox = track.rawBoundingBox
        val boxW = rawBox.right - rawBox.left
        val boxH = rawBox.bottom - rawBox.top

        if (boxW < 8f || boxH < 8f) {
            track.ageFrames++
            return
        }

        val marginX = boxW * 0.15f
        val marginY = boxH * 0.15f
        val startX = rawBox.left + marginX
        val spanX = boxW - 2f * marginX
        val startY = rawBox.top + marginY
        val spanY = boxH - 2f * marginY

        var pointIdx = 0
        for (gy in 0 until KltOpticalFlowTracker.GRID_SIDE) {
            val py = startY + spanY * (gy.toFloat() / (KltOpticalFlowTracker.GRID_SIDE - 1).toFloat())
            for (gx in 0 until KltOpticalFlowTracker.GRID_SIDE) {
                val px = startX + spanX * (gx.toFloat() / (KltOpticalFlowTracker.GRID_SIDE - 1).toFloat())
                scratchPrevPointsX[pointIdx] = px
                scratchPrevPointsY[pointIdx] = py
                pointIdx++
            }
        }

        var validInlierCount = 0
        val invW = 1f / width.toFloat()
        val invH = 1f / height.toFloat()
        for (i in 0 until KltOpticalFlowTracker.MAX_POINTS_PER_BOX) {
            val px = scratchPrevPointsX[i]
            val py = scratchPrevPointsY[i]
            if (masks.isNotEmpty()) {
                val pxNorm = px * invW
                val pyNorm = py * invH
                if (masks.any { it.containsPoint(pxNorm, pyNorm) }) {
                    scratchPointValid[i] = false
                    continue
                }
            }

            val success = solver.trackPointPyramidalMulti(
                prevPyramid, currPyramid, px, py, width, height, scratchL0Delta, numPyramidLevels
            )

            if (success) {
                val dx = scratchL0Delta[0]
                val dy = scratchL0Delta[1]
                scratchCurrPointsX[i] = px + dx
                scratchCurrPointsY[i] = py + dy
                scratchDeltasX[validInlierCount] = dx
                scratchDeltasY[validInlierCount] = dy
                scratchPointValid[i] = true
                validInlierCount++
            } else {
                scratchPointValid[i] = false
            }
        }

        if (validInlierCount >= minInliers) {
            KltMathHelper.insertionSortFloats(scratchDeltasX, validInlierCount)
            KltMathHelper.insertionSortFloats(scratchDeltasY, validInlierCount)
            val medDeltaX = scratchDeltasX[validInlierCount / 2]
            val medDeltaY = scratchDeltasY[validInlierCount / 2]

            var scalePairCount = 0
            for (i in 0 until KltOpticalFlowTracker.MAX_POINTS_PER_BOX) {
                if (!scratchPointValid[i]) continue
                val pxi = scratchPrevPointsX[i]
                val pyi = scratchPrevPointsY[i]
                val cxi = scratchCurrPointsX[i]
                val cyi = scratchCurrPointsY[i]

                for (j in (i + 1) until KltOpticalFlowTracker.MAX_POINTS_PER_BOX) {
                    if (!scratchPointValid[j]) continue
                    val pxj = scratchPrevPointsX[j]
                    val pyj = scratchPrevPointsY[j]
                    val cxj = scratchCurrPointsX[j]
                    val cyj = scratchCurrPointsY[j]

                    val dPrevX = pxi - pxj
                    val dPrevY = pyi - pyj
                    val distPrevSq = dPrevX * dPrevX + dPrevY * dPrevY

                    if (distPrevSq < 16f) continue

                    val dCurrX = cxi - cxj
                    val dCurrY = cyi - cyj
                    val distCurrSq = dCurrX * dCurrX + dCurrY * dCurrY

                    val distPrev = sqrt(distPrevSq)
                    val distCurr = sqrt(distCurrSq)
                    if (distPrev > 0.001f) {
                        scratchScales[scalePairCount++] = distCurr / distPrev
                    }
                }
            }

            val scaleChange = if (scalePairCount >= 4) {
                KltMathHelper.insertionSortFloats(scratchScales, scalePairCount)
                scratchScales[scalePairCount / 2].coerceIn(scaleMinClamp, scaleMaxClamp)
            } else {
                1.0f
            }

            val centerX = (rawBox.left + rawBox.right) * 0.5f + medDeltaX
            val centerY = (rawBox.top + rawBox.bottom) * 0.5f + medDeltaY
            val newHalfW = (boxW * 0.5f * scaleChange).coerceAtLeast(4f)
            val newHalfH = (boxH * 0.5f * scaleChange).coerceAtLeast(4f)

            val newLeft = (centerX - newHalfW).coerceIn(0f, (width - 2).toFloat())
            val newTop = (centerY - newHalfH).coerceIn(0f, (height - 2).toFloat())
            val newRight = (centerX + newHalfW).coerceIn(newLeft + 2f, width.toFloat())
            val newBottom = (centerY + newHalfH).coerceIn(newTop + 2f, height.toFloat())

            TrackedModestyBox.setRect(rawBox, newLeft, newTop, newRight, newBottom)
            TrackedModestyBox.setRect(track.boundingBox, newLeft / width, newTop / height, newRight / width, newBottom / height)
            track.validInliers = validInlierCount
            track.confidence = (validInlierCount.toFloat() / KltOpticalFlowTracker.MAX_POINTS_PER_BOX.toFloat()).coerceIn(0f, 1f)
            track.ageFrames++
        } else {
            track.validInliers = validInlierCount
            track.ageFrames++
        }
    }
}
