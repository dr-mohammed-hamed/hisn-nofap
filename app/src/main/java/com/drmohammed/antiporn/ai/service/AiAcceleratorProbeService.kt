package com.drmohammed.antiporn.ai.service

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.util.Log
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorPolicyStore
import com.drmohammed.antiporn.ai.core.inference.AiBackendMode
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeResult
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import org.tensorflow.lite.gpu.CompatibilityList
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Isolated `:ai_probe` process service that safely benchmarks XNNPACK vs LiteRT GPU delegates
 * (`GPU_FP16`, falling back to `GPU_FP32` only on output mismatch or init/runtime failure).
 *
 * Isolation invariant: this service NEVER reads or writes SharedPreferences (`hisn_ai_accelerator_prefs`)
 * to prevent multi-process corruption; it only writes shader caches into a canonically verified
 * staging directory inside `codeCacheDir/litert_gpu_staging/<deviceModelKey>`.
 */
class AiAcceleratorProbeService : Service() {

    private val probeStateLock = Any()
    private var probeRunning: Boolean = false
    private var completedResult: AiProbeResult? = null
    private val replyTargets = mutableListOf<Messenger>()
    private val mainExitHandler = Handler(Looper.getMainLooper())
    private var pendingExitRunnable: Runnable? = null

    private val incomingMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what == MSG_START_PROBE) {
                handleStartProbe(msg.replyTo, msg.data)
            } else {
                super.handleMessage(msg)
            }
        }
    })

    override fun onBind(intent: Intent?): IBinder {
        cancelPendingProcessExit()
        return incomingMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        val shouldExitNow = synchronized(probeStateLock) {
            val hasCompletedResult = completedResult != null
            if (hasCompletedResult) {
                completedResult = null
            }
            hasCompletedResult
        }
        if (shouldExitNow) {
            scheduleCleanProcessExit(delayMs = UNBIND_EXIT_DELAY_MS, replaceExisting = true)
        }
        return false
    }

    private fun handleStartProbe(replyTo: Messenger?, extras: Bundle?) {
        cancelPendingProcessExit()
        // Immediately report remote PID before touching LiteRT or starting native driver loading.
        sendPidHandshake(replyTo)

        val immediateResult: AiProbeResult?
        val shouldLaunchWorker: Boolean
        synchronized(probeStateLock) {
            val cached = completedResult
            if (cached != null) {
                immediateResult = cached
                shouldLaunchWorker = false
            } else {
                if (replyTo != null) {
                    replyTargets.add(replyTo)
                }
                if (probeRunning) {
                    immediateResult = null
                    shouldLaunchWorker = false
                } else {
                    probeRunning = true
                    immediateResult = null
                    shouldLaunchWorker = true
                }
            }
        }

        if (immediateResult != null) {
            sendProbeResult(replyTo, immediateResult)
            return
        }
        if (!shouldLaunchWorker) return

        val deviceModelKey = extras?.getString(EXTRA_DEVICE_MODEL_KEY).orEmpty()
        val requestedStagingDir = extras?.getString(EXTRA_STAGING_CACHE_DIR)
        val safeStagingDir = resolveSafeStagingDir(
            baseCodeCacheDir = safeCodeCacheDir(),
            deviceModelKey = deviceModelKey,
            requestedPath = requestedStagingDir
        )

        Thread({
            val probeFinishedLatch = CountDownLatch(1)
            startInternalWatchdog(probeFinishedLatch)

            val result = try {
                if (safeStagingDir == null) {
                    AiProbeResult(
                        status = AiProbeStatus.XNNPACK_ONLY,
                        reason = AiProbeReason.GPU_INIT_ERROR,
                        details = "Invalid or out-of-bounds staging cache path for deviceModelKey"
                    )
                } else {
                    AiProbeExecutionEngine(createAndroidBackendRunner()).executeProbe(
                        deviceModelKey = deviceModelKey,
                        stagingCacheDir = safeStagingDir.absolutePath
                    )
                }
            } catch (t: Throwable) {
                safeLogE("Unhandled error inside :ai_probe worker", t)
                AiProbeResult(
                    status = AiProbeStatus.XNNPACK_ONLY,
                    reason = AiProbeReason.GPU_INIT_ERROR,
                    details = "Unhandled probe error: ${t.message ?: t::class.java.simpleName}"
                )
            } finally {
                probeFinishedLatch.countDown()
            }

            val targetsToNotify: List<Messenger>
            synchronized(probeStateLock) {
                probeRunning = false
                completedResult = result
                targetsToNotify = replyTargets.toList()
                replyTargets.clear()
            }

            for (target in targetsToNotify) {
                sendProbeResult(target, result)
            }
            stopSelf()
            // Primary exit happens cleanly inside onUnbind() once the main process unbinds;
            // this fallback timer prevents an orphaned `:ai_probe` process if the client dies first.
            scheduleCleanProcessExit(delayMs = FALLBACK_EXIT_DELAY_MS, replaceExisting = false)
        }, "AiProbe-Worker").apply {
            isDaemon = true
            start()
        }
    }

    private fun createAndroidBackendRunner(): ProbeBackendRunner {
        val safeContext = applicationContext ?: this
        return object : ProbeBackendRunner {
            override fun checkGpuSupported(): ProbeGpuSupportCheck = try {
                val supported = CompatibilityList().use { it.isDelegateSupportedOnThisDevice }
                if (supported) ProbeGpuSupportCheck.Supported else ProbeGpuSupportCheck.Unsupported
            } catch (t: Throwable) {
                safeLogW("CompatibilityList check threw ${t::class.java.simpleName}: ${t.message}")
                ProbeGpuSupportCheck.Error("${t::class.java.simpleName}: ${t.message}")
            }

            override fun runBackendBenchmark(
                backendMode: AiBackendMode,
                stagingCacheDir: String?,
                modelToken: String?,
                inputBuffer: ByteBuffer,
                outputBuffer: Array<Array<FloatArray>>
            ): ProbeBackendRunOutcome {
                val detector = HalalifyGenderDetector()
                return try {
                    val initStartNs = System.nanoTime()
                    val initialized = detector.initialize(
                        context = safeContext,
                        backendMode = backendMode,
                        serializationDir = stagingCacheDir,
                        modelToken = modelToken,
                        allowXnnpackFallback = false
                    )
                    val initDurationMs = ((System.nanoTime() - initStartNs) / 1_000_000L).coerceAtLeast(0L)
                    if (!initialized) {
                        return ProbeBackendRunOutcome.Failure("$backendMode delegate initialization failed")
                    }
                    val warmupUs = detector.runRawInferenceMicrosForProbe(inputBuffer, outputBuffer)
                    if (warmupUs < 0L) {
                        return ProbeBackendRunOutcome.Failure("$backendMode warmup inference failed")
                    }
                    val samples = LongArray(TIMED_RUN_COUNT)
                    for (i in 0 until TIMED_RUN_COUNT) {
                        val elapsedUs = detector.runRawInferenceMicrosForProbe(inputBuffer, outputBuffer)
                        if (elapsedUs < 0L) {
                            return ProbeBackendRunOutcome.Failure("$backendMode timed run #$i failed")
                        }
                        samples[i] = elapsedUs
                    }
                    ProbeBackendRunOutcome.Success(
                        medianMicros = AiProbeExecutionEngine.computeMedian(samples),
                        initDurationMs = initDurationMs
                    )
                } catch (t: Throwable) {
                    safeLogW("Probe backend $backendMode threw ${t::class.java.simpleName}: ${t.message}")
                    ProbeBackendRunOutcome.Failure("${t::class.java.simpleName}: ${t.message}")
                } finally {
                    detector.close()
                }
            }

            override fun cleanStagingDir(stagingCacheDir: String?) {
                cleanConstrainedStagingDir(safeCodeCacheDir(), stagingCacheDir)
            }
        }
    }

    private fun safeCodeCacheDir(): File {
        val safeContext = applicationContext ?: this
        return safeContext.codeCacheDir ?: safeContext.cacheDir ?: File(safeContext.filesDir, "code_cache")
    }

    private fun sendPidHandshake(replyTo: Messenger?) {
        if (replyTo == null) return
        val handshake = Message.obtain(null, MSG_PID_HANDSHAKE, Process.myPid(), 0)
        try {
            replyTo.send(handshake)
        } catch (e: RemoteException) {
            safeLogW("Failed sending MSG_PID_HANDSHAKE: ${e.message}")
        }
    }

    private fun sendProbeResult(replyTo: Messenger?, result: AiProbeResult) {
        if (replyTo == null) return
        val message = Message.obtain(null, MSG_PROBE_RESULT).apply {
            data = toResultBundle(result)
        }
        try {
            replyTo.send(message)
        } catch (e: RemoteException) {
            safeLogW("Failed sending MSG_PROBE_RESULT: ${e.message}")
        }
    }

    private fun startInternalWatchdog(probeFinishedLatch: CountDownLatch) {
        Thread({
            try {
                val finished = probeFinishedLatch.await(INTERNAL_HALT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (!finished) {
                    safeLogW("Internal probe watchdog expired (${INTERNAL_HALT_TIMEOUT_MS}ms); halting :ai_probe")
                    Runtime.getRuntime().halt(0)
                }
            } catch (e: InterruptedException) {
                safeLogW("Internal probe watchdog interrupted: ${e.message}")
                Thread.currentThread().interrupt()
            }
        }, "AiProbe-Watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun cancelPendingProcessExit() {
        val toCancel = synchronized(probeStateLock) {
            pendingExitRunnable?.also { pendingExitRunnable = null }
        }
        if (toCancel != null) {
            mainExitHandler.removeCallbacks(toCancel)
        }
    }

    private fun scheduleCleanProcessExit(delayMs: Long, replaceExisting: Boolean) {
        if (delayMs <= 0L) {
            cancelPendingProcessExit()
            val shouldExitNow = synchronized(probeStateLock) { !probeRunning }
            if (!shouldExitNow) return
            Thread({ exitProcess(0) }, "AiProbe-ExitNow").apply {
                isDaemon = true
                start()
            }
            return
        }
        val previousToCancel: Runnable?
        val exitRunnable = object : Runnable {
            override fun run() {
                val shouldExit = synchronized(probeStateLock) {
                    if (pendingExitRunnable !== this || probeRunning) {
                        false
                    } else {
                        pendingExitRunnable = null
                        true
                    }
                }
                if (shouldExit) {
                    exitProcess(0)
                }
            }
        }
        synchronized(probeStateLock) {
            val existing = pendingExitRunnable
            if (existing != null && !replaceExisting) {
                return
            }
            previousToCancel = existing
            pendingExitRunnable = exitRunnable
        }
        if (previousToCancel != null) {
            mainExitHandler.removeCallbacks(previousToCancel)
        }
        mainExitHandler.postDelayed(exitRunnable, delayMs)
    }

    companion object {
        private const val TAG = "AiAcceleratorProbeSvc"

        const val MSG_START_PROBE = 1
        const val MSG_PID_HANDSHAKE = 2
        const val MSG_PROBE_RESULT = 3

        const val EXTRA_DEVICE_MODEL_KEY = "device_model_key"
        const val EXTRA_STAGING_CACHE_DIR = "staging_cache_dir"

        const val EXTRA_STATUS = "status"
        const val EXTRA_REASON = "reason"
        const val EXTRA_GPU_MEDIAN_MS = "gpuMedianMs"
        const val EXTRA_XNNPACK_MEDIAN_MS = "xnnpackMedianMs"
        const val EXTRA_MAX_OUTPUT_DIFF = "maxOutputDiff"
        const val EXTRA_DETAILS = "details"

        const val INTERNAL_HALT_TIMEOUT_MS = 40_000L
        private const val UNBIND_EXIT_DELAY_MS = 250L
        private const val FALLBACK_EXIT_DELAY_MS = 2_500L
        private const val TIMED_RUN_COUNT = 2

        internal fun computeMedianMs(samples: LongArray): Long = AiProbeExecutionEngine.computeMedian(samples)

        /**
         * Resolves and canonically confines the IPC staging cache directory to
         * `<baseCodeCacheDir>/litert_gpu_staging/<deviceModelKey>` to prevent path traversal (CWE-22).
         */
        internal fun resolveSafeStagingDir(
            baseCodeCacheDir: File,
            deviceModelKey: String,
            requestedPath: String?
        ): File? {
            if (!AiAcceleratorPolicyStore.CACHE_KEY_REGEX.matches(deviceModelKey)) {
                safeLogW("Rejected invalid deviceModelKey in :ai_probe: '$deviceModelKey'")
                return null
            }
            return try {
                val allowedRoot = File(baseCodeCacheDir, AiAcceleratorPolicyStore.STAGING_CACHE_ROOT).canonicalFile
                val expectedDir = File(allowedRoot, deviceModelKey).canonicalFile
                if (expectedDir.parentFile != allowedRoot || expectedDir.name != deviceModelKey) {
                    return null
                }
                if (!requestedPath.isNullOrBlank()) {
                    val requestedCanonical = File(requestedPath).canonicalFile
                    if (requestedCanonical != expectedDir) {
                        safeLogW("Rejected out-of-bounds IPC stagingCacheDir: '$requestedPath'")
                        return null
                    }
                }
                expectedDir
            } catch (t: Throwable) {
                safeLogW("Failed resolving safe staging directory: ${t.message}")
                null
            }
        }

        internal fun cleanConstrainedStagingDir(baseCodeCacheDir: File, stagingCacheDir: String?) {
            if (stagingCacheDir.isNullOrBlank()) return
            try {
                val allowedRoot = File(baseCodeCacheDir, AiAcceleratorPolicyStore.STAGING_CACHE_ROOT).canonicalFile
                val target = File(stagingCacheDir).canonicalFile
                if (target.parentFile != allowedRoot) {
                    safeLogW("Refusing to clean out-of-bounds staging dir: '$stagingCacheDir'")
                    return
                }
                if (target.exists() && target.isDirectory) {
                    target.listFiles()?.forEach { child ->
                        if (!child.deleteRecursively()) {
                            safeLogW("Failed deleting staging file: ${child.name}")
                        }
                    }
                }
            } catch (t: Throwable) {
                safeLogW("Error cleaning staging directory: ${t.message}")
            }
        }

        internal fun toResultBundle(result: AiProbeResult): Bundle = Bundle().apply {
            val encoded = AiProbeExecutionEngine.encodeResultMap(result)
            putString(EXTRA_STATUS, encoded[EXTRA_STATUS] as String)
            putString(EXTRA_REASON, encoded[EXTRA_REASON] as String)
            putLong(EXTRA_GPU_MEDIAN_MS, encoded[EXTRA_GPU_MEDIAN_MS] as Long)
            putLong(EXTRA_XNNPACK_MEDIAN_MS, encoded[EXTRA_XNNPACK_MEDIAN_MS] as Long)
            putFloat(EXTRA_MAX_OUTPUT_DIFF, encoded[EXTRA_MAX_OUTPUT_DIFF] as Float)
            putString(EXTRA_DETAILS, encoded[EXTRA_DETAILS] as String)
        }

        internal fun fromResultBundle(bundle: Bundle?): AiProbeResult {
            if (bundle == null) {
                return AiProbeExecutionEngine.decodeResultMap(null)
            }
            val map = mapOf<String, Any?>(
                EXTRA_STATUS to bundle.getString(EXTRA_STATUS),
                EXTRA_REASON to bundle.getString(EXTRA_REASON),
                EXTRA_GPU_MEDIAN_MS to bundle.getLong(EXTRA_GPU_MEDIAN_MS, 0L),
                EXTRA_XNNPACK_MEDIAN_MS to bundle.getLong(EXTRA_XNNPACK_MEDIAN_MS, 0L),
                EXTRA_MAX_OUTPUT_DIFF to bundle.getFloat(EXTRA_MAX_OUTPUT_DIFF, 0f),
                EXTRA_DETAILS to bundle.getString(EXTRA_DETAILS)
            )
            return AiProbeExecutionEngine.decodeResultMap(map)
        }

        private fun safeLogW(msg: String) {
            try {
                Log.w(TAG, msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }

        private fun safeLogE(msg: String, tr: Throwable) {
            try {
                Log.e(TAG, msg, tr)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }
    }
}
