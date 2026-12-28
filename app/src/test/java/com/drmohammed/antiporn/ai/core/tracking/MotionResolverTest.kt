package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MotionResolverTest {

    private fun rectF(l: Float, t: Float, r: Float, b: Float): RectF =
        TrackedModestyBox.createRectF(l, t, r, b)

    @Test
    fun normalization_physical240On2400_equals010NormAnd924VirtualPx() {
        val sample = MotionResolver.fromPixelScrollDelta(
            windowId = 7,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240,
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )

        assertEquals(-0.10f, sample.dyNorm, 0.0001f)
        assertEquals(-92.4f, MotionResolver.toPixelDelta(sample.dyNorm, 924), 0.01f)
        assertTrue(sample.hasKnownContainer)
    }

    @Test
    fun singleReferenceFusion_neverDoubleOffsetsA11yAndKlt() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 7,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240,
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val klt = MotionResolver.fromVirtualPixelDelta(
            windowId = 7,
            timestampMs = 1_016L,
            dxVirtualPx = 0f,
            dyVirtualPx = -92.4f,
            virtualWidth = 416,
            virtualHeight = 924,
            confidence = 0.90f,
            inlierCount = 12
        )

        val resolution = resolver.resolve(a11y = a11y, klt = klt, nowMs = 1_020L)
        assertTrue(resolution is MotionResolver.MotionResolution.ApplyDelta)
        val apply = resolution as MotionResolver.MotionResolution.ApplyDelta

        // Must be -0.10 normalized (-240px on 2400px screen), NOT -0.20 (-480px double offset)!
        assertEquals(-0.10f, apply.dyNorm, 0.001f)
        assertEquals(-240f, MotionResolver.toPixelDelta(apply.dyNorm, 2400), 1f)
        assertEquals(MotionResolver.MotionSource.A11Y_CONTAINER, apply.source)
    }

    @Test
    fun residualFusion_appliesOnlySmallBoundedCorrection() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 7,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240, // -0.10
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val klt = MotionResolver.KltSample(
            windowId = 7,
            timestampMs = 1_010L,
            dxNorm = 0f,
            dyNorm = -0.14f, // small -0.04 diff
            confidence = 0.85f,
            inlierCount = 10
        )

        val resolution = resolver.resolve(a11y = a11y, klt = klt, nowMs = 1_015L)
        val apply = resolution as MotionResolver.MotionResolution.ApplyDelta
        assertTrue(apply.fusedWithResidual)
        assertEquals(MotionResolver.MotionSource.A11Y_PLUS_RESIDUAL, apply.source)
        // -0.10 + 0.25 * (-0.04) = -0.11 (NOT -0.24!)
        assertEquals(-0.11f, apply.dyNorm, 0.001f)
    }

    @Test
    fun disagreement_betweenA11yAndKlt_triggersRequiresRescan() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 7,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240, // -0.10
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val klt = MotionResolver.KltSample(
            windowId = 7,
            timestampMs = 1_010L,
            dxNorm = 0f,
            dyNorm = +0.25f, // strongly disagrees
            confidence = 0.90f,
            inlierCount = 15
        )

        val resolution = resolver.resolve(a11y = a11y, klt = klt, nowMs = 1_015L)
        assertEquals(
            MotionResolver.MotionResolution.RequiresRescan(MotionResolver.RescanReason.A11Y_KLT_DISAGREEMENT),
            resolution
        )
    }

    @Test
    fun unknownContainer_triggersRequiresRescanInsteadOfShiftingHeader() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 7,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 180,
            screenWidth = 1080,
            screenHeight = 2400
        )

        val resolution = resolver.resolve(a11y = a11y, klt = null, nowMs = 1_000L)
        assertEquals(
            MotionResolver.MotionResolution.RequiresRescan(MotionResolver.RescanReason.UNKNOWN_CONTAINER),
            resolution
        )
    }

    @Test
    fun hugeJump_triggersRequiresRescan() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 7,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 1800, // 0.75 >= 0.65
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 200,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )

        val resolution = resolver.resolve(a11y = a11y, klt = null, nowMs = 1_000L)
        assertEquals(
            MotionResolver.MotionResolution.RequiresRescan(MotionResolver.RescanReason.HUGE_JUMP),
            resolution
        )
    }

    @Test
    fun windowMismatch_triggersRequiresRescan() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 1,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 120,
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 200,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val klt = MotionResolver.KltSample(
            windowId = 2,
            timestampMs = 1_000L,
            dxNorm = 0f,
            dyNorm = -0.05f,
            confidence = 0.8f,
            inlierCount = 8
        )

        assertEquals(
            MotionResolver.MotionResolution.RequiresRescan(MotionResolver.RescanReason.WINDOW_MISMATCH),
            resolver.resolve(a11y, klt, nowMs = 1_000L)
        )
    }

    @Test
    fun fixedHeader_outsideContainer_isUntouchedWhenScrollingInsideContainer() {
        val container = rectF(0f, 0.12f, 1f, 1f)
        val fixedHeaderBox = rectF(0.1f, 0.02f, 0.9f, 0.09f)
        val contentBox = rectF(0.2f, 0.40f, 0.6f, 0.60f)

        assertFalse(MotionResolver.isCenterInsideNormBounds(fixedHeaderBox, container))
        assertTrue(MotionResolver.isCenterInsideNormBounds(contentBox, container))
    }

    @Test
    fun offScreenBox_isEvictedBeforeClampingToEdgeStrip() {
        val container = rectF(0f, 0.12f, 1f, 1f)
        val box = rectF(0.2f, 0.14f, 0.6f, 0.24f)

        // Scroll content up by -0.15: box moves to [ -0.01, 0.09 ], completely above container.top (0.12)!
        val kept = MotionResolver.shiftAndClampOrEvict(box, 0f, -0.15f, container)
        assertFalse("Box exiting container completely must be evicted before clamping", kept)
    }

    @Test
    fun occludedMask_excludesPointFromMotionEstimation() {
        val resolver = MotionResolver()
        resolver.setActiveMasks(
            listOf(MotionResolver.MaskRect(left = 0.2f, top = 0.3f, right = 0.5f, bottom = 0.6f, drawSequence = 42L))
        )

        assertTrue(resolver.isPointOccluded(0.35f, 0.45f))
        assertTrue(resolver.isPointOccluded(0.195f, 0.45f, paddingNorm = 0.01f))
        assertFalse(resolver.isPointOccluded(0.80f, 0.80f))
    }

    @Test
    fun recordA11yScroll_thenTimeAlignedRecordKltFlow_neverDoubleAppliesA11yDelta() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 7,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240, // -0.10
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val first = resolver.recordA11yScroll(a11y)
        assertTrue(first is MotionResolver.MotionResolution.ApplyDelta)
        assertEquals(-0.10f, (first as MotionResolver.MotionResolution.ApplyDelta).dyNorm, 0.001f)

        // Exact matching KLT arrival must NOT re-emit -0.10 (would cause -0.20 double offset).
        val matchingKlt = MotionResolver.fromVirtualPixelDelta(
            windowId = 7,
            timestampMs = 1_016L,
            dxVirtualPx = 0f,
            dyVirtualPx = -92.4f,
            virtualWidth = 416,
            virtualHeight = 924,
            confidence = 0.90f,
            inlierCount = 12
        )
        assertEquals(MotionResolver.MotionResolution.NoMotion, resolver.recordKltFlow(matchingKlt))

        // Slightly different KLT (-0.14) may emit ONLY the bounded residual 0.25 * (-0.04) = -0.01.
        val residualKlt = MotionResolver.KltSample(
            windowId = 7,
            timestampMs = 1_020L,
            dxNorm = 0f,
            dyNorm = -0.14f,
            confidence = 0.90f,
            inlierCount = 12
        )
        val residualRes = resolver.recordKltFlow(residualKlt) as MotionResolver.MotionResolution.ApplyDelta
        assertTrue(residualRes.fusedWithResidual)
        assertEquals(-0.01f, residualRes.dyNorm, 0.001f)
    }

    @Test
    fun normalizedScrollDelta_mapsConsistentlyAcrossPhysicalAndVirtualSpaces() {
        val sample = MotionResolver.fromPixelScrollDelta(
            windowId = 1,
            timestampMs = 2_000L,
            scrollDeltaX = 108,
            scrollDeltaY = 480,
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        assertEquals(-0.10f, sample.dxNorm, 0.0001f)
        assertEquals(-0.20f, sample.dyNorm, 0.0001f)
        assertEquals(-108f, MotionResolver.toPixelDelta(sample.dxNorm, 1080), 0.1f)
        assertEquals(-480f, MotionResolver.toPixelDelta(sample.dyNorm, 2400), 0.1f)
        assertEquals(-41.6f, MotionResolver.toPixelDelta(sample.dxNorm, 416), 0.1f)
        assertEquals(-184.8f, MotionResolver.toPixelDelta(sample.dyNorm, 924), 0.1f)
    }

    @Test
    fun unknownWindowIdOnKlt_fusesCleanlyWithPositiveA11yWindowId() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 42,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240, // -0.10
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val unknownWinKlt = MotionResolver.fromVirtualPixelDelta(
            windowId = -1,
            timestampMs = 1_016L,
            dxVirtualPx = 0f,
            dyVirtualPx = -92.4f,
            virtualWidth = 416,
            virtualHeight = 924,
            confidence = 0.90f,
            inlierCount = 12
        )

        val directRes = resolver.resolve(a11y = a11y, klt = unknownWinKlt, nowMs = 1_020L)
        assertTrue(directRes is MotionResolver.MotionResolution.ApplyDelta)
        assertEquals(-0.10f, (directRes as MotionResolver.MotionResolution.ApplyDelta).dyNorm, 0.001f)

        val a11yFirst = resolver.recordA11yScroll(a11y)
        assertTrue(a11yFirst is MotionResolver.MotionResolution.ApplyDelta)
        assertEquals(MotionResolver.MotionResolution.NoMotion, resolver.recordKltFlow(unknownWinKlt))

        val residualUnknownKlt = MotionResolver.KltSample(
            windowId = -1,
            timestampMs = 1_020L,
            dxNorm = 0f,
            dyNorm = -0.14f,
            confidence = 0.90f,
            inlierCount = 12
        )
        val residualRes = resolver.recordKltFlow(residualUnknownKlt)
        assertTrue(residualRes is MotionResolver.MotionResolution.ApplyDelta)
        val applyResidual = residualRes as MotionResolver.MotionResolution.ApplyDelta
        assertTrue(applyResidual.fusedWithResidual)
        assertEquals(MotionResolver.MotionSource.A11Y_PLUS_RESIDUAL, applyResidual.source)
        assertEquals(-0.01f, applyResidual.dyNorm, 0.001f)

        // Symmetric case: UNKNOWN_WINDOW_ID (-1) on A11y side fuses with positive KLT windowId.
        val unknownWinA11y = a11y.copy(windowId = -1)
        val positiveKlt = unknownWinKlt.copy(windowId = 42)
        val symRes = resolver.resolve(a11y = unknownWinA11y, klt = positiveKlt, nowMs = 1_020L)
        assertTrue(symRes is MotionResolver.MotionResolution.ApplyDelta)
    }

    @Test
    fun distinctPositiveWindowIds_42And99_returnWindowMismatch() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 42,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240,
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val otherWindowKlt = MotionResolver.KltSample(
            windowId = 99,
            timestampMs = 1_010L,
            dxNorm = 0f,
            dyNorm = -0.10f,
            confidence = 0.90f,
            inlierCount = 12
        )

        assertEquals(
            MotionResolver.MotionResolution.RequiresRescan(MotionResolver.RescanReason.WINDOW_MISMATCH),
            resolver.resolve(a11y = a11y, klt = otherWindowKlt, nowMs = 1_015L)
        )

        assertTrue(resolver.recordA11yScroll(a11y) is MotionResolver.MotionResolution.ApplyDelta)
        assertEquals(
            MotionResolver.MotionResolution.RequiresRescan(MotionResolver.RescanReason.WINDOW_MISMATCH),
            resolver.recordKltFlow(otherWindowKlt)
        )
    }

    @Test
    fun concurrentRecordA11yScrollAndRecordKltFlow_isThreadSafeAndNeverDoubleApplies() {
        val resolver = MotionResolver(clock = { 1_000L })
        val a11y = MotionResolver.fromPixelScrollDelta(
            windowId = 42,
            timestampMs = 1_000L,
            scrollDeltaX = 0,
            scrollDeltaY = 240, // -0.10
            screenWidth = 1080,
            screenHeight = 2400,
            containerLeftPx = 0,
            containerTopPx = 240,
            containerRightPx = 1080,
            containerBottomPx = 2400
        )
        val klt = MotionResolver.fromVirtualPixelDelta(
            windowId = -1,
            timestampMs = 1_010L,
            dxVirtualPx = 0f,
            dyVirtualPx = -92.4f,
            virtualWidth = 416,
            virtualHeight = 924,
            confidence = 0.90f,
            inlierCount = 12
        )

        val executor = Executors.newFixedThreadPool(2)
        try {
            val failure = AtomicReference<Throwable?>(null)
            repeat(250) { round ->
                resolver.clear()
                val barrier = CyclicBarrier(2)
                val fA11y = executor.submit<MotionResolver.MotionResolution> {
                    barrier.await(2, TimeUnit.SECONDS)
                    resolver.recordA11yScroll(a11y)
                }
                val fKlt = executor.submit<MotionResolver.MotionResolution> {
                    barrier.await(2, TimeUnit.SECONDS)
                    resolver.recordKltFlow(klt)
                }
                val a11yRes = fA11y.get(2, TimeUnit.SECONDS)
                val kltRes = fKlt.get(2, TimeUnit.SECONDS)

                val appliedDy = listOf(a11yRes, kltRes)
                    .filterIsInstance<MotionResolver.MotionResolution.ApplyDelta>()
                    .sumOf { it.dyNorm.toDouble() }
                    .toFloat()
                if (kotlin.math.abs(appliedDy - (-0.10f)) > 0.002f) {
                    failure.compareAndSet(
                        null,
                        AssertionError("Round $round: expected total -0.10f, got $appliedDy (a11yRes=$a11yRes, kltRes=$kltRes)")
                    )
                }
                val validPair = (a11yRes is MotionResolver.MotionResolution.ApplyDelta &&
                    a11yRes.source == MotionResolver.MotionSource.A11Y_CONTAINER &&
                    kltRes is MotionResolver.MotionResolution.NoMotion) ||
                    (kltRes is MotionResolver.MotionResolution.ApplyDelta &&
                        kltRes.source == MotionResolver.MotionSource.KLT_OPTICAL_FLOW &&
                        a11yRes is MotionResolver.MotionResolution.NoMotion)
                if (!validPair) {
                    failure.compareAndSet(null, AssertionError("Round $round: unexpected pair a11yRes=$a11yRes, kltRes=$kltRes"))
                }
            }
            assertNull("Concurrent MotionResolver race detected: ${failure.get()}", failure.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun r01_kltFirstThenA11y_sumsToSingle240PxDisplacement_andMatchesReverseOrder() {
        fun sumAppliedPx(order: String): Float {
            val resolver = MotionResolver(clock = { 1_000L })
            val klt = MotionResolver.fromVirtualPixelDelta(
                windowId = 9,
                timestampMs = if (order == "reversed_timestamps") 1_016L else 1_000L,
                dxVirtualPx = 0f,
                dyVirtualPx = -92.4f,
                virtualWidth = 416,
                virtualHeight = 924,
                confidence = 0.8f,
                inlierCount = 14
            )
            val a11y = MotionResolver.fromPixelScrollDelta(
                windowId = 9,
                timestampMs = if (order == "reversed_timestamps") 1_000L else 1_016L,
                scrollDeltaX = 0,
                scrollDeltaY = 240,
                screenWidth = 1080,
                screenHeight = 2400,
                containerLeftPx = 0,
                containerTopPx = 240,
                containerRightPx = 1080,
                containerBottomPx = 2328
            )
            val results = when (order) {
                "klt_first" -> listOf(resolver.recordKltFlow(klt), resolver.recordA11yScroll(a11y))
                "a11y_first" -> listOf(resolver.recordA11yScroll(a11y), resolver.recordKltFlow(klt))
                "reversed_timestamps" -> listOf(resolver.recordKltFlow(klt), resolver.recordA11yScroll(a11y))
                else -> emptyList()
            }
            return results.filterIsInstance<MotionResolver.MotionResolution.ApplyDelta>()
                .sumOf { MotionResolver.toPixelDelta(it.dyNorm, 2400).toDouble() }
                .toFloat()
        }

        val kltFirstPx = sumAppliedPx("klt_first")
        val a11yFirstPx = sumAppliedPx("a11y_first")
        val revTsPx = sumAppliedPx("reversed_timestamps")

        assertEquals("KLT-first must apply -240px total (not -480px)", -240f, kltFirstPx, 1f)
        assertEquals("A11y-first must apply -240px total", -240f, a11yFirstPx, 1f)
        assertEquals("Reversed timestamps KLT-first must apply -240px total", -240f, revTsPx, 1f)
    }

    @Test
    fun r01_twoIndependentScrolls_sumTo480Px_withoutMerging() {
        val resolver = MotionResolver(clock = { 1_000L })
        val s1 = MotionResolver.fromPixelScrollDelta(9, 1_000L, 0, 240, 1080, 2400, 0, 240, 1080, 2328)
        val s2 = MotionResolver.fromPixelScrollDelta(9, 1_016L, 0, 240, 1080, 2400, 0, 240, 1080, 2328)
        val totalPx = listOf(resolver.recordA11yScroll(s1), resolver.recordA11yScroll(s2))
            .filterIsInstance<MotionResolver.MotionResolution.ApplyDelta>()
            .sumOf { MotionResolver.toPixelDelta(it.dyNorm, 2400).toDouble() }
            .toFloat()
        assertEquals(-480f, totalPx, 1f)
    }

    @Test
    fun r01_multiFrameKltSplit_matchesSingleA11yScrollInAllOrders() {
        fun sumPx(results: List<MotionResolver.MotionResolution>): Float =
            results.filterIsInstance<MotionResolver.MotionResolution.ApplyDelta>()
                .sumOf { MotionResolver.toPixelDelta(it.dyNorm, 2400).toDouble() }
                .toFloat()

        fun kltSample(ts: Long, virtualDy: Float) = MotionResolver.fromVirtualPixelDelta(
            windowId = 9, timestampMs = ts, dxVirtualPx = 0f, dyVirtualPx = virtualDy,
            virtualWidth = 416, virtualHeight = 924, confidence = 0.8f, inlierCount = 14
        )
        fun a11ySample(ts: Long, scrollDy: Int) = MotionResolver.fromPixelScrollDelta(
            windowId = 9, timestampMs = ts, scrollDeltaX = 0, scrollDeltaY = scrollDy,
            screenWidth = 1080, screenHeight = 2400, containerLeftPx = 0, containerTopPx = 240,
            containerRightPx = 1080, containerBottomPx = 2328
        )

        // 1. KLT(120) -> KLT(120) -> A11y(240)
        run {
            val r = MotionResolver(clock = { 1_000L })
            val total = sumPx(listOf(r.recordKltFlow(kltSample(1_000L, -46.2f)), r.recordKltFlow(kltSample(1_016L, -46.2f)), r.recordA11yScroll(a11ySample(1_024L, 240))))
            assertEquals("KLT120->KLT120->A11y240 must sum to -240px", -240f, total, 1f)
        }
        // 2. A11y(240) -> KLT(120) -> KLT(120)
        run {
            val r = MotionResolver(clock = { 1_000L })
            val total = sumPx(listOf(r.recordA11yScroll(a11ySample(1_000L, 240)), r.recordKltFlow(kltSample(1_016L, -46.2f)), r.recordKltFlow(kltSample(1_032L, -46.2f))))
            assertEquals("A11y240->KLT120->KLT120 must sum to -240px", -240f, total, 1f)
        }
        // 3. Interleaved: KLT(120) -> A11y(240) -> KLT(120)
        run {
            val r = MotionResolver(clock = { 1_000L })
            val total = sumPx(listOf(r.recordKltFlow(kltSample(1_000L, -46.2f)), r.recordA11yScroll(a11ySample(1_016L, 240)), r.recordKltFlow(kltSample(1_032L, -46.2f))))
            assertEquals("KLT120->A11y240->KLT120 must sum to -240px", -240f, total, 1f)
        }
        // 4. 3-frame split: KLT(80) -> KLT(80) -> KLT(80) -> A11y(240)
        run {
            val r = MotionResolver(clock = { 1_000L })
            val total = sumPx(listOf(r.recordKltFlow(kltSample(1_000L, -30.8f)), r.recordKltFlow(kltSample(1_016L, -30.8f)), r.recordKltFlow(kltSample(1_032L, -30.8f)), r.recordA11yScroll(a11ySample(1_040L, 240))))
            assertEquals("KLT80x3->A11y240 must sum to -240px", -240f, total, 1f)
        }
        // 5. Reversed timestamps: A11y(240)@1000 after KLT(120)@1032 + KLT(120)@1016
        run {
            val r = MotionResolver(clock = { 1_000L })
            val total = sumPx(listOf(r.recordKltFlow(kltSample(1_032L, -46.2f)), r.recordKltFlow(kltSample(1_016L, -46.2f)), r.recordA11yScroll(a11ySample(1_000L, 240))))
            assertEquals("Reversed timestamps KLT120+KLT120->A11y240 must sum to -240px", -240f, total, 1f)
        }
        // 6. Extra KLT frame preserved: KLT(120) -> KLT(120) -> KLT(120) -> A11y(240) = -360px
        run {
            val r = MotionResolver(clock = { 1_000L })
            val total = sumPx(listOf(r.recordKltFlow(kltSample(1_000L, -46.2f)), r.recordKltFlow(kltSample(1_016L, -46.2f)), r.recordKltFlow(kltSample(1_032L, -46.2f)), r.recordA11yScroll(a11ySample(1_040L, 240))))
            assertEquals("3xKLT120 + A11y240 must match 2 frames and preserve 3rd (-360px)", -360f, total, 1f)
        }
        // 7. Reversal disagreement: KLT(-120, -0.05) then A11y(+480, +0.20) -> diff 0.25 > 0.18 -> RequiresRescan
        run {
            val r = MotionResolver(clock = { 1_000L })
            r.recordKltFlow(kltSample(1_000L, -46.2f))
            val res = r.recordA11yScroll(a11ySample(1_016L, -480))
            assertTrue("Opposite-direction motion beyond threshold must require rescan, got $res", res is MotionResolver.MotionResolution.RequiresRescan)
        }
    }
}
