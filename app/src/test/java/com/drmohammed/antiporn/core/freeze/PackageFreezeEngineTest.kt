package com.drmohammed.antiporn.core.freeze

import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.telemetry.DpmErrorType
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PackageFreezeEngineTest {

    private lateinit var context: FakeTestApplicationContext
    private val backingStore = mutableSetOf<String>()
    private val suspendedState = mutableMapOf<String, Boolean>()
    private val hiddenState = mutableMapOf<String, Boolean>()
    private val hideCalls = mutableListOf<Pair<String, Boolean>>()
    private val suspendCalls = mutableListOf<Pair<List<String>, Boolean>>()
    private val rejectedByOs = mutableSetOf<String>()
    private var simulateDpmFailureOnSuspend = false
    private var simulateHiddenPostCheckFailure = false
    private var isDeviceOwner = true

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        backingStore.clear()
        suspendedState.clear()
        hiddenState.clear()
        hideCalls.clear()
        suspendCalls.clear()
        rejectedByOs.clear()
        simulateDpmFailureOnSuspend = false
        simulateHiddenPostCheckFailure = false
        isDeviceOwner = true

        FallbackHiddenPackageStore.backingSetOverride = backingStore

        PackageFreezeFallbackPolicy.extraEligiblePackagesForTest = null
        PackageFreezeFallbackPolicy.essentialImmunePackagesProvider = { emptySet() }
        PackageFreezeFallbackPolicy.activeDeviceAdminsProvider = { emptySet() }
        PackageFreezeFallbackPolicy.systemRolePackagesProvider = { emptySet() }

        PackageFreezeEngine.isDeviceOwnerProvider = { isDeviceOwner }
        PackageFreezeEngine.isSuspendedProvider = { _, pkg, _ ->
            DpmExecutionResult.Success(suspendedState[pkg] == true, 0L, "isPackageSuspendedBlocking")
        }
        PackageFreezeEngine.isHiddenProvider = { _, pkg, _ ->
            DpmExecutionResult.Success(hiddenState[pkg] == true, 0L, "isApplicationHiddenBlocking")
        }
        PackageFreezeEngine.setSuspendedProvider = { _, pkgs, suspended, _ ->
            suspendCalls.add(pkgs.toList() to suspended)
            if (simulateDpmFailureOnSuspend) {
                DpmExecutionResult.Failure(
                    errorType = DpmErrorType.SECURITY_EXCEPTION,
                    message = "boom",
                    executionTimeMs = 0L,
                    actionName = "setPackagesSuspendedBlocking",
                    cause = RuntimeException("boom")
                )
            } else {
                val rejected = pkgs.filter { suspended && it in rejectedByOs }.toTypedArray()
                pkgs.forEach { pkg ->
                    if (pkg !in rejected) {
                        suspendedState[pkg] = suspended
                    }
                }
                DpmExecutionResult.Success(rejected, 0L, "setPackagesSuspendedBlocking")
            }
        }
        PackageFreezeEngine.setHiddenProvider = { _, pkg, hidden, _ ->
            hideCalls.add(pkg to hidden)
            if (!simulateHiddenPostCheckFailure) {
                hiddenState[pkg] = hidden
            }
            DpmExecutionResult.Success(true, 0L, "setApplicationHiddenBlocking")
        }
        PackageFreezeEngine.isFallbackEligibleProvider = { ctx, pkg ->
            PackageFreezeFallbackPolicy.isEligibleForHideFallback(ctx, pkg)
        }
    }

    @After
    fun tearDown() {
        FallbackHiddenPackageStore.backingSetOverride = null
        FallbackHiddenPackageStore.resetCacheForTest()
        PackageFreezeFallbackPolicy.resetForTest()
        PackageFreezeEngine.resetForTest()
    }

    @Test
    fun `normal app suspends without calling setApplicationHidden`() {
        val outcome = PackageFreezeEngine.freezePackageBlocking(context, "com.example.social")

        assertEquals(PackageFreezeOutcome.SUSPENDED, outcome)
        assertTrue(suspendedState["com.example.social"] == true)
        assertTrue(hideCalls.isEmpty())
        assertTrue(backingStore.isEmpty())
    }

    @Test
    fun `play store rejected by suspend falls back to hide and is tracked`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        rejectedByOs.add(playStore)

        val outcome = PackageFreezeEngine.freezePackageBlocking(context, playStore)

        assertEquals(PackageFreezeOutcome.HIDDEN_FALLBACK, outcome)
        assertTrue(hiddenState[playStore] == true)
        assertTrue(FallbackHiddenPackageStore.contains(context, playStore))
        assertEquals(listOf(playStore to true), hideCalls)
    }

    @Test
    fun `non-eligible app rejected by suspend never falls back to hide`() {
        val randomApp = "com.example.launcher"
        rejectedByOs.add(randomApp)

        val outcome = PackageFreezeEngine.freezePackageBlocking(context, randomApp)

        assertEquals(PackageFreezeOutcome.FAILED, outcome)
        assertTrue(hideCalls.isEmpty())
        assertFalse(FallbackHiddenPackageStore.contains(context, randomApp))
    }

    @Test
    fun `transient DPM failure on play store never falls back to hide`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        simulateDpmFailureOnSuspend = true

        val outcome = PackageFreezeEngine.freezePackageBlocking(context, playStore)

        assertEquals(PackageFreezeOutcome.FAILED, outcome)
        assertTrue(hideCalls.isEmpty())
        assertFalse(FallbackHiddenPackageStore.contains(context, playStore))
    }

    @Test
    fun `failed post-write verification rolls back hide and does not record package`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        rejectedByOs.add(playStore)
        simulateHiddenPostCheckFailure = true

        val outcome = PackageFreezeEngine.freezePackageBlocking(context, playStore)

        assertEquals(PackageFreezeOutcome.FAILED, outcome)
        assertFalse(FallbackHiddenPackageStore.contains(context, playStore))
        assertEquals(listOf(playStore to true, playStore to false), hideCalls)
    }

    @Test
    fun `freeze fails closed when initial isHidden read fails`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        rejectedByOs.add(playStore)
        PackageFreezeEngine.isHiddenProvider = { _, _, _ ->
            DpmExecutionResult.Failure(
                errorType = DpmErrorType.SECURITY_EXCEPTION,
                message = "read failed",
                executionTimeMs = 0L,
                actionName = "isApplicationHiddenBlocking",
                cause = RuntimeException("read failed")
            )
        }

        val outcome = PackageFreezeEngine.freezePackageBlocking(context, playStore)

        assertEquals(PackageFreezeOutcome.FAILED, outcome)
        assertTrue(hideCalls.isEmpty())
        assertFalse(FallbackHiddenPackageStore.contains(context, playStore))
    }

    @Test
    fun `unfreeze keeps fallback tracking when isHidden read fails`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        hiddenState[playStore] = true
        backingStore.add(playStore)
        PackageFreezeEngine.isHiddenProvider = { _, _, _ ->
            DpmExecutionResult.Failure(
                errorType = DpmErrorType.SECURITY_EXCEPTION,
                message = "read failed",
                executionTimeMs = 0L,
                actionName = "isApplicationHiddenBlocking",
                cause = RuntimeException("read failed")
            )
        }

        val result = PackageFreezeEngine.unfreezePackageBlocking(context, playStore)

        assertFalse(result)
        assertTrue(FallbackHiddenPackageStore.contains(context, playStore))
        assertTrue(hideCalls.isEmpty())
    }

    @Test
    fun `fallback store add is case-insensitive and avoids duplicate entries`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        assertTrue(FallbackHiddenPackageStore.add(context, playStore))
        assertTrue(FallbackHiddenPackageStore.add(context, playStore.uppercase()))
        assertEquals(1, FallbackHiddenPackageStore.getAll(context).size)
    }

    @Test
    fun `already manually hidden app is not claimed by fallback store`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        hiddenState[playStore] = true

        val outcome = PackageFreezeEngine.freezePackageBlocking(context, playStore)

        assertEquals(PackageFreezeOutcome.ALREADY_FROZEN, outcome)
        assertTrue(hideCalls.isEmpty())
        assertFalse(FallbackHiddenPackageStore.contains(context, playStore))
    }

    @Test
    fun `unfreeze restores fallback-hidden play store and clears store`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        hiddenState[playStore] = true
        backingStore.add(playStore)

        val result = PackageFreezeEngine.unfreezePackageBlocking(context, playStore)

        assertTrue(result)
        assertFalse(hiddenState[playStore] == true)
        assertFalse(FallbackHiddenPackageStore.contains(context, playStore))
        assertEquals(listOf(playStore to false), hideCalls)
    }

    @Test
    fun `unfreeze does not unhide manually hidden app absent from fallback store`() {
        val manualHiddenPkg = "com.example.manual"
        hiddenState[manualHiddenPkg] = true

        val result = PackageFreezeEngine.unfreezePackageBlocking(context, manualHiddenPkg)

        assertTrue(result)
        assertTrue(hiddenState[manualHiddenPkg] == true)
        assertTrue(hideCalls.isEmpty())
    }

    @Test
    fun `fallback policy blocks active admin, essential role, and system role even if in registry`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE

        PackageFreezeFallbackPolicy.essentialImmunePackagesProvider = { setOf(playStore) }
        assertFalse(PackageFreezeFallbackPolicy.isEligibleForHideFallback(context, playStore))

        PackageFreezeFallbackPolicy.essentialImmunePackagesProvider = { emptySet() }
        PackageFreezeFallbackPolicy.activeDeviceAdminsProvider = { setOf(playStore) }
        assertFalse(PackageFreezeFallbackPolicy.isEligibleForHideFallback(context, playStore))

        PackageFreezeFallbackPolicy.activeDeviceAdminsProvider = { emptySet() }
        PackageFreezeFallbackPolicy.systemRolePackagesProvider = { setOf(playStore) }
        assertFalse(PackageFreezeFallbackPolicy.isEligibleForHideFallback(context, playStore))

        PackageFreezeFallbackPolicy.systemRolePackagesProvider = { emptySet() }
        assertTrue(PackageFreezeFallbackPolicy.isEligibleForHideFallback(context, playStore))
    }

    @Test
    fun `batch freeze handles mixed suspended, fallback-hidden, and rejected non-eligible targets`() {
        val playStore = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
        val normalApp = "com.example.normal"
        val protectedNonStore = "com.example.protected"
        rejectedByOs.addAll(listOf(playStore, protectedNonStore))

        val failed = PackageFreezeEngine.freezePackagesBlocking(
            context,
            listOf(normalApp, playStore, protectedNonStore)
        )

        assertEquals(listOf(protectedNonStore), failed)
        assertTrue(suspendedState[normalApp] == true)
        assertTrue(hiddenState[playStore] == true)
        assertTrue(FallbackHiddenPackageStore.contains(context, playStore))
        assertFalse(hiddenState[protectedNonStore] == true)
    }

    @Test
    fun `InstalledAppDto serializes and deserializes isHiddenFallback cleanly`() {
        val dto = InstalledAppDto(
            packageName = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE,
            appName = "Google Play Store",
            isSuspended = true,
            isHiddenFallback = true
        )
        val map = dto.toMap()
        assertEquals(true, map["isHiddenFallback"])
        val parsed = InstalledAppDto.fromMap(map)
        assertTrue(parsed.isHiddenFallback)
        assertTrue(parsed.isSuspended)

        val normalDto = InstalledAppDto(packageName = "com.example.app", appName = "App")
        assertFalse(normalDto.toMap().containsKey("isHiddenFallback"))
        assertFalse(InstalledAppDto.fromMap(normalDto.toMap()).isHiddenFallback)
    }
}
