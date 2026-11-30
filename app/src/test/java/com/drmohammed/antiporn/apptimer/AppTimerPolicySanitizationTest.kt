package com.drmohammed.antiporn.apptimer

import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.data.repository.AppTimerPolicySanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppTimerPolicySanitizationTest {

    @Test
    fun sanitizeForWard_revertsAllWhenSelfControlAppsDisallowed() {
        val current = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            selfControlAppsAllowed = false,
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.youtube" to 30),
                guardianFloorLimitsMinutes = mapOf("com.youtube" to 30)
            )
        )
        val tampered = current.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = false,
                dailyLimitsMinutes = emptyMap(),
                guardianFloorLimitsMinutes = emptyMap()
            )
        )

        val result = AppTimerPolicySanitizer.sanitizeForWard(tampered, current)
        assertEquals(current.appTimerConfig.normalized(), result)
    }

    @Test
    fun sanitizeForWard_enforcesMonotonicTightening_whenAppsAllowed() {
        val floorLimits = mapOf("com.youtube" to 30, "com.instagram" to 45)
        val current = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            selfControlAppsAllowed = true,
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = floorLimits,
                guardianFloorLimitsMinutes = floorLimits,
                warnAt5Minutes = true,
                warnAt1Minute = true
            )
        )

        // Ward attempts to:
        // - raise youtube from 30 -> 90 (MUST clamp back to 30)
        // - delete instagram (MUST restore 45)
        // - add new self-timer reddit = 20 (ALLOWED)
        // - disable timers & alerts & wipe floor map (MUST preserve enabled, alerts, and floor map)
        val candidate = current.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = false,
                dailyLimitsMinutes = mapOf("com.youtube" to 90, "com.reddit" to 20),
                guardianFloorLimitsMinutes = emptyMap(),
                warnAt5Minutes = false,
                warnAt1Minute = false
            )
        )

        val sanitized = AppTimerPolicySanitizer.sanitizeForWard(candidate, current)
        assertTrue(sanitized.isEnabled)
        assertTrue(sanitized.warnAt5Minutes)
        assertTrue(sanitized.warnAt1Minute)
        assertEquals(30, sanitized.dailyLimitsMinutes["com.youtube"])
        assertEquals(45, sanitized.dailyLimitsMinutes["com.instagram"])
        assertEquals(20, sanitized.dailyLimitsMinutes["com.reddit"])
        assertEquals(floorLimits, sanitized.guardianFloorLimitsMinutes)

        // Tightening guardian limit (30 -> 15) MUST succeed!
        val tightened = current.copy(
            appTimerConfig = current.appTimerConfig.copy(
                dailyLimitsMinutes = mapOf("com.youtube" to 15, "com.instagram" to 45)
            )
        )
        val sanitizedTighter = AppTimerPolicySanitizer.sanitizeForWard(tightened, current)
        assertEquals(15, sanitizedTighter.dailyLimitsMinutes["com.youtube"])
    }

    @Test
    fun policyMergeUtils_mergeMap_handlesConcurrentDisjointEdits() {
        val base = mapOf("a" to 30, "b" to 45)
        val latest = mapOf("a" to 30, "b" to 60, "c" to 15) // remote updated b and added c
        val draft = mapOf("b" to 45, "d" to 20)              // local removed a and added d

        val merged = PolicyMergeUtils.mergeMap(latest, base, draft)
        assertFalse(merged.containsKey("a"))
        assertEquals(60, merged["b"])
        assertEquals(15, merged["c"])
        assertEquals(20, merged["d"])
    }

    @Test
    fun bundleRoundTrip_preservesAppTimerConfigViaMapAndJson() {
        val original = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.youtube" to 30, "com.twitter" to 15),
                guardianFloorLimitsMinutes = mapOf("com.youtube" to 30),
                warnAt5Minutes = true,
                warnAt1Minute = false
            )
        )

        val fromMap = DevicePolicyBundle.fromMap(original.toMap())
        val fromJson = DevicePolicyBundle.fromJsonOrNull(original.toJson())
        assertEquals(original.appTimerConfig, fromMap.appTimerConfig)
        assertEquals(original.appTimerConfig, fromJson?.appTimerConfig)
    }

    @Test
    fun preserveWardTimersOnEqualVersion_preservesIsEnabledAndWarningsWhenGuardianDisabled() {
        val current = DevicePolicyBundle.defaultPolicy().copy(
            version = 5L,
            isSupervised = true,
            isSelfControlAllowed = true,
            selfControlAppsAllowed = true,
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.reddit" to 20),
                guardianFloorLimitsMinutes = emptyMap(),
                warnAt5Minutes = true,
                warnAt1Minute = true
            )
        )
        val cloudFromGuardian = current.copy(
            version = 5L,
            appTimerConfig = AppTimerConfig(
                isEnabled = false,
                dailyLimitsMinutes = emptyMap(),
                guardianFloorLimitsMinutes = emptyMap(),
                warnAt5Minutes = false,
                warnAt1Minute = false
            )
        )

        val preserved = AppTimerPolicySanitizer.preserveWardTimersOnEqualVersion(
            current = current,
            effectiveCloudPolicy = cloudFromGuardian,
            candidateCloudVersion = 5L,
            isFromGuardian = true
        )

        assertEquals(true, preserved?.isEnabled)
        assertEquals(true, preserved?.warnAt5Minutes)
        assertEquals(true, preserved?.warnAt1Minute)
        assertEquals(mapOf("com.reddit" to 20), preserved?.dailyLimitsMinutes)
    }
}
