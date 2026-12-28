package com.drmohammed.antiporn.ai.overlay

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import timber.log.Timber

/**
 * Immutable render payload submitted to [ScreenBlurOverlayManager] for atomic single-draw swaps.
 */
data class OverlayRenderSnapshot(
    val renderSeq: Long,
    val sceneGenerationId: Long,
    val boxRegions: List<RectF>,
    val curtainRegions: List<RectF> = emptyList(),
    val isAtomicSwap: Boolean = false
)

/**
 * مدير التعتيم والتظليل الموضعي اللحظي لشاشة الهاتف (ScreenBlurOverlayManager).
 *
 * يقوم بإنشاء نافذة WindowManager عليا فوق جميع التطبيقات:
 * - يفضّل TYPE_ACCESSIBILITY_OVERLAY عند توفر خدمة الوصول (تعتيم 100% + تمرير لمس على أندرويد 12+).
 * - على أندرويد 12+ يرفض إرفاق TYPE_APPLICATION_OVERLAY معتم يحجب اللمس دون خفض العتامة سرًا.
 * - يدعم التبديل الذرّي في رسمة واحدة بين الستار الاحترازي والصناديق المؤكدة.
 */
class ScreenBlurOverlayManager(
    private val context: Context,
    private val windowManager: WindowManager? = null,
    handler: Handler? = null,
    scheduler: OverlayScheduler? = null,
    val persistenceMs: Long = DEFAULT_PERSISTENCE_MS,
    private val canDrawOverlaysChecker: ((Context) -> Boolean)? = null,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val a11yServiceProvider: () -> HisnAccessibilityService? = { HisnAccessibilityService.instance },
    private val screenSizeProvider: (() -> Pair<Int, Int>)? = null
) : AutoCloseable {

    constructor(context: Context) : this(context, null, null, null, DEFAULT_PERSISTENCE_MS, null)

    private val lock = Any()
    private val activeRegions = mutableListOf<RectF>()
    private val activeCurtainRegions = mutableListOf<RectF>()
    private val preallocatedMapped = ArrayList<RectF>(32)
    private val clearGeneration = AtomicLong(0L)
    private val persistenceToken = AtomicLong(0L)
    private val renderSeqCounter = AtomicLong(0L)
    private val activeSceneGenerationId = AtomicLong(0L)
    private val lastAppliedRenderSeq = AtomicLong(0L)

    @Volatile
    var lastDrawnRenderSeq: Long = 0L
        private set

    @Volatile
    private var lastDrawnNormalizedMasks: List<RectF> = emptyList()

    @Volatile
    var lastFallbackReason: AiProtectionFallbackReason = AiProtectionFallbackReason.NONE
        private set

    var onOverlayAvailabilityChanged: ((isAvailable: Boolean, reason: AiProtectionFallbackReason) -> Unit)? = null

    var onDrawCommittedListener: ((renderSeq: Long, sceneGenerationId: Long, drawnAtMs: Long, normalizedMasks: List<RectF>) -> Unit)? = null

    @Volatile
    private var activeClearRunnable: Runnable? = null

    private inner class ClearTaskRunnable(
        private val expectedToken: Long
    ) : Runnable {
        override fun run() {
            if (isStaticLatch || expectedToken != persistenceToken.get()) {
                return
            }
            executeClearOnExpiry()
        }
    }

    private var activeWm: WindowManager? = null
    private var currentAttachedType: Int = 0
    private var attachedA11yServiceRef: WeakReference<HisnAccessibilityService>? = null
    private var currentLayoutParams: WindowManager.LayoutParams? = null

    init {
        registerActiveManager(this)
    }

    private val wmInstance: WindowManager? by lazy {
        windowManager ?: (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
    }

    private val overlayScheduler: OverlayScheduler by lazy {
        when {
            scheduler != null -> scheduler
            handler != null -> HandlerOverlayScheduler(handler)
            else -> HandlerOverlayScheduler(Handler(Looper.getMainLooper()))
        }
    }

    @VisibleForTesting
    internal var overlayView: BlurOverlayView? = null

    @Volatile
    var isAttached: Boolean = false
        private set

    @Volatile
    var isAttachFailedPendingRetry: Boolean = false
        private set

    private var attachRetryCount: Int = 0
    private var attachRetryRunnable: Runnable? = null

    private fun cancelAttachRetry() {
        attachRetryRunnable?.let { overlayScheduler.removeCallbacks(it) }
        attachRetryRunnable = null
        attachRetryCount = 0
    }

    private fun scheduleAttachRetryIfAllowed(expectedGen: Long, expectedSceneGen: Long) {
        if (isClosed || attachRetryCount >= MAX_ATTACH_RETRIES) return
        if (attachRetryRunnable != null) return
        // Only retry transient WindowManager addView failures, never permanent permission/API restrictions.
        if (lastFallbackReason == AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED) return
        if (a11yServiceProvider() == null && !canDrawOverlays(context)) return
        attachRetryCount++
        val retry = Runnable {
            attachRetryRunnable = null
            if (isClosed || expectedGen != clearGeneration.get() || expectedSceneGen != activeSceneGenerationId.get()) {
                return@Runnable
            }
            val (boxes, curtains) = synchronized(lock) {
                activeRegions.map { copyRect(it) } to activeCurtainRegions.map { copyRect(it) }
            }
            if (boxes.isEmpty() && curtains.isEmpty()) return@Runnable
            if (ensureAttachedForCurrentCapabilities()) {
                isAttachFailedPendingRetry = false
                attachRetryCount = 0
                renderSnapshotToOverlayView(
                    regionsSnapshot = boxes,
                    curtainSnapshot = curtains,
                    renderSeq = renderSeqCounter.incrementAndGet(),
                    sceneGenerationId = expectedSceneGen
                )
            }
        }
        attachRetryRunnable = retry
        overlayScheduler.postDelayed(retry, ATTACH_RETRY_DELAY_MS)
    }

    @Volatile
    var isClosed: Boolean = false
        private set

    @Volatile
    var isStaticLatch: Boolean = false
        private set

    @Volatile
    var isPendingClear: Boolean = false
        private set

    @Volatile
    var isKltTrackingActive: Boolean = false

    var onRegionsCleared: (() -> Unit)? = null

    private fun executeClearOnExpiry() {
        isPendingClear = false
        synchronized(lock) {
            activeRegions.clear()
            activeCurtainRegions.clear()
        }
        lastDrawnNormalizedMasks = emptyList()
        overlayView?.clearRegions()
        onRegionsCleared?.invoke()
        if (currentAttachedType != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            detachOverlay()
        }
    }

    private fun scheduleClearRunnable(delayMs: Long = persistenceMs) {
        activeClearRunnable?.let { overlayScheduler.removeCallbacks(it) }
        val token = persistenceToken.incrementAndGet()
        val task = ClearTaskRunnable(token)
        activeClearRunnable = task
        overlayScheduler.postDelayed(task, delayMs)
    }

    private fun cancelPendingClearRunnable() {
        persistenceToken.incrementAndGet()
        activeClearRunnable?.let { overlayScheduler.removeCallbacks(it) }
        activeClearRunnable = null
    }

    companion object {
        internal const val TAG = "ScreenBlurOverlay"

        /** مدة الثبات الافتراضية لمنع الرمشة (400 مللي ثانية) */
        const val DEFAULT_PERSISTENCE_MS = 400L
        internal const val MAX_ATTACH_RETRIES = 2
        internal const val ATTACH_RETRY_DELAY_MS = 120L

        /** لوحة بطاقة الحماية المعتمة بالكامل (100% Opaque Privacy Shield, alpha = 0xFF) */
        internal const val COLOR_OVERLAY_FILL = 0xFF1C2029.toInt()
        internal const val COLOR_OVERLAY_GRADIENT_TOP = 0xFF232834.toInt()
        internal const val COLOR_OVERLAY_GRADIENT_BOTTOM = 0xFF161922.toInt()
        internal const val COLOR_OVERLAY_STROKE = 0x664D5870.toInt()
        internal const val COLOR_OVERLAY_GLYPH = 0x599BA8C2.toInt()

        internal const val FALLBACK_SCREEN_WIDTH_PX = 1080
        internal const val FALLBACK_SCREEN_HEIGHT_PX = 2400

        /** الحد الأقصى لنصف قطر تدوير الأركان المتكيف بالـ DP */
        internal const val DEFAULT_CORNER_RADIUS_DP = 14f

        /** سُمك الإطار الناعم بالـ DP */
        internal const val DEFAULT_STROKE_WIDTH_DP = 1f

        /** الحد الأدنى لأبعاد الصندوق لإظهار أيقونة الدرع بالـ DP */
        internal const val MIN_GLYPH_BOX_DP = 72f

        /** معامل التنعيم الأحادي الخفيف لمنع التراكم المزدوج */
        internal const val SINGLE_STAGE_EMA_ALPHA = 0.85f

        /**
         * الأعلام الإلزامية لنافذة التعتيم:
         * - FLAG_NOT_FOCUSABLE: عدم سلب التركيز من لوحة المفاتيح أو التطبيقات.
         * - FLAG_NOT_TOUCHABLE: تمرير كافة اللمسات والنقرات بسلاسة 100% للتطبيق أسفله.
         * - FLAG_LAYOUT_IN_SCREEN: التمدد على كامل مساحة الشاشة شاملاً أشرطة النظام.
         * - FLAG_LAYOUT_INSET_DECOR: ضمان تطابق الإحداثيات مع هوامش النظام.
         * - FLAG_LAYOUT_NO_LIMITS: التمدد بحرية وتجاوز حدود الشاشة.
         * - تم استبعاد FLAG_SECURE: لمنع SurfaceFlinger من تسويد شاشة العرض الافتراضية الخاصة بـ MediaProjection.
         * - FLAG_HARDWARE_ACCELERATED: تسريع العتاد بـ GPU لرسم المستطيلات بمعدل 60/120 إطار/ثانية.
         */
        @Suppress("DEPRECATION")
        val MANDATORY_FLAGS: Int =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        /**
         * تحويل إحداثيات الصندوق إلى أبعاد الشاشة بدقة مع معالجة الإحداثيات النسبية
         * والمصفوفية (320x320) وتطويق الإحداثيات (Clamping) ضمن أبعاد الشاشة.
         */
        fun mapBoundingBox(
            box: RectF,
            targetWidth: Int,
            targetHeight: Int,
            sourceWidth: Int = 320,
            sourceHeight: Int = 320,
            outRect: RectF = RectF()
        ): RectF = OverlayRegionMathHelper.mapBoundingBox(
            box, targetWidth, targetHeight, sourceWidth, sourceHeight, outRect
        )

        /**
         * حساب نسبة التقاطع إلى الاتحاد (IoU) بين مستطيلين لتتبع الصناديق عبر الإطارات.
         */
        fun calculateRectIoU(a: RectF, b: RectF): Float = OverlayRegionMathHelper.calculateRectIoU(a, b)

        private fun copyRect(l: Float, t: Float, r: Float, b: Float): RectF = OverlayRegionMathHelper.copyRect(l, t, r, b)

        private fun copyRect(src: RectF): RectF = OverlayRegionMathHelper.copyRect(src)

        private fun resolveDesiredWindowType(
            a11y: HisnAccessibilityService?,
            sdkInt: Int = Build.VERSION.SDK_INT
        ): Int = OverlayWindowHelper.resolveDesiredWindowType(a11y, sdkInt)

        private fun logI(tag: String, msg: String) {
            try { Timber.tag(tag).i(msg) } catch (_: Throwable) {}
        }

        private fun logW(tag: String, msg: String, tr: Throwable? = null) {
            try { if (tr != null) Timber.tag(tag).w(tr, msg) else Timber.tag(tag).w(msg) } catch (_: Throwable) {}
        }

        private fun logE(tag: String, msg: String, tr: Throwable? = null) {
            try { if (tr != null) Timber.tag(tag).e(tr, msg) else Timber.tag(tag).e(msg) } catch (_: Throwable) {}
        }

        private val activeManagers = java.util.concurrent.CopyOnWriteArrayList<WeakReference<ScreenBlurOverlayManager>>()

        fun registerActiveManager(manager: ScreenBlurOverlayManager) {
            activeManagers.add(WeakReference(manager))
        }

        fun unregisterActiveManager(manager: ScreenBlurOverlayManager) {
            activeManagers.removeAll { it.get() == null || it.get() === manager }
        }

        /**
         * إشعار عند فك ارتباط أو تدمير خدمة الوصول لفصل النوافذ القديمة فوراً وسد ثغرة النافذة الميتة.
         */
        fun notifyServiceDestroyed(service: HisnAccessibilityService) {
            for (ref in activeManagers) {
                ref.get()?.onServiceDetached(service)
            }
        }

        /**
         * إخفاء وفصل كافة نوافذ التعتيم العائمة فوراً عند تشغيل التطبيقات البنكية (مثل إنستاباي)
         * لمنع اعتراض البنك لنوافذ الـ Overlay وحظر اللمس (Anti-Tapjacking).
         */
        fun dismissAllOverlaysForBanking() {
            for (ref in activeManagers) {
                val manager = ref.get() ?: continue
                manager.postToMainThread {
                    manager.detachOverlay()
                }
            }
        }
    }

    /**
     * يُستدعى عند تدمير أو فك ارتباط خدمة الوصول المرتبطة بالنافذة.
     */
    fun onServiceDetached(service: HisnAccessibilityService) {
        postToMainThread {
            val attached = attachedA11yServiceRef?.get()
            if (attached === service || (attached == null && currentAttachedType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)) {
                logI(TAG, "Attached A11y service detached/destroyed; detaching overlay window to prevent dead window.")
                detachOverlay()
            }
        }
    }

    fun nextRenderSeq(): Long = renderSeqCounter.incrementAndGet()

    /**
     * Advances the manager's scene generation ID and atomically resets [lastAppliedRenderSeq]
     * so any previously queued draw runnables targeting older scenes are rejected.
     */
    fun advanceSceneGeneration(newSceneGenerationId: Long) {
        synchronized(lock) {
            val current = activeSceneGenerationId.get()
            if (newSceneGenerationId <= current) return
            activeSceneGenerationId.set(newSceneGenerationId)
            lastAppliedRenderSeq.set(0L)
        }
        cancelAttachRetry()
    }

    fun getActiveSceneGenerationId(): Long = activeSceneGenerationId.get()

    fun getLastDrawnMasks(): List<RectF> = lastDrawnNormalizedMasks.map { copyRect(it) }

    fun getActiveCurtainRegions(): List<RectF> = synchronized(lock) {
        activeCurtainRegions.map { copyRect(it) }
    }

    fun isOpaqueApplicationOverlayTouchRestricted(): Boolean =
        a11yServiceProvider() == null && sdkIntProvider() >= Build.VERSION_CODES.S

    private fun resolveScreenBoundsPx(): Pair<Int, Int> =
        OverlayWindowHelper.resolveScreenBoundsPx(context, screenSizeProvider)

    /**
     * Applies an immutable [OverlayRenderSnapshot] atomically on the Main Thread.
     * Checks both [OverlayRenderSnapshot.sceneGenerationId] and [OverlayRenderSnapshot.renderSeq]
     * at dispatch AND inside the Main Thread runnable so stale queued updates never paint or wipe newer scenes.
     */
    fun applyRenderSnapshot(snapshot: OverlayRenderSnapshot) {
        if (isClosed) return
        val acceptedAtDispatch = synchronized(lock) {
            val currentScene = activeSceneGenerationId.get()
            when {
                snapshot.sceneGenerationId < currentScene -> false
                snapshot.sceneGenerationId == currentScene && snapshot.renderSeq < lastAppliedRenderSeq.get() -> false
                else -> true
            }
        }
        if (!acceptedAtDispatch) return
        val gen = clearGeneration.get()
        postToMainThread {
            if (isClosed || gen != clearGeneration.get()) return@postToMainThread
            val shouldApply = synchronized(lock) {
                val activeScene = activeSceneGenerationId.get()
                when {
                    snapshot.sceneGenerationId < activeScene -> false
                    snapshot.sceneGenerationId == activeScene && snapshot.renderSeq < lastAppliedRenderSeq.get() -> false
                    snapshot.sceneGenerationId > activeScene -> {
                        activeSceneGenerationId.set(snapshot.sceneGenerationId)
                        lastAppliedRenderSeq.set(snapshot.renderSeq)
                        true
                    }
                    else -> {
                        if (snapshot.renderSeq > lastAppliedRenderSeq.get()) {
                            lastAppliedRenderSeq.set(snapshot.renderSeq)
                        }
                        true
                    }
                }
            }
            if (!shouldApply) return@postToMainThread
            applyRenderSnapshotInternal(snapshot)
        }
    }

    @MainThread
    private fun applyRenderSnapshotInternal(snapshot: OverlayRenderSnapshot) {
        val validBoxes = snapshot.boxRegions.filter { isValidRect(it) }.map { copyRect(it) }
        val validCurtains = snapshot.curtainRegions.filter { isValidRect(it) }.map { copyRect(it) }

        if (validBoxes.isEmpty() && validCurtains.isEmpty()) {
            synchronized(lock) {
                activeRegions.clear()
                activeCurtainRegions.clear()
            }
            isStaticLatch = false
            isPendingClear = false
            cancelPendingClearRunnable()
            lastDrawnNormalizedMasks = emptyList()
            overlayView?.clearRegions()
            onRegionsCleared?.invoke()
            if (currentAttachedType != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
                detachOverlay()
            }
            return
        }

        isStaticLatch = false
        isPendingClear = false
        synchronized(lock) {
            activeRegions.clear()
            activeRegions.addAll(validBoxes)
            activeCurtainRegions.clear()
            activeCurtainRegions.addAll(validCurtains)
        }
        cancelPendingClearRunnable()
        if (!isKltTrackingActive && validCurtains.isEmpty()) {
            scheduleClearRunnable(persistenceMs)
        }

        if (!ensureAttachedForCurrentCapabilities()) {
            isAttachFailedPendingRetry = true
            scheduleAttachRetryIfAllowed(clearGeneration.get(), snapshot.sceneGenerationId)
            return
        }
        isAttachFailedPendingRetry = false
        attachRetryCount = 0
        renderSnapshotToOverlayView(
            regionsSnapshot = validBoxes,
            curtainSnapshot = validCurtains,
            renderSeq = snapshot.renderSeq,
            sceneGenerationId = snapshot.sceneGenerationId
        )
    }

    private fun isValidRect(r: RectF): Boolean = OverlayRegionMathHelper.isValidRect(r)

    /**
     * تحديث صناديق التعتيم النشطة.
     * يمكن استدعاؤها من أي خيط عمل (Background Worker Thread).
     *
     * آلية الثبات (Smoothing & Persistence):
     * - عند استلام قائمة غير فارغة: يتم تحديث الإحداثيات وإعادة جدولة مؤقت الإخفاء لمدة persistenceMs.
     * - عند استلام قائمة فارغة: لا يتم مسح الصناديق فوراً بل يُترك المؤقت ليكمل مدته لمنع الرمشة.
     */
    @JvmOverloads
    fun updateRegions(
        regions: List<RectF>,
        sceneGenerationId: Long = activeSceneGenerationId.get()
    ) {
        if (isClosed) return
        if (sceneGenerationId < activeSceneGenerationId.get()) return
        val gen = clearGeneration.get()
        val seq = renderSeqCounter.incrementAndGet()

        postToMainThread {
            if (gen != clearGeneration.get() || sceneGenerationId < activeSceneGenerationId.get()) return@postToMainThread
            updateRegionsInternal(regions, seq, sceneGenerationId)
        }
    }

    /**
     * تحديث صناديق التعتيم بعد تحويلها لأبعاد الشاشة المحددة (Zero-Allocation Hot Path).
     */
    @JvmOverloads
    fun updateRegionsMapped(
        rawRegions: List<RectF>,
        targetWidth: Int,
        targetHeight: Int,
        sourceWidth: Int = 320,
        sourceHeight: Int = 320,
        sceneGenerationId: Long = activeSceneGenerationId.get()
    ) {
        if (isClosed) return
        if (sceneGenerationId < activeSceneGenerationId.get()) return
        synchronized(lock) {
            while (preallocatedMapped.size < rawRegions.size) {
                preallocatedMapped.add(RectF())
            }
            val snapshot = ArrayList<RectF>(rawRegions.size)
            for (i in rawRegions.indices) {
                mapBoundingBox(rawRegions[i], targetWidth, targetHeight, sourceWidth, sourceHeight, preallocatedMapped[i])
                snapshot.add(copyRect(preallocatedMapped[i]))
            }
            updateRegions(snapshot, sceneGenerationId)
        }
    }

    /**
     * يترجم الصناديق النشطة داخل حاوية التمرير [clipBounds] بمقدار `(dx, dy)` على خيط الواجهة الرئيسي بمعدل 60Hz،
     * ويزيل أي صندوق يخرج كلياً من حدود الحاوية مع إعادة ضبط مؤقت الثبات.
     */
    @JvmOverloads
    fun translateRegionsInBounds(dx: Float, dy: Float, clipBounds: Rect? = null) {
        if (isClosed) return
        if (!dx.isFinite() || !dy.isFinite()) return
        if (dx == 0f && dy == 0f) return
        val gen = clearGeneration.get()
        postToMainThread {
            if (isClosed || gen != clearGeneration.get()) return@postToMainThread
            translateRegionsInBoundsInternal(dx, dy, clipBounds)
        }
    }

    @MainThread
    private fun translateRegionsInBoundsInternal(dx: Float, dy: Float, clipBounds: Rect?) {
        if (isClosed) return
        val (screenW, screenH) = resolveScreenBoundsPx()
        val regionsSnapshot: List<RectF>
        synchronized(lock) {
            if (activeRegions.isEmpty()) return
            regionsSnapshot = OverlayRegionMathHelper.translateRegionsInPlace(
                activeRegions = activeRegions,
                dx = dx,
                dy = dy,
                clipBounds = clipBounds,
                screenW = screenW,
                screenH = screenH
            )
        }

        if (regionsSnapshot.isEmpty()) {
            isStaticLatch = false
            isPendingClear = false
            cancelPendingClearRunnable()
            lastDrawnNormalizedMasks = emptyList()
            overlayView?.clearRegions()
            onRegionsCleared?.invoke()
            if (currentAttachedType != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
                detachOverlay()
            }
            return
        }

        isStaticLatch = false
        isPendingClear = false
        cancelPendingClearRunnable()
        if (!isKltTrackingActive) {
            scheduleClearRunnable(persistenceMs)
        }
        renderSnapshotToOverlayView(
            regionsSnapshot = regionsSnapshot,
            curtainSnapshot = getActiveCurtainRegions(),
            renderSeq = renderSeqCounter.incrementAndGet(),
            sceneGenerationId = activeSceneGenerationId.get()
        )
    }

    @MainThread
    private fun updateRegionsInternal(
        regions: List<RectF>,
        renderSeq: Long = renderSeqCounter.incrementAndGet(),
        sceneGenerationId: Long = activeSceneGenerationId.get()
    ) {
        if (isClosed) return

        val shouldApply = synchronized(lock) {
            val activeScene = activeSceneGenerationId.get()
            when {
                sceneGenerationId < activeScene -> false
                sceneGenerationId == activeScene && renderSeq < lastAppliedRenderSeq.get() -> false
                sceneGenerationId > activeScene -> {
                    activeSceneGenerationId.set(sceneGenerationId)
                    lastAppliedRenderSeq.set(renderSeq)
                    true
                }
                else -> {
                    if (renderSeq > lastAppliedRenderSeq.get()) {
                        lastAppliedRenderSeq.set(renderSeq)
                    }
                    true
                }
            }
        }
        if (!shouldApply) return

        // تصفية الصناديق السليمة فقط
        val validRegions = regions.filter { isValidRect(it) }

        if (validRegions.isEmpty()) {
            // فك القفل الثباتي وجدولة مؤقت الإزالة (persistenceMs) لمنع تعليق المربع (Ghost Box)
            isStaticLatch = false
            synchronized(lock) {
                if (activeRegions.isNotEmpty() || activeCurtainRegions.isNotEmpty()) {
                    isPendingClear = true
                    scheduleClearRunnable(persistenceMs)
                } else {
                    isPendingClear = false
                }
            }
            return
        }

        // إعادة ضبط القفل الثباتي وحالة الإزالة المعلقة عند استلام تحديث جديد حتى تتمكن آلية التثبيت من إدارته
        isStaticLatch = false
        isPendingClear = false

        val processedRegions: ArrayList<RectF>
        synchronized(lock) {
            processedRegions = OverlayRegionMathHelper.smoothRegionsWithEma(
                activeRegions = activeRegions,
                validRegions = validRegions,
                isKltTrackingActive = isKltTrackingActive,
                alpha = SINGLE_STAGE_EMA_ALPHA
            )
            activeRegions.clear()
            activeRegions.addAll(processedRegions)
        }

        // إلغاء مؤقت المسح طالما توجد مناطق تظليل نشطة معروضة
        cancelPendingClearRunnable()
        isPendingClear = false
        if (!isKltTrackingActive) {
            scheduleClearRunnable(persistenceMs)
        }

        if (!ensureAttachedForCurrentCapabilities()) {
            isAttachFailedPendingRetry = true
            scheduleAttachRetryIfAllowed(clearGeneration.get(), sceneGenerationId)
            return
        }
        isAttachFailedPendingRetry = false
        attachRetryCount = 0

        renderSnapshotToOverlayView(
            regionsSnapshot = processedRegions,
            curtainSnapshot = getActiveCurtainRegions(),
            renderSeq = renderSeq,
            sceneGenerationId = sceneGenerationId
        )
    }

    @MainThread
    private fun ensureAttachedForCurrentCapabilities(): Boolean {
        val a11y = a11yServiceProvider()
        val desiredType = resolveDesiredWindowType(a11y, sdkIntProvider())

        if (isAttached && currentAttachedType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            if (a11y == null || attachedA11yServiceRef?.get() !== a11y) {
                logW(TAG, "A11y service instance changed during update, detaching dead window")
                detachOverlay()
            }
        }

        return if (!isAttached || currentAttachedType != desiredType) {
            attachOverlay()
        } else {
            true
        }
    }

    @MainThread
    private fun renderSnapshotToOverlayView(
        regionsSnapshot: List<RectF>,
        curtainSnapshot: List<RectF> = emptyList(),
        renderSeq: Long = renderSeqCounter.get(),
        sceneGenerationId: Long = activeSceneGenerationId.get()
    ) {
        val view = overlayView ?: return
        view.compensateScreenOffset =
            (currentAttachedType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        // Always enforce solid 1.0f alpha — never reduce opacity secretly.
        currentLayoutParams?.alpha = 1.0f
        view.updateSnapshot(
            renderSeq = renderSeq,
            sceneGenerationId = sceneGenerationId,
            boxRegions = regionsSnapshot,
            curtainRects = curtainSnapshot
        )
    }

    /**
     * يجدد مؤقت الثبات (Standalone Persistence) عند تأكيد بقاء الصناديق في مكانها دون تغيير ملحوظ
     * حتى لا تنتهي صلاحية التعتيم كل 1.8 ثانية أثناء وجود حركة طفيفة في جزء آخر من الشاشة.
     */
    fun refreshPersistenceTimer() {
        if (isClosed || isKltTrackingActive) return
        val gen = clearGeneration.get()
        postToMainThread {
            if (isClosed || gen != clearGeneration.get() || isPendingClear) return@postToMainThread
            val hasRegions = synchronized(lock) { activeRegions.isNotEmpty() }
            if (hasRegions) {
                cancelPendingClearRunnable()
                if (!isStaticLatch) {
                    scheduleClearRunnable(persistenceMs)
                }
            }
        }
    }

    /**
     * تثبيت دائم للصناديق النشطة حالياً لمنع سقوطها أو وميضها طالما أن الشاشة ساكنة.
     * يلغي مؤقت الحذف ويقفل الحالة (Static Latch) بترتيب FIFO صارم على خيط الواجهة الرئيسي.
     */
    fun retainActiveRegions() {
        if (isClosed) return
        val gen = clearGeneration.get()
        postToMainThread {
            if (isClosed || gen != clearGeneration.get() || isPendingClear || isStaticLatch) {
                return@postToMainThread
            }
            val hasRegions = synchronized(lock) { activeRegions.isNotEmpty() }
            if (!hasRegions) return@postToMainThread
            isStaticLatch = true
            cancelPendingClearRunnable()
        }
    }

    /**
     * مسح فوري وسريع (<50ms) للصناديق النشطة عند اكتشاف مغادرة المحتوى بالتمرير السريع.
     * يمنع تعليق المربع الأسود فوق المحتوى البريء (Ghost Box).
     */
    fun dismissFast() {
        if (isClosed) return
        isStaticLatch = false
        isPendingClear = false
        clearImmediate()
    }

    /**
     * مسح فوري لجميع صناديق التعتيم دون انتظار المؤقت.
     */
    fun clearImmediate() {
        val gen = clearGeneration.incrementAndGet()
        isStaticLatch = false
        isPendingClear = false
        isAttachFailedPendingRetry = false
        cancelAttachRetry()
        synchronized(lock) {
            activeRegions.clear()
            activeCurtainRegions.clear()
        }
        lastDrawnNormalizedMasks = emptyList()
        postToMainThread {
            if (gen != clearGeneration.get()) return@postToMainThread
            if (synchronized(lock) { activeRegions.isNotEmpty() || activeCurtainRegions.isNotEmpty() }) {
                return@postToMainThread
            }
            cancelPendingClearRunnable()
            overlayView?.clearRegions()
            onRegionsCleared?.invoke()
            if (currentAttachedType != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
                detachOverlay()
            }
        }
    }

    /**
     * جلب نسخة غير قابلة للتعديل من الصناديق النشطة حالياً.
     */
    fun getActiveRegions(): List<RectF> {
        synchronized(lock) {
            return activeRegions.map { copyRect(it) }
        }
    }

    val hasActiveRegions: Boolean
        get() = synchronized(lock) { activeRegions.isNotEmpty() }

    val hasActiveOverlay: Boolean
        get() = synchronized(lock) { activeRegions.isNotEmpty() || activeCurtainRegions.isNotEmpty() }

    /**
     * التحقق من منح إذن نافذة النظام SYSTEM_ALERT_WINDOW ومحاولة منحها تلقائياً عبر Device Owner
     */
    fun canDrawOverlays(context: Context): Boolean =
        OverlayWindowHelper.canDrawOverlays(context, canDrawOverlaysChecker)

    /**
     * إنشاء معلمات النافذة القياسية LayoutParams
     */
    fun createLayoutParams(
        windowType: Int = resolveDesiredWindowType(a11yServiceProvider(), sdkIntProvider())
    ): WindowManager.LayoutParams = OverlayWindowHelper.createLayoutParams(
        windowType = windowType,
        sdkInt = sdkIntProvider(),
        mandatoryFlags = MANDATORY_FLAGS
    )

    /**
     * ربط الـ View بالـ WindowManager بأمان.
     * يدعم TYPE_ACCESSIBILITY_OVERLAY عبر سياق HisnAccessibilityService عندما تكون متصلة.
     */
    @MainThread
    fun attachOverlay(): Boolean {
        if (isClosed) return false

        val a11y = a11yServiceProvider()
        val desiredType = resolveDesiredWindowType(a11y, sdkIntProvider())

        if (isAttached) {
            if (currentAttachedType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
                val attachedA11y = attachedA11yServiceRef?.get()
                if (a11y != null && attachedA11y === a11y) {
                    return true
                }
                // تغيرت نسخة الخدمة (مثل بعد استعادة وضع التخفي البنكي) أو تم فك ارتباطها
                logW(TAG, "A11y instance changed (old=$attachedA11y, new=$a11y); detaching dead window")
                detachOverlay()
            } else if (currentAttachedType == desiredType) {
                return true
            } else {
                detachOverlay()
            }
        }

        // Android 12+ (API 31+): never silently drop alpha or attach an opaque TYPE_APPLICATION_OVERLAY
        // that blocks user touch passthrough. Require the supported TYPE_ACCESSIBILITY_OVERLAY path.
        if (desiredType != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY && isOpaqueApplicationOverlayTouchRestricted()) {
            logW(TAG, "Refusing opaque TYPE_APPLICATION_OVERLAY on API 31+ to preserve touch passthrough; Accessibility path required.")
            lastFallbackReason = AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED
            onOverlayAvailabilityChanged?.invoke(false, AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED)
            return false
        }

        if (a11y == null && !canDrawOverlays(context)) {
            logW(TAG, "Cannot attach overlay: Settings.canDrawOverlays is false and A11y not connected")
            lastFallbackReason = AiProtectionFallbackReason.OVERLAY_UNAVAILABLE
            onOverlayAvailabilityChanged?.invoke(false, AiProtectionFallbackReason.OVERLAY_UNAVAILABLE)
            return false
        }

        val targetContext = a11y ?: context
        val wm = (targetContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: wmInstance ?: run {
            logE(TAG, "Cannot attach overlay: WindowManager not available")
            lastFallbackReason = AiProtectionFallbackReason.OVERLAY_UNAVAILABLE
            onOverlayAvailabilityChanged?.invoke(false, AiProtectionFallbackReason.OVERLAY_UNAVAILABLE)
            return false
        }

        return try {
            val view = BlurOverlayView(targetContext).also { created ->
                created.onDrawCommitted = { renderSeq, sceneGenId, drawnAtMs, drawnPixelRegions ->
                    handleViewDrawCommitted(renderSeq, sceneGenId, drawnAtMs, drawnPixelRegions)
                }
                overlayView = created
            }
            val params = createLayoutParams(desiredType)
            wm.addView(view, params)
            activeWm = wm
            currentAttachedType = desiredType
            currentLayoutParams = params
            attachedA11yServiceRef = if (desiredType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY && a11y != null) {
                WeakReference(a11y)
            } else {
                null
            }
            isAttached = true
            lastFallbackReason = AiProtectionFallbackReason.NONE
            onOverlayAvailabilityChanged?.invoke(true, AiProtectionFallbackReason.NONE)
            logI(TAG, "ScreenBlurOverlay attached successfully with type: $desiredType (A11yActive=${a11y != null})")
            true
        } catch (e: Exception) {
            logE(TAG, "Failed to attach overlay view to WindowManager", e)
            lastFallbackReason = AiProtectionFallbackReason.OVERLAY_UNAVAILABLE
            onOverlayAvailabilityChanged?.invoke(false, AiProtectionFallbackReason.OVERLAY_UNAVAILABLE)
            resetAttachedState()
            false
        }
    }

    internal fun handleViewDrawCommitted(
        renderSeq: Long,
        sceneGenerationId: Long,
        drawnAtMs: Long,
        drawnPixelRegions: List<RectF>
    ) {
        lastDrawnRenderSeq = renderSeq
        val (sw, sh) = resolveScreenBoundsPx()
        val invW = if (sw > 0) 1f / sw.toFloat() else 0f
        val invH = if (sh > 0) 1f / sh.toFloat() else 0f
        val normalized = if (invW > 0f && invH > 0f) {
            drawnPixelRegions.map { r ->
                copyRect(
                    (r.left * invW).coerceIn(0f, 1f),
                    (r.top * invH).coerceIn(0f, 1f),
                    (r.right * invW).coerceIn(0f, 1f),
                    (r.bottom * invH).coerceIn(0f, 1f)
                )
            }
        } else {
            emptyList()
        }
        lastDrawnNormalizedMasks = normalized
        onDrawCommittedListener?.invoke(renderSeq, sceneGenerationId, drawnAtMs, normalized)
    }

    private fun resetAttachedState() {
        isAttached = false
        overlayView = null
        activeWm = null
        currentAttachedType = 0
        currentLayoutParams = null
        attachedA11yServiceRef = null
        lastDrawnNormalizedMasks = emptyList()
    }

    /**
     * إزالة الـ View من الـ WindowManager بأمان مع كتل try-catch محصنة.
     */
    @MainThread
    fun detachOverlay() {
        val currentLooper = try { Looper.myLooper() } catch (_: Throwable) { null }
        val mainLooper = try { Looper.getMainLooper() } catch (_: Throwable) { null }
        if (mainLooper != null && currentLooper != mainLooper) {
            overlayScheduler.post(Runnable { detachOverlayInternal() })
            return
        }
        detachOverlayInternal()
    }

    @MainThread
    private fun detachOverlayInternal() {
        cancelPendingClearRunnable()
        cancelAttachRetry()
        if (!isAttached && overlayView == null) return

        try {
            overlayView?.let { view ->
                (activeWm ?: wmInstance)?.removeView(view)
            }
        } catch (e: IllegalArgumentException) {
            logW(TAG, "Overlay view was not attached to WindowManager during detach", e)
        } catch (e: Exception) {
            logE(TAG, "Failed to remove overlay view from WindowManager", e)
        } finally {
            resetAttachedState()
        }
    }

    /**
     * إغلاق وتحرير كافة الموارد وإلغاء الاشتراكات بأمان.
     */
    fun destroy() {
        if (isClosed) return
        isClosed = true
        clearGeneration.incrementAndGet()
        unregisterActiveManager(this)
        isStaticLatch = false
        isPendingClear = false
        synchronized(lock) {
            activeRegions.clear()
            activeCurtainRegions.clear()
        }
        lastDrawnNormalizedMasks = emptyList()
        postToMainThread {
            cancelPendingClearRunnable()
            detachOverlay()
        }
    }

    override fun close() {
        destroy()
    }

    private fun postToMainThread(action: Runnable) {
        val currentLooper = try { Looper.myLooper() } catch (_: Throwable) { null }
        val mainLooper = try { Looper.getMainLooper() } catch (_: Throwable) { null }

        if (currentLooper != null && mainLooper != null && currentLooper == mainLooper) {
            action.run()
        } else {
            overlayScheduler.post(action)
        }
    }

    @VisibleForTesting
    internal fun triggerPersistenceExpiryForTesting() {
        isStaticLatch = false
        executeClearOnExpiry()
    }
}
