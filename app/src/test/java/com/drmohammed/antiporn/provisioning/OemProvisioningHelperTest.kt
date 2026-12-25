package com.drmohammed.antiporn.provisioning

import android.content.Context
import android.os.TestUserManager
import android.os.UserHandle
import android.os.UserManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.DeviceFingerprintCollector
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class OemProvisioningHelperTest {

    @After
    fun tearDown() {
        ActivationProfileRegistry.resetForTesting()
    }

    private fun createUserHandle(): UserHandle {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(UserHandle::class.java) as UserHandle
    }

    private class TestContext(
        private val userManager: UserManager?
    ) : android.content.ContextWrapper(null) {
        override fun getSystemService(name: String): Any? {
            return if (name == Context.USER_SERVICE) userManager else null
        }
        override fun getPackageManager(): android.content.pm.PackageManager? = null
    }

    @Test
    fun testHasConflictingProfile_nullUserManager() {
        val context = TestContext(userManager = null)
        assertFalse(OemProvisioningHelper.hasConflictingProfile(context))
    }

    @Test
    fun testHasConflictingProfile_singleUserProfile() {
        val userHandle = createUserHandle()
        val userManager = TestUserManager(listOf(userHandle))
        val context = TestContext(userManager)
        assertFalse("Single user profile should not be considered conflicting", OemProvisioningHelper.hasConflictingProfile(context))
    }

    @Test
    fun testHasConflictingProfile_multipleUserProfiles() {
        val user1 = createUserHandle()
        val user2 = createUserHandle()
        val userManager = TestUserManager(listOf(user1, user2))
        val context = TestContext(userManager)
        assertTrue("Multiple user profiles should be flagged as conflicting", OemProvisioningHelper.hasConflictingProfile(context))
    }

    @Test
    fun testHasConflictingProfile_emptyUserProfiles() {
        val userManager = TestUserManager(emptyList())
        val context = TestContext(userManager)
        assertFalse("Empty user profile list should not be conflicting", OemProvisioningHelper.hasConflictingProfile(context))
    }

    @Test
    fun testHasConflictingProfile_exceptionHandling() {
        val context = object : android.content.ContextWrapper(null) {
            override fun getSystemService(name: String): Any? {
                throw RuntimeException("Simulated security/binder error")
            }
        }
        assertFalse("Exceptions should be caught and return false safely", OemProvisioningHelper.hasConflictingProfile(context))
    }

    @Test
    fun testGetOemWarning_withConflictingProfile() {
        val user1 = createUserHandle()
        val user2 = createUserHandle()
        val userManager = TestUserManager(listOf(user1, user2))
        val context = TestContext(userManager)

        val warning = OemProvisioningHelper.getOemWarning(context)
        assertNotNull("Warning should not be null when conflicting profiles exist", warning)
        if (OemProvisioningHelper.isSamsung()) {
            assertEquals(R.string.oem_samsung_multiuser_title, warning?.titleRes)
            assertEquals(R.string.oem_samsung_multiuser_desc, warning?.descRes)
            assertEquals(true, warning?.isCritical)
        } else {
            assertEquals(R.string.dialog_danger_private_space_title, warning?.titleRes)
            assertEquals(
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    R.string.dialog_danger_private_space_desc
                } else {
                    R.string.dialog_danger_secondary_space_legacy_desc
                },
                warning?.descRes
            )
            assertEquals(true, warning?.isCritical)
        }
    }

    @Test
    fun testGetOemWarning_withoutConflictingProfile() {
        val userHandle = createUserHandle()
        val userManager = TestUserManager(listOf(userHandle))
        val context = TestContext(userManager)

        val warning = OemProvisioningHelper.getOemWarning(context)
        if (OemProvisioningHelper.isSamsung()) {
            assertNotNull("Samsung devices should show preventive warning", warning)
            assertEquals(R.string.oem_samsung_preventive_title, warning?.titleRes)
            assertEquals(R.string.oem_samsung_preventive_desc, warning?.descRes)
            assertEquals(true, warning?.isCritical)
        } else if (!OemProvisioningHelper.isXiaomi() && !OemProvisioningHelper.isRealmeOrOppo()) {
            assertNull("Warning should be null on standard devices with no conflicting profiles", warning)
        }
    }

    @Test
    fun testCheckSamsungMultiUser() {
        val user1 = createUserHandle()
        val user2 = createUserHandle()
        val userManager = TestUserManager(listOf(user1, user2))
        val context = TestContext(userManager)

        val result = OemProvisioningHelper.checkSamsungMultiUser(context)
        if (OemProvisioningHelper.isSamsung()) {
            assertTrue(result)
        } else {
            assertFalse(result)
        }
    }

    @Test
    fun testBuildAllOemWarnings_samsungWithConflictingProfile() {
        val warnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = true,
            isXiaomi = false,
            isRealmeOrOppo = false
        )
        assertEquals(1, warnings.size)
        assertEquals(R.string.oem_samsung_multiuser_title, warnings[0].titleRes)
        assertEquals(R.string.oem_samsung_multiuser_desc, warnings[0].descRes)
        assertTrue("Samsung detected conflict warning must be critical", warnings[0].isCritical)
    }

    @Test
    fun testBuildAllOemWarnings_samsungWithoutConflictingProfileShowsPreventiveWarning() {
        val warnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = false,
            isSamsung = true,
            isXiaomi = false,
            isRealmeOrOppo = false
        )
        assertEquals(1, warnings.size)
        assertEquals(R.string.oem_samsung_preventive_title, warnings[0].titleRes)
        assertEquals(R.string.oem_samsung_preventive_desc, warnings[0].descRes)
        assertTrue("Samsung preventive warning must be critical", warnings[0].isCritical)
    }

    @Test
    fun testBuildAllOemWarnings_nonSamsungWithCloneProfile() {
        val warnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = false,
            isXiaomi = false,
            isRealmeOrOppo = true,
            isOnlyCloneProfile = true
        )
        assertEquals(2, warnings.size)
        assertEquals(R.string.oem_clone_profile_warning_title, warnings[0].titleRes)
        assertEquals(R.string.oem_clone_profile_warning_desc, warnings[0].descRes)
        assertTrue("Clone profile warning must be critical", warnings[0].isCritical)
        assertEquals(R.string.oem_realme_oppo_title, warnings[1].titleRes)
        assertFalse("OPPO warning should not be critical", warnings[1].isCritical)
    }

    @Test
    fun testBuildAllOemWarnings_xiaomiWithConflictingProfile() {
        val warnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = false,
            isXiaomi = true,
            isRealmeOrOppo = false,
            isOnlyCloneProfile = true
        )
        assertEquals(2, warnings.size)
        assertEquals(R.string.oem_xiaomi_multiuser_title, warnings[0].titleRes)
        assertEquals(R.string.oem_xiaomi_multiuser_desc, warnings[0].descRes)
        assertTrue("Xiaomi Dual Apps conflict warning must be critical", warnings[0].isCritical)
        assertEquals(R.string.oem_xiaomi_title, warnings[1].titleRes)
        assertFalse("Xiaomi USB debugging notice should not be critical", warnings[1].isCritical)
    }

    @Test
    fun testBuildAllOemWarnings_xiaomiWithoutConflictingProfileShowsCalmNoticeOnly() {
        val warnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = false,
            isSamsung = false,
            isXiaomi = true,
            isRealmeOrOppo = false
        )
        assertEquals(1, warnings.size)
        assertEquals(R.string.oem_xiaomi_title, warnings[0].titleRes)
        assertEquals(R.string.oem_xiaomi_desc, warnings[0].descRes)
        assertFalse("Xiaomi USB debugging notice should not be critical", warnings[0].isCritical)
    }

    @Test
    fun testBuildAllOemWarnings_benignCloneOnly_calmForNonSamsungAndStrictForSamsung() {
        val nonSamsungWarnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = false,
            isXiaomi = false,
            isRealmeOrOppo = false,
            isOnlyCloneProfile = true,
            isBenignCloneOnly = true
        )
        assertEquals(1, nonSamsungWarnings.size)
        assertEquals(R.string.oem_benign_clone_info_title, nonSamsungWarnings[0].titleRes)
        assertEquals(R.string.oem_benign_clone_info_desc, nonSamsungWarnings[0].descRes)
        assertFalse("Benign clones on non-Samsung must be non-critical", nonSamsungWarnings[0].isCritical)

        val xiaomiWarnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = false,
            isXiaomi = true,
            isRealmeOrOppo = false,
            isOnlyCloneProfile = true,
            isBenignCloneOnly = true
        )
        assertEquals(2, xiaomiWarnings.size)
        assertEquals(R.string.oem_benign_clone_info_title, xiaomiWarnings[0].titleRes)
        assertFalse("Benign clones on Xiaomi must be non-critical", xiaomiWarnings[0].isCritical)
        assertEquals(R.string.oem_xiaomi_title, xiaomiWarnings[1].titleRes)
        assertFalse(xiaomiWarnings[1].isCritical)

        val samsungWarnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = true,
            isXiaomi = false,
            isRealmeOrOppo = false,
            isOnlyCloneProfile = true,
            isBenignCloneOnly = true
        )
        assertEquals(1, samsungWarnings.size)
        assertEquals(R.string.oem_samsung_multiuser_title, samsungWarnings[0].titleRes)
        assertEquals(R.string.oem_samsung_multiuser_desc, samsungWarnings[0].descRes)
        assertTrue("Samsung must stay strict even for benign clones", samsungWarnings[0].isCritical)
    }

    @Test
    fun testBuildAllOemWarnings_nonSamsungNonXiaomiWithPrivateSpace() {
        val nonSamsungWarnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = false,
            isXiaomi = false,
            isRealmeOrOppo = true,
            isOnlyCloneProfile = false,
            sdkInt = 35
        )
        assertEquals(2, nonSamsungWarnings.size)
        assertEquals(R.string.dialog_danger_private_space_title, nonSamsungWarnings[0].titleRes)
        assertEquals(R.string.dialog_danger_private_space_desc, nonSamsungWarnings[0].descRes)
        assertTrue("Private space warning must be critical", nonSamsungWarnings[0].isCritical)
        assertEquals(R.string.oem_realme_oppo_title, nonSamsungWarnings[1].titleRes)
        assertFalse("Realme/OPPO warning should not be critical", nonSamsungWarnings[1].isCritical)

        val api34Warnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = false,
            isXiaomi = false,
            isRealmeOrOppo = false,
            isOnlyCloneProfile = false,
            sdkInt = 34
        )
        assertEquals(R.string.dialog_danger_secondary_space_legacy_desc, api34Warnings[0].descRes)
    }

    @Test
    fun testRequiresPreActivationDangerAck_withConflictingProfile() {
        val user1 = createUserHandle()
        val user2 = createUserHandle()
        val context = TestContext(TestUserManager(listOf(user1, user2)))
        assertTrue(
            "Conflicting profiles must always require danger acknowledgment",
            OemProvisioningHelper.requiresPreActivationDangerAck(context)
        )
    }

    @Test
    fun testRequiresPreActivationDangerAck_withoutConflictingProfile() {
        val context = TestContext(TestUserManager(emptyList()))
        val requiredApi34 = OemProvisioningHelper.requiresPreActivationDangerAck(context, sdkInt = 34)
        if (OemProvisioningHelper.isSamsung() || OemProvisioningHelper.isXiaomi()) {
            assertTrue("Samsung and Xiaomi devices must require preventive danger acknowledgment", requiredApi34)
        } else {
            assertFalse("Generic API 34 devices without high-risk conflicting profiles should not require danger ack", requiredApi34)
        }
        assertTrue(
            "API 35+ devices must require preventive Private Space ack even when hidden",
            OemProvisioningHelper.requiresPreActivationDangerAck(context, sdkInt = 35)
        )
    }

    @Test
    fun testGetDangerDialogStrings_withConflictingProfile() {
        val user1 = createUserHandle()
        val user2 = createUserHandle()
        val context = TestContext(TestUserManager(listOf(user1, user2)))
        val copy = OemProvisioningHelper.getDangerDialogStrings(context)
        when {
            OemProvisioningHelper.isSamsung() -> {
                assertEquals(R.string.oem_samsung_multiuser_title, copy.titleRes)
                assertEquals(R.string.oem_samsung_multiuser_desc, copy.descRes)
            }
            OemProvisioningHelper.isXiaomi() -> {
                assertEquals(R.string.oem_xiaomi_multiuser_title, copy.titleRes)
                assertEquals(R.string.oem_xiaomi_multiuser_desc, copy.descRes)
            }
            else -> {
                assertEquals(R.string.dialog_danger_private_space_title, copy.titleRes)
                assertEquals(
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        R.string.dialog_danger_private_space_desc
                    } else {
                        R.string.dialog_danger_secondary_space_legacy_desc
                    },
                    copy.descRes
                )
            }
        }
        assertTrue("Recheck button must be enabled when conflicting profiles are detected", copy.showRecheckButton)
    }

    @Test
    fun testGetDangerDialogStrings_withoutConflictingProfile() {
        val context = TestContext(TestUserManager(emptyList()))
        val copy34 = OemProvisioningHelper.getDangerDialogStrings(context, sdkInt = 34)
        when {
            OemProvisioningHelper.isSamsung() -> assertEquals(R.string.dialog_danger_samsung_preventive_desc, copy34.descRes)
            OemProvisioningHelper.isXiaomi() -> assertEquals(R.string.dialog_danger_xiaomi_second_space_preventive_desc, copy34.descRes)
            else -> assertEquals(R.string.dialog_danger_secondary_space_legacy_desc, copy34.descRes)
        }
        assertFalse("Recheck button is disabled for preventive warnings without active conflict", copy34.showRecheckButton)
    }

    @Test
    fun testBuildDangerDialogStrings_allOemAndConflictCombinations() {
        val samsungConflict = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = true, isXiaomi = false, hasConflict = true, sdkInt = 34)
        assertEquals(R.string.oem_samsung_multiuser_title, samsungConflict.titleRes)
        assertEquals(R.string.oem_samsung_multiuser_desc, samsungConflict.descRes)
        assertTrue(samsungConflict.showRecheckButton)

        val samsungPreventive34 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = true, isXiaomi = false, hasConflict = false, sdkInt = 34)
        assertEquals(R.string.dialog_danger_samsung_preventive_desc, samsungPreventive34.descRes)
        assertFalse(samsungPreventive34.showRecheckButton)

        val samsungPreventive35 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = true, isXiaomi = false, hasConflict = false, sdkInt = 35)
        assertEquals(R.string.dialog_danger_samsung_and_private_space_preventive_desc, samsungPreventive35.descRes)
        assertFalse(samsungPreventive35.showRecheckButton)

        val xiaomiConflict = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = false, isXiaomi = true, hasConflict = true, sdkInt = 34)
        assertEquals(R.string.oem_xiaomi_multiuser_title, xiaomiConflict.titleRes)
        assertEquals(R.string.oem_xiaomi_multiuser_desc, xiaomiConflict.descRes)
        assertTrue(xiaomiConflict.showRecheckButton)

        val xiaomiPreventive34 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = false, isXiaomi = true, hasConflict = false, sdkInt = 34)
        assertEquals(R.string.dialog_danger_xiaomi_second_space_preventive_title, xiaomiPreventive34.titleRes)
        assertEquals(R.string.dialog_danger_xiaomi_second_space_preventive_desc, xiaomiPreventive34.descRes)
        assertFalse(xiaomiPreventive34.showRecheckButton)

        val xiaomiPreventive35 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = false, isXiaomi = true, hasConflict = false, sdkInt = 35)
        assertEquals(R.string.dialog_danger_xiaomi_and_private_space_preventive_desc, xiaomiPreventive35.descRes)
        assertFalse(xiaomiPreventive35.showRecheckButton)

        val genericConflict35 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = false, isXiaomi = false, hasConflict = true, sdkInt = 35)
        assertEquals(R.string.dialog_danger_private_space_desc, genericConflict35.descRes)
        assertTrue(genericConflict35.showRecheckButton)

        val genericConflict34 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = false, isXiaomi = false, hasConflict = true, sdkInt = 34)
        assertEquals(R.string.dialog_danger_secondary_space_legacy_desc, genericConflict34.descRes)
        assertTrue(genericConflict34.showRecheckButton)

        val genericNoConflict35 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = false, isXiaomi = false, hasConflict = false, sdkInt = 35)
        assertEquals(R.string.dialog_danger_private_space_preventive_desc, genericNoConflict35.descRes)
        assertFalse(genericNoConflict35.showRecheckButton)

        val genericNoConflict34 = OemProvisioningHelper.buildDangerDialogStrings(isSamsung = false, isXiaomi = false, hasConflict = false, sdkInt = 34)
        assertEquals(R.string.dialog_danger_secondary_space_legacy_desc, genericNoConflict34.descRes)
        assertFalse(genericNoConflict34.showRecheckButton)
    }

    @Test
    fun testXiaomiBenignClonesOnly_usesPreventiveSecondSpaceCopyWithoutDualAppsScare() {
        val xiaomiHasConflict = OemProvisioningHelper.shouldTreatAsDangerConflict(
            isSamsung = false,
            hasAnyConflictingProfile = true,
            isHighRisk = false
        )
        assertFalse("BenignClonesOnly on Xiaomi must not trigger Dual Apps conflict copy", xiaomiHasConflict)

        val copy34 = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = false,
            isXiaomi = true,
            hasConflict = xiaomiHasConflict,
            sdkInt = 34
        )
        assertEquals(R.string.dialog_danger_xiaomi_second_space_preventive_title, copy34.titleRes)
        assertEquals(R.string.dialog_danger_xiaomi_second_space_preventive_desc, copy34.descRes)
        assertFalse(copy34.showRecheckButton)

        val copy35 = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = false,
            isXiaomi = true,
            hasConflict = xiaomiHasConflict,
            sdkInt = 35
        )
        assertEquals(R.string.dialog_danger_xiaomi_second_space_preventive_title, copy35.titleRes)
        assertEquals(R.string.dialog_danger_xiaomi_and_private_space_preventive_desc, copy35.descRes)
        assertFalse(copy35.showRecheckButton)

        val samsungHasConflict = OemProvisioningHelper.shouldTreatAsDangerConflict(
            isSamsung = true,
            hasAnyConflictingProfile = true,
            isHighRisk = false
        )
        assertTrue("Samsung must remain strict even for BenignClonesOnly", samsungHasConflict)
    }

    @Test
    fun testIsRealmeOrOppo_delegatesToActivationProfileRegistry() {
        val realmeUnisoc = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "realme",
                model = "RMX3760",
                sdkInt = 33,
                socManufacturer = "Spreadtrum",
                propReader = { key -> if (key == "ro.board.platform") "ums9230" else null },
                settingsVersionProvider = { "13" },
                totalRamMbProvider = { 4096 }
            )
        )
        ActivationProfileRegistry.testProfileOverride = realmeUnisoc
        assertFalse(OemProvisioningHelper.isRealmeOrOppo())

        val oos11 = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "OnePlus",
                model = "GM1903",
                sdkInt = 30,
                socManufacturer = "qualcomm",
                propReader = { null },
                settingsVersionProvider = { "11" },
                totalRamMbProvider = { 8192 }
            )
        )
        ActivationProfileRegistry.testProfileOverride = oos11
        assertFalse(OemProvisioningHelper.isRealmeOrOppo())

        val colorOs15: DeviceActivationProfile = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "OPPO",
                model = "PHY110",
                sdkInt = 35,
                socManufacturer = "qualcomm",
                propReader = { key -> if (key == "ro.build.version.oplusrom") "V15.0.0" else null },
                settingsVersionProvider = { "15.001.0" },
                totalRamMbProvider = { 12288 }
            )
        )
        ActivationProfileRegistry.testProfileOverride = colorOs15
        assertTrue(OemProvisioningHelper.isRealmeOrOppo())
    }

    @Test
    fun testResolveDevOptionsDialogDescription_coversOemFamilies() {
        assertEquals(
            R.string.dialog_enable_dev_desc_samsung,
            OemProvisioningHelper.resolveDevOptionsDialogDescription(OemFamily.SAMSUNG)
        )
        assertEquals(
            R.string.dialog_enable_dev_desc_miui,
            OemProvisioningHelper.resolveDevOptionsDialogDescription(OemFamily.XIAOMI)
        )
        assertEquals(
            R.string.dialog_enable_dev_desc_oplus,
            OemProvisioningHelper.resolveDevOptionsDialogDescription(OemFamily.OPLUS)
        )
        assertEquals(
            R.string.dialog_enable_dev_desc_vivo,
            OemProvisioningHelper.resolveDevOptionsDialogDescription(OemFamily.VIVO_IQOO)
        )
        assertEquals(
            R.string.dialog_enable_dev_desc,
            OemProvisioningHelper.resolveDevOptionsDialogDescription(OemFamily.AOSP_GENERIC)
        )
    }
}
