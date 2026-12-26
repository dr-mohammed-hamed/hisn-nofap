package com.drmohammed.antiporn.core.engine

import android.os.Build
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerBrandingPlusTest {

    private val defaultOrg = "حماية حصن"
    private val defaultLock = "حماية حصن نشطة."
    private val defaultShort = "رسالة دعم قصيرة"
    private val defaultLong = "رسالة دعم طويلة"

    @Test
    fun freeUser_alwaysFallsBackToDefaultBranding() {
        val prefs = PlusAppearancePrefs(
            customDoOrgName = "حِصْن بلس",
            customDoLockScreenInfo = "رسالة مخصصة",
            hideDoLockScreenInfo = true
        )

        val resolved = DeviceOwnerBrandingManager.resolveBrandingStrings(
            defaultOrgName = defaultOrg,
            defaultLockInfo = defaultLock,
            defaultShortSupport = defaultShort,
            defaultLongSupport = defaultLong,
            isPlusActive = false,
            prefs = prefs
        )

        assertEquals(defaultOrg, resolved.organizationName)
        assertEquals(defaultLock, resolved.lockScreenInfo)
        assertEquals(defaultShort, resolved.shortSupportMessage)
        assertEquals(defaultLong, resolved.longSupportMessage)
    }

    @Test
    fun plusUser_appliesCustomOrgNameAndLockScreenInfoWithTrimAndBounds() {
        val overlongOrg = "  " + "أ".repeat(90) + "  "
        val overlongLock = "  " + "ب".repeat(150) + "  "
        val prefs = PlusAppearancePrefs(
            customDoOrgName = overlongOrg,
            customDoLockScreenInfo = overlongLock,
            hideDoLockScreenInfo = false
        )

        val resolved = DeviceOwnerBrandingManager.resolveBrandingStrings(
            defaultOrgName = defaultOrg,
            defaultLockInfo = defaultLock,
            defaultShortSupport = defaultShort,
            defaultLongSupport = defaultLong,
            isPlusActive = true,
            prefs = prefs
        )

        assertEquals(DeviceOwnerBrandingManager.MAX_CUSTOM_ORG_NAME_CHARS, resolved.organizationName.length)
        assertEquals(DeviceOwnerBrandingManager.MAX_CUSTOM_LOCK_INFO_CHARS, resolved.lockScreenInfo?.length)
    }

    @Test
    fun plusUser_hideLockScreenInfo_passesNullToDpmSetter() {
        val prefs = PlusAppearancePrefs(
            customDoOrgName = "إدارة الجهاز",
            customDoLockScreenInfo = "ينبغي إخفاؤها",
            hideDoLockScreenInfo = true
        )

        val resolved = DeviceOwnerBrandingManager.resolveBrandingStrings(
            defaultOrgName = defaultOrg,
            defaultLockInfo = defaultLock,
            defaultShortSupport = defaultShort,
            defaultLongSupport = defaultLong,
            isPlusActive = true,
            prefs = prefs
        )

        assertEquals("إدارة الجهاز", resolved.organizationName)
        assertNull(resolved.lockScreenInfo)

        var lockInfoCalled = false
        var lockInfoArg: CharSequence? = "SENTINEL"
        val ops = object : DeviceOwnerBrandingManager.BrandingOperations {
            override fun isDeviceOwner(): Boolean = true
            override fun getLockScreenInfo(): CharSequence? = defaultLock
            override fun setOrganizationName(title: CharSequence?) {}
            override fun setLockScreenInfo(info: CharSequence?) {
                lockInfoCalled = true
                lockInfoArg = info
            }
            override fun setShortSupportMessage(message: CharSequence?) {}
            override fun setLongSupportMessage(message: CharSequence?) {}
        }

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = resolved,
            ops = ops,
            apiLevel = Build.VERSION_CODES.O
        )

        assertTrue(lockInfoCalled)
        assertNull(lockInfoArg)
    }

    @Test
    fun plusUser_blankCustomFields_fallBackToDefaults() {
        val prefs = PlusAppearancePrefs(
            customDoOrgName = "   ",
            customDoLockScreenInfo = "",
            hideDoLockScreenInfo = false
        )

        val resolved = DeviceOwnerBrandingManager.resolveBrandingStrings(
            defaultOrgName = defaultOrg,
            defaultLockInfo = defaultLock,
            defaultShortSupport = defaultShort,
            defaultLongSupport = defaultLong,
            isPlusActive = true,
            prefs = prefs
        )

        assertEquals(defaultOrg, resolved.organizationName)
        assertEquals(defaultLock, resolved.lockScreenInfo)
    }
}
