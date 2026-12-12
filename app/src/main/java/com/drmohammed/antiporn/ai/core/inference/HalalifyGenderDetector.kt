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
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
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
    val confidenceThreshold: Float = DEFAULT_CONFIDENCE_THRESHOLD,
    val iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
    private val numThreads: Int = 4
) : AutoCloseable {

    constructor(context: Context) : this() {
        initialize(context)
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

    // مصفوفة الخرج مسبقة الحجز لتفادي ضغط مجمع النفايات [1, 7, 14365]
    private val outputArray: Array<Array<FloatArray>> =
        Array(1) { Array(OUTPUT_CHANNELS) { FloatArray(NUM_CANDIDATES) } }

    // حاوية بايتات الإدخال مسبقة الحجز لتحويل Bitmap إلى Float32 NHWC
    private val preallocatedInputBuffer: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(1 * MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * MODEL_CHANNELS * 4).apply {
            order(ByteOrder.nativeOrder())
        }
    }

    private val pixelArray by lazy { IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE) }
    private val floatInputArray by lazy { FloatArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * MODEL_CHANNELS) }

    private var letterboxedBitmap: Bitmap? = null
    private var letterboxCanvas: Canvas? = null
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcCropRect = Rect()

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
     * تهيئة المفسر وتحميل أوزان النموذج من مجلد Assets بأمان
     */
    fun initialize(context: Context): Boolean {
        synchronized(inferenceLock) {
            close()
            return try {
                val assetFd = context.assets.openFd(modelAssetPath)
                val modelBuffer = try {
                    FileInputStream(assetFd.fileDescriptor).use { inputStream ->
                        inputStream.channel.map(
                            FileChannel.MapMode.READ_ONLY,
                            assetFd.startOffset,
                            assetFd.declaredLength
                        )
                    }
                } finally {
                    try { assetFd.close() } catch (e: Exception) { safeLogW("Error closing assetFd: ${e.message}") }
                }

                var createdGpuDelegate: GpuDelegate? = null
                val interp = try {
                    val compatList = CompatibilityList()
                    if (compatList.isDelegateSupportedOnThisDevice) {
                        val delegateOptions = compatList.bestOptionsForThisDevice
                        val delegate = GpuDelegate(delegateOptions)
                        createdGpuDelegate = delegate
                        val gpuOptions = Interpreter.Options().apply {
                            addDelegate(delegate)
                        }
                        val gpuInterpreter = Interpreter(modelBuffer, gpuOptions)
                        this.gpuDelegate = delegate
                        this.activeDelegateName = "GPU"
                        safeLogI("Halalify v2 initialized with LiteRT GPU Delegate")
                        gpuInterpreter
                    } else {
                        null
                    }
                } catch (gpuError: Throwable) {
                    safeLogW("GPU Delegate unavailable, falling back to XNNPACK: ${gpuError.message}")
                    try {
                        createdGpuDelegate?.close()
                    } catch (cleanupErr: Throwable) {
                        safeLogW("Error closing failed GPU delegate: ${cleanupErr.message}")
                    }
                    this.gpuDelegate = null
                    null
                } ?: run {
                    val cpuOptions = Interpreter.Options().apply {
                        setNumThreads(numThreads)
                        setUseNNAPI(false)
                        setUseXNNPACK(true)
                    }
                    this.activeDelegateName = "XNNPACK"
                    safeLogI("Halalify v2 initialized with XNNPACK ($numThreads threads)")
                    Interpreter(modelBuffer, cpuOptions)
                }
                this.interpreter = interp
                safeLogI("Halalify v2 model initialized successfully from $modelAssetPath")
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
    fun detect(inputBitmap: Bitmap): List<HalalifyDetection> {
        return detectInternal(inputBitmap, hasCrop = false, cropLeft = 0, cropTop = 0, cropRight = 0, cropBottom = 0)
    }

    /**
     * تشغيل الاستدلال مباشرة على منطقة مقصوصة من Bitmap دون إنشاء Bitmap مؤقت (Zero-Copy ROI)
     */
    fun detectRegion(
        inputBitmap: Bitmap,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int
    ): List<HalalifyDetection> {
        return detectInternal(inputBitmap, hasCrop = true, cropLeft, cropTop, cropRight, cropBottom)
    }

    private fun detectInternal(
        inputBitmap: Bitmap,
        hasCrop: Boolean,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int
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
            buffer.rewind()

            val (letterboxed, canvas) = getOrCreateLetterbox()
            canvas.drawColor(Color.rgb(114, 114, 114))

            val dstRect = HalalifyDetection.createRectF(padX, padY, padX + resizedW, padY + resizedH)
            canvas.drawBitmap(inputBitmap, srcRect, dstRect, letterboxPaint)

            letterboxed.getPixels(pixelArray, 0, MODEL_INPUT_SIZE, 0, 0, MODEL_INPUT_SIZE, MODEL_INPUT_SIZE)

            var floatIdx = 0
            val inv255 = 1.0f / 255.0f
            for (pixel in pixelArray) {
                floatInputArray[floatIdx++] = ((pixel shr 16) and 0xFF) * inv255
                floatInputArray[floatIdx++] = ((pixel shr 8) and 0xFF) * inv255
                floatInputArray[floatIdx++] = (pixel and 0xFF) * inv255
            }
            buffer.asFloatBuffer().put(floatInputArray)
            buffer.rewind()

            interp.run(buffer, outputArray)

            return parseDetections(outputArray, origWidth, origHeight, scale, padX, padY)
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
