package com.drmohammed.antiporn.ai.core.inference

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AiAcceleratorPolicyStoreTest {

    private lateinit var tempRoot: File
    private lateinit var prefs: InMemorySharedPreferences
    private var fingerprint = "google/husky/husky:14/AP2A.240905.003:user/release-keys"
    private var modelLength = 4_123_456L
    private var clockMs = 1_700_000_000_000L
    private var processPid = 1001
    private lateinit var store: AiAcceleratorPolicyStore

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("ai_policy_store_test").toFile()
        prefs = InMemorySharedPreferences()
        val env = object : PolicyStoreEnvironment {
            override fun prefs(): SharedPreferences = prefs
            override fun codeCacheDir(): File = tempRoot
            override fun buildFingerprint(): String = fingerprint
            override fun modelAssetLength(assetPath: String): Long = modelLength
            override fun currentTimeMs(): Long = clockMs
            override fun currentPid(): Int = processPid
        }
        store = AiAcceleratorPolicyStore(injectedEnv = env)
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun testBuildDeviceModelKey_isDeterministicAndSensitiveToAllInputs() {
        val k1 = AiAcceleratorPolicyStore.buildDeviceModelKey("fp1", "halalify_v2.tflite", 1000L, 1)
        val k2 = AiAcceleratorPolicyStore.buildDeviceModelKey("fp1", "halalify_v2.tflite", 1000L, 1)
        assertEquals(k1, k2)
        assertEquals(64, k1.length)

        assertNotEquals(k1, AiAcceleratorPolicyStore.buildDeviceModelKey("fp2", "halalify_v2.tflite", 1000L, 1))
        assertNotEquals(k1, AiAcceleratorPolicyStore.buildDeviceModelKey("fp1", "other.tflite", 1000L, 1))
        assertNotEquals(k1, AiAcceleratorPolicyStore.buildDeviceModelKey("fp1", "halalify_v2.tflite", 1001L, 1))
        assertNotEquals(k1, AiAcceleratorPolicyStore.buildDeviceModelKey("fp1", "halalify_v2.tflite", 1000L, 2))
    }

    @Test
    fun testEnumHelpers_toPreferredBackendAndTransientAndTerminal() {
        assertEquals(AiBackendMode.GPU_FP16, AiProbeStatus.GPU_FP16_VERIFIED.toPreferredBackend())
        assertEquals(AiBackendMode.GPU_FP32, AiProbeStatus.GPU_FP32_VERIFIED.toPreferredBackend())
        assertEquals(AiBackendMode.XNNPACK_ONLY, AiProbeStatus.UNKNOWN.toPreferredBackend())
        assertEquals(AiBackendMode.XNNPACK_ONLY, AiProbeStatus.PROBING.toPreferredBackend())
        assertEquals(AiBackendMode.XNNPACK_ONLY, AiProbeStatus.XNNPACK_ONLY.toPreferredBackend())

        assertTrue(AiProbeReason.TRANSIENT_BIND_FAILED.isTransientFailure())
        assertTrue(AiProbeReason.PROBE_BASELINE_FAILED.isTransientFailure())
        assertFalse(AiProbeReason.GPU_PROBE_CRASH.isTransientFailure())
        assertFalse(AiProbeReason.GPU_OUTPUT_MISMATCH.isTransientFailure())
        assertFalse(AiProbeReason.GPU_SLOWER_THAN_XNNPACK.isTransientFailure())
        assertFalse(AiProbeReason.NONE.isTransientFailure())

        assertTrue(AiProbeStatus.GPU_FP16_VERIFIED.isPermanentlyDecided())
        assertTrue(AiProbeStatus.GPU_FP32_VERIFIED.isPermanentlyDecided())
        assertTrue(AiProbeStatus.XNNPACK_ONLY.isPermanentlyDecided())
        assertFalse(AiProbeStatus.UNKNOWN.isPermanentlyDecided())
        assertFalse(AiProbeStatus.PROBING.isPermanentlyDecided())
    }

    @Test
    fun testReadDecision_defaultsToUnknownOnFreshStore() {
        val decision = store.readDecision()
        assertEquals(AiProbeStatus.UNKNOWN, decision.status)
        assertEquals(AiProbeReason.NONE, decision.reason)
        assertEquals(store.computeDeviceModelKey(), decision.deviceModelKey)
        assertEquals(0, decision.transientFailures)
    }

    @Test
    fun testSaveAndReadDecision_roundTripPreservesFields() {
        val key = store.computeDeviceModelKey()
        val saved = AiAcceleratorDecision(
            status = AiProbeStatus.GPU_FP16_VERIFIED,
            reason = AiProbeReason.GPU_VERIFIED_FP16,
            deviceModelKey = key,
            gpuMedianMs = 11L,
            xnnpackMedianMs = 34L,
            transientFailures = 1,
            updatedAtMs = 123456L
        )
        store.saveDecision(saved)

        val read = store.readDecision()
        assertEquals(saved, read)
    }

    @Test
    fun testReadDecision_invalidatesAndPurgesCachesWhenFingerprintOrModelChanges() {
        val oldKey = store.computeDeviceModelKey()
        store.saveDecision(
            AiAcceleratorDecision(
                status = AiProbeStatus.GPU_FP16_VERIFIED,
                reason = AiProbeReason.GPU_VERIFIED_FP16,
                deviceModelKey = oldKey,
                gpuMedianMs = 12L,
                xnnpackMedianMs = 35L
            )
        )

        val staging = store.prepareStagingCacheDir(oldKey)
        File(staging, "shader.bin").writeText("cached")
        assertTrue(store.promoteStagingCacheToProduction(oldKey))
        assertTrue(store.getProductionCacheDir(oldKey).exists())

        // Simulate OTA OS upgrade
        fingerprint = "google/husky/husky:15/AP3A.250101.001:user/release-keys"
        val newKey = store.computeDeviceModelKey()
        assertNotEquals(oldKey, newKey)

        val decision = store.readDecision()
        assertEquals(AiProbeStatus.UNKNOWN, decision.status)
        assertEquals(AiProbeReason.NONE, decision.reason)
        assertEquals(newKey, decision.deviceModelKey)
        assertEquals(0, decision.transientFailures)
        assertFalse("Old GPU cache must be purged on key invalidation", store.getProductionCacheDir(oldKey).exists())
    }

    @Test
    fun testMarkProbing_transitionsUnknownOnlyAndNeverOverwritesTerminalDecision() {
        assertTrue(store.markProbing())
        assertEquals(AiProbeStatus.PROBING, store.readDecision().status)

        val key = store.computeDeviceModelKey()
        store.saveDecision(
            AiAcceleratorDecision(
                status = AiProbeStatus.GPU_FP32_VERIFIED,
                reason = AiProbeReason.GPU_VERIFIED_FP32,
                deviceModelKey = key
            )
        )

        assertFalse(store.markProbing())
        assertEquals(AiProbeStatus.GPU_FP32_VERIFIED, store.readDecision().status)
    }

    @Test
    fun testRecordTransientFailure_capsAtMaxAndTransitionsToXnnpackOnly() {
        val key = store.computeDeviceModelKey()
        val staging = store.prepareStagingCacheDir(key)
        File(staging, "partial.bin").writeText("partial")

        // First transient failure -> stays UNKNOWN with count = 1
        val first = store.recordTransientFailure(AiProbeReason.TRANSIENT_BIND_FAILED)
        assertEquals(AiProbeStatus.UNKNOWN, first.status)
        assertEquals(AiProbeReason.TRANSIENT_BIND_FAILED, first.reason)
        assertEquals(1, first.transientFailures)

        // Mark probing preserves transient failure count
        assertTrue(store.markProbing())
        assertEquals(1, store.readDecision().transientFailures)

        // Second transient failure -> permanent XNNPACK_ONLY & purges cache
        val second = store.recordTransientFailure(AiProbeReason.TRANSIENT_BIND_FAILED)
        assertEquals(AiProbeStatus.XNNPACK_ONLY, second.status)
        assertEquals(AiProbeReason.TRANSIENT_BIND_FAILED, second.reason)
        assertEquals(AiAcceleratorPolicyStore.MAX_TRANSIENT_FAILURES, second.transientFailures)
        assertFalse(staging.exists())
    }

    @Test
    fun testCrashOnLoadLatch_sameProcessReadDoesNotTripWhilePriorDeadProcessTripsAndPurges() {
        val key = store.computeDeviceModelKey()
        val verified = AiAcceleratorDecision(
            status = AiProbeStatus.GPU_FP16_VERIFIED,
            reason = AiProbeReason.GPU_VERIFIED_FP16,
            deviceModelKey = key,
            gpuMedianMs = 10L,
            xnnpackMedianMs = 30L
        )
        store.saveDecision(verified)
        val prodDir = store.getProductionCacheDir(key)
        prodDir.mkdirs()
        File(prodDir, "corrupt_shader.bin").writeText("boom")

        // Active load in current process (PID 1001): concurrent read must NOT false-trip or purge cache
        store.setRuntimeGpuLoadInProgress(true)
        assertTrue(prefs.commitCount > 0)
        assertTrue(store.isRuntimeGpuLoadInProgress())
        val concurrentRead = store.readDecision()
        assertEquals(AiProbeStatus.GPU_FP16_VERIFIED, concurrentRead.status)
        assertTrue("Active same-process load must not purge GPU cache", prodDir.exists())

        // Simulate native SIGSEGV -> app restarts with new OS PID (2002) and fresh store instance
        processPid = 2002
        val restartedStore = AiAcceleratorPolicyStore(
            injectedEnv = object : PolicyStoreEnvironment {
                override fun prefs(): SharedPreferences = prefs
                override fun codeCacheDir(): File = tempRoot
                override fun buildFingerprint(): String = fingerprint
                override fun modelAssetLength(assetPath: String): Long = modelLength
                override fun currentTimeMs(): Long = clockMs
                override fun currentPid(): Int = processPid
            }
        )

        val afterCrash = restartedStore.readDecision()
        assertEquals(AiProbeStatus.XNNPACK_ONLY, afterCrash.status)
        assertEquals(AiProbeReason.GPU_RUNTIME_CRASH_LATCH, afterCrash.reason)
        assertFalse("Latch must be cleared after downgrade", restartedStore.isRuntimeGpuLoadInProgress())
        assertFalse("GPU cache must be purged after runtime crash latch", prodDir.exists())
    }

    @Test
    fun testCrashOnLoadLatch_refCountedOverlappingLoadsClearOnlyWhenLastFinishes() {
        store.setRuntimeGpuLoadInProgress(true)
        store.setRuntimeGpuLoadInProgress(true)
        assertTrue(store.isRuntimeGpuLoadInProgress())

        store.setRuntimeGpuLoadInProgress(false)
        assertTrue("Latch must stay active while second overlapping load is still running", store.isRuntimeGpuLoadInProgress())

        store.setRuntimeGpuLoadInProgress(false)
        assertFalse("Latch must clear once all overlapping loads finish", store.isRuntimeGpuLoadInProgress())
    }

    @Test
    fun testValidateCacheKeySegment_rejectsDotTraversalAndUnsafeCharacters() {
        val invalidKeys = listOf("", "   ", ".", "..", "../escape", "a/b", "a\\b", "key with space", "bad:key")
        for (invalid in invalidKeys) {
            var threw = false
            try {
                store.getProductionCacheDir(invalid)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for invalid cache key '$invalid'", threw)
        }
    }

    @Test
    fun testAtomicCachePromotion_replacesOldProductionAndPurgesCleanly() {
        val key = store.computeDeviceModelKey()
        val prodDir = store.getProductionCacheDir(key)
        prodDir.mkdirs()
        File(prodDir, "old.bin").writeText("stale")

        val stagingDir = store.prepareStagingCacheDir(key)
        assertTrue(stagingDir.exists())
        File(stagingDir, "new.bin").writeText("fresh-shader")

        assertTrue(store.promoteStagingCacheToProduction(key))
        assertFalse(File(prodDir, "old.bin").exists())
        assertEquals("fresh-shader", File(prodDir, "new.bin").readText())
        assertFalse(stagingDir.exists())

        store.purgeAllGpuCaches()
        assertFalse(prodDir.exists())
    }

    @Test
    fun testPromoteStagingCache_returnsFalseWhenStagingMissing() {
        val key = store.computeDeviceModelKey()
        assertFalse(store.promoteStagingCacheToProduction(key))
    }

    @Test
    fun testReadDecision_handlesCorruptEnumValuesGracefully() {
        val key = store.computeDeviceModelKey()
        prefs.edit()
            .putString("device_model_key", key)
            .putString("status", "FUTURE_UNKNOWN_ENUM")
            .putString("reason", "SOME_REMOVED_REASON")
            .commit()

        val decision = store.readDecision()
        assertEquals(AiProbeStatus.UNKNOWN, decision.status)
        assertEquals(AiProbeReason.NONE, decision.reason)
    }

    @Test
    fun testProbePolicyVersion_bumpedTo2_andResetForReprobeClearsPolicyLatchAndCaches() {
        assertEquals(2, PROBE_POLICY_VERSION)
        assertEquals(2, AiAcceleratorPolicyStore.SCHEMA_VERSION)

        val key = store.computeDeviceModelKey()
        val prodDir = store.getProductionCacheDir(key)
        prodDir.mkdirs()
        File(prodDir, "shader.bin").writeText("cached")
        store.saveDecision(
            AiAcceleratorDecision(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.GPU_PROBE_TIMEOUT,
                deviceModelKey = key
            )
        )
        store.setRuntimeGpuLoadInProgress(true)

        val reset = store.resetForReprobe()
        assertEquals(AiProbeStatus.UNKNOWN, reset.status)
        assertEquals(AiProbeReason.NONE, reset.reason)
        assertFalse(store.isRuntimeGpuLoadInProgress())
        assertFalse(prodDir.exists())
        assertEquals(AiProbeStatus.UNKNOWN, store.readDecision().status)
    }

    @Test
    fun testSaveDecisionWithClearLatch_preventsFalseCrashLatchOnRestartAfterHang() {
        val key = store.computeDeviceModelKey()
        store.setRuntimeGpuLoadInProgress(true)
        assertTrue(store.isRuntimeGpuLoadInProgress())

        store.saveDecision(
            AiAcceleratorDecision(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.GPU_RUNTIME_HANG,
                deviceModelKey = key
            ),
            clearLatch = true
        )

        assertFalse(store.isRuntimeGpuLoadInProgress())

        processPid = 3003
        val restartedStore = AiAcceleratorPolicyStore(
            injectedEnv = object : PolicyStoreEnvironment {
                override fun prefs(): SharedPreferences = prefs
                override fun codeCacheDir(): File = tempRoot
                override fun buildFingerprint(): String = fingerprint
                override fun modelAssetLength(assetPath: String): Long = modelLength
                override fun currentTimeMs(): Long = clockMs
                override fun currentPid(): Int = processPid
            }
        )
        val readAfterRestart = restartedStore.readDecision()
        assertEquals(AiProbeStatus.XNNPACK_ONLY, readAfterRestart.status)
        assertEquals(AiProbeReason.GPU_RUNTIME_HANG, readAfterRestart.reason)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        var commitCount = 0
            private set

        override fun getAll(): MutableMap<String, *> = HashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        }

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = values?.toSet()
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    pending.remove(key)
                    removals.add(key)
                }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                pending.clear()
                removals.clear()
                clearAll = true
            }

            override fun commit(): Boolean {
                commitCount++
                applyChanges()
                return true
            }

            override fun apply() {
                applyChanges()
            }

            private fun applyChanges() {
                if (clearAll) {
                    data.clear()
                }
                for (k in removals) {
                    data.remove(k)
                }
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
