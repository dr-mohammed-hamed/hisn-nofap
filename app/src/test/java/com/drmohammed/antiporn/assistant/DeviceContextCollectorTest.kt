package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.domain.DeviceContextSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceContextCollectorTest {

    @Test
    fun `snapshot toJsonObject matches strict allowlist and contains zero PII keys`() {
        val snapshot = DeviceContextSnapshot(
            manufacturer = "Google",
            model = "Pixel 8",
            androidVersion = "15",
            sdkInt = 35,
            appVersionName = "1.99.7",
            appVersionCode = 67L,
            channel = "beta",
            isDeviceOwner = true,
            isAccessibilityEnabled = false,
            isAccessibilityRequired = false,
            hasWriteSecureSettings = true,
            isPrivateDnsActive = true,
            isVpnActive = false,
            isIgnoringBatteryOptimizations = true,
            isCurfewActive = false,
            isFortressActive = true,
            language = "ar",
            isCurfewEnabled = true,
            isWaqfaEnabled = true,
            isWordShieldEnabled = false,
            isPageShieldEnabled = true,
            isHiddenBrowserShieldEnabled = false,
            isYouTubeRestrictedEnabled = true,
            isNewInstallsLocked = true,
            isDateTimeLocked = false,
            isClearAppDataBlocked = true,
            isSupervised = false,
            hasSelfControlLocks = true,
            isAppLimitsEnabled = false
        )

        val json = snapshot.toJsonObject()
        val actualKeys = mutableSetOf<String>()
        val iter = json.keys()
        while (iter.hasNext()) {
            actualKeys.add(iter.next())
        }

        assertEquals(DeviceContextSnapshot.ALLOWED_KEYS, actualKeys)
        assertEquals(29, actualKeys.size)

        val forbiddenPiiKeys = listOf(
            "email",
            "phone",
            "phoneNumber",
            "installedApps",
            "packages",
            "blockedWords",
            "blockedUrls",
            "guardianUid",
            "wardUid",
            "uid",
            "chatHistory"
        )
        forbiddenPiiKeys.forEach { forbidden ->
            assertFalse("Forbidden PII key found: $forbidden", json.has(forbidden))
        }

        assertEquals("Google", json.getString("manufacturer"))
        assertTrue(json.getBoolean("isDeviceOwner"))
        assertTrue(json.getBoolean("isCurfewEnabled"))
        assertTrue(json.getBoolean("hasSelfControlLocks"))
        assertFalse(json.getBoolean("isWordShieldEnabled"))
        assertTrue(json.getBoolean("isWaqfaEnabled"))
        assertTrue(json.getBoolean("isPageShieldEnabled"))
        assertFalse(json.getBoolean("isHiddenBrowserShieldEnabled"))
        assertTrue(json.getBoolean("isYouTubeRestrictedEnabled"))
        assertTrue(json.getBoolean("isNewInstallsLocked"))
        assertFalse(json.getBoolean("isDateTimeLocked"))
        assertTrue(json.getBoolean("isClearAppDataBlocked"))
        assertFalse(json.getBoolean("isSupervised"))
        assertFalse(json.getBoolean("isAppLimitsEnabled"))
        assertEquals(67L, json.getLong("appVersionCode"))
    }
}
