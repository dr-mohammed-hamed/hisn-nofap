package com.drmohammed.antiporn.ai.core.inference

import android.content.Context
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Isolated OS/LiteRT interpreter construction bridge extracted from [HalalifyGenderDetector]
 * to keep model loading, XNNPACK setup, and GPU delegate serialization modular (< 150 lines).
 */
internal object HalalifyInterpreterBridge {

    internal data class InterpreterInitResult(
        val interpreter: Interpreter,
        val gpuDelegate: GpuDelegate?,
        val activeDelegateName: String
    )

    fun loadModelBuffer(
        context: Context,
        modelAssetPath: String,
        onWarn: (String) -> Unit
    ): MappedByteBuffer {
        val assetFd = context.assets.openFd(modelAssetPath)
        return try {
            FileInputStream(assetFd.fileDescriptor).use { inputStream ->
                inputStream.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    assetFd.startOffset,
                    assetFd.declaredLength
                )
            }
        } finally {
            try {
                assetFd.close()
            } catch (e: Exception) {
                onWarn("Error closing assetFd: ${e.message}")
            }
        }
    }

    fun createInterpreter(
        modelBuffer: ByteBuffer,
        backendMode: AiBackendMode,
        numThreads: Int,
        serializationDir: String?,
        modelToken: String?,
        allowXnnpackFallback: Boolean,
        onInfo: (String) -> Unit,
        onWarn: (String) -> Unit
    ): InterpreterInitResult? = when (backendMode) {
        AiBackendMode.XNNPACK_ONLY -> createXnnpackInterpreter(modelBuffer, numThreads, onInfo)

        AiBackendMode.GPU_FP16,
        AiBackendMode.GPU_FP32 -> {
            val gpuResult = tryCreateGpuInterpreter(
                modelBuffer = modelBuffer,
                backendMode = backendMode,
                numThreads = numThreads,
                serializationDir = serializationDir,
                modelToken = modelToken,
                onInfo = onInfo,
                onWarn = onWarn
            )
            when {
                gpuResult != null -> gpuResult
                !allowXnnpackFallback -> {
                    onWarn("GPU Delegate unavailable and XNNPACK fallback disabled (mode=$backendMode)")
                    null
                }
                else -> createXnnpackInterpreter(modelBuffer, numThreads, onInfo)
            }
        }
    }

    private fun createXnnpackInterpreter(
        modelBuffer: ByteBuffer,
        numThreads: Int,
        onInfo: (String) -> Unit
    ): InterpreterInitResult {
        val cpuOptions = Interpreter.Options().apply {
            setNumThreads(numThreads)
            setUseNNAPI(false)
            setUseXNNPACK(true)
        }
        val interpreter = Interpreter(modelBuffer, cpuOptions)
        onInfo("Halalify v2 initialized with XNNPACK ($numThreads threads)")
        return InterpreterInitResult(
            interpreter = interpreter,
            gpuDelegate = null,
            activeDelegateName = "XNNPACK"
        )
    }

    private fun tryCreateGpuInterpreter(
        modelBuffer: ByteBuffer,
        backendMode: AiBackendMode,
        numThreads: Int,
        serializationDir: String?,
        modelToken: String?,
        onInfo: (String) -> Unit,
        onWarn: (String) -> Unit
    ): InterpreterInitResult? {
        var createdGpuDelegate: GpuDelegate? = null
        return try {
            CompatibilityList().use { compatList ->
                if (!compatList.isDelegateSupportedOnThisDevice) {
                    onWarn("GPU Delegate unsupported on this device per CompatibilityList")
                    null
                } else {
                    val delegateOptions = compatList.bestOptionsForThisDevice
                        ?: run {
                            onWarn("CompatibilityList.bestOptionsForThisDevice returned null ($backendMode)")
                            return@use null
                        }
                    delegateOptions.setPrecisionLossAllowed(backendMode == AiBackendMode.GPU_FP16)
                    delegateOptions.setInferencePreference(
                        GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED
                    )
                    val effectiveToken = modelToken?.takeIf { it.isNotBlank() }?.let {
                        "${it}_${backendMode.name}"
                    }
                    if (!serializationDir.isNullOrBlank() && effectiveToken != null) {
                        val cacheDir = File(serializationDir)
                        if (!cacheDir.exists()) {
                            cacheDir.mkdirs()
                        }
                        if (cacheDir.isDirectory) {
                            delegateOptions.setSerializationParams(cacheDir.absolutePath, effectiveToken)
                        }
                    }
                    val delegate = GpuDelegate(delegateOptions)
                    createdGpuDelegate = delegate
                    val gpuOptions = Interpreter.Options().apply {
                        setNumThreads(numThreads.coerceAtLeast(1))
                        addDelegate(delegate)
                    }
                    val gpuInterpreter = Interpreter(modelBuffer, gpuOptions)
                    val delegateName = if (backendMode == AiBackendMode.GPU_FP32) "GPU_FP32" else "GPU_FP16"
                    onInfo("Halalify v2 initialized with LiteRT $delegateName Delegate")
                    InterpreterInitResult(
                        interpreter = gpuInterpreter,
                        gpuDelegate = delegate,
                        activeDelegateName = delegateName
                    )
                }
            }
        } catch (gpuError: Throwable) {
            onWarn("GPU Delegate unavailable ($backendMode): ${gpuError.message}")
            try {
                createdGpuDelegate?.close()
            } catch (cleanupErr: Throwable) {
                onWarn("Error closing failed GPU delegate: ${cleanupErr.message}")
            }
            null
        }
    }
}
