package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.domain.DeviceContextCollector
import com.drmohammed.antiporn.assistant.domain.DeviceContextSnapshot
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.plus.model.PlusAccountSnapshot
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusEntitlementTokenPayload
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import com.drmohammed.antiporn.plus.model.PlusPlan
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
            isAppLimitsEnabled = false,
            plusStatus = "active",
            isAppLockEnabled = true,
            isStealthIconActive = true,
            networkHealthStatus = "degraded",
            isDataSaverActive = false,
            dnsModeSummary = "cloudflare_family",
            isFullSystemFilteringEnabled = true,
            isAdBlockingEnabled = true,
            browserFilterMode = "blocklist",
            isCoreWallLocked = true,
            activeLockCount = 14,
            hasEmergencyRecoveryPending = false,
            isRecentsLockGuardEnabled = true,
            isBackgroundKeepAliveEnabled = true,
            lastActivationErrorCode = "NOT_PAIRED",
            isBankingCloakConfigured = true
        )

        val json = snapshot.toJsonObject()
        val actualKeys = mutableSetOf<String>()
        val iter = json.keys()
        while (iter.hasNext()) {
            actualKeys.add(iter.next())
        }

        val coreKeys = DeviceContextSnapshot.ALLOWED_KEYS - DeviceContextSnapshot.ACTIVATION_COACH_ALLOWED_KEYS
        assertEquals(coreKeys, actualKeys)
        assertEquals(45, actualKeys.size)
        assertEquals(57, DeviceContextSnapshot.ALLOWED_KEYS.size)

        val forbiddenPiiKeys = listOf(
            "email",
            "phone",
            "phoneNumber",
            "installedApps",
            "packages",
            "bankingApps",
            "customDnsHost",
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
        assertEquals("active", json.getString("plusStatus"))
        assertTrue(json.getBoolean("isAppLockEnabled"))
        assertTrue(json.getBoolean("isStealthIconActive"))
        assertEquals("degraded", json.getString("networkHealthStatus"))
        assertFalse(json.getBoolean("isDataSaverActive"))
        assertEquals("cloudflare_family", json.getString("dnsModeSummary"))
        assertTrue(json.getBoolean("isFullSystemFilteringEnabled"))
        assertTrue(json.getBoolean("isAdBlockingEnabled"))
        assertEquals("blocklist", json.getString("browserFilterMode"))
        assertTrue(json.getBoolean("isCoreWallLocked"))
        assertEquals(14, json.getInt("activeLockCount"))
        assertFalse(json.getBoolean("hasEmergencyRecoveryPending"))
        assertTrue(json.getBoolean("isRecentsLockGuardEnabled"))
        assertTrue(json.getBoolean("isBackgroundKeepAliveEnabled"))
        assertEquals("NOT_PAIRED", json.getString("lastActivationErrorCode"))
        assertTrue(json.getBoolean("isBankingCloakConfigured"))
    }

    @Test
    fun `blank lastActivationErrorCode is omitted from json`() {
        val snapshot = DeviceContextSnapshot(
            manufacturer = "Samsung",
            model = "S24",
            androidVersion = "15",
            sdkInt = 35,
            appVersionName = "1.99.7",
            appVersionCode = 72L,
            channel = "stable",
            isDeviceOwner = true,
            isAccessibilityEnabled = true,
            isVpnActive = false,
            isIgnoringBatteryOptimizations = true,
            isCurfewActive = false,
            isFortressActive = false,
            language = "ar",
            lastActivationErrorCode = ""
        )
        val json = snapshot.toJsonObject()
        assertFalse(json.has("lastActivationErrorCode"))
    }

    @Test
    fun `activationCoachExtras only emits allowlisted keys and cannot shadow core flags`() {
        val snapshot = DeviceContextSnapshot(
            manufacturer = "Xiaomi",
            model = "Redmi Note 13",
            androidVersion = "14",
            sdkInt = 34,
            appVersionName = "1.99.7",
            appVersionCode = 67L,
            channel = "stable",
            isDeviceOwner = false,
            isAccessibilityEnabled = false,
            isVpnActive = false,
            isIgnoringBatteryOptimizations = true,
            isCurfewActive = false,
            isFortressActive = false,
            language = "ar",
            lastActivationErrorCode = "TIMEOUT",
            activationCoachExtras = mapOf(
                "oemBrand" to "xiaomi",
                "romSkin" to "HyperOS 1",
                "systemLocale" to "ar-EG",
                "wizardStep" to "ERROR_OEM_PERMISSION",
                "isWifiConnected" to true,
                "isDevOptionsEnabled" to true,
                "isWirelessAdbEnabled" to true,
                "hasPairingPort" to false,
                "notifReadiness" to "READY",
                "hasConflictingProfile" to false,
                "lastProvisioningErrorCode" to "XIAOMI_SECURITY_SETTINGS",
                "coachRetryCount" to 2,
                "email" to "secret@example.com",
                "isDeviceOwner" to true
            )
        )

        val json = snapshot.toJsonObject()
        val actualKeys = mutableSetOf<String>()
        val iter = json.keys()
        while (iter.hasNext()) {
            actualKeys.add(iter.next())
        }

        assertEquals(DeviceContextSnapshot.ALLOWED_KEYS, actualKeys)
        assertFalse(json.has("email"))
        assertFalse(json.getBoolean("isDeviceOwner"))
        assertEquals("xiaomi", json.getString("oemBrand"))
        assertEquals(2, json.getInt("coachRetryCount"))
    }

    @Test
    fun `safe enum mappers return expected values without leaking raw domains`() {
        val payloadBase = PlusEntitlementTokenPayload(
            version = 1,
            licenseId = "lic-1",
            installId = "inst-1",
            planId = "annual",
            tier = "plus",
            issuedAtMs = 1L,
            expiresAtMs = 2L,
            epoch = 1
        )
        assertEquals("none", DeviceContextCollector.mapPlusStatus(null))
        assertEquals("none", DeviceContextCollector.mapPlusStatus(PlusAccountSnapshot()))
        assertEquals(
            "active",
            DeviceContextCollector.mapPlusStatus(
                PlusAccountSnapshot(state = PlusEntitlementState.Active("t", payloadBase, false, 30))
            )
        )
        assertEquals(
            "grace",
            DeviceContextCollector.mapPlusStatus(
                PlusAccountSnapshot(state = PlusEntitlementState.Active("t", payloadBase, true, 0))
            )
        )
        assertEquals(
            "trial",
            DeviceContextCollector.mapPlusStatus(
                PlusAccountSnapshot(
                    state = PlusEntitlementState.Active(
                        "t",
                        payloadBase.copy(planId = PlusPlan.TRIAL_48H_ID),
                        false,
                        2
                    )
                )
            )
        )
        assertEquals(
            "provisional",
            DeviceContextCollector.mapPlusStatus(
                PlusAccountSnapshot(
                    state = PlusEntitlementState.Active(
                        "t",
                        payloadBase.copy(planId = PlusPlan.PENDING_12H_ID),
                        false,
                        0
                    )
                )
            )
        )
        assertEquals(
            "pending_review",
            DeviceContextCollector.mapPlusStatus(
                PlusAccountSnapshot(
                    state = PlusEntitlementState.PendingReview("req-1", "annual", PlusGiftMode.SELF)
                )
            )
        )
        assertEquals(
            "expired",
            DeviceContextCollector.mapPlusStatus(PlusAccountSnapshot(trialJustExpired = true))
        )
        assertEquals(
            "rejected",
            DeviceContextCollector.mapPlusStatus(
                PlusAccountSnapshot(
                    latestRequest = PlusPendingRequestSummary(
                        requestId = "r1",
                        status = "REJECTED",
                        planId = "annual",
                        giftMode = PlusGiftMode.SELF
                    )
                )
            )
        )

        assertEquals("healthy", DeviceContextCollector.mapNetworkHealthStatus(null))
        assertEquals(
            "degraded",
            DeviceContextCollector.mapNetworkHealthStatus(AppNetworkHealthMonitor.NetworkHealthIssue.DNS_UNCERTAIN)
        )
        assertEquals(
            "blocked",
            DeviceContextCollector.mapNetworkHealthStatus(AppNetworkHealthMonitor.NetworkHealthIssue.DATA_SAVER_BLOCKED)
        )
        assertEquals(
            "blocked",
            DeviceContextCollector.mapNetworkHealthStatus(AppNetworkHealthMonitor.NetworkHealthIssue.EXTERNAL_VPN_CONFLICT)
        )

        assertEquals("off", DeviceContextCollector.mapDnsModeSummary(false, "family.cloudflare-dns.com"))
        assertEquals("cloudflare_family", DeviceContextCollector.mapDnsModeSummary(true, "family.cloudflare-dns.com"))
        assertEquals("adguard_family", DeviceContextCollector.mapDnsModeSummary(true, "family.adguard-dns.com"))
        assertEquals("controld", DeviceContextCollector.mapDnsModeSummary(true, "no-ads-porn.freedns.controld.com"))
        assertEquals("cleanbrowsing", DeviceContextCollector.mapDnsModeSummary(true, "family-filter-dns.cleanbrowsing.org"))
        assertEquals("custom", DeviceContextCollector.mapDnsModeSummary(true, "private.my-secret-domain.example"))

        assertEquals("off", DeviceContextCollector.mapBrowserFilterMode(DevicePolicyBundle.BROWSER_FILTER_OFF))
        assertEquals("blocklist", DeviceContextCollector.mapBrowserFilterMode(DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST))
        assertEquals("whitelist", DeviceContextCollector.mapBrowserFilterMode(DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY))
    }
}
