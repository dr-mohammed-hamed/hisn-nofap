package com.drmohammed.antiporn.core.engine

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerBrandingManagerTest {

    private class FakeBrandingOperations(
        private val deviceOwner: Boolean = true,
        private val profileOwner: Boolean = false,
        private val failOnOrgName: Boolean = false,
        private val currentOrgName: CharSequence? = null,
        private val currentLockInfo: CharSequence? = null,
        private val currentShortMsg: CharSequence? = null,
        private val currentLongMsg: CharSequence? = null
    ) : DeviceOwnerBrandingManager.BrandingOperations {
        var orgNameCalled = false
        var orgNameValue: CharSequence? = "UNSET"
        var lockInfoCalled = false
        var lockInfoValue: CharSequence? = "UNSET"
        var shortMsgCalled = false
        var shortMsgValue: CharSequence? = "UNSET"
        var longMsgCalled = false
        var longMsgValue: CharSequence? = "UNSET"

        override fun isDeviceOwner(): Boolean = deviceOwner
        override fun isProfileOwner(): Boolean = profileOwner
        override fun getOrganizationName(): CharSequence? = currentOrgName
        override fun getLockScreenInfo(): CharSequence? = currentLockInfo
        override fun getShortSupportMessage(): CharSequence? = currentShortMsg
        override fun getLongSupportMessage(): CharSequence? = currentLongMsg

        override fun setOrganizationName(title: CharSequence?) {
            orgNameCalled = true
            if (failOnOrgName) throw SecurityException("OEM blocked org name")
            orgNameValue = title
        }

        override fun setLockScreenInfo(info: CharSequence?) {
            lockInfoCalled = true
            lockInfoValue = info
        }

        override fun setShortSupportMessage(message: CharSequence?) {
            shortMsgCalled = true
            shortMsgValue = message
        }

        override fun setLongSupportMessage(message: CharSequence?) {
            longMsgCalled = true
            longMsgValue = message
        }
    }

    private val sampleStrings = DeviceOwnerBrandingManager.BrandingStrings(
        organizationName = "حماية حصن",
        lockScreenInfo = "حماية حصن نشطة.",
        shortSupportMessage = "هذا التطبيق أو الإعداد محمي بواسطة حصن. إن واجهت مشكلة، يمكنك سؤال الخادم داخل التطبيق أو التواصل في مجتمع حصن: t.me/hisn_org",
        longSupportMessage = "يعمل تطبيق «حصن» محليًا على جهازك فقط لحمايتك."
    )

    @Test
    fun applyBranding_api26Plus_setsAllFourFields() {
        val ops = FakeBrandingOperations(deviceOwner = true)

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings,
            ops = ops,
            apiLevel = Build.VERSION_CODES.O
        )

        assertTrue(ops.orgNameCalled)
        assertEquals("حماية حصن", ops.orgNameValue)
        assertTrue(ops.lockInfoCalled)
        assertEquals("حماية حصن نشطة.", ops.lockInfoValue)
        assertTrue(ops.shortMsgCalled)
        assertEquals(sampleStrings.shortSupportMessage, ops.shortMsgValue)
        assertTrue(ops.longMsgCalled)
        assertEquals(sampleStrings.longSupportMessage, ops.longMsgValue)
    }

    @Test
    fun applyBranding_api24And25_skipsOrgNameAndAppliesOthers() {
        val ops = FakeBrandingOperations(deviceOwner = true)

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings,
            ops = ops,
            apiLevel = Build.VERSION_CODES.N
        )

        assertFalse(ops.orgNameCalled)
        assertTrue(ops.lockInfoCalled)
        assertEquals("حماية حصن نشطة.", ops.lockInfoValue)
        assertTrue(ops.shortMsgCalled)
        assertTrue(ops.longMsgCalled)
    }

    @Test
    fun applyBranding_notDeviceOwner_noOps() {
        val ops = FakeBrandingOperations(deviceOwner = false)

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings,
            ops = ops,
            apiLevel = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        )

        assertFalse(ops.orgNameCalled)
        assertFalse(ops.lockInfoCalled)
        assertFalse(ops.shortMsgCalled)
        assertFalse(ops.longMsgCalled)
    }

    @Test
    fun applyBranding_truncatesShortSupportMessageTo200Chars() {
        val ops = FakeBrandingOperations(deviceOwner = true)
        val overlong = "a".repeat(250)

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings.copy(shortSupportMessage = overlong),
            ops = ops,
            apiLevel = Build.VERSION_CODES.O
        )

        assertEquals(200, ops.shortMsgValue?.length)
    }

    @Test
    fun applyBranding_isolatesFailureInOrgName() {
        val ops = FakeBrandingOperations(deviceOwner = true, failOnOrgName = true)

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings,
            ops = ops,
            apiLevel = Build.VERSION_CODES.O
        )

        assertTrue(ops.orgNameCalled)
        assertTrue(ops.lockInfoCalled)
        assertTrue(ops.shortMsgCalled)
        assertTrue(ops.longMsgCalled)
    }

    @Test
    fun clearBranding_api26Plus_clearsAllFieldsWithNull() {
        val ops = FakeBrandingOperations(deviceOwner = true)

        DeviceOwnerBrandingManager.clearBrandingInternal(
            ops = ops,
            apiLevel = Build.VERSION_CODES.O
        )

        assertTrue(ops.orgNameCalled)
        assertNull(ops.orgNameValue)
        assertTrue(ops.lockInfoCalled)
        assertNull(ops.lockInfoValue)
        assertTrue(ops.shortMsgCalled)
        assertNull(ops.shortMsgValue)
        assertTrue(ops.longMsgCalled)
        assertNull(ops.longMsgValue)
    }

    @Test
    fun clearBranding_api24_skipsOrgNameAndClearsOthersWithNull() {
        val ops = FakeBrandingOperations(deviceOwner = true)

        DeviceOwnerBrandingManager.clearBrandingInternal(
            ops = ops,
            apiLevel = Build.VERSION_CODES.N
        )

        assertFalse(ops.orgNameCalled)
        assertTrue(ops.lockInfoCalled)
        assertNull(ops.lockInfoValue)
        assertTrue(ops.shortMsgCalled)
        assertNull(ops.shortMsgValue)
        assertTrue(ops.longMsgCalled)
        assertNull(ops.longMsgValue)
    }

    @Test
    fun applyBranding_skipsSettersWhenValuesAlreadyMatch() {
        val ops = FakeBrandingOperations(
            deviceOwner = true,
            currentOrgName = sampleStrings.organizationName,
            currentLockInfo = sampleStrings.lockScreenInfo,
            currentShortMsg = sampleStrings.shortSupportMessage,
            currentLongMsg = sampleStrings.longSupportMessage
        )

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings,
            ops = ops,
            apiLevel = Build.VERSION_CODES.O
        )

        assertFalse(ops.orgNameCalled)
        assertFalse(ops.lockInfoCalled)
        assertFalse(ops.shortMsgCalled)
        assertFalse(ops.longMsgCalled)
    }

    @Test
    fun applyBranding_updatesOnlyChangedFields() {
        val ops = FakeBrandingOperations(
            deviceOwner = true,
            currentOrgName = sampleStrings.organizationName,
            currentLockInfo = "Old lock info",
            currentShortMsg = sampleStrings.shortSupportMessage,
            currentLongMsg = sampleStrings.longSupportMessage
        )

        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings,
            ops = ops,
            apiLevel = Build.VERSION_CODES.O
        )

        assertFalse(ops.orgNameCalled)
        assertTrue(ops.lockInfoCalled)
        assertEquals(sampleStrings.lockScreenInfo, ops.lockInfoValue)
        assertFalse(ops.shortMsgCalled)
        assertFalse(ops.longMsgCalled)
    }

    @Test
    fun profileOwner_appliesAndClearsWithoutLockScreenInfo() {
        val applyOps = FakeBrandingOperations(deviceOwner = false, profileOwner = true)
        DeviceOwnerBrandingManager.applyBrandingInternal(
            strings = sampleStrings,
            ops = applyOps,
            apiLevel = Build.VERSION_CODES.O
        )

        assertTrue(applyOps.orgNameCalled)
        assertFalse(applyOps.lockInfoCalled)
        assertTrue(applyOps.shortMsgCalled)
        assertTrue(applyOps.longMsgCalled)

        val clearOps = FakeBrandingOperations(deviceOwner = false, profileOwner = true)
        DeviceOwnerBrandingManager.clearBrandingInternal(
            ops = clearOps,
            apiLevel = Build.VERSION_CODES.O
        )

        assertTrue(clearOps.orgNameCalled)
        assertNull(clearOps.orgNameValue)
        assertFalse(clearOps.lockInfoCalled)
        assertTrue(clearOps.shortMsgCalled)
        assertNull(clearOps.shortMsgValue)
        assertTrue(clearOps.longMsgCalled)
        assertNull(clearOps.longMsgValue)
    }
}
