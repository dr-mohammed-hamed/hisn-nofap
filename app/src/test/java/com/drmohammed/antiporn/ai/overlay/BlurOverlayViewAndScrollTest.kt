package com.drmohammed.antiporn.ai.overlay

import android.content.Context
import android.content.ContextWrapper
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.WindowManager
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.WeakReference

class BlurOverlayViewAndScrollTest {

    private class TestOverlayScheduler : OverlayScheduler {
        val postedRunnables = mutableListOf<Runnable>()
        val delayedTasks = mutableListOf<DelayedTask>()
        var cancelledCallbacksCount = 0

        data class DelayedTask(val runnable: Runnable, val delayMs: Long)

        override fun post(runnable: Runnable) {
            postedRunnables.add(runnable)
            runnable.run()
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayedTasks.add(DelayedTask(runnable, delayMs))
        }

        override fun removeCallbacks(runnable: Runnable) {
            val removed = delayedTasks.removeAll { it.runnable == runnable }
            if (removed) {
                cancelledCallbacksCount++
            }
        }
    }

    private class DeferredFifoOverlayScheduler : OverlayScheduler {
        val postedQueue = ArrayDeque<Runnable>()
        val delayedTasks = mutableListOf<Runnable>()

        override fun post(runnable: Runnable) {
            postedQueue.addLast(runnable)
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayedTasks.add(runnable)
        }

        override fun removeCallbacks(runnable: Runnable) {
            delayedTasks.remove(runnable)
        }

        fun drainPosted() {
            while (postedQueue.isNotEmpty()) {
                postedQueue.removeFirst().run()
            }
        }
    }

    private fun createRect(l: Float, t: Float, r: Float, b: Float): RectF = RectF().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private val stubContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    // =========================================================================
    // 4. اختبارات معلمات النافذة والأعلام الإلزامية (LayoutParams & Flags Tests)
    // =========================================================================

    @Test
    fun testLayoutParams_mandatoryFlagsVerification() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        val params = manager.createLayoutParams()

        // الأعلام الإلزامية
        val flags = params.flags
        assertTrue("Must have FLAG_NOT_FOCUSABLE", (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
        assertTrue("Must have FLAG_NOT_TOUCHABLE", (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
        assertTrue("Must have FLAG_LAYOUT_IN_SCREEN", (flags and WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN) != 0)
        assertTrue("Must have FLAG_LAYOUT_NO_LIMITS", (flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) != 0)
        assertFalse("Must NOT have FLAG_SECURE to avoid blacking out MediaProjection", (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        assertTrue("Must have FLAG_HARDWARE_ACCELERATED", (flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) != 0)

        // التنسيق والأبعاد
        assertEquals(PixelFormat.TRANSLUCENT, params.format)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, params.width)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, params.height)

        // نمط النافذة TYPE_APPLICATION_OVERLAY
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, params.type)
        }

        // إعدادات تجنب إزاحة شريط الحالة / شريط التنقل
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            assertEquals(0, params.fitInsetsTypes)
            assertEquals(0, params.fitInsetsSides)
        }
    }

    // =========================================================================
    // 5. اختبارات دورة الحياة الآمنة والتحصين (Lifecycle & Hardening Tests)
    // =========================================================================

    @Test
    fun testCanDrawOverlays_respectsPermissionChecker() {
        val scheduler = TestOverlayScheduler()
        var permissionGranted = false

        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { permissionGranted }
        )

        assertFalse(manager.canDrawOverlays(stubContext))
        assertFalse(manager.attachOverlay()) // لا يجب أن ترتبط بدون إذن

        permissionGranted = true
        assertTrue(manager.canDrawOverlays(stubContext))
    }

    @Test
    fun testLifecycle_safeDestroyAndClose() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        manager.updateRegions(listOf(createRect(10f, 20f, 100f, 200f)))
        assertTrue(manager.hasActiveRegions)

        manager.destroy()

        assertTrue(manager.isClosed)
        assertFalse(manager.hasActiveRegions)
        assertTrue(manager.getActiveRegions().isEmpty())

        // لا يجب أن تقبل تحديثات بعد الإغلاق
        manager.updateRegions(listOf(createRect(50f, 50f, 80f, 80f)))
        assertFalse(manager.hasActiveRegions)
    }

    @Test
    fun testLifecycle_detachWhenNotAttached_doesNotThrow() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        // استدعاء detachOverlay وهي غير مربوطة لا يجب أن يرمي أي خطأ
        manager.detachOverlay()
        assertFalse(manager.isAttached)
    }

    @Test
    fun testCalculateRectIoU() {
        // متطابقان: IoU = 1.0
        val a = createRect(0f, 0f, 100f, 100f)
        val b = createRect(0f, 0f, 100f, 100f)
        assertEquals(1.0f, ScreenBlurOverlayManager.calculateRectIoU(a, b), 0.0001f)

        // متباعدان تماماً: IoU = 0.0
        val c = createRect(200f, 200f, 300f, 300f)
        assertEquals(0.0f, ScreenBlurOverlayManager.calculateRectIoU(a, c), 0.0001f)

        // تداخل 50% أفقياً: interArea = 50 * 100 = 5000, unionArea = 10000 + 10000 - 5000 = 15000 -> IoU = 1/3
        val d = createRect(50f, 0f, 150f, 100f)
        assertEquals(1f / 3f, ScreenBlurOverlayManager.calculateRectIoU(a, d), 0.001f)
    }

    @Test
    fun testEmaSmoothing_smoothsJitteringBoxes() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        // الإطار الأول: صندوق أولي
        manager.updateRegions(listOf(createRect(100f, 200f, 300f, 800f)))
        val first = manager.getActiveRegions()[0]
        assertEquals(100f, first.left, 0.001f)
        assertEquals(200f, first.top, 0.001f)
        assertEquals(300f, first.right, 0.001f)
        assertEquals(800f, first.bottom, 0.001f)

        // الإطار الثاني: اهتزاز بسيط (مثلاً قفزة 50 بكسل في القاع و 20 في اليمين)
        // newBox: L:100, T:200, R:320, B:850
        // التنعيم الأحادي الخفيف: alpha = 0.85f
        // smoothedRight = 300 + 0.85 * (320 - 300) = 317
        // smoothedBottom = 800 + 0.85 * (850 - 800) = 842.5
        manager.updateRegions(listOf(createRect(100f, 200f, 320f, 850f)))
        val smoothed = manager.getActiveRegions()[0]
        assertEquals(100f, smoothed.left, 0.01f)
        assertEquals(200f, smoothed.top, 0.01f)
        assertEquals(317f, smoothed.right, 0.01f)
        assertEquals(842.5f, smoothed.bottom, 0.01f)
    }

    @Test
    fun testEmaSmoothing_disjointBoxSnapsImmediately() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        // صندوق في أعلى الشاشة
        manager.updateRegions(listOf(createRect(0f, 0f, 100f, 100f)))

        // صندوق جديد تماماً في أسفل الشاشة (لا يوجد تداخل، IoU < 0.25)
        manager.updateRegions(listOf(createRect(500f, 800f, 600f, 900f)))
        val current = manager.getActiveRegions()[0]

        // يجب أن يظهر الصندوق الجديد فوراً بكامل أبعاده دون تنعيم بطيء
        assertEquals(500f, current.left, 0.001f)
        assertEquals(800f, current.top, 0.001f)
        assertEquals(600f, current.right, 0.001f)
        assertEquals(900f, current.bottom, 0.001f)
    }

    // =========================================================================
    // 7. اختبارات سد الثغرات (Dead Window & Solid Alpha 1.0f Tests - P0)
    // =========================================================================

    @Test
    fun testLayoutParams_solidAlpha_alwaysOnePointZero() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        val a11yParams = manager.createLayoutParams(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        assertEquals("Accessibility overlay must have solid alpha 1.0f", 1.0f, a11yParams.alpha, 0.001f)

        val appParams = manager.createLayoutParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        assertEquals("Application overlay must have solid alpha 1.0f to eliminate transparency leak", 1.0f, appParams.alpha, 0.001f)
    }

    @Test
    fun testDetachOverlay_resetsAttachedStateAndNullsViews() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        val attachField = ScreenBlurOverlayManager::class.java.getDeclaredField("isAttached")
        attachField.isAccessible = true
        attachField.set(manager, true)

        assertTrue("isAttached must be true initially for test", manager.isAttached)

        manager.detachOverlay()
        assertFalse("isAttached must be false after detachOverlay", manager.isAttached)
    }

    @Test
    fun testOnServiceDetached_whenWeakRefCollected_stillDetachesDeadOverlay() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        val attachField = ScreenBlurOverlayManager::class.java.getDeclaredField("isAttached")
        attachField.isAccessible = true
        attachField.set(manager, true)

        val typeField = ScreenBlurOverlayManager::class.java.getDeclaredField("currentAttachedType")
        typeField.isAccessible = true
        typeField.set(manager, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)

        val refField = ScreenBlurOverlayManager::class.java.getDeclaredField("attachedA11yServiceRef")
        refField.isAccessible = true
        refField.set(manager, WeakReference<HisnAccessibilityService>(null))

        val service = HisnAccessibilityService()
        manager.onServiceDetached(service)

        assertFalse("Overlay must be detached even if weak reference was GC-collected", manager.isAttached)
    }

    @Test
    fun testDismissFast_invalidatesPreviouslyQueuedUpdateRegions() {
        val scheduler = DeferredFifoOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        )

        // Worker queues a pre-scroll update
        manager.updateRegions(listOf(createRect(10f, 20f, 200f, 300f)))
        assertEquals(1, scheduler.postedQueue.size)

        // Scroll dismisses immediately before queued update runs
        manager.dismissFast()
        scheduler.drainPosted()

        assertFalse("Stale pre-scroll update must NOT resurrect blur after dismissFast", manager.hasActiveRegions)
        assertTrue(manager.getActiveRegions().isEmpty())
    }

    @Test
    fun testRetainActiveRegions_queuedBehindEmptyUpdateDoesNotCancelClear() {
        val scheduler = DeferredFifoOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        ).apply { isKltTrackingActive = true }

        // Establish active overlay
        manager.updateRegions(listOf(createRect(10f, 20f, 200f, 300f)))
        scheduler.drainPosted()
        assertTrue(manager.hasActiveRegions)

        // Worker queues empty update AND immediately calls retainActiveRegions() before Main drains queue
        manager.updateRegions(emptyList())
        manager.retainActiveRegions()
        scheduler.drainPosted()

        assertTrue("isPendingClear must stay true", manager.isPendingClear)
        assertFalse("isStaticLatch must NOT activate behind pending empty update", manager.isStaticLatch)
        assertEquals("clearRunnable must remain scheduled (no permanent ghost box)", 1, scheduler.delayedTasks.size)
    }

    @Test
    fun testRefreshPersistenceTimer_renewsStandaloneTimerWithoutRedraw() {
        val scheduler = DeferredFifoOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            persistenceMs = 1800L,
            canDrawOverlaysChecker = { false }
        ).apply { isKltTrackingActive = false }

        manager.updateRegions(listOf(createRect(10f, 20f, 200f, 300f)))
        scheduler.drainPosted()
        assertEquals(1, scheduler.delayedTasks.size)

        // Simulate clearing old timer check and calling refreshPersistenceTimer()
        scheduler.delayedTasks.clear()
        manager.refreshPersistenceTimer()
        scheduler.drainPosted()

        assertEquals("refreshPersistenceTimer must re-arm standalone clearRunnable", 1, scheduler.delayedTasks.size)
        assertTrue(manager.hasActiveRegions)
    }

    @Test
    fun testTranslateRegionsInBounds_translatesInsideContainerAndRemovesExited() {
        val scheduler = DeferredFifoOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            persistenceMs = 650L,
            canDrawOverlaysChecker = { false }
        ).apply { isKltTrackingActive = false }

        val feedBox = createRect(100f, 300f, 300f, 500f)
        val stickyHeaderBox = createRect(100f, 20f, 300f, 120f)
        val scrollContainer = Rect().apply {
            left = 0
            top = 200
            right = 720
            bottom = 1200
        }

        manager.updateRegions(listOf(feedBox, stickyHeaderBox))
        scheduler.drainPosted()
        assertEquals(2, manager.getActiveRegions().size)

        // Scroll up by 120px inside scrollContainer -> feedBox moves to [180..380] clamped at top=200 -> [200..380]
        manager.translateRegionsInBounds(dx = 0f, dy = -120f, clipBounds = scrollContainer)
        scheduler.drainPosted()

        val afterSmallScroll = manager.getActiveRegions()
        assertEquals(2, afterSmallScroll.size)
        assertEquals(200f, afterSmallScroll[0].top, 0.01f)
        assertEquals(380f, afterSmallScroll[0].bottom, 0.01f)
        // Sticky header outside scrollContainer stays untouched
        assertEquals(20f, afterSmallScroll[1].top, 0.01f)
        assertEquals(120f, afterSmallScroll[1].bottom, 0.01f)

        // Scroll up another 300px -> feedBox exits scrollContainer completely and is removed
        manager.translateRegionsInBounds(dx = 0f, dy = -300f, clipBounds = scrollContainer)
        scheduler.drainPosted()
        val afterExit = manager.getActiveRegions()
        assertEquals(1, afterExit.size)
        assertEquals(20f, afterExit[0].top, 0.01f)
    }

    @Test
    fun testStaleClearTaskToken_doesNotClearNewerRegions() {
        val scheduler = DeferredFifoOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            persistenceMs = 650L,
            canDrawOverlaysChecker = { false }
        ).apply { isKltTrackingActive = false }

        manager.updateRegions(listOf(createRect(10f, 10f, 100f, 100f)))
        scheduler.drainPosted()
        val staleTask = scheduler.delayedTasks.single()

        // New update replaces timer token
        manager.updateRegions(listOf(createRect(20f, 20f, 120f, 120f)))
        scheduler.drainPosted()

        // Even if the stale task had already been dequeued and runs now, token mismatch ignores it!
        staleTask.run()
        assertTrue("Stale timer task must NOT clear newer regions", manager.hasActiveRegions)
        assertEquals(1, manager.getActiveRegions().size)
    }

    @Test
    fun testBlurOverlayView_emptySnapshot_triggersDrawCommittedWithEmptyList() {
        var pendingCommit = true
        var lastVisible: Boolean? = null
        var callbackCount = 0
        var lastSeq = -1L
        var lastSceneGen = -1L
        var lastDrawnAt = -1L
        var lastRegions: List<RectF>? = null

        BlurOverlayView.commitSnapshotState(
            hasAny = false,
            renderSeq = 42L,
            sceneGenerationId = 9L,
            nowMs = 1234L,
            setPendingDrawCommit = { pendingCommit = it },
            setVisibleAndInvalidate = { lastVisible = it },
            onDrawCommitted = { seq, sceneGen, drawnAt, regions ->
                callbackCount++
                lastSeq = seq
                lastSceneGen = sceneGen
                lastDrawnAt = drawnAt
                lastRegions = regions
            }
        )

        assertFalse("Empty snapshot must clear pendingDrawCommit", pendingCommit)
        assertEquals("Empty snapshot must hide view", false, lastVisible)
        assertEquals("Empty snapshot MUST invoke onDrawCommitted directly even when GONE", 1, callbackCount)
        assertEquals(42L, lastSeq)
        assertEquals(9L, lastSceneGen)
        assertEquals(1234L, lastDrawnAt)
        assertTrue(lastRegions?.isEmpty() == true)

        // Non-empty snapshot waits for onDraw() commit instead of notifying immediately.
        BlurOverlayView.commitSnapshotState(
            hasAny = true,
            renderSeq = 43L,
            sceneGenerationId = 9L,
            nowMs = 1300L,
            setPendingDrawCommit = { pendingCommit = it },
            setVisibleAndInvalidate = { lastVisible = it },
            onDrawCommitted = { _, _, _, _ -> callbackCount++ }
        )
        assertTrue(pendingCommit)
        assertEquals(true, lastVisible)
        assertEquals(1, callbackCount)
    }

    @Test
    fun testHasActiveOverlayAndDestroy_clearsCurtainAndMasks() {
        val scheduler = TestOverlayScheduler()
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false },
            screenSizeProvider = { 1000 to 2000 }
        )

        manager.applyRenderSnapshot(
            OverlayRenderSnapshot(
                renderSeq = 1L,
                sceneGenerationId = 3L,
                boxRegions = emptyList(),
                curtainRegions = listOf(createRect(0f, 0f, 1000f, 2000f))
            )
        )
        manager.handleViewDrawCommitted(1L, 3L, 100L, listOf(createRect(0f, 0f, 1000f, 2000f)))

        assertFalse(manager.hasActiveRegions)
        assertTrue("Curtain-only overlay must count as active overlay", manager.hasActiveOverlay)
        assertEquals(1, manager.getLastDrawnMasks().size)

        manager.destroy()
        assertFalse(manager.hasActiveOverlay)
        assertTrue(manager.getActiveCurtainRegions().isEmpty())
        assertTrue(manager.getLastDrawnMasks().isEmpty())
    }
}
