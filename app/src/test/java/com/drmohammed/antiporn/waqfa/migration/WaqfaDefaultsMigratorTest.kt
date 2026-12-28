package com.drmohammed.antiporn.waqfa.migration

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaqfaDefaultsMigratorTest {

    @Test
    fun hasExplicitPauseModeInRawJson_returnsFalse_forLegacyJsonWithoutPauseMode() {
        val raw = """{"waqfaConfig":{"isEnabled":true,"targetPackages":["com.instagram.android"]}}"""
        assertFalse(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson(raw))
    }

    @Test
    fun hasExplicitPauseModeInRawJson_returnsTrue_whenPauseModeIsTimedBreathing() {
        val raw = """{"waqfaConfig":{"isEnabled":true,"pauseMode":"TIMED_BREATHING"}}"""
        assertTrue(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson(raw))
    }

    @Test
    fun hasExplicitPauseModeInRawJson_returnsFalse_forMalformedOrNullJson() {
        assertFalse(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson(null))
        assertFalse(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson(""))
        assertFalse(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson("{not-valid-json"))
        assertFalse(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson("""{"waqfaConfig":null}"""))
        assertFalse(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson("""{"waqfaConfig":{"pauseMode":null}}"""))
        assertFalse(WaqfaDefaultsMigrator.hasExplicitPauseModeInRawJson("""{"waqfaConfig":{"pauseMode":"   "}}"""))
    }

    @Test
    fun preDhikrMigration_migratesLegacyUserOnce_andPreservesExistingAppsAndTimers() {
        val legacyPolicy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                targetPackages = setOf("com.google.android.youtube", "com.instagram.android"),
                quickDurationsMinutes = listOf(10, 20, 45),
                timeoutReactionType = WaqfaTimeoutReactionType.EXIT_ONLY,
                cooldownMinutes = 7,
                pauseMode = WaqfaPauseMode.TIMED_BREATHING,
                dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                dhikrTargetCount = 33,
                dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
            )
        )

        val result = WaqfaDefaultsMigrator.computePreDhikrMigration(
            policy = legacyPolicy,
            hasPersistedPolicy = true,
            hasExplicitPauseMode = false,
            hasGuardians = false,
            alreadyMigrated = false
        )

        assertTrue(result.changed)
        assertTrue(result.markCompleted)
        val migrated = result.policy.waqfaConfig
        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, migrated.pauseMode)
        assertEquals(WaqfaDhikrOption.RANDOM.id, migrated.dhikrOptionId)
        assertEquals(10, migrated.dhikrTargetCount)
        assertEquals(WaqfaRapidTapAction.IGNORE_RAPID_TAP, migrated.dhikrRapidTapAction)
        // Existing user choices preserved verbatim
        assertTrue(migrated.isEnabled)
        assertEquals(setOf("com.google.android.youtube", "com.instagram.android"), migrated.targetPackages)
        assertEquals(listOf(10, 20, 45), migrated.quickDurationsMinutes)
        assertEquals(WaqfaTimeoutReactionType.EXIT_ONLY, migrated.timeoutReactionType)
        assertEquals(7, migrated.cooldownMinutes)
    }

    @Test
    fun preDhikrMigration_doesNotOverwriteUserWhoExplicitlyChoseTimedBreathing() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                pauseMode = WaqfaPauseMode.TIMED_BREATHING,
                dhikrOptionId = WaqfaDhikrOption.ALHAMDULILLAH.id,
                dhikrTargetCount = 33
            )
        )

        val result = WaqfaDefaultsMigrator.computePreDhikrMigration(
            policy = policy,
            hasPersistedPolicy = true,
            hasExplicitPauseMode = true,
            hasGuardians = false,
            alreadyMigrated = false
        )

        assertFalse(result.changed)
        assertTrue(result.markCompleted)
        assertEquals(WaqfaPauseMode.TIMED_BREATHING, result.policy.waqfaConfig.pauseMode)
        assertEquals(WaqfaDhikrOption.ALHAMDULILLAH.id, result.policy.waqfaConfig.dhikrOptionId)
        assertEquals(33, result.policy.waqfaConfig.dhikrTargetCount)
    }

    @Test
    fun preDhikrMigration_isIdempotent_whenAlreadyMigrated() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(pauseMode = WaqfaPauseMode.TIMED_BREATHING)
        )

        val result = WaqfaDefaultsMigrator.computePreDhikrMigration(
            policy = policy,
            hasPersistedPolicy = true,
            hasExplicitPauseMode = false,
            hasGuardians = false,
            alreadyMigrated = true
        )

        assertFalse(result.changed)
        assertFalse(result.markCompleted)
        assertEquals(WaqfaPauseMode.TIMED_BREATHING, result.policy.waqfaConfig.pauseMode)
    }

    @Test
    fun preDhikrMigration_skipsFreshInstall_andMarksCompleted() {
        val policy = DevicePolicyBundle.defaultPolicy()

        val result = WaqfaDefaultsMigrator.computePreDhikrMigration(
            policy = policy,
            hasPersistedPolicy = false,
            hasExplicitPauseMode = false,
            hasGuardians = false,
            alreadyMigrated = false
        )

        assertFalse(result.changed)
        assertTrue(result.markCompleted)
    }

    @Test
    fun preDhikrMigration_neverMutatesSupervisedPolicy() {
        val supervisedByFlag = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            waqfaConfig = WaqfaConfig(pauseMode = WaqfaPauseMode.TIMED_BREATHING)
        )
        val resultFlag = WaqfaDefaultsMigrator.computePreDhikrMigration(
            policy = supervisedByFlag,
            hasPersistedPolicy = true,
            hasExplicitPauseMode = false,
            hasGuardians = false,
            alreadyMigrated = false
        )
        assertFalse(resultFlag.changed)
        assertFalse(resultFlag.markCompleted)

        val supervisedByGuardian = DevicePolicyBundle.defaultPolicy().copy(
            guardianUid = "guardian-123",
            waqfaConfig = WaqfaConfig(pauseMode = WaqfaPauseMode.TIMED_BREATHING)
        )
        val resultGuardian = WaqfaDefaultsMigrator.computePreDhikrMigration(
            policy = supervisedByGuardian,
            hasPersistedPolicy = true,
            hasExplicitPauseMode = false,
            hasGuardians = false,
            alreadyMigrated = false
        )
        assertFalse(resultGuardian.changed)
        assertFalse(resultGuardian.markCompleted)

        val hasGuardiansResult = WaqfaDefaultsMigrator.computePreDhikrMigration(
            policy = DevicePolicyBundle.defaultPolicy().copy(
                waqfaConfig = WaqfaConfig(pauseMode = WaqfaPauseMode.TIMED_BREATHING)
            ),
            hasPersistedPolicy = true,
            hasExplicitPauseMode = false,
            hasGuardians = true,
            alreadyMigrated = false
        )
        assertFalse(hasGuardiansResult.changed)
        assertFalse(hasGuardiansResult.markCompleted)
    }

    @Test
    fun postActivationAutoSeed_waitsUntilBothDoAndWssAreGranted() {
        val policy = DevicePolicyBundle.defaultPolicy()
        val recommended = setOf("com.zhiliaoapp.musically", "com.instagram.android")

        val doOnly = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = policy,
            isDeviceOwner = true,
            hasWriteSecureSettings = false,
            hasGuardians = false,
            alreadySeeded = false,
            installedRecommendedPackages = recommended
        )
        assertFalse(doOnly.changed)
        assertFalse(doOnly.markCompleted)

        val wssOnly = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = policy,
            isDeviceOwner = false,
            hasWriteSecureSettings = true,
            hasGuardians = false,
            alreadySeeded = false,
            installedRecommendedPackages = recommended
        )
        assertFalse(wssOnly.changed)
        assertFalse(wssOnly.markCompleted)
    }

    @Test
    fun postActivationAutoSeed_enablesWaqfaAndSeedsOnlyInstalledRecommendedApps() {
        val filtered = WaqfaRecommendedAppsCatalog.filterRecommendedPackages(
            installedPackages = setOf(
                "com.zhiliaoapp.musically",
                "com.instagram.android",
                "com.whatsapp"
            ),
            selfPackageName = "com.drmohammed.antiporn"
        )
        assertEquals(setOf("com.zhiliaoapp.musically", "com.instagram.android"), filtered)

        val result = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = DevicePolicyBundle.defaultPolicy(),
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = false,
            alreadySeeded = false,
            installedRecommendedPackages = filtered
        )

        assertTrue(result.changed)
        assertTrue(result.markCompleted)
        assertTrue(result.policy.waqfaConfig.isEnabled)
        assertEquals(setOf("com.zhiliaoapp.musically", "com.instagram.android"), result.policy.waqfaConfig.targetPackages)
    }

    @Test
    fun postActivationAutoSeed_doesNotEnableWaqfa_whenZeroRecommendedAppsInstalled() {
        val result = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = DevicePolicyBundle.defaultPolicy(),
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = false,
            alreadySeeded = false,
            installedRecommendedPackages = emptySet()
        )

        assertFalse(result.changed)
        assertTrue(result.markCompleted)
        assertFalse(result.policy.waqfaConfig.isEnabled)
        assertTrue(result.policy.waqfaConfig.targetPackages.isEmpty())
    }

    @Test
    fun postActivationAutoSeed_neverReEnables_whenAlreadySeededFlagIsTrue() {
        val userDisabledPolicy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(isEnabled = false, targetPackages = emptySet())
        )

        val result = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = userDisabledPolicy,
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = false,
            alreadySeeded = true,
            installedRecommendedPackages = setOf("com.instagram.android")
        )

        assertFalse(result.changed)
        assertFalse(result.markCompleted)
        assertFalse(result.policy.waqfaConfig.isEnabled)
    }

    @Test
    fun postActivationAutoSeed_respectsExistingManualWaqfaConfig_andMarksCompleted() {
        val manuallyEnabled = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = emptySet())
        )
        val resEnabled = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = manuallyEnabled,
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = false,
            alreadySeeded = false,
            installedRecommendedPackages = setOf("com.instagram.android")
        )
        assertFalse(resEnabled.changed)
        assertTrue(resEnabled.markCompleted)

        val manuallyConfiguredApps = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(isEnabled = false, targetPackages = setOf("com.example.custom"))
        )
        val resApps = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = manuallyConfiguredApps,
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = false,
            alreadySeeded = false,
            installedRecommendedPackages = setOf("com.instagram.android")
        )
        assertFalse(resApps.changed)
        assertTrue(resApps.markCompleted)
        assertFalse(resApps.policy.waqfaConfig.isEnabled)
        assertEquals(setOf("com.example.custom"), resApps.policy.waqfaConfig.targetPackages)
    }

    @Test
    fun postActivationAutoSeed_neverMutatesGuardianSupervisedDevice() {
        val supervised = DevicePolicyBundle.defaultPolicy().copy(isSupervised = true)
        val resSupervised = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = supervised,
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = false,
            alreadySeeded = false,
            installedRecommendedPackages = setOf("com.instagram.android")
        )
        assertFalse(resSupervised.changed)
        assertTrue(resSupervised.markCompleted)

        val withGuardianRow = DevicePolicyBundle.defaultPolicy()
        val resGuardianRow = WaqfaDefaultsMigrator.computePostActivationAutoSeed(
            policy = withGuardianRow,
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = true,
            alreadySeeded = false,
            installedRecommendedPackages = setOf("com.instagram.android")
        )
        assertFalse(resGuardianRow.changed)
        assertTrue(resGuardianRow.markCompleted)
    }

    @Test
    fun recommendedCatalog_excludesSelfImmuneAndBlacklistedPackages() {
        val installed = setOf(
            "com.drmohammed.antiporn",
            "com.android.settings",
            "com.instagram.android",
            "com.zhiliaoapp.musically",
            "com.whatsapp"
        )
        val result = WaqfaRecommendedAppsCatalog.filterRecommendedPackages(
            installedPackages = installed,
            selfPackageName = "com.drmohammed.antiporn",
            blacklistedPackages = setOf("com.zhiliaoapp.musically")
        )
        assertEquals(setOf("com.instagram.android"), result)
    }
}
