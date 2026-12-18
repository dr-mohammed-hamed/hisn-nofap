package com.drmohammed.antiporn.ai.core.inference

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import androidx.core.graphics.createBitmap
import timber.log.Timber
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * محرك استدلال نموذج Halalify v2 للكشف عن النساء وتحديد مواقعهن على الشاشة.
 *
 * - المدخلات: [1, 416, 416, 3] Float32 (NHWC)، تطبيع [0, 1] (value / 255.0f).
 * - المخرجات: مصفوفة مسبقة الحجز [1, 7, 14365]:
 *   - القنوات 0..3: cx, cy, w, h
 *   - القناة 4: female (الفئة 0)
 *   - القناة 5: male (الفئة 1)
 *   - القناة 6: ignored (الفئة 2)
 * - المرشحات: إذا كانت القناة 4 (female) أكبر من القنوات الأخرى وثقتها >= confidenceThreshold (افتراضياً 0.35f).
 * - معالجة لاحقة: فك الـ Letterbox بناءً على أبعاد الإطار، ثم تطبيق NMS (عتبة IoU 0.45).
 * - يدعم التزامن الآمن (inferenceLock) والتحرير السليم للموارد عبر close().
 */
class HalalifyGenderDetector(
    val modelAssetPath: String = DEFAULT_MODEL_ASSET,
    @Volatile var confidenceThreshold: Float = DEFAULT_CONFIDENCE_THRESHOLD,
    val iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
    private val numThreads: Int = 4
) : AutoCloseable {

    constructor(context: Context) : this() {
        initialize(context)
    }

    constructor(
        context: Context,
        backendMode: AiBackendMode,
        serializationDir: String? = null,
        modelToken: String? = null,
        allowXnnpackFallback: Boolean = true
    ) : this() {
        initialize(context, backendMode, serializationDir, modelToken, allowXnnpackFallback)
    }

    internal constructor(
        interpreter: Interpreter?,
        confidenceThreshold: Float = DEFAULT_CONFIDENCE_THRESHOLD,
        iouThreshold: Float = DEFAULT_IOU_THRESHOLD
    ) : this(DEFAULT_MODEL_ASSET, confidenceThreshold, iouThreshold) {
        this.interpreter = interpreter
    }

    private var interpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    private val inferenceLock = Any()

    @Volatile
    var activeDelegateName: String = "UNINITIALIZED"
        private set

    @Volatile
    var lastMaxRawFemaleConfidence: Float = 0f
        private set

    // مصفوفة الخرج مسبقة الحجز لتفادي ضغط مجمع النفايات [1, 7, 14365] (lazy so raw probes skip extra 402KB)
    private val outputArray: Array<Array<FloatArray>> by lazy {
        Array(1) { Array(OUTPUT_CHANNELS) { FloatArray(NUM_CANDIDATES) } }
    }

    // حاوية بايتات الإدخال مسبقة الحجز لتحويل Bitmap إلى Float32 NHWC
    private val preallocatedInputBuffer: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(1 * MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * MODEL_CHANNELS * 4).apply {
            order(ByteOrder.nativeOrder())
        }
    }
    private val preallocatedFloatView: FloatBuffer by lazy {
        preallocatedInputBuffer.asFloatBuffer()
    }

    private val pixelArray by lazy { IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE) }

    private var letterboxedBitmap: Bitmap? = null
    private var letterboxCanvas: Canvas? = null
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcCropRect = Rect()
    private val dstLetterboxRect = RectF()

    private var lastContentLeft: Int = -1
    private var lastContentTop: Int = -1
    private var lastContentRight: Int = -1
    private var lastContentBottom: Int = -1

    private fun getOrCreateLetterbox(): Pair<Bitmap, Canvas> {
        var b = letterboxedBitmap
        var c = letterboxCanvas
        if (b == null || b.isRecycled || c == null) {
            b = createBitmap(MODEL_INPUT_SIZE, MODEL_INPUT_SIZE)
            c = Canvas(b)
            letterboxedBitmap = b
            letterboxCanvas = c
        }
        return Pair(b, c)
    }

    companion object {
        private const val TAG = "HalalifyGenderDetector"
        const val DEFAULT_MODEL_ASSET = "halalify_v2.tflite"
        const val MODEL_INPUT_SIZE = 416
        const val MODEL_CHANNELS = 3
        const val NUM_CANDIDATES = 14365
        const val OUTPUT_CHANNELS = 7
        const val DEFAULT_CONFIDENCE_THRESHOLD = 0.35f
        const val DEFAULT_IOU_THRESHOLD = 0.45f
        const val MAX_DETECTIONS = 100
        private const val LETTERBOX_GRAY_NORM = 114f / 255f

        internal fun clampCropBounds(
            cropLeft: Int,
            cropTop: Int,
            cropRight: Int,
            cropBottom: Int,
            bitmapWidth: Int,
            bitmapHeight: Int
        ): IntArray? {
            if (bitmapWidth <= 0 || bitmapHeight <= 0) return null
            val l = cropLeft.coerceIn(0, bitmapWidth)
            val t = cropTop.coerceIn(0, bitmapHeight)
            val r = cropRight.coerceIn(0, bitmapWidth)
            val b = cropBottom.coerceIn(0, bitmapHeight)
            if (r <= l || b <= t) return null
            return intArrayOf(l, t, r, b)
        }

        private fun safeLogI(msg: String) {
            try {
                Timber.tag(TAG).i(msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }

        private fun safeLogW(msg: String) {
            try {
                Timber.tag(TAG).w(msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }

        private fun safeLogE(msg: String, tr: Throwable? = null) {
            try {
                if (tr != null) Timber.tag(TAG).e(tr, msg) else Timber.tag(TAG).e(msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }
    }

    /**
     * تهيئة المفسر وتحميل أوزان النموذج من مجلد Assets بأمان مع اختيار المسرّع المطلوب
     */
    @JvmOverloads
    fun initialize(
        context: Context,
        backendMode: AiBackendMode = AiBackendMode.GPU_FP16,
        serializationDir: String? = null,
        modelToken: String? = null,
        allowXnnpackFallback: Boolean = true
    ): Boolean {
        synchronized(inferenceLock) {
            close()
            return try {
                val modelBuffer = HalalifyInterpreterBridge.loadModelBuffer(
                    context = context,
                    modelAssetPath = modelAssetPath,
                    onWarn = ::safeLogW
                )
                val result = HalalifyInterpreterBridge.createInterpreter(
                    modelBuffer = modelBuffer,
                    backendMode = backendMode,
                    numThreads = numThreads,
                    serializationDir = serializationDir,
                    modelToken = modelToken,
                    allowXnnpackFallback = allowXnnpackFallback,
                    onInfo = ::safeLogI,
                    onWarn = ::safeLogW
                )
                if (result == null) {
                    close()
                    return false
                }
                this.interpreter = result.interpreter
                this.gpuDelegate = result.gpuDelegate
                this.activeDelegateName = result.activeDelegateName
                safeLogI("Halalify v2 model initialized successfully from $modelAssetPath (delegate=$activeDelegateName)")
                true
            } catch (e: Throwable) {
                safeLogE("Failed to initialize Halalify v2 model from $modelAssetPath", e)
                close()
                false
            }
        }
    }

    /**
     * تشغيل الاستدلال على صورة Bitmap كاملة مع تطبيق معالجة Letterbox التلقائية
     */
    @JvmOverloads
    fun detect(
        inputBitmap: Bitmap,
        confidenceThreshold: Float = this.confidenceThreshold
    ): List<HalalifyDetection> {
        return detectInternal(
            inputBitmap = inputBitmap,
            hasCrop = false,
            cropLeft = 0,
            cropTop = 0,
            cropRight = 0,
            cropBottom = 0,
            confidenceThreshold = confidenceThreshold
        )
    }

    /**
     * تشغيل الاستدلال مباشرة على منطقة مقصوصة من Bitmap دون إنشاء Bitmap مؤقت (Zero-Copy ROI)
     */
    @JvmOverloads
    fun detectRegion(
        inputBitmap: Bitmap,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
        confidenceThreshold: Float = this.confidenceThreshold
    ): List<HalalifyDetection> {
        return detectInternal(
            inputBitmap = inputBitmap,
            hasCrop = true,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropRight = cropRight,
            cropBottom = cropBottom,
            confidenceThreshold = confidenceThreshold
        )
    }

    private fun detectInternal(
        inputBitmap: Bitmap,
        hasCrop: Boolean,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
        confidenceThreshold: Float
    ): List<HalalifyDetection> {
        synchronized(inferenceLock) {
            val interp = interpreter ?: run {
                safeLogW("Interpreter is not initialized")
                return emptyList()
            }

            if (inputBitmap.isRecycled) return emptyList()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && inputBitmap.config == Bitmap.Config.HARDWARE) {
                safeLogW("Cannot run direct inference on HARDWARE bitmap without software copy")
                return emptyList()
            }
            val bmpW = inputBitmap.width
            val bmpH = inputBitmap.height
            if (bmpW <= 0 || bmpH <= 0) return emptyList()

            val srcRect: Rect?
            val origWidth: Int
            val origHeight: Int
            if (hasCrop) {
                val clamped = clampCropBounds(cropLeft, cropTop, cropRight, cropBottom, bmpW, bmpH)
                    ?: return emptyList()
                val isFullFrame = clamped[0] == 0 && clamped[1] == 0 && clamped[2] == bmpW && clamped[3] == bmpH
                if (isFullFrame) {
                    srcRect = null
                    origWidth = bmpW
                    origHeight = bmpH
                } else {
                    srcCropRect.set(clamped[0], clamped[1], clamped[2], clamped[3])
                    srcRect = srcCropRect
                    origWidth = clamped[2] - clamped[0]
                    origHeight = clamped[3] - clamped[1]
                }
            } else {
                srcRect = null
                origWidth = bmpW
                origHeight = bmpH
            }

            val scale = minOf(
                MODEL_INPUT_SIZE.toFloat() / origWidth,
                MODEL_INPUT_SIZE.toFloat() / origHeight
            )
            val resizedW = (origWidth * scale).roundToInt().coerceAtLeast(1)
            val resizedH = (origHeight * scale).roundToInt().coerceAtLeast(1)
            val padX = (MODEL_INPUT_SIZE - resizedW) / 2f
            val padY = (MODEL_INPUT_SIZE - resizedH) / 2f

            val buffer = preallocatedInputBuffer
            val floatView = preallocatedFloatView

            val (letterboxed, canvas) = getOrCreateLetterbox()
            canvas.drawColor(Color.rgb(114, 114, 114))

            dstLetterboxRect.set(padX, padY, padX + resizedW, padY + resizedH)
            canvas.drawBitmap(inputBitmap, srcRect, dstLetterboxRect, letterboxPaint)

            val contentLeft = floor(padX).toInt().coerceIn(0, MODEL_INPUT_SIZE)
            val contentTop = floor(padY).toInt().coerceIn(0, MODEL_INPUT_SIZE)
            val contentRight = ceil(padX + resizedW).toInt().coerceIn(contentLeft, MODEL_INPUT_SIZE)
            val contentBottom = ceil(padY + resizedH).toInt().coerceIn(contentTop, MODEL_INPUT_SIZE)

            ensureLetterboxGrayBordersFilled(floatView, contentLeft, contentTop, contentRight, contentBottom)

            val regionW = contentRight - contentLeft
            val regionH = contentBottom - contentTop
            if (regionW > 0 && regionH > 0) {
                letterboxed.getPixels(
                    pixelArray,
                    contentTop * MODEL_INPUT_SIZE + contentLeft,
                    MODEL_INPUT_SIZE,
                    contentLeft,
                    contentTop,
                    regionW,
                    regionH
                )

                val inv255 = 1.0f / 255.0f
                for (y in contentTop until contentBottom) {
                    val rowPixelStart = y * MODEL_INPUT_SIZE
                    floatView.position((rowPixelStart + contentLeft) * MODEL_CHANNELS)
                    for (x in contentLeft until contentRight) {
                        val pixel = pixelArray[rowPixelStart + x]
                        floatView.put(((pixel shr 16) and 0xFF) * inv255)
                        floatView.put(((pixel shr 8) and 0xFF) * inv255)
                        floatView.put((pixel and 0xFF) * inv255)
                    }
                }
            }

            buffer.rewind()
            interp.run(buffer, outputArray)

            return parseDetections(outputArray, origWidth, origHeight, scale, padX, padY, confidenceThreshold)
        }
    }

    private fun ensureLetterboxGrayBordersFilled(
        floatView: FloatBuffer,
        contentLeft: Int,
        contentTop: Int,
        contentRight: Int,
        contentBottom: Int
    ) {
        if (lastContentLeft == contentLeft &&
            lastContentTop == contentTop &&
            lastContentRight == contentRight &&
            lastContentBottom == contentBottom
        ) {
            return
        }
        val gray = LETTERBOX_GRAY_NORM
        if (lastContentTop == -1) {
            // First frame: pre-fill entire buffer once so all border strips hold exact 114/255f
            floatView.rewind()
            val totalFloats = MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * MODEL_CHANNELS
            for (i in 0 until totalFloats) {
                floatView.put(gray)
            }
        } else {
            // Only refill the border strips outside [contentLeft, contentTop, contentRight, contentBottom)
            for (y in 0 until contentTop) {
                fillRowSpanGray(floatView, y, 0, MODEL_INPUT_SIZE, gray)
            }
            for (y in contentBottom until MODEL_INPUT_SIZE) {
                fillRowSpanGray(floatView, y, 0, MODEL_INPUT_SIZE, gray)
            }
            for (y in contentTop until contentBottom) {
                if (contentLeft > 0) {
                    fillRowSpanGray(floatView, y, 0, contentLeft, gray)
                }
                if (contentRight < MODEL_INPUT_SIZE) {
                    fillRowSpanGray(floatView, y, contentRight, MODEL_INPUT_SIZE, gray)
                }
            }
        }
        lastContentLeft = contentLeft
        lastContentTop = contentTop
        lastContentRight = contentRight
        lastContentBottom = contentBottom
    }

    private fun fillRowSpanGray(
        floatView: FloatBuffer,
        y: Int,
        startX: Int,
        endX: Int,
        gray: Float
    ) {
        if (endX <= startX) return
        floatView.position((y * MODEL_INPUT_SIZE + startX) * MODEL_CHANNELS)
        val floatCount = (endX - startX) * MODEL_CHANNELS
        for (i in 0 until floatCount) {
            floatView.put(gray)
        }
    }

    /**
     * تشغيل الاستدلال على مصفوفة بايتات معالجة مسبقاً بحجم [1, 416, 416, 3] Float32
     */
    fun detect(
        inputBuffer: ByteBuffer,
        sourceWidth: Int = MODEL_INPUT_SIZE,
        sourceHeight: Int = MODEL_INPUT_SIZE
    ): List<HalalifyDetection> {
        synchronized(inferenceLock) {
            val interp = interpreter ?: run {
                safeLogW("Interpreter is not initialized")
                return emptyList()
            }

            val scale = minOf(
                MODEL_INPUT_SIZE.toFloat() / sourceWidth,
                MODEL_INPUT_SIZE.toFloat() / sourceHeight
            )
            val resizedW = (sourceWidth * scale).roundToInt().coerceAtLeast(1)
            val resizedH = (sourceHeight * scale).roundToInt().coerceAtLeast(1)
            val padX = (MODEL_INPUT_SIZE - resizedW) / 2f
            val padY = (MODEL_INPUT_SIZE - resizedH) / 2f

            inputBuffer.rewind()
            interp.run(inputBuffer, outputArray)

            return parseDetections(outputArray, sourceWidth, sourceHeight, scale, padX, padY)
        }
    }

    /**
     * تشغيل استدلال خام مباشر لأغراض المسبار والقياس المرجعي دون فك التشفير اللاحق.
     * يعيد زمن التنفيذ بالميكروثانية (>= 1L)، أو -1L إذا لم يكن المفسر مهيأً أو فشل الاستدلال.
     */
    fun runRawInferenceMicrosForProbe(
        inputBuffer: ByteBuffer,
        targetOutput: Array<Array<FloatArray>>
    ): Long {
        synchronized(inferenceLock) {
            val interp = interpreter ?: return -1L
            return try {
                inputBuffer.rewind()
                val startNs = System.nanoTime()
                interp.run(inputBuffer, targetOutput)
                ((System.nanoTime() - startNs) / 1_000L).coerceAtLeast(1L)
            } catch (t: Throwable) {
                safeLogE("Raw probe inference failed on $activeDelegateName", t)
                -1L
            }
        }
    }

    /**
     * تشغيل استدلال خام مباشر لأغراض المسبار والقياس المرجعي دون فك التشفير اللاحق.
     * يعيد زمن التنفيذ بالمللي ثانية، أو -1L إذا لم يكن المفسر مهيأً أو فشل الاستدلال.
     */
    fun runRawInferenceForProbe(
        inputBuffer: ByteBuffer,
        targetOutput: Array<Array<FloatArray>>
    ): Long {
        val micros = runRawInferenceMicrosForProbe(inputBuffer, targetOutput)
        if (micros < 0L) return -1L
        return ((micros + 500L) / 1_000L).coerceAtLeast(1L)
    }

    /**
     * فك مصفوفة الخرج واستخراج الصناديق وتطبيق NMS
     */
    internal fun parseDetections(
        output: Array<Array<FloatArray>>,
        origWidth: Int = MODEL_INPUT_SIZE,
        origHeight: Int = MODEL_INPUT_SIZE,
        confidenceThreshold: Float = this.confidenceThreshold,
        iouThreshold: Float = this.iouThreshold
    ): List<HalalifyDetection> {
        val scale = minOf(
            MODEL_INPUT_SIZE.toFloat() / origWidth,
            MODEL_INPUT_SIZE.toFloat() / origHeight
        )
        val resizedW = (origWidth * scale).roundToInt().coerceAtLeast(1)
        val resizedH = (origHeight * scale).roundToInt().coerceAtLeast(1)
        val padX = (MODEL_INPUT_SIZE - resizedW) / 2f
        val padY = (MODEL_INPUT_SIZE - resizedH) / 2f
        return parseDetections(output, origWidth, origHeight, scale, padX, padY, confidenceThreshold, iouThreshold)
    }

    /**
     * فك تفصيلي لمصفوفة الخرج بناءً على بارامترات الـ Letterbox المحددة
     */
    internal fun parseDetections(
        output: Array<Array<FloatArray>>,
        origWidth: Int,
        origHeight: Int,
        scale: Float,
        padX: Float,
        padY: Float,
        confidenceThreshold: Float = this.confidenceThreshold,
        iouThreshold: Float = this.iouThreshold
    ): List<HalalifyDetection> {
        val outcome = HalalifyOutputParser.parse(
            output = output,
            origWidth = origWidth,
            origHeight = origHeight,
            scale = scale,
            padX = padX,
            padY = padY,
            confidenceThreshold = confidenceThreshold,
            iouThreshold = iouThreshold,
            onUnsupportedShape = { dim0, dim1 ->
                safeLogE("Unsupported output shape: [$dim0, $dim1]")
            }
        )
        lastMaxRawFemaleConfidence = outcome.maxRawFemaleConfidence
        return outcome.detections
    }

    internal fun applyNms(
        candidates: MutableList<HalalifyDetection>,
        iouThreshold: Float,
        maxDetections: Int = MAX_DETECTIONS
    ): List<HalalifyDetection> = HalalifyOutputParser.applyNms(candidates, iouThreshold, maxDetections)

    internal fun calculateIoU(a: RectF, b: RectF): Float = HalalifyOutputParser.calculateIoU(a, b)

    val isInitialized: Boolean
        get() = synchronized(inferenceLock) { interpreter != null }

    override fun close() {
        synchronized(inferenceLock) {
            try {
                interpreter?.close()
            } catch (e: Exception) {
                safeLogE("Error closing TFLite interpreter", e)
            } finally {
                interpreter = null
            }
            try {
                gpuDelegate?.close()
            } catch (e: Throwable) {
                safeLogW("Error closing GPU delegate: ${e.message}")
            } finally {
                gpuDelegate = null
                activeDelegateName = "UNINITIALIZED"
            }
            try {
                letterboxedBitmap?.let {
                    if (!it.isRecycled) it.recycle()
                }
            } catch (e: Exception) {
                safeLogW("Error recycling letterboxed bitmap: ${e.message}")
            }
            letterboxedBitmap = null
            letterboxCanvas = null
        }
    }
}
