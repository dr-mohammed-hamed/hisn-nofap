package com.drmohammed.antiporn.ai.core.inference

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import androidx.annotation.WorkerThread
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import timber.log.Timber
import java.io.File
import java.security.MessageDigest

/**
 * Abstracted runtime environment for [AiAcceleratorPolicyStore] so all persistence,
 * cache-directory, PID crash-latch, and key-invalidation logic can be unit-tested on pure JVM.
 */
internal interface PolicyStoreEnvironment {
    fun prefs(): SharedPreferences
    fun codeCacheDir(): File
    fun buildFingerprint(): String
    fun modelAssetLength(assetPath: String): Long
    fun currentTimeMs(): Long
    fun currentPid(): Int = 1000
}

/**
 * Production Android implementation of [PolicyStoreEnvironment].
 */
private class AndroidPolicyStoreEnvironment(context: Context) : PolicyStoreEnvironment {
    private val appContext = context.applicationContext ?: context

    override fun prefs(): SharedPreferences =
        appContext.getSharedPreferences(AiAcceleratorPolicyStore.PREFS_NAME, Context.MODE_PRIVATE)

    override fun codeCacheDir(): File =
        appContext.codeCacheDir ?: appContext.cacheDir ?: File(appContext.filesDir, "code_cache")

    override fun buildFingerprint(): String = Build.FINGERPRINT ?: "unknown"

    override fun modelAssetLength(assetPath: String): Long = try {
        appContext.assets.openFd(assetPath).use { it.declaredLength }
    } catch (t: Throwable) {
        AiAcceleratorPolicyStore.logStoreWarning("Failed resolving asset length for $assetPath: ${t.message}")
        -1L
    }

    override fun currentTimeMs(): Long = try {
        TrustedTimeProvider.currentTimeMillis(appContext)
    } catch (t: Throwable) {
        AiAcceleratorPolicyStore.logStoreWarning("TrustedTimeProvider unavailable, using wall time: ${t.message}")
        System.currentTimeMillis()
    }

    override fun currentPid(): Int = try {
        Process.myPid()
    } catch (_: Throwable) {
        1
    }
}

/**
 * Thread-safe persistent store for LiteRT hardware acceleration decisions,
 * PID-scoped native crash-on-load latches, and atomic GPU shader serialization caches.
 */
class AiAcceleratorPolicyStore internal constructor(
    private val injectedEnv: PolicyStoreEnvironment?,
    private val modelAssetPath: String = HalalifyGenderDetector.DEFAULT_MODEL_ASSET
) {

    constructor(modelAssetPath: String = HalalifyGenderDetector.DEFAULT_MODEL_ASSET) : this(
        injectedEnv = null,
        modelAssetPath = modelAssetPath
    )

    private val instanceLock = Any()
    private var instanceGpuLoadCount: Int = 0

    @Volatile
    private var cachedDeviceModelKeyInputs: DeviceModelKeyInputs? = null

    @Volatile
    private var cachedDeviceModelKeyValue: String? = null

    private data class DeviceModelKeyInputs(
        val fingerprint: String,
        val modelAssetPath: String,
        val modelLength: Long,
        val schemaVersion: Int
    )

    private fun lockForCall(): Any = if (injectedEnv != null) instanceLock else processLock

    private fun currentInProcessGpuLoadCountLocked(): Int =
        if (injectedEnv != null) instanceGpuLoadCount else processGpuLoadCount

    private fun updateInProcessGpuLoadCountLocked(nextCount: Int) {
        if (injectedEnv != null) {
            instanceGpuLoadCount = nextCount
        } else {
            processGpuLoadCount = nextCount
        }
    }

    private fun resolveEnv(context: Context): PolicyStoreEnvironment =
        injectedEnv ?: AndroidPolicyStoreEnvironment(context)

    private fun requireInjectedEnv(): PolicyStoreEnvironment =
        requireNotNull(injectedEnv) { "Injected PolicyStoreEnvironment is required when calling without Context" }

    @WorkerThread
    fun computeDeviceModelKey(context: Context): String =
        synchronized(lockForCall()) { computeDeviceModelKeyInternal(resolveEnv(context)) }

    internal fun computeDeviceModelKey(): String =
        synchronized(lockForCall()) { computeDeviceModelKeyInternal(requireInjectedEnv()) }

    @WorkerThread
    fun readDecision(context: Context): AiAcceleratorDecision =
        synchronized(lockForCall()) { readDecisionInternal(resolveEnv(context)) }

    internal fun readDecision(): AiAcceleratorDecision =
        synchronized(lockForCall()) { readDecisionInternal(requireInjectedEnv()) }

    @JvmOverloads
    @WorkerThread
    fun saveDecision(
        context: Context,
        decision: AiAcceleratorDecision,
        clearLatch: Boolean = false
    ) {
        synchronized(lockForCall()) { saveDecisionInternal(resolveEnv(context), decision, clearLatch) }
    }

    @JvmOverloads
    internal fun saveDecision(
        decision: AiAcceleratorDecision,
        clearLatch: Boolean = false
    ) {
        synchronized(lockForCall()) { saveDecisionInternal(requireInjectedEnv(), decision, clearLatch) }
    }

    /**
     * Purges GPU shader caches, clears any crash latch, and resets persisted policy to
     * [AiProbeStatus.UNKNOWN] so the user or system can cleanly re-run the GPU probe.
     */
    @WorkerThread
    fun resetForReprobe(context: Context): AiAcceleratorDecision =
        synchronized(lockForCall()) { resetForReprobeInternal(resolveEnv(context)) }

    internal fun resetForReprobe(): AiAcceleratorDecision =
        synchronized(lockForCall()) { resetForReprobeInternal(requireInjectedEnv()) }

    /**
     * Marks the policy state as [AiProbeStatus.PROBING] unless a terminal decision
     * has already been persisted for the current device/model key.
     */
    @WorkerThread
    fun markProbing(context: Context): Boolean =
        synchronized(lockForCall()) { markProbingInternal(resolveEnv(context)) }

    internal fun markProbing(): Boolean =
        synchronized(lockForCall()) { markProbingInternal(requireInjectedEnv()) }

    /**
     * Increments [AiAcceleratorDecision.transientFailures] and promotes to permanent
     * [AiProbeStatus.XNNPACK_ONLY] once [MAX_TRANSIENT_FAILURES] is reached.
     */
    @WorkerThread
    fun recordTransientFailure(context: Context, reason: AiProbeReason): AiAcceleratorDecision =
        synchronized(lockForCall()) { recordTransientFailureInternal(resolveEnv(context), reason) }

    internal fun recordTransientFailure(reason: AiProbeReason): AiAcceleratorDecision =
        synchronized(lockForCall()) { recordTransientFailureInternal(requireInjectedEnv(), reason) }

    /**
     * Reference-counted, PID-scoped synchronous crash-on-load latch committed via
     * [SharedPreferences.Editor.commit] so an immediate native SIGSEGV inside `GpuDelegate`
     * leaves a dead-PID latch intact on next launch without false-tripping concurrent readers
     * in the same live process.
     */
    @WorkerThread
    fun setRuntimeGpuLoadInProgress(context: Context, inProgress: Boolean) {
        synchronized(lockForCall()) { setRuntimeGpuLoadInProgressInternal(resolveEnv(context), inProgress) }
    }

    internal fun setRuntimeGpuLoadInProgress(inProgress: Boolean) {
        synchronized(lockForCall()) { setRuntimeGpuLoadInProgressInternal(requireInjectedEnv(), inProgress) }
    }

    internal fun isRuntimeGpuLoadInProgress(): Boolean =
        synchronized(lockForCall()) { isRuntimeGpuLoadInProgressInternal(requireInjectedEnv()) }

    @WorkerThread
    fun getProductionCacheDir(context: Context, deviceModelKey: String): File =
        getProductionCacheDirInternal(resolveEnv(context), deviceModelKey)

    internal fun getProductionCacheDir(deviceModelKey: String): File =
        getProductionCacheDirInternal(requireInjectedEnv(), deviceModelKey)

    internal fun getStagingCacheDir(deviceModelKey: String): File =
        getStagingCacheDirInternal(requireInjectedEnv(), deviceModelKey)

    /**
     * Recreates a clean, empty staging directory for GPU shader serialization during probing.
     */
    @WorkerThread
    fun prepareStagingCacheDir(context: Context, deviceModelKey: String): File =
        synchronized(lockForCall()) { prepareStagingCacheDirInternal(resolveEnv(context), deviceModelKey) }

    internal fun prepareStagingCacheDir(deviceModelKey: String): File =
        synchronized(lockForCall()) { prepareStagingCacheDirInternal(requireInjectedEnv(), deviceModelKey) }

    /**
     * Atomically promotes a verified staging shader cache directory to production,
     * falling back to copy-to-temp-sibling + atomic rename (and full cleanup on failure).
     */
    @WorkerThread
    fun promoteStagingCacheToProduction(context: Context, deviceModelKey: String): Boolean =
        synchronized(lockForCall()) { promoteStagingCacheToProductionInternal(resolveEnv(context), deviceModelKey) }

    internal fun promoteStagingCacheToProduction(deviceModelKey: String): Boolean =
        synchronized(lockForCall()) { promoteStagingCacheToProductionInternal(requireInjectedEnv(), deviceModelKey) }

    @WorkerThread
    fun purgeAllGpuCaches(context: Context) {
        synchronized(lockForCall()) { purgeAllGpuCachesInternal(resolveEnv(context)) }
    }

    internal fun purgeAllGpuCaches() {
        synchronized(lockForCall()) { purgeAllGpuCachesInternal(requireInjectedEnv()) }
    }

    private fun computeDeviceModelKeyInternal(env: PolicyStoreEnvironment): String {
        val fingerprint = env.buildFingerprint()
        val modelLength = if (injectedEnv == null) {
            cachedAndroidAssetLengths[modelAssetPath]?.takeIf { it >= 0L }
                ?: env.modelAssetLength(modelAssetPath).also { len ->
                    if (len >= 0L) {
                        cachedAndroidAssetLengths[modelAssetPath] = len
                    }
                }
        } else {
            env.modelAssetLength(modelAssetPath)
        }
        val inputs = DeviceModelKeyInputs(
            fingerprint = fingerprint,
            modelAssetPath = modelAssetPath,
            modelLength = modelLength,
            schemaVersion = SCHEMA_VERSION
        )
        val existingInputs = cachedDeviceModelKeyInputs
        val existingKey = cachedDeviceModelKeyValue
        if (existingKey != null && existingInputs == inputs) {
            return existingKey
        }
        return buildDeviceModelKey(
            fingerprint = fingerprint,
            modelAssetPath = modelAssetPath,
            modelLength = modelLength,
            schemaVersion = SCHEMA_VERSION
        ).also { computed ->
            cachedDeviceModelKeyInputs = inputs
            cachedDeviceModelKeyValue = computed
        }
    }

    private fun readDecisionInternal(env: PolicyStoreEnvironment): AiAcceleratorDecision {
        val prefs = env.prefs()
        val currentKey = computeDeviceModelKeyInternal(env)
        val storedKey = prefs.getString(KEY_DEVICE_MODEL_KEY, null)

        if (!storedKey.isNullOrEmpty() && storedKey != currentKey) {
            logStoreWarning("Device/model key changed ($storedKey -> $currentKey); invalidating GPU policy and caches")
            clearStoredDecisionAndLatch(prefs)
            purgeAllGpuCachesInternal(env)
            return AiAcceleratorDecision(
                status = AiProbeStatus.UNKNOWN,
                reason = AiProbeReason.NONE,
                deviceModelKey = currentKey
            )
        }

        val gpuMedianMs = prefs.getLong(KEY_GPU_MEDIAN_MS, 0L)
        val xnnpackMedianMs = prefs.getLong(KEY_XNNPACK_MEDIAN_MS, 0L)

        val latchActive = prefs.getBoolean(KEY_RUNTIME_GPU_LOAD_IN_PROGRESS, false)
        val latchPid = prefs.getInt(KEY_RUNTIME_GPU_LOAD_PID, 0)
        val currentPid = env.currentPid()
        val isPriorProcessCrashLatch = latchActive &&
            currentInProcessGpuLoadCountLocked() == 0 &&
            (latchPid <= 0 || latchPid != currentPid)

        if (isPriorProcessCrashLatch) {
            logStoreWarning("Runtime GPU crash-on-load latch detected (latchPid=$latchPid, currentPid=$currentPid); downgrading to XNNPACK_ONLY")
            purgeAllGpuCachesInternal(env)
            val downgraded = AiAcceleratorDecision(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.GPU_RUNTIME_CRASH_LATCH,
                deviceModelKey = currentKey,
                gpuMedianMs = gpuMedianMs,
                xnnpackMedianMs = xnnpackMedianMs,
                transientFailures = 0,
                updatedAtMs = env.currentTimeMs()
            )
            saveDecisionInternal(env, downgraded, clearLatch = true)
            return downgraded
        }

        if (storedKey.isNullOrEmpty()) {
            return AiAcceleratorDecision(
                status = AiProbeStatus.UNKNOWN,
                reason = AiProbeReason.NONE,
                deviceModelKey = currentKey
            )
        }

        val status = parseEnum(prefs.getString(KEY_STATUS, null), AiProbeStatus.UNKNOWN)
        val reason = parseEnum(prefs.getString(KEY_REASON, null), AiProbeReason.NONE)
        val transientFailures = prefs.getInt(KEY_TRANSIENT_FAILURES, 0).coerceAtLeast(0)
        val updatedAtMs = prefs.getLong(KEY_UPDATED_AT_MS, 0L)

        return AiAcceleratorDecision(
            status = status,
            reason = reason,
            deviceModelKey = storedKey,
            gpuMedianMs = gpuMedianMs,
            xnnpackMedianMs = xnnpackMedianMs,
            transientFailures = transientFailures,
            updatedAtMs = updatedAtMs
        )
    }

    private fun saveDecisionInternal(
        env: PolicyStoreEnvironment,
        decision: AiAcceleratorDecision,
        clearLatch: Boolean = false
    ) {
        if (clearLatch) {
            updateInProcessGpuLoadCountLocked(0)
        }
        commitChecked(env.prefs(), "saveDecision(${decision.status})") { editor ->
            editor.putString(KEY_STATUS, decision.status.name)
                .putString(KEY_REASON, decision.reason.name)
                .putString(KEY_DEVICE_MODEL_KEY, decision.deviceModelKey)
                .putLong(KEY_GPU_MEDIAN_MS, decision.gpuMedianMs)
                .putLong(KEY_XNNPACK_MEDIAN_MS, decision.xnnpackMedianMs)
                .putInt(KEY_TRANSIENT_FAILURES, decision.transientFailures.coerceAtLeast(0))
                .putLong(KEY_UPDATED_AT_MS, decision.updatedAtMs)
            if (clearLatch) {
                editor.putBoolean(KEY_RUNTIME_GPU_LOAD_IN_PROGRESS, false)
                    .remove(KEY_RUNTIME_GPU_LOAD_PID)
            }
        }
    }

    private fun resetForReprobeInternal(env: PolicyStoreEnvironment): AiAcceleratorDecision {
        purgeAllGpuCachesInternal(env)
        clearStoredDecisionAndLatch(env.prefs())
        return AiAcceleratorDecision(
            status = AiProbeStatus.UNKNOWN,
            reason = AiProbeReason.NONE,
            deviceModelKey = computeDeviceModelKeyInternal(env)
        )
    }

    private fun markProbingInternal(env: PolicyStoreEnvironment): Boolean {
        val current = readDecisionInternal(env)
        if (current.status.isPermanentlyDecided()) {
            return false
        }
        val probing = current.copy(
            status = AiProbeStatus.PROBING,
            updatedAtMs = env.currentTimeMs()
        )
        saveDecisionInternal(env, probing)
        return true
    }

    private fun recordTransientFailureInternal(
        env: PolicyStoreEnvironment,
        reason: AiProbeReason
    ): AiAcceleratorDecision {
        val current = readDecisionInternal(env)
        if (current.status.isPermanentlyDecided()) {
            return current
        }

        val nextFailures = current.transientFailures + 1
        val reachedCap = nextFailures >= MAX_TRANSIENT_FAILURES
        if (reachedCap) {
            purgeAllGpuCachesInternal(env)
        }

        val updated = current.copy(
            status = if (reachedCap) AiProbeStatus.XNNPACK_ONLY else AiProbeStatus.UNKNOWN,
            reason = reason,
            transientFailures = nextFailures,
            updatedAtMs = env.currentTimeMs()
        )
        saveDecisionInternal(env, updated)
        return updated
    }

    private fun setRuntimeGpuLoadInProgressInternal(env: PolicyStoreEnvironment, inProgress: Boolean) {
        val currentCount = currentInProcessGpuLoadCountLocked()
        if (inProgress) {
            val nextCount = currentCount + 1
            updateInProcessGpuLoadCountLocked(nextCount)
            if (nextCount == 1) {
                commitChecked(env.prefs(), "setRuntimeGpuLoadInProgress(true)") { editor ->
                    editor.putBoolean(KEY_RUNTIME_GPU_LOAD_IN_PROGRESS, true)
                        .putInt(KEY_RUNTIME_GPU_LOAD_PID, env.currentPid())
                }
            }
        } else {
            val nextCount = (currentCount - 1).coerceAtLeast(0)
            updateInProcessGpuLoadCountLocked(nextCount)
            if (nextCount == 0) {
                commitChecked(env.prefs(), "setRuntimeGpuLoadInProgress(false)") { editor ->
                    editor.putBoolean(KEY_RUNTIME_GPU_LOAD_IN_PROGRESS, false)
                        .remove(KEY_RUNTIME_GPU_LOAD_PID)
                }
            }
        }
    }

    private fun isRuntimeGpuLoadInProgressInternal(env: PolicyStoreEnvironment): Boolean =
        env.prefs().getBoolean(KEY_RUNTIME_GPU_LOAD_IN_PROGRESS, false)

    private fun clearStoredDecisionAndLatch(prefs: SharedPreferences) {
        updateInProcessGpuLoadCountLocked(0)
        commitChecked(prefs, "clearStoredDecisionAndLatch") { editor ->
            editor.remove(KEY_STATUS)
                .remove(KEY_REASON)
                .remove(KEY_DEVICE_MODEL_KEY)
                .remove(KEY_GPU_MEDIAN_MS)
                .remove(KEY_XNNPACK_MEDIAN_MS)
                .remove(KEY_TRANSIENT_FAILURES)
                .remove(KEY_UPDATED_AT_MS)
                .putBoolean(KEY_RUNTIME_GPU_LOAD_IN_PROGRESS, false)
                .remove(KEY_RUNTIME_GPU_LOAD_PID)
        }
    }

    private fun getProductionCacheDirInternal(env: PolicyStoreEnvironment, deviceModelKey: String): File {
        validateCacheKeySegment(deviceModelKey)
        val root = File(env.codeCacheDir(), PROD_CACHE_ROOT).canonicalFile
        val target = File(root, deviceModelKey).canonicalFile
        require(target.parentFile == root && target.name == deviceModelKey) {
            "Production cache directory escaped root for key: '$deviceModelKey'"
        }
        return target
    }

    private fun getStagingCacheDirInternal(env: PolicyStoreEnvironment, deviceModelKey: String): File {
        validateCacheKeySegment(deviceModelKey)
        val root = File(env.codeCacheDir(), STAGING_CACHE_ROOT).canonicalFile
        val target = File(root, deviceModelKey).canonicalFile
        require(target.parentFile == root && target.name == deviceModelKey) {
            "Staging cache directory escaped root for key: '$deviceModelKey'"
        }
        return target
    }

    private fun prepareStagingCacheDirInternal(env: PolicyStoreEnvironment, deviceModelKey: String): File {
        val stagingDir = getStagingCacheDirInternal(env, deviceModelKey)
        if (stagingDir.exists()) {
            stagingDir.deleteRecursively()
        }
        stagingDir.mkdirs()
        return stagingDir
    }

    private fun promoteStagingCacheToProductionInternal(
        env: PolicyStoreEnvironment,
        deviceModelKey: String
    ): Boolean {
        val stagingDir = getStagingCacheDirInternal(env, deviceModelKey)
        if (!stagingDir.exists() || !stagingDir.isDirectory) {
            return false
        }

        val prodDir = getProductionCacheDirInternal(env, deviceModelKey)
        val parentDir = prodDir.parentFile ?: return false
        val tempDir = File(parentDir, "$deviceModelKey.tmp")
        val backupDir = File(parentDir, "$deviceModelKey.bak")
        return try {
            parentDir.mkdirs()
            if (tempDir.exists()) {
                tempDir.deleteRecursively()
            }
            if (backupDir.exists()) {
                backupDir.deleteRecursively()
            }

            if (!prodDir.exists() && stagingDir.renameTo(prodDir)) {
                return true
            }

            // Copy staging into tempDir BEFORE touching existing prodDir so failure never loses prodDir.
            val copied = stagingDir.copyRecursively(tempDir, overwrite = true)
            if (!copied || !tempDir.exists()) {
                tempDir.deleteRecursively()
                stagingDir.deleteRecursively()
                logStoreWarning("Failed atomic copy fallback for GPU staging cache ($deviceModelKey)")
                return false
            }

            var movedProdToBackup = false
            if (prodDir.exists()) {
                movedProdToBackup = prodDir.renameTo(backupDir)
                if (!movedProdToBackup) {
                    prodDir.deleteRecursively()
                }
            }

            val renamed = tempDir.renameTo(prodDir)
            stagingDir.deleteRecursively()
            if (!renamed) {
                tempDir.deleteRecursively()
                if (movedProdToBackup && backupDir.exists() && !prodDir.exists()) {
                    backupDir.renameTo(prodDir)
                }
                logStoreWarning("Failed renaming temp GPU cache to production ($deviceModelKey)")
                false
            } else {
                if (backupDir.exists()) {
                    backupDir.deleteRecursively()
                }
                true
            }
        } catch (t: Throwable) {
            tempDir.deleteRecursively()
            stagingDir.deleteRecursively()
            if (!prodDir.exists() && backupDir.exists()) {
                runCatching { backupDir.renameTo(prodDir) }
            } else {
                backupDir.deleteRecursively()
            }
            logStoreWarning("Failed to promote GPU staging cache: ${t.message}")
            false
        }
    }

    private fun purgeAllGpuCachesInternal(env: PolicyStoreEnvironment) {
        try {
            val prodRoot = File(env.codeCacheDir(), PROD_CACHE_ROOT)
            if (prodRoot.exists() && !prodRoot.deleteRecursively()) {
                logStoreWarning("Incomplete purge of GPU production cache root")
            }
        } catch (t: Throwable) {
            logStoreWarning("Failed to purge GPU production cache: ${t.message}")
        }
        try {
            val stagingRoot = File(env.codeCacheDir(), STAGING_CACHE_ROOT)
            if (stagingRoot.exists() && !stagingRoot.deleteRecursively()) {
                logStoreWarning("Incomplete purge of GPU staging cache root")
            }
        } catch (t: Throwable) {
            logStoreWarning("Failed to purge GPU staging cache: ${t.message}")
        }
    }

    @SuppressLint("ApplySharedPref", "UseKtx")
    private inline fun commitChecked(
        prefs: SharedPreferences,
        operation: String,
        block: (SharedPreferences.Editor) -> Unit
    ) {
        val editor = prefs.edit()
        block(editor)
        val committed = editor.commit()
        if (!committed) {
            logStoreWarning("SharedPreferences.commit() returned false for $operation")
        }
    }

    companion object {
        private const val TAG = "AiAcceleratorPolicyStore"
        const val PREFS_NAME = "hisn_ai_accelerator_prefs"
        const val SCHEMA_VERSION = PROBE_POLICY_VERSION
        const val MAX_TRANSIENT_FAILURES = 2

        internal const val PROD_CACHE_ROOT = "litert_gpu_cache"
        internal const val STAGING_CACHE_ROOT = "litert_gpu_staging"
        internal val CACHE_KEY_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")

        private const val KEY_STATUS = "status"
        private const val KEY_REASON = "reason"
        private const val KEY_DEVICE_MODEL_KEY = "device_model_key"
        private const val KEY_GPU_MEDIAN_MS = "gpu_median_ms"
        private const val KEY_XNNPACK_MEDIAN_MS = "xnnpack_median_ms"
        private const val KEY_TRANSIENT_FAILURES = "transient_failures"
        private const val KEY_UPDATED_AT_MS = "updated_at_ms"
        private const val KEY_RUNTIME_GPU_LOAD_IN_PROGRESS = "runtime_gpu_load_in_progress"
        private const val KEY_RUNTIME_GPU_LOAD_PID = "runtime_gpu_load_pid"

        private val processLock = Any()
        private var processGpuLoadCount: Int = 0
        private val cachedAndroidAssetLengths = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private val defaultInstance = AiAcceleratorPolicyStore()

        /**
         * Pure SHA-256 device+model cache key helper suitable for both Android and pure JVM tests.
         */
        fun buildDeviceModelKey(
            fingerprint: String,
            modelAssetPath: String,
            modelLength: Long,
            schemaVersion: Int = SCHEMA_VERSION
        ): String {
            val payload = "$fingerprint|$modelAssetPath|$modelLength|$schemaVersion"
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val hex = (b.toInt() and 0xFF).toString(16)
                    if (hex.length == 1) append('0')
                    append(hex)
                }
            }
        }

        @WorkerThread
        fun computeDeviceModelKey(context: Context): String = defaultInstance.computeDeviceModelKey(context)

        @WorkerThread
        fun readDecision(context: Context): AiAcceleratorDecision = defaultInstance.readDecision(context)

        @JvmOverloads
        @WorkerThread
        fun saveDecision(
            context: Context,
            decision: AiAcceleratorDecision,
            clearLatch: Boolean = false
        ) = defaultInstance.saveDecision(context, decision, clearLatch)

        @WorkerThread
        fun resetForReprobe(context: Context): AiAcceleratorDecision =
            defaultInstance.resetForReprobe(context)

        @WorkerThread
        fun markProbing(context: Context): Boolean = defaultInstance.markProbing(context)

        @WorkerThread
        fun recordTransientFailure(context: Context, reason: AiProbeReason): AiAcceleratorDecision =
            defaultInstance.recordTransientFailure(context, reason)

        @WorkerThread
        fun setRuntimeGpuLoadInProgress(context: Context, inProgress: Boolean) =
            defaultInstance.setRuntimeGpuLoadInProgress(context, inProgress)

        @WorkerThread
        fun getProductionCacheDir(context: Context, deviceModelKey: String): File =
            defaultInstance.getProductionCacheDir(context, deviceModelKey)

        @WorkerThread
        fun prepareStagingCacheDir(context: Context, deviceModelKey: String): File =
            defaultInstance.prepareStagingCacheDir(context, deviceModelKey)

        @WorkerThread
        fun promoteStagingCacheToProduction(context: Context, deviceModelKey: String): Boolean =
            defaultInstance.promoteStagingCacheToProduction(context, deviceModelKey)

        @WorkerThread
        fun purgeAllGpuCaches(context: Context) = defaultInstance.purgeAllGpuCaches(context)

        internal fun validateCacheKeySegment(deviceModelKey: String) {
            require(CACHE_KEY_REGEX.matches(deviceModelKey)) {
                "Invalid deviceModelKey segment: '$deviceModelKey'"
            }
        }

        private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
            if (raw.isNullOrBlank()) return fallback
            return enumValues<T>().firstOrNull { it.name == raw } ?: fallback
        }

        internal fun logStoreWarning(msg: String) {
            try {
                Timber.tag(TAG).w(msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }
    }
}
