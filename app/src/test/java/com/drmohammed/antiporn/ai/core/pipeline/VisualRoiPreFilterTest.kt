package com.drmohammed.antiporn.ai.core.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualRoiPreFilterTest {

    private val width = 416
    private val height = 924

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun solidFrame(color: Int): IntArray = IntArray(width * height) { color }

    private fun drawTextLines(
        pixels: IntArray,
        textColor: Int,
        aaColor: Int,
        startY: Int = 60,
        endY: Int = 860,
        startX: Int = 24,
        endX: Int = 390
    ) {
        var y = startY
        while (y + 3 < endY) {
            for (x in startX until endX) {
                if ((x % 9) < 6) {
                    pixels[y * width + x] = textColor
                    pixels[(y + 1) * width + x] = textColor
                    pixels[(y + 2) * width + x] = aaColor
                }
            }
            y += 18
        }
    }

    @Test
    fun testBlankWhiteAndDarkScreens_earlyExitEmpty() {
        val filter = VisualRoiPreFilter()

        val whiteRes = filter.extractRois(solidFrame(argb(255, 255, 255)), width, height)
        assertTrue(whiteRes.isTextOrBlankOnly)
        assertTrue(whiteRes.crops.isEmpty())
        assertEquals(0, whiteRes.activeCellCount)

        val darkRes = filter.extractRois(solidFrame(argb(18, 20, 26)), width, height)
        assertTrue(darkRes.isTextOrBlankOnly)
        assertTrue(darkRes.crops.isEmpty())
    }

    @Test
    fun testTextLinesOnWhiteAndDarkBackground_earlyExitEmpty() {
        val filter = VisualRoiPreFilter()

        val lightPage = solidFrame(argb(255, 255, 255))
        drawTextLines(lightPage, textColor = argb(20, 20, 20), aaColor = argb(140, 140, 140))
        val lightRes = filter.extractRois(lightPage, width, height)
        assertTrue("Light text page should early-exit", lightRes.isTextOrBlankOnly)
        assertTrue(lightRes.crops.isEmpty())

        val darkPage = solidFrame(argb(18, 18, 22))
        drawTextLines(darkPage, textColor = argb(235, 235, 235), aaColor = argb(110, 110, 115))
        val darkRes = filter.extractRois(darkPage, width, height)
        assertTrue("Dark text page should early-exit", darkRes.isTextOrBlankOnly)
        assertTrue(darkRes.crops.isEmpty())
    }

    @Test
    fun testColoredChatBubbleWithWhiteText_earlyExitEmpty() {
        val filter = VisualRoiPreFilter()
        val frame = solidFrame(argb(236, 229, 221))
        val greenBubble = argb(37, 211, 102)
        val white = argb(255, 255, 255)
        val bubbleAa = argb(145, 232, 178)

        for (y in 200 until 360) {
            for (x in 110 until 390) {
                frame[y * width + x] = greenBubble
            }
        }
        drawTextLines(frame, textColor = white, aaColor = bubbleAa, startY = 220, endY = 340, startX = 126, endX = 372)

        val result = filter.extractRois(frame, width, height)
        assertTrue("Colored chat bubble with white text should early-exit", result.isTextOrBlankOnly)
        assertTrue(result.crops.isEmpty())
    }

    @Test
    fun testColorPhotoRegionInTextFeed_returnsSingleTightPaddedCrop() {
        val filter = VisualRoiPreFilter()
        val frame = solidFrame(argb(255, 255, 255))
        drawTextLines(frame, textColor = argb(25, 25, 25), aaColor = argb(130, 130, 130), startY = 40, endY = 260)

        // 240x200 multi-gradient color photo patch in the middle
        val photoL = 88
        val photoT = 320
        val photoR = 328
        val photoB = 520
        for (y in photoT until photoB) {
            for (x in photoL until photoR) {
                val r = ((x - photoL) * 255) / (photoR - photoL)
                val g = ((y - photoT) * 255) / (photoB - photoT)
                val b = (((x + y) * 3) % 256)
                frame[y * width + x] = argb(r, g, b)
            }
        }

        val result = filter.extractRois(frame, width, height)
        assertFalse(result.isTextOrBlankOnly)
        assertEquals(1, result.crops.size)
        val crop = result.crops[0]
        assertTrue("Crop should cover photo left", crop.left <= photoL)
        assertTrue("Crop should cover photo top", crop.top <= photoT)
        assertTrue("Crop should cover photo right", crop.right >= photoR)
        assertTrue("Crop should cover photo bottom", crop.bottom >= photoB)
        assertTrue("Crop width must be >= 220", crop.width >= 220)
        assertTrue("Crop height must be >= 220", crop.height >= 220)
    }

    @Test
    fun testGrayscaleLowContrastPortrait_isNeverDropped() {
        val filter = VisualRoiPreFilter()
        val frame = solidFrame(argb(16, 16, 16))

        // 200x240 pure grayscale (R == G == B) spanning 10 distinct luma bins (40..200)
        val patchL = 108
        val patchT = 300
        val patchR = 308
        val patchB = 540
        for (y in patchT until patchB) {
            for (x in patchL until patchR) {
                val gray = 40 + (((x - patchL) + (y - patchT)) * 160) / ((patchR - patchL) + (patchB - patchT))
                frame[y * width + x] = argb(gray, gray, gray)
            }
        }

        val result = filter.extractRois(frame, width, height)
        assertFalse("Pure grayscale portrait must NEVER be skipped", result.isTextOrBlankOnly)
        assertTrue(result.crops.isNotEmpty())
        val crop = result.crops[0]
        assertTrue(crop.left <= patchL && crop.right >= patchR)
        assertTrue(crop.top <= patchT && crop.bottom >= patchB)
    }

    @Test
    fun testSmallAvatarPatch_isDetectedAndExpandedToMinCropSize() {
        val filter = VisualRoiPreFilter()
        val frame = solidFrame(argb(255, 255, 255))

        // 44x44 colorful avatar patch centered around (60, 220)
        val avL = 38
        val avT = 198
        val avR = 82
        val avB = 242
        for (y in avT until avB) {
            for (x in avL until avR) {
                val r = ((x - avL) * 6) % 256
                val g = ((y - avT) * 6) % 256
                val b = ((x * 5 + y * 3) % 256)
                frame[y * width + x] = argb(r, g, b)
            }
        }

        val result = filter.extractRois(frame, width, height)
        assertFalse("Small avatar must be detected", result.isTextOrBlankOnly)
        assertEquals(1, result.crops.size)
        val crop = result.crops[0]
        assertTrue("Expanded width must be >= 220", crop.width >= 220)
        assertTrue("Expanded height must be >= 220", crop.height >= 220)
        assertTrue(crop.left <= avL && crop.right >= avR)
        assertTrue(crop.top <= avT && crop.bottom >= avB)
    }

    @Test
    fun testFullScreenVideo_splitsIntoTwoOverlappingSlices() {
        val filter = VisualRoiPreFilter()
        val frame = IntArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            argb((x * 3) % 256, (y * 2) % 256, ((x + y) * 5) % 256)
        }

        val result = filter.extractRois(frame, width, height)
        assertFalse(result.isTextOrBlankOnly)
        assertEquals(2, result.crops.size)
        assertEquals(0, result.crops[0].top)
        assertEquals(height, result.crops[1].bottom)
        assertTrue("Slices must overlap vertically", result.crops[0].bottom > result.crops[1].top)
    }

    @Test
    fun testZeroTrustSafetyFallback_triggersEvery6SkippedFrames() {
        val filter = VisualRoiPreFilter(safetyFallbackInterval = 6)
        val blank = solidFrame(argb(255, 255, 255))

        for (i in 1..5) {
            val res = filter.extractRois(blank, width, height)
            assertTrue("Frame $i should early-exit", res.isTextOrBlankOnly)
            assertFalse(res.usedSafetyFallback)
            assertTrue(res.crops.isEmpty())
        }

        val sixth = filter.extractRois(blank, width, height)
        assertFalse("Frame 6 must trigger zero-trust fallback", sixth.isTextOrBlankOnly)
        assertTrue(sixth.usedSafetyFallback)
        assertTrue(sixth.crops.isNotEmpty())
    }

    @Test
    fun testMaxCropsOverflow_fallsBackToFullFrameCrops() {
        val filter = VisualRoiPreFilter()
        val frame = solidFrame(argb(255, 255, 255))
        // Two separated colorful regions -> > 1 crop -> falls back to full-frame slices
        for (y in 50..180) {
            for (x in 50..180) {
                frame[y * width + x] = argb((x * 9) % 256, (y * 7) % 256, ((x + y) * 5) % 256)
            }
        }
        for (y in 650..780) {
            for (x in 220..360) {
                frame[y * width + x] = argb(((x + 40) * 11) % 256, (y * 3) % 256, (x * 7) % 256)
            }
        }

        val result = filter.extractRois(frame, width, height, maxCrops = 1)
        assertFalse(result.isTextOrBlankOnly)
        assertEquals(2, result.crops.size)
        assertEquals(0, result.crops[0].top)
        assertEquals(height, result.crops[1].bottom)
    }

    @Test
    fun testLandscapeFrameAndHorizontalSplit_handlesWidthGreaterThanHeight() {
        val landW = 924
        val landH = 416
        val filter = VisualRoiPreFilter()
        val frame = IntArray(landW * landH) { idx ->
            val x = idx % landW
            val y = idx / landW
            argb((x * 5) % 256, (y * 7) % 256, ((x + y) * 3) % 256)
        }

        val result = filter.extractRois(frame, landW, landH)
        assertFalse(result.isTextOrBlankOnly)
        assertEquals(2, result.crops.size)
        assertEquals(0, result.crops[0].left)
        assertEquals(landW, result.crops[1].right)
        assertTrue("Landscape slices must overlap horizontally", result.crops[0].right > result.crops[1].left)
    }

    @Test
    fun testReset_clearsConsecutiveSkippedFramesCounter() {
        val filter = VisualRoiPreFilter(safetyFallbackInterval = 6)
        val blank = solidFrame(argb(255, 255, 255))

        repeat(5) {
            assertTrue(filter.extractRois(blank, width, height).isTextOrBlankOnly)
        }
        filter.reset()

        val afterReset = filter.extractRois(blank, width, height)
        assertTrue("Counter should reset so frame 1 after reset skips instead of fallback", afterReset.isTextOrBlankOnly)
        assertFalse(afterReset.usedSafetyFallback)
    }

    @Test
    fun testTinyPipWindow_failsClosedToFullFrameFallback() {
        val filter = VisualRoiPreFilter()
        val pipW = 64
        val pipH = 96
        val blankPip = IntArray(pipW * pipH) { argb(24, 24, 24) }

        val res = filter.extractRois(blankPip, pipW, pipH)
        assertFalse("Tiny PiP window must never be dropped as text-only", res.isTextOrBlankOnly)
        assertTrue("Tiny PiP window must fail closed via safety fallback", res.usedSafetyFallback)
        assertTrue(res.crops.isNotEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun testConstructorValidation_rejectsNonPositiveSafetyFallbackInterval() {
        VisualRoiPreFilter(safetyFallbackInterval = 0)
    }

    @Test
    fun testHorizontalThumbnail16by9_isNotSplitIntoTwoCrops() {
        val out = ArrayList<RoiCropRect>()
        // 16:9 horizontal YouTube thumbnail (aspect ~1.78 <= 2.0) must remain a single crop
        RoiCropGeometry.splitIfElongated(RoiCropRect(0, 100, 356, 300), out)
        assertEquals(1, out.size)
        assertEquals(356, out[0].width)
    }

    @Test
    fun testMaxCropsOverflow_setsUsedSafetyFallbackTrue() {
        val filter = VisualRoiPreFilter()
        val frame = solidFrame(argb(255, 255, 255))
        for (y in 50..180) {
            for (x in 50..180) {
                frame[y * width + x] = argb((x * 9) % 256, (y * 7) % 256, ((x + y) * 5) % 256)
            }
        }
        for (y in 650..780) {
            for (x in 220..360) {
                frame[y * width + x] = argb(((x + 40) * 11) % 256, (y * 3) % 256, (x * 7) % 256)
            }
        }

        val result = filter.extractRois(frame, width, height, maxCrops = 1)
        assertTrue("Overflow fallback must report usedSafetyFallback=true", result.usedSafetyFallback)
    }
}
