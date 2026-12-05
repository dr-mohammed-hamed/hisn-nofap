package com.drmohammed.antiporn.shields

import android.os.Build
import android.os.Bundle
import android.os.UserManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TetheringRestrictionHelperTest {

    @Test
    fun getRequiredRestrictions_preAndroid13_returnsConfigTetheringOnly() {
        val keys = TetheringRestrictionHelper.getRequiredRestrictions(sdkInt = Build.VERSION_CODES.S_V2)
        assertEquals(listOf(UserManager.DISALLOW_CONFIG_TETHERING), keys)
    }

    @Test
    fun getRequiredRestrictions_android13AndAbove_includesWifiTethering() {
        val keys = TetheringRestrictionHelper.getRequiredRestrictions(sdkInt = Build.VERSION_CODES.TIRAMISU)
        assertEquals(
            listOf(UserManager.DISALLOW_CONFIG_TETHERING, UserManager.DISALLOW_WIFI_TETHERING),
            keys
        )
    }

    @Test
    fun isCompliant_whenBlockEnabled_requiresAllKeysForSdk() {
        val partial = mapOf(
            UserManager.DISALLOW_CONFIG_TETHERING to true,
            UserManager.DISALLOW_WIFI_TETHERING to false
        )
        val full = mapOf(
            UserManager.DISALLOW_CONFIG_TETHERING to true,
            UserManager.DISALLOW_WIFI_TETHERING to true
        )

        assertTrue(TetheringRestrictionHelper.isCompliant(partial, shouldBlock = true, sdkInt = Build.VERSION_CODES.S_V2))
        assertFalse(TetheringRestrictionHelper.isCompliant(partial, shouldBlock = true, sdkInt = Build.VERSION_CODES.TIRAMISU))
        assertTrue(TetheringRestrictionHelper.isCompliant(full, shouldBlock = true, sdkInt = Build.VERSION_CODES.TIRAMISU))
    }

    @Test
    fun isCompliant_whenBlockDisabled_requiresAllKeysCleared() {
        val leftoverWifi = mapOf(
            UserManager.DISALLOW_CONFIG_TETHERING to false,
            UserManager.DISALLOW_WIFI_TETHERING to true
        )
        val cleared = mapOf(
            UserManager.DISALLOW_CONFIG_TETHERING to false,
            UserManager.DISALLOW_WIFI_TETHERING to false
        )

        assertFalse(TetheringRestrictionHelper.isCompliant(leftoverWifi, shouldBlock = false, sdkInt = Build.VERSION_CODES.TIRAMISU))
        assertTrue(TetheringRestrictionHelper.isCompliant(cleared, shouldBlock = false, sdkInt = Build.VERSION_CODES.TIRAMISU))
    }

    @Test
    fun isCompliant_whenRestrictionsBundleIsNull_handlesBlockAndUnblockSafely() {
        assertFalse(TetheringRestrictionHelper.isCompliant(null as Bundle?, shouldBlock = true, sdkInt = Build.VERSION_CODES.TIRAMISU))
        assertTrue(TetheringRestrictionHelper.isCompliant(null as Bundle?, shouldBlock = false, sdkInt = Build.VERSION_CODES.TIRAMISU))
        assertFalse(TetheringRestrictionHelper.isCompliant(emptyMap(), shouldBlock = true, sdkInt = Build.VERSION_CODES.TIRAMISU))
        assertTrue(TetheringRestrictionHelper.isCompliant(emptyMap(), shouldBlock = false, sdkInt = Build.VERSION_CODES.TIRAMISU))
    }
}
