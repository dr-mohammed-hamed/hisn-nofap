package com.drmohammed.antiporn.hiddenbrowser

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.engine.FortressActivationResult
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserKind
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserReactionExecutor
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HiddenBrowserReactionExecutorTest {

    private var backCalled = 0
    private var homeCalled = 0
    private var toastCalled = 0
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
        HiddenBrowserReactionExecutor.resetOverridesForTesting()
        backCalled = 0
        homeCalled = 0
        toastCalled = 0
        freezeCalls.clear()
        notifCalls.clear()
        recordedActions.clear()
        lastRequestedFortressId = null

        HiddenBrowserReactionExecutor.globalBackActionOverride = { _ ->
            backCalled++
            true
        }
        HiddenBrowserReactionExecutor.globalHomeActionOverride = { _ ->
            homeCalled++
            true
        }
        HiddenBrowserReactionExecutor.toastDisplayOverride = { _ ->
            toastCalled++
        }
        HiddenBrowserReactionExecutor.freezeLeaseAcquirerOverride = { _, pkg, _, mins ->
            freezeCalls.add(pkg to mins)
            FreezeLeaseStore.FreezeLease(
                packageName = pkg,
                ownerShieldId = FreezeLeaseStore.SHIELD_HIDDEN_BROWSER,
                appName = pkg,
                freezeStartEpochMs = 1_000L,
                freezeEndEpochMs = 1_000L + mins * 60_000L,
                durationMinutes = mins
            )
        }
        HiddenBrowserReactionExecutor.freezeNotificationOverride = { _, appName, mins ->
            notifCalls.add(appName to mins)
        }
        HiddenBrowserReactionExecutor.fortressActivatorOverride = { _, targetId, _ ->
            lastRequestedFortressId = targetId
            fortressResultToReturn
        }
        HiddenBrowserReactionExecutor.blackBoxRecorderOverride = { _, action, _, details ->
            recordedActions.add("$action:${details.orEmpty()}")
        }
        HiddenBrowserReactionExecutor.ioDispatcherOverride = Dispatchers.Unconfined
    }

    @After
    fun tearDown() {
        HiddenBrowserReactionExecutor.resetOverridesForTesting()
    }

    @Test
    fun closeOnly_sendsBackAndEscalatesToHomeOnlyWhenStillVisible() = runBlocking {
        val config = HiddenBrowserShieldConfig(
            isEnabled = true,
            reaction = HiddenBrowserReaction.CLOSE_ONLY
        )
        val policy = DevicePolicyBundle.defaultPolicy()

        val noEscalateJob = HiddenBrowserReactionExecutor.executeReaction(
            service = dummyService(),
            hostPackage = "com.whatsapp",
            browserKind = HiddenBrowserKind.WEBVIEW,
            config = config,
            policy = policy,
            isStillVisibleCheck = { false }
        )
        noEscalateJob?.join()
        assertEquals(1, backCalled)
        assertEquals(0, homeCalled)

        HiddenBrowserReactionExecutor.resetOverridesForTesting()
        setUp()

        val escalateJob = HiddenBrowserReactionExecutor.executeReaction(
            service = dummyService(),
            hostPackage = "com.whatsapp",
            browserKind = HiddenBrowserKind.CUSTOM_TAB,
            config = config,
            policy = policy,
            isStillVisibleCheck = { true }
        )
        escalateJob?.join()
        assertEquals(1, backCalled)
        assertEquals(1, homeCalled)
        assertTrue(recordedActions.any { it.startsWith("CLOSE_ONLY_ESCALATED_HOME:") })
    }

    @Test
    fun exitAndFreeze_freezesHostPackageAndNeverFreezesImmuneOrBanking() = runBlocking {
        val config = HiddenBrowserShieldConfig(
            isEnabled = true,
            reaction = HiddenBrowserReaction.EXIT_AND_FREEZE,
            freezeDurationMinutes = 10
        )
        val policy = DevicePolicyBundle.defaultPolicy()

        // Immune (own package & system settings) and banking packages must be ignored
        assertNull(
            HiddenBrowserReactionExecutor.executeReaction(
                service = dummyService(),
                hostPackage = "com.drmohammed.antiporn",
                browserKind = HiddenBrowserKind.WEBVIEW,
                config = config,
                policy = policy,
                isStillVisibleCheck = { true }
            )
        )
        assertNull(
            HiddenBrowserReactionExecutor.executeReaction(
                service = dummyService(),
                hostPackage = "com.android.settings",
                browserKind = HiddenBrowserKind.WEBVIEW,
                config = config,
                policy = policy,
                isStillVisibleCheck = { true }
            )
        )
        assertNull(
            HiddenBrowserReactionExecutor.executeReaction(
                service = dummyService(),
                hostPackage = "com.egyptianbanks.instapay",
                browserKind = HiddenBrowserKind.WEBVIEW,
                config = config,
                policy = policy,
                isStillVisibleCheck = { true }
            )
        )
        assertTrue(freezeCalls.isEmpty())

        // Targeted host package is exited and frozen
        val job = HiddenBrowserReactionExecutor.executeReaction(
            service = dummyService(),
            hostPackage = "com.whatsapp",
            browserKind = HiddenBrowserKind.CUSTOM_TAB,
            config = config,
            policy = policy,
            isStillVisibleCheck = { true }
        )
        job?.join()

        assertEquals(1, backCalled)
        assertEquals(1, homeCalled)
        assertEquals(listOf("com.whatsapp" to 10), freezeCalls)
        assertEquals(listOf("com.whatsapp" to 10), notifCalls)
        assertTrue(recordedActions.any { it.startsWith("REACTION_EXIT_AND_FREEZE:") })
    }

    @Test
    fun applyFortress_activatesFortressAndFallsBackTo5mFreezeOnTargetNotFound() = runBlocking {
        val policy = DevicePolicyBundle.defaultPolicy()

        // Case 1: Fortress started
        fortressResultToReturn = FortressActivationResult.Started(FortressProfile.defaultEmergency(), 60_000L)
        val startedJob = HiddenBrowserReactionExecutor.executeReaction(
            service = dummyService(),
            hostPackage = "com.whatsapp",
            browserKind = HiddenBrowserKind.WEBVIEW,
            config = HiddenBrowserShieldConfig(
                isEnabled = true,
                reaction = HiddenBrowserReaction.APPLY_FORTRESS,
                targetFortressId = null
            ),
            policy = policy,
            isStillVisibleCheck = { true }
        )
        startedJob?.join()
        assertEquals(FortressProfile.EMERGENCY_FORTRESS_ID, lastRequestedFortressId)
        assertTrue(freezeCalls.isEmpty())
        assertTrue(recordedActions.any { it.startsWith("FORTRESS_ACTIVATED:") })

        // Case 2: TargetNotFound -> 5m freeze fallback
        fortressResultToReturn = FortressActivationResult.TargetNotFound
        val fallbackJob = HiddenBrowserReactionExecutor.executeReaction(
            service = dummyService(),
            hostPackage = "com.whatsapp",
            browserKind = HiddenBrowserKind.WEBVIEW,
            config = HiddenBrowserShieldConfig(
                isEnabled = true,
                reaction = HiddenBrowserReaction.APPLY_FORTRESS,
                targetFortressId = "deleted_fortress"
            ),
            policy = policy,
            isStillVisibleCheck = { true }
        )
        fallbackJob?.join()
        assertEquals("deleted_fortress", lastRequestedFortressId)
        assertEquals(listOf("com.whatsapp" to 5), freezeCalls)
        assertEquals(listOf("com.whatsapp" to 5), notifCalls)
        assertTrue(recordedActions.any { it.startsWith("FORTRESS_NOT_FOUND_FALLBACK_FREEZE:") })
    }
}
