package com.drmohammed.antiporn.fortress.engine

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.fortress.model.FortressAppMode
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
        FortressActivationCoordinator.isCurfewActiveOverride = { false }
    }

    @After
    fun tearDown() {
        FortressActivationCoordinator.isDeviceOwnerOverride = null
        FortressActivationCoordinator.afterMutationSyncOverride = null
        FortressActivationCoordinator.isCurfewActiveOverride = null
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

    @Test
    fun activateOrEscalate_escalatesFromBlockListToAllowListAndRejectsDowngradeToBlockList() = runBlocking {
        val blockList = FortressProfile(
            id = "social_block",
            name = "Social Block",
            durationMinutes = 30,
            isEmergency = false,
            isInternetCutEnabled = false,
            allowedPackages = emptySet(),
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.instagram.android")
        )
        val allowList = FortressProfile(
            id = "study_allow",
            name = "Study Allow",
            durationMinutes = 30,
            isEmergency = false,
            isInternetCutEnabled = false,
            allowedPackages = setOf("com.xodo.pdf.reader", "com.whatsapp"),
            appMode = FortressAppMode.ALLOW_LIST
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(blockList).upsert(allowList)
        )

        val startResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "social_block",
            policy = policy
        )
        assertTrue(startResult is FortressActivationResult.Started)
        assertEquals("social_block", FortressSessionController.getActiveSession(context)?.fortressId)

        // Escalate from BLOCK_LIST (which has allowedPackages = emptySet()) to ALLOW_LIST must succeed
        val escalateResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "study_allow",
            policy = policy
        )
        assertTrue(escalateResult is FortressActivationResult.Escalated)
        assertEquals("study_allow", FortressSessionController.getActiveSession(context)?.fortressId)

        // Downgrade from ALLOW_LIST back to BLOCK_LIST must be rejected
        val downgradeResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "social_block",
            policy = policy
        )
        assertTrue(downgradeResult is FortressActivationResult.AlreadyActiveOrStricter)
        assertEquals("study_allow", FortressSessionController.getActiveSession(context)?.fortressId)
    }

    @Test
    fun activateOrEscalate_escalatesWithinBlockListWhenMorePackagesBlocked() = runBlocking {
        val blockOne = FortressProfile(
            id = "block_one",
            name = "Block One",
            durationMinutes = 30,
            isEmergency = false,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.instagram.android")
        )
        val blockThree = FortressProfile(
            id = "block_three",
            name = "Block Three",
            durationMinutes = 30,
            isEmergency = false,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.instagram.android", "com.zhiliaoapp.musically", "com.snapchat.android")
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(blockOne).upsert(blockThree)
        )

        val startResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "block_one",
            policy = policy
        )
        assertTrue(startResult is FortressActivationResult.Started)

        val escalateResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "block_three",
            policy = policy
        )
        assertTrue(escalateResult is FortressActivationResult.Escalated)
        assertEquals("block_three", FortressSessionController.getActiveSession(context)?.fortressId)

        val downgradeResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "block_one",
            policy = policy
        )
        assertTrue(downgradeResult is FortressActivationResult.AlreadyActiveOrStricter)
        assertEquals("block_three", FortressSessionController.getActiveSession(context)?.fortressId)
    }

    @Test
    fun activateOrEscalate_rejectsBlockListSwitchThatUnblocksActivePackage() = runBlocking {
        val blockA = FortressProfile(
            id = "block_a",
            name = "Block A",
            durationMinutes = 30,
            isEmergency = false,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.instagram.android")
        )
        val blockBC = FortressProfile(
            id = "block_bc",
            name = "Block B C",
            durationMinutes = 60,
            isEmergency = false,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.zhiliaoapp.musically", "com.snapchat.android")
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(blockA).upsert(blockBC)
        )

        val startResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "block_a",
            policy = policy
        )
        assertTrue(startResult is FortressActivationResult.Started)

        val switchResult = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = "block_bc",
            policy = policy
        )
        assertTrue(switchResult is FortressActivationResult.AlreadyActiveOrStricter)
        assertEquals("block_a", FortressSessionController.getActiveSession(context)?.fortressId)
    }

    @Test
    fun startAndActivateFortress_rejectedWhenNightCurfewIsActive() = runBlocking {
        FortressActivationCoordinator.isCurfewActiveOverride = { true }
        val policy = DevicePolicyBundle.defaultPolicy()
        val emergency = policy.fortressesConfig.getEmergencyFortress()

        val started = FortressActivationCoordinator.startFortress(context, emergency)
        val activated = FortressActivationCoordinator.activateOrEscalateFortress(
            context = context,
            targetFortressId = emergency.id,
            policy = policy
        )

        assertTrue(!started)
        assertTrue(activated is FortressActivationResult.Failed)
        assertEquals(0, syncCount)
    }

    @Test
    fun extendActiveCurfew_rejectedWhenNotDeviceOwnerOrFortressActive() = runBlocking {
        FortressActivationCoordinator.isDeviceOwnerOverride = { false }
        FortressActivationCoordinator.isCurfewActiveOverride = { true }
        assertTrue(!FortressActivationCoordinator.extendActiveCurfew(context))

        FortressActivationCoordinator.isDeviceOwnerOverride = { true }
        FortressActivationCoordinator.isCurfewActiveOverride = { false }
        val policy = DevicePolicyBundle.defaultPolicy()
        val emergency = policy.fortressesConfig.getEmergencyFortress()
        assertTrue(FortressActivationCoordinator.startFortress(context, emergency))

        FortressActivationCoordinator.isCurfewActiveOverride = { true }
        assertTrue(!FortressActivationCoordinator.extendActiveCurfew(context))
    }

    @Test
    fun isTargetStrictlyStricter_kioskEnabledBeatsNonKiosk() {
        val nonKiosk = FortressProfile(
            id = "study",
            name = "Study",
            durationMinutes = 30,
            isEmergency = false,
            isInternetCutEnabled = true,
            allowedPackages = setOf("com.app.a"),
            isKioskModeEnabled = false
        )
        val kiosk = nonKiosk.copy(id = "study_kiosk", isKioskModeEnabled = true)
        val session = com.drmohammed.antiporn.fortress.model.ActiveFortressSession(
            fortressId = nonKiosk.id,
            fortressName = nonKiosk.name,
            isEmergency = false,
            durationMinutes = 30,
            startElapsedMs = 0L,
            endElapsedMs = 30 * 60_000L,
            endWallMs = 30 * 60_000L,
            remainingMs = 30 * 60_000L,
            isKioskModeEnabled = false
        )
        assertTrue(FortressActivationCoordinator.isTargetStrictlyStricter(kiosk, session, nonKiosk))
    }

    @Test
    fun isTargetStrictlyStricter_usesLiveSessionFlagsOverEditedPolicyProfile() {
        val activeProfileEdited = FortressProfile(
            id = "study",
            name = "Study",
            durationMinutes = 30,
            isEmergency = false,
            isInternetCutEnabled = true,
            allowedPackages = setOf("com.app.a"),
            isKioskModeEnabled = true,
            isStrictNoEarlyUnlock = true
        )
        val liveSessionNonKiosk = com.drmohammed.antiporn.fortress.model.ActiveFortressSession(
            fortressId = activeProfileEdited.id,
            fortressName = activeProfileEdited.name,
            isEmergency = false,
            durationMinutes = 30,
            startElapsedMs = 0L,
            endElapsedMs = 30 * 60_000L,
            endWallMs = 30 * 60_000L,
            remainingMs = 30 * 60_000L,
            isKioskModeEnabled = false,
            isStrictNoEarlyUnlock = false
        )
        val targetKiosk = activeProfileEdited.copy(id = "target_kiosk", isKioskModeEnabled = true, isStrictNoEarlyUnlock = false)
        assertTrue(FortressActivationCoordinator.isTargetStrictlyStricter(targetKiosk, liveSessionNonKiosk, activeProfileEdited))
    }
}
