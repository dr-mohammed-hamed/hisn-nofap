package com.drmohammed.antiporn.accessibility

import android.content.ComponentName
import android.os.SystemClock
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AccessibilitySelfActivatorTest {

    private var fakeElapsedMs = 10_000L

    @Before
    fun setUp() {
        fakeElapsedMs = 10_000L
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsedMs }
        AccessibilitySelfActivator.clearIntentionalDisable()
        AccessibilitySelfActivator.clearRebindAndEnableTrackingForTesting()
    }

    @After
    fun tearDown() {
        AccessibilitySelfActivator.clearIntentionalDisable()
        AccessibilitySelfActivator.clearRebindAndEnableTrackingForTesting()
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
    }

    @Test
    fun testIntentionalDisableLifecycleAndNegativeTimestampGuard() {
        assertFalse(AccessibilitySelfActivator.isIntentionalDisableActive())

        AccessibilitySelfActivator.markIntentionalDisable()
        assertTrue(AccessibilitySelfActivator.isIntentionalDisableInProgress)
        assertTrue(AccessibilitySelfActivator.isIntentionalDisableActive())

        // Within 5000ms grace window
        fakeElapsedMs += 4_999L
        assertTrue(AccessibilitySelfActivator.isIntentionalDisableActive())

        // Past 5000ms grace window -> expires and clears
        fakeElapsedMs += 2L
        assertFalse(AccessibilitySelfActivator.isIntentionalDisableActive())
        assertFalse(AccessibilitySelfActivator.isIntentionalDisableInProgress)

        // Corrupt/negative markedAt timestamp must be treated as inactive and cleared
        AccessibilitySelfActivator.markIntentionalDisable()
        val markedAtField = AccessibilitySelfActivator::class.java.getDeclaredField("intentionalDisableMarkedAtMs")
        markedAtField.isAccessible = true
        markedAtField.setLong(AccessibilitySelfActivator, -1L)

        assertFalse(AccessibilitySelfActivator.isIntentionalDisableActive())
        assertFalse(AccessibilitySelfActivator.isIntentionalDisableInProgress)
    }

    @Test
    fun testTemporarilyCloakedFlagTransitions() {
        val dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }

        // Test cloaking sets the flag to true
        AccessibilitySelfActivator.disableAndCloakSilently(dummyContext, isTemporaryCloak = true)
        assertTrue(AccessibilitySelfActivator.isTemporarilyCloaked)

        // enableSilently without forceUncloak should be skipped while cloaked
        val resultWhileCloaked = AccessibilitySelfActivator.enableSilently(dummyContext, forceUncloak = false)
        assertFalse(resultWhileCloaked)
        assertTrue(AccessibilitySelfActivator.isTemporarilyCloaked)

        // enableSilently with forceUncloak resets the flag
        AccessibilitySelfActivator.enableSilently(dummyContext, forceUncloak = true)
        assertFalse(AccessibilitySelfActivator.isTemporarilyCloaked)
    }

    @Test
    fun testColonSeparatedServiceParsingLogic() {
        val longComponent = "com.drmohammed.antiporn/com.drmohammed.antiporn.accessibility.HisnAccessibilityService"
        val shortComponent = "com.drmohammed.antiporn/.accessibility.HisnAccessibilityService"
        val otherService = "com.google.android.marvin.talkback/.TalkBackService"

        val rawServicesWithShort = "$otherService:$shortComponent"
        val tokensWithShort = rawServicesWithShort.split(":").map { it.trim() }

        assertTrue(tokensWithShort.contains(shortComponent))
        assertFalse(tokensWithShort.contains(longComponent))

        // Ensure filtering removes our service without removing talkback
        val filtered = tokensWithShort.filter { it != longComponent && it != shortComponent }
        assertEquals(listOf(otherService), filtered)

        // Ensure adding appends cleanly
        val updated = (filtered + longComponent).joinToString(":")
        assertEquals("$otherService:$longComponent", updated)
    }

    @Test
    fun testComponentMatchesCanonicalClassName() {
        assertEquals(
            "com.drmohammed.antiporn.accessibility.HisnAccessibilityService",
            HisnAccessibilityService::class.java.name
        )
    }

    @Test
    fun testRebindToggleGuardIsIndependentOfIntentionalDisableAndExpires() {
        assertFalse(AccessibilitySelfActivator.isRebindToggleActive())
        assertFalse(AccessibilitySelfActivator.isIntentionalDisableActive())

        val inProgressField = AccessibilitySelfActivator::class.java.getDeclaredField("isRebindToggleInProgress")
        inProgressField.isAccessible = true
        val endedAtField = AccessibilitySelfActivator::class.java.getDeclaredField("rebindToggleEndedAtMs")
        endedAtField.isAccessible = true

        // While rebind toggle is in progress, intentional disable must remain false
        inProgressField.setBoolean(AccessibilitySelfActivator, true)
        assertTrue(AccessibilitySelfActivator.isRebindToggleActive())
        assertFalse(AccessibilitySelfActivator.isIntentionalDisableActive())

        // After toggle ends, grace window stays active for 1500ms then expires
        inProgressField.setBoolean(AccessibilitySelfActivator, false)
        endedAtField.setLong(AccessibilitySelfActivator, fakeElapsedMs)
        fakeElapsedMs += 1_500L
        assertTrue(AccessibilitySelfActivator.isRebindToggleActive())
        assertFalse(AccessibilitySelfActivator.isIntentionalDisableActive())

        fakeElapsedMs += 1L
        assertFalse(AccessibilitySelfActivator.isRebindToggleActive())
    }

    @Test
    fun testHasRecentSilentEnableTracksMonotonicGraceWindow() {
        assertFalse(AccessibilitySelfActivator.hasRecentSilentEnable(5_000L))

        val lastEnabledField = AccessibilitySelfActivator::class.java.getDeclaredField("lastEnableSilentlySucceededAtMs")
        lastEnabledField.isAccessible = true
        lastEnabledField.setLong(AccessibilitySelfActivator, fakeElapsedMs)

        assertTrue(AccessibilitySelfActivator.hasRecentSilentEnable(5_000L))
        fakeElapsedMs += 4_999L
        assertTrue(AccessibilitySelfActivator.hasRecentSilentEnable(5_000L))
        fakeElapsedMs += 1L
        assertFalse(AccessibilitySelfActivator.hasRecentSilentEnable(5_000L))
        // Non-positive grace window always returns false
        assertFalse(AccessibilitySelfActivator.hasRecentSilentEnable(0L))
    }

    @Test
    fun testEnableSilentlyRebindToggle_returnsFalseAndDoesNotStampGraceWhenStripWriteFails() {
        val dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getContentResolver(): android.content.ContentResolver? = null
        }
        val inProgressField = AccessibilitySelfActivator::class.java.getDeclaredField("isRebindToggleInProgress")
        inProgressField.isAccessible = true
        val gateway = com.drmohammed.antiporn.core.settings.SafeSecureSettingsGateway
        val svcName = "com.drmohammed.antiporn/${HisnAccessibilityService::class.java.name}"
        try {
            var writeCalls = 0
            gateway.canWriteSecureSettingsOverride = { true }
            gateway.secureStringReader = { _, _ -> svcName }
            gateway.secureIntReader = { _, _ -> 1 }
            gateway.secureStringWriter = { _, _, _ ->
                writeCalls++
                false
            }

            assertFalse(AccessibilitySelfActivator.enableSilently(dummyContext, forceRebindToggle = true))
            assertEquals(1, writeCalls)
            assertFalse(inProgressField.getBoolean(AccessibilitySelfActivator))
            assertFalse(AccessibilitySelfActivator.isRebindToggleActive())

            writeCalls = 0
            gateway.secureStringWriter = { _, _, _ ->
                writeCalls++
                throw SecurityException("denied")
            }
            assertFalse(AccessibilitySelfActivator.enableSilently(dummyContext, forceRebindToggle = true))
            assertEquals(1, writeCalls)
            assertFalse(inProgressField.getBoolean(AccessibilitySelfActivator))
            assertFalse(AccessibilitySelfActivator.isRebindToggleActive())
        } finally {
            gateway.resetForTesting()
            AccessibilitySelfActivator.clearRebindAndEnableTrackingForTesting()
        }
    }

    @Test
    fun testEnableSilentlyRebindToggle_doesNotStampGraceWhenReAddFails_andStampsGraceOnSuccess() {
        val dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getContentResolver(): android.content.ContentResolver? = null
        }
        val inProgressField = AccessibilitySelfActivator::class.java.getDeclaredField("isRebindToggleInProgress")
        inProgressField.isAccessible = true
        val gateway = com.drmohammed.antiporn.core.settings.SafeSecureSettingsGateway
        val svcName = "com.drmohammed.antiporn/${HisnAccessibilityService::class.java.name}"
        try {
            var writeCalls = 0
            var storedServices = svcName
            gateway.canWriteSecureSettingsOverride = { true }
            gateway.secureStringReader = { _, _ -> storedServices }
            gateway.secureIntReader = { _, _ -> 1 }
            // Strip succeeds (call 1), re-add fails (call 2)
            gateway.secureStringWriter = { _, _, value ->
                writeCalls++
                if (writeCalls == 1) {
                    storedServices = value
                    true
                } else {
                    false
                }
            }

            assertFalse(AccessibilitySelfActivator.enableSilently(dummyContext, forceRebindToggle = true))
            assertEquals(2, writeCalls)
            assertFalse(inProgressField.getBoolean(AccessibilitySelfActivator))
            assertFalse(AccessibilitySelfActivator.isRebindToggleActive())

            // Both strip and re-add succeed -> returns true and stamps rebind grace window
            writeCalls = 0
            storedServices = svcName
            gateway.secureStringWriter = { _, _, value ->
                writeCalls++
                storedServices = value
                true
            }
            assertTrue(AccessibilitySelfActivator.enableSilently(dummyContext, forceRebindToggle = true))
            assertEquals(2, writeCalls)
            assertFalse(inProgressField.getBoolean(AccessibilitySelfActivator))
            assertTrue(AccessibilitySelfActivator.isRebindToggleActive())
        } finally {
            gateway.resetForTesting()
            AccessibilitySelfActivator.clearRebindAndEnableTrackingForTesting()
        }
    }
}
