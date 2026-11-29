package com.drmohammed.antiporn.wordshield

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.engine.FortressActivationResult
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.wordshield.engine.WordShieldReactionExecutor
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        WordShieldReactionExecutor.resetOverridesForTesting()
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
    fun exitOnly_clearsInputAndGoesHomeWithoutFreezing() {
        val job = WordShieldReactionExecutor.executeReaction(
            service = dummyService(),
            event = null,
            packageName = "com.android.chrome",
            config = WordShieldConfig(isEnabled = true, blockedWords = listOf("test"), reaction = WordShieldReaction.EXIT_ONLY),
            policy = DevicePolicyBundle.defaultPolicy()
        )
        assertNull(job)
        assertEquals(1, clearCalled)
        assertEquals(1, homeCalled)
        assertTrue(freezeCalls.isEmpty())
        assertTrue(recordedActions.any { it.startsWith("REACTION_EXIT_ONLY:") })
    }

    @Test
    fun exitAndFreeze_clearsGoesHomeFreezesAndPostsLocalNotification() {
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
        assertNull(job)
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
}
