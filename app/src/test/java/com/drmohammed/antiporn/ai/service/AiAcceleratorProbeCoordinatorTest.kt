package com.drmohammed.antiporn.ai.service

import android.content.SharedPreferences
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorPolicyStore
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeResult
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.inference.PolicyStoreEnvironment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AiAcceleratorProbeCoordinatorTest {

    private lateinit var tempRoot: File
    private lateinit var prefs: FakeSharedPreferences
    private lateinit var policyStore: AiAcceleratorPolicyStore
    private lateinit var gateway: FakeProbeProcessGateway
    private lateinit var scheduler: FakeProbeScheduler
    private lateinit var telemetry: FakeProbeTelemetrySink
    private lateinit var engine: ProbeCoordinatorEngine

    private var clockMs = 1_700_000_000_000L
    private var teardownActive = false

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("ai_probe_coord_test").toFile()
        prefs = FakeSharedPreferences()
        val env = object : PolicyStoreEnvironment {
            override fun prefs(): SharedPreferences = prefs
            override fun codeCacheDir(): File = tempRoot
            override fun buildFingerprint(): String = "google/husky/husky:14/AP2A:user/release-keys"
            override fun modelAssetLength(assetPath: String): Long = 4_123_456L
            override fun currentTimeMs(): Long = clockMs
        }
        policyStore = AiAcceleratorPolicyStore(injectedEnv = env)
        gateway = FakeProbeProcessGateway()
        scheduler = FakeProbeScheduler()
        telemetry = FakeProbeTelemetrySink()
        engine = ProbeCoordinatorEngine(
            policyStorage = StoreBackedProbePolicyStorage(policyStore),
            gateway = gateway,
            telemetry = telemetry,
            scheduler = scheduler,
            clock = ProbeClock { clockMs },
            isTeardownInProgress = { teardownActive },
            timeoutMs = AiAcceleratorProbeCoordinator.DEFAULT_PROBE_TIMEOUT_MS
        )
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun testAlreadyDecided_gpuFp16_doesNotBindAndNotifiesListener() {
        val key = policyStore.computeDeviceModelKey()
        val saved = AiAcceleratorDecision(
            status = AiProbeStatus.GPU_FP16_VERIFIED,
            reason = AiProbeReason.GPU_VERIFIED_FP16,
            deviceModelKey = key,
            gpuMedianMs = 10L,
            xnnpackMedianMs = 30L,
            updatedAtMs = clockMs
        )
        policyStore.saveDecision(saved)

        val delivered = mutableListOf<AiAcceleratorDecision>()
        engine.ensureProbedIfNeeded { delivered.add(it) }

        assertEquals(0, gateway.bindCount)
        assertFalse(engine.isProbeInFlight())
        assertEquals(listOf(saved), delivered)
    }

    @Test
    fun testAlreadyDecided_xnnpackOnly_doesNotBindAndNotifiesListener() {
        val key = policyStore.computeDeviceModelKey()
        val saved = AiAcceleratorDecision(
            status = AiProbeStatus.XNNPACK_ONLY,
            reason = AiProbeReason.GPU_UNSUPPORTED,
            deviceModelKey = key,
            xnnpackMedianMs = 28L,
            updatedAtMs = clockMs
        )
        policyStore.saveDecision(saved)

        val delivered = mutableListOf<AiAcceleratorDecision>()
        engine.ensureProbedIfNeeded { delivered.add(it) }

        assertEquals(0, gateway.bindCount)
        assertFalse(engine.isProbeInFlight())
        assertEquals(listOf(saved), delivered)
    }

    @Test
    fun testConcurrentCalls_singleBindOnlyAndBothListenersNotified() {
        val firstCallbacks = mutableListOf<AiAcceleratorDecision>()
        val secondCallbacks = mutableListOf<AiAcceleratorDecision>()

        engine.ensureProbedIfNeeded { firstCallbacks.add(it) }
        assertTrue(engine.isProbeInFlight())
        assertEquals(1, gateway.bindCount)

        engine.ensureProbedIfNeeded { secondCallbacks.add(it) }
        assertEquals(1, gateway.bindCount)
        assertEquals(0, firstCallbacks.size)
        assertEquals(0, secondCallbacks.size)

        gateway.lastCallbacks!!.onPidReceived(4242)
        gateway.lastCallbacks!!.onResult(
            AiProbeResult(
                status = AiProbeStatus.GPU_FP16_VERIFIED,
                reason = AiProbeReason.GPU_VERIFIED_FP16,
                gpuMedianMs = 9L,
                xnnpackMedianMs = 31L,
                maxOutputDiff = 0.01f
            )
        )

        assertFalse(engine.isProbeInFlight())
        assertEquals(1, firstCallbacks.size)
        assertEquals(1, secondCallbacks.size)
        assertEquals(AiProbeStatus.GPU_FP16_VERIFIED, firstCallbacks.single().status)
        assertEquals(firstCallbacks.single(), secondCallbacks.single())
    }

    @Test
    fun testCleanGpuFp16Verified_promotesStagingCachePersistsDecisionAndNotifies() {
        val key = policyStore.computeDeviceModelKey()
        val delivered = mutableListOf<AiAcceleratorDecision>()

        engine.ensureProbedIfNeeded { delivered.add(it) }
        assertEquals(AiProbeStatus.PROBING, policyStore.readDecision().status)

        val stagingDir = File(gateway.lastStagingCacheDir!!)
        assertTrue(stagingDir.exists())
        File(stagingDir, "shader_program.bin").writeText("compiled-shader")

        gateway.lastCallbacks!!.onPidReceived(8801)
        gateway.lastCallbacks!!.onResult(
            AiProbeResult(
                status = AiProbeStatus.GPU_FP16_VERIFIED,
                reason = AiProbeReason.GPU_VERIFIED_FP16,
                gpuMedianMs = 11L,
                xnnpackMedianMs = 38L,
                maxOutputDiff = 0.02f,
                details = "OK"
            )
        )

        assertFalse(engine.isProbeInFlight())
        assertEquals(1, gateway.unbindCount)
        assertTrue("Clean probe success must not SIGKILL :ai_probe", gateway.killedPids.isEmpty())
        assertTrue(scheduler.lastScheduledHandle!!.cancelled)

        val prodCacheFile = File(policyStore.getProductionCacheDir(key), "shader_program.bin")
        assertTrue(prodCacheFile.exists())
        assertEquals("compiled-shader", prodCacheFile.readText())
        assertFalse(stagingDir.exists())

        val persisted = policyStore.readDecision()
        assertEquals(AiProbeStatus.GPU_FP16_VERIFIED, persisted.status)
        assertEquals(AiProbeReason.GPU_VERIFIED_FP16, persisted.reason)
        assertEquals(11L, persisted.gpuMedianMs)
        assertEquals(38L, persisted.xnnpackMedianMs)
        assertEquals(listOf(persisted), delivered)
        assertEquals(listOf("VERIFIED:GPU_FP16_VERIFIED"), telemetry.events)
    }

    @Test
    fun testCleanGpuSlowerThanXnnpack_purgesCachesAndPersistsXnnpackOnly() {
        val key = policyStore.computeDeviceModelKey()
        val delivered = mutableListOf<AiAcceleratorDecision>()

        engine.ensureProbedIfNeeded { delivered.add(it) }
        val stagingDir = File(gateway.lastStagingCacheDir!!)
        File(stagingDir, "shader.bin").writeText("slow-shader")

        gateway.lastCallbacks!!.onPidReceived(9001)
        gateway.lastCallbacks!!.onResult(
            AiProbeResult(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.GPU_SLOWER_THAN_XNNPACK,
                gpuMedianMs = 42L,
                xnnpackMedianMs = 30L,
                maxOutputDiff = 0.01f
            )
        )

        assertFalse(stagingDir.exists())
        assertFalse(policyStore.getProductionCacheDir(key).exists())
        val persisted = policyStore.readDecision()
        assertEquals(AiProbeStatus.XNNPACK_ONLY, persisted.status)
        assertEquals(AiProbeReason.GPU_SLOWER_THAN_XNNPACK, persisted.reason)
        assertEquals(listOf(persisted), delivered)
        assertEquals(listOf("FALLBACK:GPU_SLOWER_THAN_XNNPACK"), telemetry.events)
    }

    @Test
    fun testProbeTimeout_killsPidPurgesCacheAndPersistsTimeoutDecision() {
        val key = policyStore.computeDeviceModelKey()
        val delivered = mutableListOf<AiAcceleratorDecision>()

        engine.ensureProbedIfNeeded { delivered.add(it) }
        val stagingDir = File(gateway.lastStagingCacheDir!!)
        File(stagingDir, "partial.bin").writeText("partial")
        gateway.lastCallbacks!!.onPidReceived(5512)

        // Fire the scheduled 8,000ms timeout
        assertEquals(AiAcceleratorProbeCoordinator.DEFAULT_PROBE_TIMEOUT_MS, scheduler.lastDelayMs)
        scheduler.fireLastScheduled()

        assertFalse(engine.isProbeInFlight())
        assertEquals(1, gateway.unbindCount)
        assertEquals(listOf(5512), gateway.killedPids)
        assertFalse(stagingDir.exists())
        assertFalse(policyStore.getProductionCacheDir(key).exists())

        val persisted = policyStore.readDecision()
        assertEquals(AiProbeStatus.XNNPACK_ONLY, persisted.status)
        assertEquals(AiProbeReason.GPU_PROBE_TIMEOUT, persisted.reason)
        assertEquals(listOf(persisted), delivered)
        assertEquals(listOf("TIMEOUT:5512"), telemetry.events)

        // Late result arriving after timeout must be ignored
        gateway.lastCallbacks!!.onResult(
            AiProbeResult(
                status = AiProbeStatus.GPU_FP16_VERIFIED,
                reason = AiProbeReason.GPU_VERIFIED_FP16,
                gpuMedianMs = 10L,
                xnnpackMedianMs = 30L
            )
        )
        assertEquals(AiProbeStatus.XNNPACK_ONLY, policyStore.readDecision().status)
        assertEquals(1, delivered.size)
    }

    @Test
    fun testOnBindingDiedOrDisconnected_purgesCacheKillsPidAndPersistsCrashDecision() {
        val key = policyStore.computeDeviceModelKey()
        val delivered = mutableListOf<AiAcceleratorDecision>()

        engine.ensureProbedIfNeeded { delivered.add(it) }
        val stagingDir = File(gateway.lastStagingCacheDir!!)
        File(stagingDir, "corrupt.bin").writeText("corrupt")

        gateway.lastCallbacks!!.onPidReceived(7733)
        gateway.lastCallbacks!!.onDisconnectedOrDied("onBindingDied")

        assertFalse(engine.isProbeInFlight())
        assertTrue(scheduler.lastScheduledHandle!!.cancelled)
        assertEquals(1, gateway.unbindCount)
        assertEquals(listOf(7733), gateway.killedPids)
        assertFalse(stagingDir.exists())
        assertFalse(policyStore.getProductionCacheDir(key).exists())

        val persisted = policyStore.readDecision()
        assertEquals(AiProbeStatus.XNNPACK_ONLY, persisted.status)
        assertEquals(AiProbeReason.GPU_PROBE_CRASH, persisted.reason)
        assertEquals(listOf(persisted), delivered)
        assertEquals(listOf("CRASH:onBindingDied"), telemetry.events)
    }

    @Test
    fun testBindFailed_staysUnknownOnFirstFailureAndLocksXnnpackOnSecondFailure() {
        gateway.shouldFailBind = true
        val firstResults = mutableListOf<AiAcceleratorDecision>()
        val secondResults = mutableListOf<AiAcceleratorDecision>()

        // 1st transient bind failure -> stays UNKNOWN with transientFailures = 1
        engine.ensureProbedIfNeeded { firstResults.add(it) }
        assertFalse(engine.isProbeInFlight())
        assertTrue(scheduler.lastScheduledHandle!!.cancelled)

        val afterFirst = policyStore.readDecision()
        assertEquals(AiProbeStatus.UNKNOWN, afterFirst.status)
        assertEquals(AiProbeReason.TRANSIENT_BIND_FAILED, afterFirst.reason)
        assertEquals(1, afterFirst.transientFailures)
        assertEquals(listOf(afterFirst), firstResults)

        // 2nd transient bind failure -> locks XNNPACK_ONLY permanently
        engine.ensureProbedIfNeeded { secondResults.add(it) }
        assertFalse(engine.isProbeInFlight())

        val afterSecond = policyStore.readDecision()
        assertEquals(AiProbeStatus.XNNPACK_ONLY, afterSecond.status)
        assertEquals(AiProbeReason.TRANSIENT_BIND_FAILED, afterSecond.reason)
        assertEquals(2, afterSecond.transientFailures)
        assertEquals(listOf(afterSecond), secondResults)

        // 3rd call -> already permanently decided, does not bind again
        val bindCountBeforeThird = gateway.bindCount
        val thirdResults = mutableListOf<AiAcceleratorDecision>()
        engine.ensureProbedIfNeeded { thirdResults.add(it) }
        assertEquals(bindCountBeforeThird, gateway.bindCount)
        assertEquals(listOf(afterSecond), thirdResults)
    }

    @Test
    fun testTeardownInProgress_skipsProbeCleanlyAndNotifiesCurrentDecision() {
        teardownActive = true
        val delivered = mutableListOf<AiAcceleratorDecision>()

        engine.ensureProbedIfNeeded { delivered.add(it) }

        assertEquals(0, gateway.bindCount)
        assertFalse(engine.isProbeInFlight())
        val persisted = policyStore.readDecision()
        assertEquals(AiProbeStatus.UNKNOWN, persisted.status)
        assertEquals(listOf(persisted), delivered)
    }

    @Test
    fun testBindTimeout_triggersTransientFailureWithoutWaitingFullProbeTimeout() {
        val delivered = mutableListOf<AiAcceleratorDecision>()
        engine.ensureProbedIfNeeded { delivered.add(it) }

        assertEquals(AiAcceleratorProbeCoordinator.DEFAULT_BIND_TIMEOUT_MS, scheduler.lastDelayMs)
        scheduler.fireLastScheduled()

        assertFalse(engine.isProbeInFlight())
        assertEquals(1, gateway.unbindCount)
        val afterBindTimeout = policyStore.readDecision()
        assertEquals(AiProbeStatus.UNKNOWN, afterBindTimeout.status)
        assertEquals(AiProbeReason.TRANSIENT_BIND_FAILED, afterBindTimeout.reason)
        assertEquals(1, afterBindTimeout.transientFailures)
        assertEquals(listOf(afterBindTimeout), delivered)
    }

    @Test
    fun testLateBindCleanup_doesNotPurgePromotedCacheWhenResultAlreadyVerified() {
        val key = policyStore.computeDeviceModelKey()
        gateway.deferReturnHandleAndCompleteDuringBind = { callbacks, stagingDir ->
            File(stagingDir, "compiled.bin").writeText("good-shader")
            callbacks.onPidReceived(9191)
            callbacks.onResult(
                AiProbeResult(
                    status = AiProbeStatus.GPU_FP16_VERIFIED,
                    reason = AiProbeReason.GPU_VERIFIED_FP16,
                    gpuMedianMs = 10L,
                    xnnpackMedianMs = 30L
                )
            )
        }

        val delivered = mutableListOf<AiAcceleratorDecision>()
        engine.ensureProbedIfNeeded { delivered.add(it) }

        val prodFile = File(policyStore.getProductionCacheDir(key), "compiled.bin")
        assertTrue("Late-binding cleanup must NOT purge already-promoted verified GPU cache", prodFile.exists())
        assertEquals(AiProbeStatus.GPU_FP16_VERIFIED, policyStore.readDecision().status)
        assertEquals(1, gateway.unbindCount)
        assertTrue(gateway.killedPids.isEmpty())
    }

    @Test
    fun testComputeMedianMs_returnsSortedMiddleElement() {
        assertEquals(22L, AiAcceleratorProbeService.computeMedianMs(longArrayOf(40L, 12L, 22L)))
        assertEquals(15L, AiAcceleratorProbeService.computeMedianMs(longArrayOf(15L, 15L, 15L)))
    }

    @Test
    fun testStaleProbingStateFromInterruptedProcess_incrementsTransientFailuresAndCapsAtXnnpackOnly() {
        // Simulate a prior process that wrote PROBING then died/rebooted before finishing
        assertTrue(policyStore.markProbing())
        assertEquals(AiProbeStatus.PROBING, policyStore.readDecision().status)

        // First recovery run records 1st transient crash (transientFailures = 1) and launches a retry probe
        engine.ensureProbedIfNeeded()
        assertTrue(engine.isProbeInFlight())
        assertEquals(1, gateway.bindCount)
        assertEquals(1, policyStore.readDecision().transientFailures)

        // Simulate second process death mid-probe using a fresh engine instance against same store
        val freshEngine = ProbeCoordinatorEngine(
            policyStorage = StoreBackedProbePolicyStorage(policyStore),
            gateway = gateway,
            telemetry = telemetry,
            scheduler = scheduler,
            clock = ProbeClock { clockMs },
            isTeardownInProgress = { false }
        )
        val delivered = mutableListOf<AiAcceleratorDecision>()
        freshEngine.ensureProbedIfNeeded { delivered.add(it) }

        assertEquals("Second stale PROBING hit cap and must not launch another probe", 1, gateway.bindCount)
        assertFalse(freshEngine.isProbeInFlight())
        assertEquals(AiProbeStatus.XNNPACK_ONLY, policyStore.readDecision().status)
        assertEquals(AiProbeReason.GPU_PROBE_CRASH, policyStore.readDecision().reason)
        assertEquals(1, delivered.size)
        assertEquals(AiProbeStatus.XNNPACK_ONLY, delivered.single().status)
    }

    @Test
    fun testTransientBaselineFailureResult_retriesBeforeLockingXnnpackOnly() {
        val firstDelivered = mutableListOf<AiAcceleratorDecision>()
        engine.ensureProbedIfNeeded { firstDelivered.add(it) }
        gateway.lastCallbacks!!.onResult(
            AiProbeResult(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.PROBE_BASELINE_FAILED,
                details = "XNNPACK baseline OOM"
            )
        )
        assertEquals(AiProbeStatus.UNKNOWN, policyStore.readDecision().status)
        assertEquals(1, policyStore.readDecision().transientFailures)
        assertEquals(AiProbeStatus.UNKNOWN, firstDelivered.single().status)

        // Second baseline failure hits cap -> permanent XNNPACK_ONLY
        val secondDelivered = mutableListOf<AiAcceleratorDecision>()
        engine.ensureProbedIfNeeded { secondDelivered.add(it) }
        gateway.lastCallbacks!!.onResult(
            AiProbeResult(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.PROBE_BASELINE_FAILED,
                details = "XNNPACK baseline OOM again"
            )
        )
        assertEquals(AiProbeStatus.XNNPACK_ONLY, policyStore.readDecision().status)
        assertEquals(AiProbeReason.PROBE_BASELINE_FAILED, policyStore.readDecision().reason)
        assertEquals(AiProbeStatus.XNNPACK_ONLY, secondDelivered.single().status)
    }

    @Test
    fun testResolveSafeStagingDir_enforcesCanonicalContainmentAndKeyAllowlist() {
        val validKey = "abc123_valid-key"
        val expectedDir = File(File(tempRoot, AiAcceleratorPolicyStore.STAGING_CACHE_ROOT), validKey).canonicalFile

        assertEquals(
            expectedDir,
            AiAcceleratorProbeService.resolveSafeStagingDir(tempRoot, validKey, expectedDir.absolutePath)
        )
        assertEquals(
            expectedDir,
            AiAcceleratorProbeService.resolveSafeStagingDir(tempRoot, validKey, null)
        )
        assertEquals(
            null,
            AiAcceleratorProbeService.resolveSafeStagingDir(tempRoot, ".", expectedDir.absolutePath)
        )
        assertEquals(
            null,
            AiAcceleratorProbeService.resolveSafeStagingDir(tempRoot, "../escape", expectedDir.absolutePath)
        )
        assertEquals(
            null,
            AiAcceleratorProbeService.resolveSafeStagingDir(tempRoot, validKey, tempRoot.absolutePath)
        )
    }

    @Test
    fun testIsolatedAiProbeProcessName_matchesOnlyAiProbeSuffix() {
        assertTrue(com.drmohammed.antiporn.AntiPornApplication.isIsolatedAiProbeProcessName("com.drmohammed.antiporn:ai_probe"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedAiProbeProcessName("com.drmohammed.antiporn"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedAiProbeProcessName("com.drmohammed.antiporn:ai_probe_other"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedAiProbeProcessName(null))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedAiProbeProcessName("   "))
    }

    private class FakeProbeProcessGateway : ProbeProcessGateway {
        var shouldFailBind: Boolean = false
        var deferReturnHandleAndCompleteDuringBind: ((ProbeGatewayCallbacks, String) -> Unit)? = null
        var bindCount: Int = 0
        var unbindCount: Int = 0
        var lastDeviceModelKey: String? = null
        var lastStagingCacheDir: String? = null
        var lastCallbacks: ProbeGatewayCallbacks? = null
        val killedPids = mutableListOf<Int>()

        override fun bindAndStartProbe(
            deviceModelKey: String,
            stagingCacheDir: String,
            callbacks: ProbeGatewayCallbacks
        ): ProbeBindingHandle? {
            bindCount++
            lastDeviceModelKey = deviceModelKey
            lastStagingCacheDir = stagingCacheDir
            lastCallbacks = callbacks
            if (shouldFailBind) {
                return null
            }
            deferReturnHandleAndCompleteDuringBind?.invoke(callbacks, stagingCacheDir)
            return ProbeBindingHandle { unbindCount++ }
        }

        override fun killRemoteProbeProcess(knownPid: Int) {
            killedPids.add(knownPid)
        }
    }

    private class FakeProbeScheduler : ProbeScheduler {
        var lastDelayMs: Long = -1L
        var lastTask: Runnable? = null
        var lastScheduledHandle: FakeScheduledHandle? = null

        override fun schedule(delayMs: Long, task: Runnable): ProbeScheduledHandle {
            lastDelayMs = delayMs
            lastTask = task
            return FakeScheduledHandle().also { lastScheduledHandle = it }
        }

        fun fireLastScheduled() {
            val handle = lastScheduledHandle
            val task = lastTask
            if (handle != null && !handle.cancelled) {
                task?.run()
            }
        }
    }

    private class FakeScheduledHandle : ProbeScheduledHandle {
        var cancelled: Boolean = false
        override fun cancel() {
            cancelled = true
        }
    }

    private class FakeProbeTelemetrySink : ProbeTelemetrySink {
        val events = mutableListOf<String>()

        override fun recordVerified(result: AiProbeResult, deviceModelKey: String) {
            events.add("VERIFIED:${result.status.name}")
        }

        override fun recordFallback(result: AiProbeResult, deviceModelKey: String) {
            events.add("FALLBACK:${result.reason.name}")
        }

        override fun recordTimeout(timeoutMs: Long, knownPid: Int, deviceModelKey: String) {
            events.add("TIMEOUT:$knownPid")
        }

        override fun recordCrash(details: String, knownPid: Int, deviceModelKey: String) {
            events.add("CRASH:$details")
        }

        override fun recordTransientBindFailure(decision: AiAcceleratorDecision) {
            events.add("BIND_FAILED:${decision.transientFailures}")
        }
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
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
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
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
                applyChanges()
                return true
            }

            override fun apply() {
                applyChanges()
            }

            private fun applyChanges() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
