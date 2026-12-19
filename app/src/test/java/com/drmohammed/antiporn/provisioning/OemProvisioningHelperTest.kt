package com.drmohammed.antiporn.provisioning

import android.content.Context
import android.os.TestUserManager
import android.os.UserHandle
import android.os.UserManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class OemProvisioningHelperTest {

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
            assertEquals(R.string.dialog_danger_private_space_desc, warning?.descRes)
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
        val warnings = OemProvisioningHelper.buildAllOemWarnings(
            hasConflictingProfile = true,
            isSamsung = false,
            isXiaomi = false,
            isRealmeOrOppo = true,
            isOnlyCloneProfile = false
        )
        assertEquals(2, warnings.size)
        assertEquals(R.string.dialog_danger_private_space_title, warnings[0].titleRes)
        assertEquals(R.string.dialog_danger_private_space_desc, warnings[0].descRes)
        assertTrue("Private space warning must be critical", warnings[0].isCritical)
        assertEquals(R.string.oem_realme_oppo_title, warnings[1].titleRes)
        assertFalse("Realme/OPPO warning should not be critical", warnings[1].isCritical)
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
        val required = OemProvisioningHelper.requiresPreActivationDangerAck(context)
        if (OemProvisioningHelper.isSamsung()) {
            assertTrue("Samsung devices must always require danger acknowledgment even without active profiles", required)
        } else {
            assertFalse("Non-Samsung devices without high-risk conflicting profiles should not require danger ack", required)
        }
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
                assertEquals(R.string.dialog_danger_private_space_desc, copy.descRes)
            }
        }
        assertTrue("Recheck button must be enabled when conflicting profiles are detected", copy.showRecheckButton)
    }

    @Test
    fun testGetDangerDialogStrings_withoutConflictingProfile() {
        val context = TestContext(TestUserManager(emptyList()))
        val copy = OemProvisioningHelper.getDangerDialogStrings(context)
        if (OemProvisioningHelper.isSamsung()) {
            assertEquals(R.string.dialog_danger_private_space_title, copy.titleRes)
            assertEquals(R.string.dialog_danger_samsung_preventive_desc, copy.descRes)
        } else {
            assertEquals(R.string.dialog_danger_private_space_title, copy.titleRes)
            assertEquals(R.string.dialog_danger_private_space_desc, copy.descRes)
        }
        assertFalse("Recheck button is disabled for preventive warnings without active conflict", copy.showRecheckButton)
    }

    @Test
    fun testBuildDangerDialogStrings_allOemAndConflictCombinations() {
        val samsungConflict = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = true,
            isXiaomi = false,
            hasConflict = true
        )
        assertEquals(R.string.oem_samsung_multiuser_title, samsungConflict.titleRes)
        assertEquals(R.string.oem_samsung_multiuser_desc, samsungConflict.descRes)
        assertTrue(samsungConflict.showRecheckButton)

        val samsungPreventive = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = true,
            isXiaomi = false,
            hasConflict = false
        )
        assertEquals(R.string.dialog_danger_private_space_title, samsungPreventive.titleRes)
        assertEquals(R.string.dialog_danger_samsung_preventive_desc, samsungPreventive.descRes)
        assertFalse(samsungPreventive.showRecheckButton)

        val xiaomiConflict = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = false,
            isXiaomi = true,
            hasConflict = true
        )
        assertEquals(R.string.oem_xiaomi_multiuser_title, xiaomiConflict.titleRes)
        assertEquals(R.string.oem_xiaomi_multiuser_desc, xiaomiConflict.descRes)
        assertTrue(xiaomiConflict.showRecheckButton)

        val xiaomiNoConflict = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = false,
            isXiaomi = true,
            hasConflict = false
        )
        assertEquals(R.string.dialog_danger_private_space_title, xiaomiNoConflict.titleRes)
        assertEquals(R.string.dialog_danger_private_space_desc, xiaomiNoConflict.descRes)
        assertFalse(xiaomiNoConflict.showRecheckButton)

        val genericConflict = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = false,
            isXiaomi = false,
            hasConflict = true
        )
        assertEquals(R.string.dialog_danger_private_space_title, genericConflict.titleRes)
        assertEquals(R.string.dialog_danger_private_space_desc, genericConflict.descRes)
        assertTrue(genericConflict.showRecheckButton)

        val genericNoConflict = OemProvisioningHelper.buildDangerDialogStrings(
            isSamsung = false,
            isXiaomi = false,
            hasConflict = false
        )
        assertEquals(R.string.dialog_danger_private_space_title, genericNoConflict.titleRes)
        assertEquals(R.string.dialog_danger_private_space_desc, genericNoConflict.descRes)
        assertFalse(genericNoConflict.showRecheckButton)
    }
}
