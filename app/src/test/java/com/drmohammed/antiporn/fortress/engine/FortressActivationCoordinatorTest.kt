package com.drmohammed.antiporn.fortress.engine

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FortressActivationCoordinatorTest {

    private lateinit var context: FakeTestApplicationContext
    private var fakeElapsedMs = 10_000L
    private var fakeWallMs = 1_790_000_000_000L
    private var syncCount = 0
    private var isDeviceOwner = true

    @Before
    fun setUp() {
        FortressSessionController.resetForTesting()
        context = FakeTestApplicationContext()
        FortressSessionController.elapsedProvider = { fakeElapsedMs }
        FortressSessionController.wallProvider = { fakeWallMs }
        FortressSessionController.bootCountProvider = { 1 }

        syncCount = 0
        isDeviceOwner = true
        FortressActivationCoordinator.isDeviceOwnerOverride = { isDeviceOwner }
        FortressActivationCoordinator.afterMutationSyncOverride = { syncCount++ }
    }

    @After
    fun tearDown() {
        FortressActivationCoordinator.isDeviceOwnerOverride = null
        FortressActivationCoordinator.afterMutationSyncOverride = null
        TrustedTimeProvider.resetForTesting()
        FortressSessionController.resetForTesting()
    }

    @Test
    fun activateOrEscalate_returnsTargetNotFoundWhenProfileMissing() = runBlocking {
        val policy = DevicePolicyBundle.defaultPolicy()
        val result = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "non_existent_fortress",
            policy = policy
        )
        assertTrue(result is FortressActivationResult.TargetNotFound)
        assertEquals(0, syncCount)
    }

    @Test
    fun activateOrEscalate_startsWhenIdleAndEscalatesToStricterFortress() = runBlocking {
        val study = FortressProfile(
            id = "study",
            name = "Study",
            durationMinutes = 30,
            isEmergency = false,
            isInternetCutEnabled = false,
            allowedPackages = setOf("com.app.a", "com.app.b")
        )
        val emergency = FortressProfile.defaultEmergency().copy(durationMinutes = 60)
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig(listOf(emergency, study))
        )

        val startResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "study",
            policy = policy
        )
        assertTrue(startResult is FortressActivationResult.Started)
        assertEquals("study", FortressSessionController.getActiveSession(context)?.fortressId)
        assertEquals(1, syncCount)

        // Escalate from non-emergency Study to Emergency Fortress
        val escalateResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = FortressProfile.EMERGENCY_FORTRESS_ID,
            policy = policy
        )
        assertTrue(escalateResult is FortressActivationResult.Escalated)
        val activeAfter = FortressSessionController.getActiveSession(context)
        assertEquals(FortressProfile.EMERGENCY_FORTRESS_ID, activeAfter?.fortressId)
        assertTrue(activeAfter?.isEmergency == true)
        assertEquals(2, syncCount)

        // Attempting to activate less strict "study" while Emergency is active returns AlreadyActiveOrStricter
        val downgradeResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "study",
            policy = policy
        )
        assertTrue(downgradeResult is FortressActivationResult.AlreadyActiveOrStricter)
        assertEquals(FortressProfile.EMERGENCY_FORTRESS_ID, FortressSessionController.getActiveSession(context)?.fortressId)
        assertEquals(2, syncCount)
    }

    @Test
    fun activateOrEscalate_returnsDeviceOwnerRequiredWhenNotDeviceOwner() = runBlocking {
        isDeviceOwner = false
        val policy = DevicePolicyBundle.defaultPolicy()
        val result = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = FortressProfile.EMERGENCY_FORTRESS_ID,
            policy = policy
        )
        assertTrue(result is FortressActivationResult.DeviceOwnerRequired)
        assertEquals(0, syncCount)
    }
}
