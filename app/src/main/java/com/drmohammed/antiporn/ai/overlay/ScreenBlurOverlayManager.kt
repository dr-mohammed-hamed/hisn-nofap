package com.drmohammed.antiporn.ai.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import timber.log.Timber

/**
 * مدير التعتيم والتظليل الموضعي اللحظي لشاشة الهاتف (ScreenBlurOverlayManager).
 *
 * يقوم بإنشاء نافذة WindowManager عليا فوق جميع التطبيقات بنمط TYPE_APPLICATION_OVERLAY
 * لرسم مستطيلات تظليل داكنة أنيقة ودائرية الأركان فوق المناطق المحددة (العورات/المخالفات).
 *
 * الميزات الجوهرية:
 * 1. عدم استخدام FLAG_SECURE لمنع قيام SurfaceFlinger بتسويد شاشة العرض الافتراضية لـ MediaProjection.
 * 2. عدم اعتراض لمسات ونقرات المستخدم عبر FLAG_NOT_TOUCHABLE بنسبة 100%.
 * 3. ثبات وتنعيم زمني (Smoothing & Persistence) مدته 400ms لتفادي التقطيع بين الإطارات.
 * 4. إدارة دورة حياة آمنة ومحصنة مع تحرير الموارد وتفادي أي استثناءات runtime.
 */
class ScreenBlurOverlayManager(
    private val context: Context,
    private val windowManager: WindowManager? = null,
    handler: Handler? = null,
    scheduler: OverlayScheduler? = null,
    val persistenceMs: Long = DEFAULT_PERSISTENCE_MS,
    private val canDrawOverlaysChecker: ((Context) -> Boolean)? = null
) : AutoCloseable {

    constructor(context: Context) : this(context, null, null, null, DEFAULT_PERSISTENCE_MS, null)

    private val lock = Any()
    private val activeRegions = mutableListOf<RectF>()
    private val preallocatedMapped = ArrayList<RectF>(32)
    private val clearGeneration = AtomicLong(0L)
    private val persistenceToken = AtomicLong(0L)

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
        }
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

        /** لوحة بطاقة الحماية الناعمة (Soft Adaptive Privacy Shield Card) */
        internal const val COLOR_OVERLAY_FILL = 0xEB1C2029.toInt()
        internal const val COLOR_OVERLAY_GRADIENT_TOP = 0xEB232834.toInt()
        internal const val COLOR_OVERLAY_GRADIENT_BOTTOM = 0xEB161922.toInt()
        internal const val COLOR_OVERLAY_STROKE = 0x664D5870.toInt()
        internal const val COLOR_OVERLAY_GLYPH = 0x599BA8C2.toInt()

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
        ): RectF {
            val result = outRect
            if (targetWidth <= 0 || targetHeight <= 0 ||
                !box.left.isFinite() || !box.top.isFinite() || !box.right.isFinite() || !box.bottom.isFinite()
            ) {
                result.left = 0f; result.top = 0f; result.right = 0f; result.bottom = 0f
                return result
            }

            val isNormalized = box.left in 0f..1.05f && box.right in 0f..1.05f &&
                    box.top in 0f..1.05f && box.bottom in 0f..1.05f

            val l: Float
            val t: Float
            val r: Float
            val b: Float

            when {
                isNormalized -> {
                    l = box.left * targetWidth
                    t = box.top * targetHeight
                    r = box.right * targetWidth
                    b = box.bottom * targetHeight
                }
                sourceWidth > 0 && sourceHeight > 0 &&
                        box.right <= (sourceWidth * 1.15f) && box.bottom <= (sourceHeight * 1.15f) &&
                        (targetWidth != sourceWidth || targetHeight != sourceHeight) -> {
                    val scaleX = targetWidth.toFloat() / sourceWidth
                    val scaleY = targetHeight.toFloat() / sourceHeight
                    l = box.left * scaleX
                    t = box.top * scaleY
                    r = box.right * scaleX
                    b = box.bottom * scaleY
                }
                else -> {
                    l = box.left
                    t = box.top
                    r = box.right
                    b = box.bottom
                }
            }

            val minX = minOf(l, r).coerceIn(0f, targetWidth.toFloat())
            val minY = minOf(t, b).coerceIn(0f, targetHeight.toFloat())
            val maxX = maxOf(l, r).coerceIn(0f, targetWidth.toFloat())
            val maxY = maxOf(t, b).coerceIn(0f, targetHeight.toFloat())

            result.left = minX
            result.top = minY
            result.right = maxX
            result.bottom = maxY
            return result
        }

        /**
         * حساب نسبة التقاطع إلى الاتحاد (IoU) بين مستطيلين لتتبع الصناديق عبر الإطارات.
         */
        fun calculateRectIoU(a: RectF, b: RectF): Float {
            val interLeft = maxOf(a.left, b.left)
            val interTop = maxOf(a.top, b.top)
            val interRight = minOf(a.right, b.right)
            val interBottom = minOf(a.bottom, b.bottom)

            val interWidth = maxOf(0f, interRight - interLeft)
            val interHeight = maxOf(0f, interBottom - interTop)
            val interArea = interWidth * interHeight

            if (interArea <= 0f) return 0f

            val areaA = maxOf(0f, a.right - a.left) * maxOf(0f, a.bottom - a.top)
            val areaB = maxOf(0f, b.right - b.left) * maxOf(0f, b.bottom - b.top)
            val unionArea = areaA + areaB - interArea

            return if (unionArea > 0f) interArea / unionArea else 0f
        }

        private fun copyRect(l: Float, t: Float, r: Float, b: Float): RectF = RectF().apply {
            left = l; top = t; right = r; bottom = b
        }

        private fun copyRect(src: RectF): RectF = copyRect(src.left, src.top, src.right, src.bottom)

        private fun resolveDesiredWindowType(a11y: HisnAccessibilityService?): Int = when {
            a11y != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }
        }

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

    /**
     * تحديث صناديق التعتيم النشطة.
     * يمكن استدعاؤها من أي خيط عمل (Background Worker Thread).
     *
     * آلية الثبات (Smoothing & Persistence):
     * - عند استلام قائمة غير فارغة: يتم تحديث الإحداثيات وإعادة جدولة مؤقت الإخفاء لمدة persistenceMs.
     * - عند استلام قائمة فارغة: لا يتم مسح الصناديق فوراً بل يُترك المؤقت ليكمل مدته لمنع الرمشة.
     */
    fun updateRegions(regions: List<RectF>) {
        if (isClosed) return
        val gen = clearGeneration.get()

        postToMainThread {
            if (gen != clearGeneration.get()) return@postToMainThread
            updateRegionsInternal(regions)
        }
    }

    /**
     * تحديث صناديق التعتيم بعد تحويلها لأبعاد الشاشة المحددة (Zero-Allocation Hot Path).
     */
    fun updateRegionsMapped(
        rawRegions: List<RectF>,
        targetWidth: Int,
        targetHeight: Int,
        sourceWidth: Int = 320,
        sourceHeight: Int = 320
    ) {
        if (isClosed) return
        synchronized(lock) {
            while (preallocatedMapped.size < rawRegions.size) {
                preallocatedMapped.add(RectF())
            }
            val snapshot = ArrayList<RectF>(rawRegions.size)
            for (i in rawRegions.indices) {
                mapBoundingBox(rawRegions[i], targetWidth, targetHeight, sourceWidth, sourceHeight, preallocatedMapped[i])
                snapshot.add(copyRect(preallocatedMapped[i]))
            }
            updateRegions(snapshot)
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
        val regionsSnapshot: List<RectF>
        synchronized(lock) {
            if (activeRegions.isEmpty()) return
            var writeIdx = 0
            for (i in activeRegions.indices) {
                val r = activeRegions[i]
                val cx = (r.left + r.right) * 0.5f
                val cy = (r.top + r.bottom) * 0.5f
                val inBounds = clipBounds == null || (
                    cx >= clipBounds.left && cx <= clipBounds.right &&
                        cy >= clipBounds.top && cy <= clipBounds.bottom
                    )
                if (inBounds) {
                    r.left += dx
                    r.top += dy
                    r.right += dx
                    r.bottom += dy
                    if (clipBounds != null) {
                        r.left = maxOf(r.left, clipBounds.left.toFloat())
                        r.top = maxOf(r.top, clipBounds.top.toFloat())
                        r.right = minOf(r.right, clipBounds.right.toFloat())
                        r.bottom = minOf(r.bottom, clipBounds.bottom.toFloat())
                    }
                    if (r.right > r.left + 1f && r.bottom > r.top + 1f) {
                        activeRegions[writeIdx++] = r
                    }
                } else {
                    activeRegions[writeIdx++] = r
                }
            }
            while (activeRegions.size > writeIdx) {
                activeRegions.removeAt(activeRegions.size - 1)
            }
            regionsSnapshot = activeRegions.map { copyRect(it) }
        }

        if (regionsSnapshot.isEmpty()) {
            isStaticLatch = false
            isPendingClear = false
            cancelPendingClearRunnable()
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
        renderSnapshotToOverlayView(regionsSnapshot)
    }

    @MainThread
    private fun updateRegionsInternal(regions: List<RectF>) {
        if (isClosed) return

        // تصفية الصناديق السليمة فقط
        val validRegions = regions.filter { r ->
            r.left.isFinite() && r.top.isFinite() && r.right.isFinite() && r.bottom.isFinite() &&
                r.right > r.left && r.bottom > r.top
        }

        if (validRegions.isEmpty()) {
            // فك القفل الثباتي وجدولة مؤقت الإزالة (persistenceMs) لمنع تعليق المربع (Ghost Box)
            isStaticLatch = false
            synchronized(lock) {
                if (activeRegions.isNotEmpty()) {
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

        val processedRegions = ArrayList<RectF>(validRegions.size)

        synchronized(lock) {
            if (isKltTrackingActive) {
                // رسم مباشر دقيق 100% دون تأخير EMA مزدوج لمنع تأخر المربع خلف حركة KLT السريعة
                for (newBox in validRegions) {
                    processedRegions.add(copyRect(newBox))
                }
            } else {
                val usedPrev = BooleanArray(activeRegions.size)
                for (newBox in validRegions) {
                    var bestMatchIdx = -1
                    var bestIou = 0.25f // عتبة مطابقة الصناديق عبر الإطارات

                    for (prevIdx in activeRegions.indices) {
                        if (usedPrev[prevIdx]) continue
                        val iou = calculateRectIoU(activeRegions[prevIdx], newBox)
                        if (iou > bestIou) {
                            bestIou = iou
                            bestMatchIdx = prevIdx
                        }
                    }

                    if (bestMatchIdx >= 0) {
                        usedPrev[bestMatchIdx] = true
                        val bestMatch = activeRegions[bestMatchIdx]
                        // تنعيم أحادي خفيف (0.85) بمطابقة ثنائية حصرية (Bijective) دون أي EMA مزدوج
                        val alpha = SINGLE_STAGE_EMA_ALPHA
                        processedRegions.add(
                            copyRect(
                                bestMatch.left + alpha * (newBox.left - bestMatch.left),
                                bestMatch.top + alpha * (newBox.top - bestMatch.top),
                                bestMatch.right + alpha * (newBox.right - bestMatch.right),
                                bestMatch.bottom + alpha * (newBox.bottom - bestMatch.bottom)
                            )
                        )
                    } else {
                        // صندوق جديد أو انتقال مكاني كبير: استجابة فورية 100% دون أي تأخير
                        processedRegions.add(copyRect(newBox))
                    }
                }
            }

            activeRegions.clear()
            activeRegions.addAll(processedRegions)
        }

        // إلغاء مؤقت المسح طالما توجد مناطق تظليل نشطة معروضة
        cancelPendingClearRunnable()
        isPendingClear = false
        if (!isKltTrackingActive) {
            scheduleClearRunnable(persistenceMs)
        }

        // التأكد من ربط الـ Overlay بالـ WindowManager أو ترقية نوع النافذة إذا تم تفعيل AccessibilityService
        val a11y = HisnAccessibilityService.instance
        val desiredType = resolveDesiredWindowType(a11y)

        if (isAttached && currentAttachedType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            if (a11y == null || attachedA11yServiceRef?.get() !== a11y) {
                logW(TAG, "A11y service instance changed during update, detaching dead window")
                detachOverlay()
            }
        }

        if (!isAttached || currentAttachedType != desiredType) {
            val attached = attachOverlay()
            if (!attached) return
        }

        renderSnapshotToOverlayView(processedRegions)
    }

    @MainThread
    private fun renderSnapshotToOverlayView(regionsSnapshot: List<RectF>) {
        overlayView?.compensateScreenOffset =
            (currentAttachedType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)

        // تحديث الرسم في الـ View وحصر النافذة إذا كانت TYPE_APPLICATION_OVERLAY على أندرويد 12+
        if (currentAttachedType == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (regionsSnapshot.isNotEmpty()) {
                val minL = regionsSnapshot.minOf { it.left }
                val minT = regionsSnapshot.minOf { it.top }
                val maxR = regionsSnapshot.maxOf { it.right }
                val maxB = regionsSnapshot.maxOf { it.bottom }
                val boxX = minL.toInt().coerceAtLeast(0)
                val boxY = minT.toInt().coerceAtLeast(0)
                val boxW = (maxR - minL).toInt().coerceAtLeast(1)
                val boxH = (maxB - minT).toInt().coerceAtLeast(1)

                val params = currentLayoutParams ?: createLayoutParams(currentAttachedType).also { currentLayoutParams = it }
                params.x = boxX
                params.y = boxY
                params.width = boxW
                params.height = boxH
                params.alpha = 1.0f
                try {
                    activeWm?.updateViewLayout(overlayView, params)
                } catch (e: Exception) {
                    logW(TAG, "Failed to update view layout for bounded overlay: ${e.message}")
                }

                val relativeRegions = regionsSnapshot.map {
                    copyRect(
                        it.left - boxX.toFloat(),
                        it.top - boxY.toFloat(),
                        it.right - boxX.toFloat(),
                        it.bottom - boxY.toFloat()
                    )
                }
                overlayView?.updateRegions(relativeRegions)
            } else {
                overlayView?.clearRegions()
            }
        } else {
            overlayView?.updateRegions(regionsSnapshot)
        }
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
        clearGeneration.incrementAndGet()
        isStaticLatch = false
        isPendingClear = false
        synchronized(lock) {
            activeRegions.clear()
        }
        postToMainThread {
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

    /**
     * التحقق من منح إذن نافذة النظام SYSTEM_ALERT_WINDOW ومحاولة منحها تلقائياً عبر Device Owner
     */
    fun canDrawOverlays(context: Context): Boolean {
        val checker = canDrawOverlaysChecker
        if (checker != null) {
            return checker(context)
        }
        return try {
            if (Settings.canDrawOverlays(context)) {
                true
            } else {
                tryAutoGrantDeviceOwner(context)
                Settings.canDrawOverlays(context)
            }
        } catch (e: Exception) {
            logE(TAG, "Error checking Settings.canDrawOverlays", e)
            false
        }
    }

    private fun tryAutoGrantDeviceOwner(context: Context) {
        try {
            if (com.drmohammed.antiporn.telemetry.SafeDpmGateway.isDeviceOwner(context)) {
                com.drmohammed.antiporn.telemetry.SafeDpmGateway.setPermissionGrantStateBlocking(
                    context = context,
                    packageName = context.packageName,
                    permission = android.Manifest.permission.SYSTEM_ALERT_WINDOW,
                    grantState = android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
        } catch (e: Throwable) {
            logW(TAG, "Failed to auto-grant overlay permission via DeviceOwner", e)
        }
    }

    /**
     * إنشاء معلمات النافذة القياسية LayoutParams
     */
    fun createLayoutParams(
        windowType: Int = resolveDesiredWindowType(HisnAccessibilityService.instance)
    ): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            MANDATORY_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.width = WindowManager.LayoutParams.MATCH_PARENT
            this.height = WindowManager.LayoutParams.MATCH_PARENT
            this.type = windowType
            this.flags = MANDATORY_FLAGS
            this.format = PixelFormat.TRANSLUCENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                this.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                this.fitInsetsTypes = 0
                this.fitInsetsSides = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                this.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            // شفافية صلبة 1.0f دائماً لمنع أي تسريب بصري للمناطق الحساسة
            this.alpha = 1.0f
        }
        try {
            params.gravity = Gravity.TOP or Gravity.START
        } catch (e: Throwable) {
            logW(TAG, "Overlay property setup ignored: ${e.message}")
        }
        try {
            params.title = "AntiPornScreenBlurOverlay"
        } catch (e: Throwable) {
            logW(TAG, "Overlay property setup ignored: ${e.message}")
        }
        return params
    }

    /**
     * ربط الـ View بالـ WindowManager بأمان.
     * يدعم TYPE_ACCESSIBILITY_OVERLAY عبر سياق HisnAccessibilityService عندما تكون متصلة.
     */
    @MainThread
    fun attachOverlay(): Boolean {
        if (isClosed) return false

        val a11y = HisnAccessibilityService.instance
        val desiredType = resolveDesiredWindowType(a11y)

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

        if (a11y == null && !canDrawOverlays(context)) {
            logW(TAG, "Cannot attach overlay: Settings.canDrawOverlays is false and A11y not connected")
            return false
        }

        val targetContext = a11y ?: context
        val wm = (targetContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: wmInstance ?: run {
            logE(TAG, "Cannot attach overlay: WindowManager not available")
            return false
        }

        return try {
            val view = BlurOverlayView(targetContext).also { overlayView = it }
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
            logI(TAG, "ScreenBlurOverlay attached successfully with type: $desiredType (A11yActive=${a11y != null})")
            true
        } catch (e: Exception) {
            logE(TAG, "Failed to attach overlay view to WindowManager", e)
            resetAttachedState()
            false
        }
    }

    private fun resetAttachedState() {
        isAttached = false
        overlayView = null
        activeWm = null
        currentAttachedType = 0
        currentLayoutParams = null
        attachedA11yServiceRef = null
    }

    /**
     * إزالة الـ View من الـ WindowManager بأمان مع كتل try-catch محصنة.
     */
    @MainThread
    fun detachOverlay() {
        cancelPendingClearRunnable()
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
        }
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
