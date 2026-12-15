package com.drmohammed.antiporn.wordshield

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard
import com.drmohammed.antiporn.telemetry.DpmErrorType
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.engine.FortressActivationResult
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.wordshield.engine.WordShieldReactionExecutor
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WordShieldReactionExecutorTest {

    private var clearCalled = 0
    private var homeCalled = 0
    private val freezeCalls = mutableListOf<Pair<String, Int>>()
    private val notifCalls = mutableListOf<Pair<String, Int>>()
    private val recordedActions = mutableListOf<String>()
    private var fortressResultToReturn: FortressActivationResult = FortressActivationResult.TargetNotFound
    private var lastRequestedFortressId: String? = null

    private fun dummyService(): AccessibilityService {
        return object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun getApplicationContext(): Context = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
                override fun getPackageName(): String = "com.drmohammed.antiporn"
            }
        }
    }

    @Before
    fun setUp() {
        WordShieldReactionExecutor.resetOverridesForTesting()
        clearCalled = 0
        homeCalled = 0
        freezeCalls.clear()
        notifCalls.clear()
        recordedActions.clear()
        lastRequestedFortressId = null

        WordShieldReactionExecutor.clearInputOverride = { _, _ ->
            clearCalled++
            true
        }
        WordShieldReactionExecutor.globalHomeActionOverride = { _ ->
            homeCalled++
            true
        }
        WordShieldReactionExecutor.freezeLeaseAcquirerOverride = { _, pkg, _, mins ->
            freezeCalls.add(pkg to mins)
            FreezeLeaseStore.FreezeLease(
                packageName = pkg,
                ownerShieldId = FreezeLeaseStore.SHIELD_WORD_SHIELD,
                appName = pkg,
                freezeStartEpochMs = 1_000L,
                freezeEndEpochMs = 1_000L + mins * 60_000L,
                durationMinutes = mins
            )
        }
        WordShieldReactionExecutor.freezeNotificationOverride = { _, appName, mins ->
            notifCalls.add(appName to mins)
        }
        WordShieldReactionExecutor.blackBoxRecorderOverride = { _, action, _, details ->
            recordedActions.add("$action:${details.orEmpty()}")
        }
        WordShieldReactionExecutor.fortressActivatorOverride = { _, targetId, _ ->
            lastRequestedFortressId = targetId
            fortressResultToReturn
        }
        WordShieldReactionExecutor.ioDispatcherOverride = Dispatchers.Unconfined
    }

    @After
    fun tearDown() {
        ProtectionTransitionGuard.isTeardownInProgress = false
        WordShieldReactionExecutor.resetOverridesForTesting()
        UnsuspendSafetyGuard.activeLeasesProviderOverride = null
        UnsuspendSafetyGuard.curfewBlockingOverride = null
        UnsuspendSafetyGuard.approvalsProviderOverride = null
        AppFreezeLeaseManager.immuneCheckOverride = null
    }

    @Test
    fun ownPackage_isStrictlyIgnored() {
        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.drmohammed.antiporn",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_AND_FREEZE),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        assertNull(job)
        assertEquals(0, clearCalled)
        assertEquals(0, homeCalled)
        assertTrue(freezeCalls.isEmpty())
    }

    @Test
    fun eraseOnly_clearsInputWithoutExitingOrFreezing() {
        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.ERASE_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        assertNull(job)
        assertEquals(1, clearCalled)
        assertEquals(0, homeCalled)
        assertTrue(freezeCalls.isEmpty())
        assertTrue(recordedActions.any { it.startsWith("REACTION_ERASE_ONLY:") })
        assertFalse(recordedActions.any { it.contains("test") })
    }

    @Test
    fun exitOnly_clearsInputAndGoesHomeWithoutFreezing() = runBlocking {
        WordShieldReactionExecutor.isDeviceOwnerOverride = { false }
        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        job?.join()
        assertEquals(1, clearCalled)
        assertEquals(1, homeCalled)
        assertTrue(freezeCalls.isEmpty())
        assertTrue(recordedActions.any { it.startsWith("REACTION_EXIT_ONLY:") })
    }

    @Test
    fun exitAndFreeze_clearsGoesHomeFreezesAndPostsLocalNotification() = runBlocking {
        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("test"),
                reaction = WordShieldReaction.EXIT_AND_FREEZE,
                freezeDurationMinutes = 12
            ),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        assertNotNull(job)
        job?.join()
        assertEquals(1, clearCalled)
        assertEquals(1, homeCalled)
        assertEquals(listOf("com.android.chrome" to 12), freezeCalls)
        assertEquals(listOf("com.android.chrome" to 12), notifCalls)
        assertTrue(recordedActions.any { it.startsWith("REACTION_EXIT_AND_FREEZE:") })
    }

    @Test
    fun applyFortress_started_activatesWithoutExtraFreeze() = runBlocking {
        val profile = FortressProfile.defaultEmergency()
        fortressResultToReturn = FortressActivationResult.Started(profile, 60_000L)

        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("test"),
                reaction = WordShieldReaction.APPLY_FORTRESS,
                targetFortressId = null
            ),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        job?.join()

        assertEquals(FortressProfile.EMERGENCY_FORTRESS_ID, lastRequestedFortressId)
        assertEquals(1, clearCalled)
        assertEquals(1, homeCalled)
        assertTrue(freezeCalls.isEmpty())
        assertTrue(recordedActions.any { it.startsWith("FORTRESS_ACTIVATED:") })
    }

    @Test
    fun applyFortress_deletedCustomFortress_fallsBackToFiveMinuteFreeze() = runBlocking {
        fortressResultToReturn = FortressActivationResult.TargetNotFound

        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("test"),
                reaction = WordShieldReaction.APPLY_FORTRESS,
                targetFortressId = "deleted_custom_id"
            ),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        job?.join()

        assertEquals("deleted_custom_id", lastRequestedFortressId)
        assertEquals(listOf("com.android.chrome" to 5), freezeCalls)
        assertEquals(listOf("com.android.chrome" to 5), notifCalls)
        assertTrue(recordedActions.any { it.startsWith("FORTRESS_NOT_FOUND_FALLBACK_FREEZE:") })
    }

    @Test
    fun applyFortress_alreadyActiveOrStricter_freezesCurrentAppFiveMinutesWithoutInterruptingFortress() = runBlocking {
        fortressResultToReturn = FortressActivationResult.AlreadyActiveOrStricter(
            ActiveFortressSession(
                fortressId = FortressProfile.EMERGENCY_FORTRESS_ID,
                fortressName = "Emergency",
                isEmergency = true,
                durationMinutes = 60,
                startElapsedMs = 1_000L,
                endElapsedMs = 61_000L,
                endWallMs = 1_000_060_000L,
                remainingMs = 60_000L
            )
        )

        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("test"),
                reaction = WordShieldReaction.APPLY_FORTRESS,
                targetFortressId = "custom_fortress"
            ),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        job?.join()

        assertEquals(listOf("com.android.chrome" to 5), freezeCalls)
        assertEquals(listOf("com.android.chrome" to 5), notifCalls)
        assertTrue(recordedActions.any { it.startsWith("FORTRESS_ACTIVE_FALLBACK_FREEZE:") })
    }

    @Test
    fun exitOnly_invokesPulseSuspensionForTargetPackage() {
        val pulsedPackages = mutableListOf<String>()
        WordShieldReactionExecutor.pulseSuspensionOverride = { _, pkg, _ ->
            pulsedPackages.add(pkg)
        }

        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )

        assertEquals(listOf("com.android.chrome"), pulsedPackages)
    }

    @Test
    fun eraseOnly_doesNotInvokePulseSuspension() {
        val pulsedPackages = mutableListOf<String>()
        WordShieldReactionExecutor.pulseSuspensionOverride = { _, pkg, _ ->
            pulsedPackages.add(pkg)
        }

        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.ERASE_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )

        assertTrue(pulsedPackages.isEmpty())
    }

    @Test
    fun pulseSuspension_isSkippedWhenUnsuspendGuardBlocks() = runBlocking {
        val suspendCalls = mutableListOf<Pair<String, Boolean>>()
        WordShieldReactionExecutor.isDeviceOwnerOverride = { true }
        WordShieldReactionExecutor.dpmSuspendOverride = { _, packages, suspended ->
            suspendCalls.add(packages.first() to suspended)
            DpmExecutionResult.Success(emptyArray(), 0L, "setPackagesSuspended")
        }
        UnsuspendSafetyGuard.activeLeasesProviderOverride = { _, _ -> emptyList() }
        UnsuspendSafetyGuard.curfewBlockingOverride = { _, _ -> true }
        UnsuspendSafetyGuard.approvalsProviderOverride = { emptyList() }

        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()

        assertTrue(suspendCalls.isEmpty())

        // When guard allows, pulse executes suspend(true) followed by suspend(false)
        UnsuspendSafetyGuard.curfewBlockingOverride = { _, _ -> false }
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()

        assertEquals(
            listOf("com.android.chrome" to true, "com.android.chrome" to false),
            suspendCalls
        )
    }

    @Test
    fun pulseSuspension_skipsImmuneNotDeviceOwnerAndHandlesSuspendFailureOrPostSuspendLock() = runBlocking {
        val suspendCalls = mutableListOf<Pair<String, Boolean>>()
        UnsuspendSafetyGuard.activeLeasesProviderOverride = { _, _ -> emptyList() }
        UnsuspendSafetyGuard.curfewBlockingOverride = { _, _ -> false }
        UnsuspendSafetyGuard.approvalsProviderOverride = { emptyList() }
        WordShieldReactionExecutor.dpmSuspendOverride = { _, packages, suspended ->
            suspendCalls.add(packages.first() to suspended)
            DpmExecutionResult.Success(emptyArray(), 0L, "setPackagesSuspended")
        }

        // 1. Immune package is never suspended
        WordShieldReactionExecutor.isDeviceOwnerOverride = { true }
        AppFreezeLeaseManager.immuneCheckOverride = { _, pkg -> pkg == "com.android.settings" }
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.settings",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()
        assertTrue(suspendCalls.isEmpty())
        AppFreezeLeaseManager.immuneCheckOverride = null

        // 2. Non-DO skips pulse suspension
        WordShieldReactionExecutor.isDeviceOwnerOverride = { false }
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()
        assertTrue(suspendCalls.isEmpty())

        // 3. Failed suspend(true) does not invoke suspend(false)
        WordShieldReactionExecutor.isDeviceOwnerOverride = { true }
        WordShieldReactionExecutor.dpmSuspendOverride = { _, packages, suspended ->
            suspendCalls.add(packages.first() to suspended)
            DpmExecutionResult.Failure(DpmErrorType.EXECUTION_FAILED, "failed", 0L, "setPackagesSuspended")
        }
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()
        assertEquals(listOf("com.android.chrome" to true), suspendCalls)

        // 4. Post-suspend guard blocking skips suspend(false)
        suspendCalls.clear()
        var evalCount = 0
        UnsuspendSafetyGuard.curfewBlockingOverride = { _, _ ->
            evalCount++
            evalCount >= 2
        }
        WordShieldReactionExecutor.dpmSuspendOverride = { _, packages, suspended ->
            suspendCalls.add(packages.first() to suspended)
            DpmExecutionResult.Success(emptyArray(), 0L, "setPackagesSuspended")
        }
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()
        assertEquals(listOf("com.android.chrome" to true), suspendCalls)
    }

    @Test
    fun pulseSuspension_persistsPendingMarkerRetriesUnsuspendAndChecksLatestPolicyAndTeardown() = runBlocking {
        val suspendCalls = mutableListOf<Pair<String, Boolean>>()
        val pulseMarks = mutableListOf<Pair<String, Boolean>>()
        UnsuspendSafetyGuard.activeLeasesProviderOverride = { _, _ -> emptyList() }
        UnsuspendSafetyGuard.curfewBlockingOverride = { _, _ -> false }
        UnsuspendSafetyGuard.approvalsProviderOverride = { emptyList() }
        WordShieldReactionExecutor.isDeviceOwnerOverride = { true }
        WordShieldReactionExecutor.pulseRetryDelayMsOverride = 0L
        WordShieldReactionExecutor.pendingPulseTrackerOverride = { _, pkg, pending ->
            pulseMarks.add(pkg to pending)
        }

        // 1. Transient unsuspend failure triggers bounded retry and clears pending marker once recovered
        var unsuspendAttempt = 0
        WordShieldReactionExecutor.dpmSuspendOverride = { _, packages, suspended ->
            suspendCalls.add(packages.first() to suspended)
            if (!suspended && unsuspendAttempt++ == 0) {
                DpmExecutionResult.Failure(DpmErrorType.EXECUTION_FAILED, "transient", 0L, "setPackagesSuspended")
            } else {
                DpmExecutionResult.Success(emptyArray(), 0L, "setPackagesSuspended")
            }
        }
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()
        assertEquals(
            listOf("com.android.chrome" to true, "com.android.chrome" to false, "com.android.chrome" to false),
            suspendCalls
        )
        assertEquals(listOf("com.android.chrome" to true, "com.android.chrome" to false), pulseMarks)

        // 2. Policy updated to blacklist pkg mid-pulse prevents unsuspending despite non-blacklisted trigger policy
        suspendCalls.clear()
        pulseMarks.clear()
        var policyReads = 0
        WordShieldReactionExecutor.latestPolicyProviderOverride = {
            policyReads++
            if (policyReads == 1) DevicePolicyBundle.defaultPolicy()
            else DevicePolicyBundle.defaultPolicy().copy(customBlacklistPackages = setOf("com.android.chrome"))
        }
        WordShieldReactionExecutor.dpmSuspendOverride = { _, packages, suspended ->
            suspendCalls.add(packages.first() to suspended)
            DpmExecutionResult.Success(emptyArray(), 0L, "setPackagesSuspended")
        }
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()
        assertEquals(listOf("com.android.chrome" to true), suspendCalls)
        assertEquals(listOf("com.android.chrome" to true, "com.android.chrome" to false), pulseMarks)

        // 3. Teardown flag set aborts before suspend
        suspendCalls.clear()
        ProtectionTransitionGuard.isTeardownInProgress = true
        WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )?.join()
        assertTrue(suspendCalls.isEmpty())
    }
}
