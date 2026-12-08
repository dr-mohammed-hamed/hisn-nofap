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
            appVersionName = "1.99.6",
            appVersionCode = 60L,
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
            language = "ar"
        )

        val json = snapshot.toJsonObject()
        val actualKeys = mutableSetOf<String>()
        val iter = json.keys()
        while (iter.hasNext()) {
            actualKeys.add(iter.next())
        }

        assertEquals(DeviceContextSnapshot.ALLOWED_KEYS, actualKeys)
        assertEquals(17, actualKeys.size)

        val forbiddenPiiKeys = listOf(
            "email",
            "phone",
            "phoneNumber",
            "installedApps",
            "packages",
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
        assertEquals(60L, json.getLong("appVersionCode"))
    }
}
