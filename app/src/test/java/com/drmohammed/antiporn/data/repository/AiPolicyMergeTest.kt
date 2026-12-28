package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.AiPolicyPatchMerger
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.ai.core.policy.RemoteAiPolicyPatchRequest
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class AiPolicyMergeTest {

    @Test
    fun sensitivityThresholds_matchContractAndAreIndependentFromProtectionLevel() {
        assertEquals(0.45f, AiSensitivity.QUIET.candidateThreshold, 0.0001f)
        assertEquals(0.60f, AiSensitivity.QUIET.instantThreshold, 0.0001f)
        assertEquals(0.35f, AiSensitivity.BALANCED.candidateThreshold, 0.0001f)
        assertEquals(0.55f, AiSensitivity.BALANCED.instantThreshold, 0.0001f)
        assertEquals(0.30f, AiSensitivity.STRICT.candidateThreshold, 0.0001f)
        assertEquals(0.30f, AiSensitivity.STRICT.instantThreshold, 0.0001f)

        for (level in AiProtectionLevel.entries) {
            val policy = DevicePolicyBundle(
                isScreenAiEnabledGlobally = true,
                screenAiProtectionLevel = level.wireValue,
                screenAiSensitivity = AiSensitivity.QUIET.wireValue,
                version = 5L
            )
            val snapshot = AiEnginePolicySnapshot.fromPolicy(policy, engineV2Enabled = true)
            assertEquals(AiSensitivity.QUIET, snapshot.sensitivity)
            assertEquals(0.45f, snapshot.sensitivity.candidateThreshold, 0.0001f)
            assertEquals(0.60f, snapshot.sensitivity.instantThreshold, 0.0001f)
        }
    }

    @Test
    fun snapshot_respectsFeatureFlagAndUnknownLevelDiagnosticAndRevisionMonotonicity() {
        val maxPolicy = DevicePolicyBundle(
            isScreenAiEnabledGlobally = true,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
            screenAiSensitivity = AiSensitivity.WIRE_BALANCED,
            version = 10L
        )
        val v1FlagOff = AiEnginePolicySnapshot.fromPolicy(maxPolicy, engineV2Enabled = false)
        assertEquals(AiProtectionLevel.MAXIMUM, v1FlagOff.configuredLevel)
        assertEquals(AiProtectionLevel.STRICT, v1FlagOff.effectiveLevel)
        assertFalse(v1FlagOff.isUnsupportedConfiguredLevel)

        val v2FlagOn = AiEnginePolicySnapshot.fromPolicy(maxPolicy, engineV2Enabled = true)
        assertEquals(AiProtectionLevel.MAXIMUM, v2FlagOn.effectiveLevel)

        val unknownPolicy = maxPolicy.copy(screenAiProtectionLevel = "ULTRA_FUTURE")
        val unknownSnap = AiEnginePolicySnapshot.fromPolicy(unknownPolicy, engineV2Enabled = true)
        assertEquals(AiProtectionLevel.BALANCED, unknownSnap.configuredLevel)
        assertEquals(AiProtectionLevel.BALANCED, unknownSnap.effectiveLevel)
        assertTrue(unknownSnap.isUnsupportedConfiguredLevel)
        assertEquals(AiProtectionFallbackReason.UNSUPPORTED_LEVEL_VALUE, unknownSnap.fallbackReason)
        assertEquals("ULTRA_FUTURE", unknownSnap.rawConfiguredLevel)

        val staleSnap = v2FlagOn.copy(policyVersion = 9L)
        assertFalse(staleSnap.shouldAcceptRevision(v2FlagOn))
        assertTrue(v2FlagOn.shouldAcceptRevision(staleSnap))
        assertTrue(
            v2FlagOn.copy(policyVersion = 11L, sensitivity = AiSensitivity.STRICT)
                .requiresRescanComparedTo(v2FlagOn)
        )
    }

    @Test
    fun mergeRemotePatch_mergesOnlyModifiedFieldsAndPreservesSchemaV3() {
        val latest = DevicePolicyBundle(
            isScreenAiEnabledGlobally = true,
            screenAiSchemaVersion = 3,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_QUIET,
            customAiScanPackages = setOf("com.example.a"),
            version = 12L
        )
        val request = RemoteAiPolicyPatchRequest(
            wardId = "ward-1",
            baseProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            updatedProtectionLevel = " strict "
        )
        val outcome = AiPolicyPatchMerger.mergeRemotePatch(
            targetWardId = "ward-1",
            latestWardId = "ward-1",
            latest = latest,
            request = request
        )
        assertTrue(outcome is AiPolicyMergeOutcome.Merged)
        val merged = outcome as AiPolicyMergeOutcome.Merged
        assertEquals(AiProtectionLevel.WIRE_STRICT, merged.policy.screenAiProtectionLevel)
        assertEquals(AiSensitivity.WIRE_QUIET, merged.policy.screenAiSensitivity)
        assertEquals(setOf("com.example.a"), merged.policy.customAiScanPackages)
        assertEquals(3, merged.policy.screenAiSchemaVersion)
        assertEquals(setOf(RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL), merged.changedFields)
        assertFalse(merged.wardAckConfirmed)
    }

    @Test
    fun mergeRemotePatch_detectsSameFieldConflictWithoutOverwriting() {
        val latest = DevicePolicyBundle(
            isScreenAiEnabledGlobally = true,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
            screenAiSensitivity = AiSensitivity.WIRE_BALANCED,
            version = 15L
        )
        val request = RemoteAiPolicyPatchRequest(
            wardId = "ward-1",
            baseProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            updatedProtectionLevel = AiProtectionLevel.WIRE_STRICT
        )
        val outcome = AiPolicyPatchMerger.mergeRemotePatch(
            targetWardId = "ward-1",
            latestWardId = "ward-1",
            latest = latest,
            request = request
        )
        assertTrue(outcome is AiPolicyMergeOutcome.Conflict)
        val conflict = outcome as AiPolicyMergeOutcome.Conflict
        assertEquals(setOf(RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL), conflict.conflictingFields)
        assertEquals(AiProtectionLevel.WIRE_MAXIMUM, conflict.latestPolicy.screenAiProtectionLevel)
    }

    @Test
    fun mergeRemotePatch_rejectsCrossWardAndInvalidWriteInputs() {
        val latest = DevicePolicyBundle(version = 4L)
        val crossWard = AiPolicyPatchMerger.mergeRemotePatch(
            targetWardId = "ward-2",
            latestWardId = "ward-2",
            latest = latest,
            request = RemoteAiPolicyPatchRequest(
                wardId = "ward-1",
                updatedProtectionLevel = AiProtectionLevel.WIRE_STRICT
            )
        )
        assertTrue(crossWard is AiPolicyMergeOutcome.Unauthorized)

        val invalidLevel = AiPolicyPatchMerger.mergeRemotePatch(
            targetWardId = "ward-1",
            latestWardId = "ward-1",
            latest = latest,
            request = RemoteAiPolicyPatchRequest(
                wardId = "ward-1",
                updatedProtectionLevel = "ULTRA"
            )
        )
        assertTrue(invalidLevel is AiPolicyMergeOutcome.InvalidInput)

        val invalidSensitivity = AiPolicyPatchMerger.mergeRemotePatch(
            targetWardId = "ward-1",
            latestWardId = "ward-1",
            latest = latest,
            request = RemoteAiPolicyPatchRequest(
                wardId = "ward-1",
                updatedSensitivity = "EXTREME"
            )
        )
        assertTrue(invalidSensitivity is AiPolicyMergeOutcome.InvalidInput)
    }

    @Test
    fun mergeLocalSelfAiPatch_enforcesSupervisionPermissionWithoutLockingBehindAppsAllowed() {
        val lockedBySelfControl = DevicePolicyBundle(
            isSupervised = false,
            guardianUid = "guardian-1",
            isSelfControlAllowed = false,
            selfControlAppsAllowed = true,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_BALANCED
        )
        assertTrue(lockedBySelfControl.isEffectivelySupervised)
        val deniedLevel = AiPolicyPatchMerger.mergeLocalSelfAiPatch(
            current = lockedBySelfControl,
            isEffectivelySupervised = lockedBySelfControl.isEffectivelySupervised,
            newProtectionLevel = AiProtectionLevel.WIRE_STRICT
        )
        assertTrue(deniedLevel is AiPolicyMergeOutcome.Unauthorized)

        val deniedSens = AiPolicyPatchMerger.mergeLocalSelfAiPatch(
            current = lockedBySelfControl,
            isEffectivelySupervised = lockedBySelfControl.isEffectivelySupervised,
            newSensitivity = AiSensitivity.WIRE_QUIET
        )
        assertTrue(deniedSens is AiPolicyMergeOutcome.Unauthorized)

        val appsLockedOnly = lockedBySelfControl.copy(
            isSelfControlAllowed = true,
            selfControlAppsAllowed = false,
            isScreenAiEnabledGlobally = true,
            customAiScanPackages = setOf("com.example.browser"),
            screenAiSchemaVersion = 3
        )
        val allowed = AiPolicyPatchMerger.mergeLocalSelfAiPatch(
            current = appsLockedOnly,
            isEffectivelySupervised = appsLockedOnly.isEffectivelySupervised,
            newProtectionLevel = " maximum ",
            newSensitivity = " quiet "
        )
        assertTrue(allowed is AiPolicyMergeOutcome.Merged)
        val merged = allowed as AiPolicyMergeOutcome.Merged
        assertEquals(AiProtectionLevel.WIRE_MAXIMUM, merged.policy.screenAiProtectionLevel)
        assertEquals(AiSensitivity.WIRE_QUIET, merged.policy.screenAiSensitivity)
        assertTrue(merged.policy.isScreenAiEnabledGlobally)
        assertEquals(setOf("com.example.browser"), merged.policy.customAiScanPackages)
        assertEquals(3, merged.policy.screenAiSchemaVersion)
    }

    @Test
    fun equalVersionReconciler_preservesWardAiTuningAndHigherSchemaVersion() {
        val local = DevicePolicyBundle(
            isSupervised = true,
            guardianUid = "g-1",
            isSelfControlAllowed = true,
            screenAiSchemaVersion = 3,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_STRICT,
            screenAiSensitivity = AiSensitivity.WIRE_QUIET,
            version = 10L,
            updatedAt = 2_000L,
            lastSelfModifiedAt = 2_000L
        )
        val staleCloud = local.copy(
            screenAiSchemaVersion = 2,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_BALANCED,
            version = 10L,
            updatedAt = 1_000L,
            lastSelfModifiedAt = null
        )
        val result = PolicyCloudReconciler.preserveWardSelfEditableFieldsOnEqualVersion(
            current = local,
            effectiveCloudPolicy = staleCloud,
            candidateCloudVersion = staleCloud.version,
            isFromGuardian = true
        )
        assertEquals(AiProtectionLevel.WIRE_STRICT, result.policy.screenAiProtectionLevel)
        assertEquals(AiSensitivity.WIRE_QUIET, result.policy.screenAiSensitivity)
        assertEquals(3, result.policy.screenAiSchemaVersion)
        assertTrue(result.preservedAiTuning)
        assertFalse(PolicyCloudSyncBridge.isAiTuningSupervisoryDiff(staleCloud, local))

        val lockedResult = PolicyCloudReconciler.preserveWardSelfEditableFieldsOnEqualVersion(
            current = local.copy(isSelfControlAllowed = false),
            effectiveCloudPolicy = staleCloud,
            candidateCloudVersion = staleCloud.version,
            isFromGuardian = true
        )
        assertFalse(lockedResult.preservedAiTuning)
        assertEquals(AiProtectionLevel.WIRE_BALANCED, lockedResult.policy.screenAiProtectionLevel)
        assertEquals(3, lockedResult.policy.screenAiSchemaVersion)
    }

    @Test
    fun equalVersionReconciler_guardianRevocationOverridesWardOfflineAiEdits() {
        val local = DevicePolicyBundle(
            isSupervised = true,
            guardianUid = "g-1",
            isSelfControlAllowed = true,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_QUIET,
            version = 10L,
            updatedAt = 2_000L,
            lastSelfModifiedAt = 2_000L
        )
        val guardianRevocation = local.copy(
            isSelfControlAllowed = false,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
            screenAiSensitivity = AiSensitivity.WIRE_STRICT,
            version = 10L,
            updatedAt = 1_500L,
            lastSelfModifiedAt = null
        )

        val result = PolicyCloudReconciler.preserveWardSelfEditableFieldsOnEqualVersion(
            current = local,
            effectiveCloudPolicy = guardianRevocation,
            candidateCloudVersion = guardianRevocation.version,
            isFromGuardian = true
        )

        assertFalse(result.preservedAiTuning)
        assertFalse(result.policy.isSelfControlAllowed)
        assertEquals(AiProtectionLevel.WIRE_MAXIMUM, result.policy.screenAiProtectionLevel)
        assertEquals(AiSensitivity.WIRE_STRICT, result.policy.screenAiSensitivity)
        assertTrue(PolicyCloudSyncBridge.isAiTuningSupervisoryDiff(guardianRevocation, local))
    }

    @Test
    fun equalVersionReconciler_newerGuardianPushIsNotClobberedByInflatedLocalVersion() {
        val local = DevicePolicyBundle(
            isSupervised = true,
            guardianUid = "g-1",
            isSelfControlAllowed = true,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_QUIET,
            version = 15L,
            updatedAt = 2_000L,
            lastSelfModifiedAt = 2_000L
        )
        val newerGuardianPush = local.copy(
            screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
            screenAiSensitivity = AiSensitivity.WIRE_STRICT,
            version = 10L,
            updatedAt = 5_000L,
            lastSelfModifiedAt = null
        )

        val result = PolicyCloudReconciler.preserveWardSelfEditableFieldsOnEqualVersion(
            current = local,
            effectiveCloudPolicy = newerGuardianPush,
            candidateCloudVersion = newerGuardianPush.version,
            isFromGuardian = true
        )

        assertFalse(result.preservedAiTuning)
        assertEquals(AiProtectionLevel.WIRE_MAXIMUM, result.policy.screenAiProtectionLevel)
        assertEquals(AiSensitivity.WIRE_STRICT, result.policy.screenAiSensitivity)
        assertTrue(PolicyCloudSyncBridge.isAiTuningSupervisoryDiff(newerGuardianPush, local))

        // Even if local.updatedAt was later bumped by an unrelated edit, older lastSelfModifiedAt must yield
        val localWithStaleSelfEdit = local.copy(updatedAt = 6_000L, lastSelfModifiedAt = 2_000L)
        val staleSelfResult = PolicyCloudReconciler.preserveWardSelfEditableFieldsOnEqualVersion(
            current = localWithStaleSelfEdit,
            effectiveCloudPolicy = newerGuardianPush,
            candidateCloudVersion = newerGuardianPush.version,
            isFromGuardian = true
        )
        assertFalse(staleSelfResult.preservedAiTuning)
        assertEquals(AiProtectionLevel.WIRE_MAXIMUM, staleSelfResult.policy.screenAiProtectionLevel)
        assertTrue(PolicyCloudSyncBridge.isAiTuningSupervisoryDiff(newerGuardianPush, localWithStaleSelfEdit))
    }

    @Test
    fun buildRemoteAiPatchMap_writesMigratedDisabledFlagWhenCloudDocIsLegacyV1() {
        val request = RemoteAiPolicyPatchRequest(
            wardId = "ward-1",
            baseSensitivity = AiSensitivity.WIRE_BALANCED,
            updatedSensitivity = AiSensitivity.WIRE_STRICT
        )
        val migratedFinal = DevicePolicyBundle(
            isScreenAiEnabledGlobally = false,
            screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION,
            screenAiSensitivity = AiSensitivity.WIRE_STRICT,
            version = 8L,
            updatedAt = 10_000L
        )

        val legacyPatch = PolicyCloudSyncBridge.buildRemoteAiPatchMap(
            request = request,
            finalPolicy = migratedFinal,
            rawCloudSchemaVersion = 1,
            resolvedGuardianUid = "guardian-1",
            resolvedGuardianName = "Guardian"
        )
        assertEquals(false, legacyPatch[RemoteAiPolicyPatchRequest.FIELD_ENABLED])
        assertEquals(DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION, legacyPatch["screenAiSchemaVersion"])
        assertEquals(AiSensitivity.WIRE_STRICT, legacyPatch[RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY])

        val v2Patch = PolicyCloudSyncBridge.buildRemoteAiPatchMap(
            request = request,
            finalPolicy = migratedFinal,
            rawCloudSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION,
            resolvedGuardianUid = "guardian-1",
            resolvedGuardianName = "Guardian"
        )
        assertFalse(v2Patch.containsKey(RemoteAiPolicyPatchRequest.FIELD_ENABLED))
    }

    @Test
    fun guardianLockedTargetSanitizer_blocksWeakeningAiProfileUnderAppManagerLock() {
        val baseline = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            isSelfControlAllowed = true,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
            screenAiSensitivity = AiSensitivity.WIRE_STRICT,
            guardianLockedTargets = mapOf(
                LockTargetIds.PAGE_APP_MANAGER to GuardianTargetLockMode.HARD_LOCKED.wireValue
            )
        )

        val weakenedLevel = GuardianLockedTargetSanitizer.sanitize(
            sanitized = baseline.copy(screenAiProtectionLevel = AiProtectionLevel.WIRE_STRICT),
            current = baseline,
            hasValidReadyGrant = { false }
        )
        assertTrue(LockTargetIds.PAGE_APP_MANAGER in weakenedLevel.blockedTargetIds)
        assertEquals(AiProtectionLevel.WIRE_MAXIMUM, weakenedLevel.policy.screenAiProtectionLevel)

        val weakenedSens = GuardianLockedTargetSanitizer.sanitize(
            sanitized = baseline.copy(screenAiSensitivity = AiSensitivity.WIRE_BALANCED),
            current = baseline,
            hasValidReadyGrant = { false }
        )
        assertTrue(LockTargetIds.PAGE_APP_MANAGER in weakenedSens.blockedTargetIds)
        assertEquals(AiSensitivity.WIRE_STRICT, weakenedSens.policy.screenAiSensitivity)

        // Unknown/unsupported future level changed to a known level is treated conservatively as weakening
        val futureBaseline = baseline.copy(screenAiProtectionLevel = "FUTURE_V9")
        val weakenedFuture = GuardianLockedTargetSanitizer.sanitize(
            sanitized = futureBaseline.copy(screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM),
            current = futureBaseline,
            hasValidReadyGrant = { false }
        )
        assertTrue(LockTargetIds.PAGE_APP_MANAGER in weakenedFuture.blockedTargetIds)
        assertEquals("FUTURE_V9", weakenedFuture.policy.screenAiProtectionLevel)

        // Strengthening must remain allowed without blocking
        val lowerBaseline = baseline.copy(
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_QUIET
        )
        val strengthened = GuardianLockedTargetSanitizer.sanitize(
            sanitized = lowerBaseline.copy(
                screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
                screenAiSensitivity = AiSensitivity.WIRE_STRICT
            ),
            current = lowerBaseline,
            hasValidReadyGrant = { false }
        )
        assertTrue(strengthened.blockedTargetIds.isEmpty())
        assertEquals(AiProtectionLevel.WIRE_MAXIMUM, strengthened.policy.screenAiProtectionLevel)
        assertEquals(AiSensitivity.WIRE_STRICT, strengthened.policy.screenAiSensitivity)

        // APPROVAL_REQUIRED allows weakening only with a valid ready grant and marks target for consumption
        val approvalBaseline = baseline.copy(
            guardianLockedTargets = mapOf(
                LockTargetIds.PAGE_APP_MANAGER to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue
            )
        )
        val weakenedDraft = approvalBaseline.copy(screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED)
        val blockedWithoutGrant = GuardianLockedTargetSanitizer.sanitize(weakenedDraft, approvalBaseline) { false }
        assertTrue(LockTargetIds.PAGE_APP_MANAGER in blockedWithoutGrant.blockedTargetIds)

        val allowedWithGrant = GuardianLockedTargetSanitizer.sanitize(weakenedDraft, approvalBaseline) {
            it == LockTargetIds.PAGE_APP_MANAGER
        }
        assertTrue(allowedWithGrant.blockedTargetIds.isEmpty())
        assertEquals(AiProtectionLevel.WIRE_BALANCED, allowedWithGrant.policy.screenAiProtectionLevel)
        val consumed = GuardianLockedTargetSanitizer.findTargetsToConsumeAfterSave(
            previous = approvalBaseline,
            updated = allowedWithGrant.policy,
            hasValidReadyGrant = { it == LockTargetIds.PAGE_APP_MANAGER }
        )
        assertEquals(setOf(LockTargetIds.PAGE_APP_MANAGER), consumed)
    }

    @Test
    fun updateLocalScreenAiProfile_enforcesGuardianLockedTargetsAndSetsSupervisedFlag() = runBlocking {
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { 10_000L }
        TrustedTimeProvider.wallTimeProvider = { 1_790_000_000_000L }
        TrustedTimeProvider.setAnchorForTesting(1_790_000_000_000L, 10_000L)
        try {
            val fakeContext = FakeAppContext()
            val lockedPolicy = DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = false,
                guardianUid = "guardian-1",
                isSelfControlAllowed = true,
                screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
                screenAiSensitivity = AiSensitivity.WIRE_BALANCED,
                guardianLockedTargets = mapOf(
                    LockTargetIds.PAGE_APP_MANAGER to GuardianTargetLockMode.HARD_LOCKED.wireValue
                ),
                version = 5L
            )
            val policyDao = FakeDevicePolicyDao().apply {
                saveDevicePolicyBlocking(DevicePolicyEntity.fromBundle(lockedPolicy))
            }
            val partnerDao = FakePartnerDao()
            AccountabilityRepository.setInstance(
                AccountabilityRepository(fakeContext, partnerDao, policyDao)
            )
            val repo = PolicyRepository(fakeContext, policyDao, partnerDao).apply {
                isDeviceOwnerProvider = { true }
                guardianGrantStoreProvider = { null }
                selfControlLockStoreProvider = { null }
                unlockRequestRepositoryProvider = { null }
            }
            withTimeout(5_000L) {
                while (!repo.isInitialReconciliationComplete) {
                    delay(5L)
                }
            }

            // Weakening under locked PAGE_APP_MANAGER is rejected
            val blocked = repo.updateLocalScreenAiProfile(
                newProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
                requireDeviceOwner = true
            )
            assertTrue(blocked is AiPolicyMergeOutcome.Unauthorized)
            assertEquals("guardian_target_locked", (blocked as AiPolicyMergeOutcome.Unauthorized).reason)
            assertEquals(AiProtectionLevel.WIRE_MAXIMUM, repo.getCurrentPolicy().screenAiProtectionLevel)

            // Strengthening sensitivity under locked PAGE_APP_MANAGER succeeds and sets isSupervised = true
            val strengthened = repo.updateLocalScreenAiProfile(
                newSensitivity = AiSensitivity.WIRE_STRICT,
                requireDeviceOwner = true
            )
            assertTrue(strengthened is AiPolicyMergeOutcome.Merged)
            val saved = (strengthened as AiPolicyMergeOutcome.Merged).policy
            assertTrue(saved.isSupervised)
            assertEquals(AiSensitivity.WIRE_STRICT, saved.screenAiSensitivity)
        } finally {
            PolicyRepository.setInstance(null)
            AccountabilityRepository.setInstance(null)
            TrustedTimeProvider.resetForTesting()
            TrustedTimeProvider.elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
            TrustedTimeProvider.wallTimeProvider = { System.currentTimeMillis() }
        }
    }

    @Test
    fun mergeRemoteAndLocalPatches_neverDowngradeSchemaVersionFromThreeOrHigher() {
        val v4Policy = DevicePolicyBundle(
            isScreenAiEnabledGlobally = true,
            screenAiSchemaVersion = 4,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_BALANCED,
            version = 20L
        )
        val remoteMerged = AiPolicyPatchMerger.mergeRemotePatch(
            targetWardId = "ward-1",
            latestWardId = "ward-1",
            latest = v4Policy,
            request = RemoteAiPolicyPatchRequest(
                wardId = "ward-1",
                baseSensitivity = AiSensitivity.WIRE_BALANCED,
                updatedSensitivity = AiSensitivity.WIRE_STRICT
            )
        ) as AiPolicyMergeOutcome.Merged
        assertEquals(4, remoteMerged.policy.screenAiSchemaVersion)

        val localMerged = AiPolicyPatchMerger.mergeLocalSelfAiPatch(
            current = v4Policy,
            isEffectivelySupervised = false,
            newProtectionLevel = AiProtectionLevel.WIRE_STRICT
        ) as AiPolicyMergeOutcome.Merged
        assertEquals(4, localMerged.policy.screenAiSchemaVersion)
    }

    @Test
    fun wardAcknowledgement_distinguishesCloudSaveFromWardApplication() {
        assertFalse(AiPolicyPatchMerger.isWardVersionAcknowledged(savedVersion = 10L, acknowledgedVersion = null))
        assertFalse(AiPolicyPatchMerger.isWardVersionAcknowledged(savedVersion = 10L, acknowledgedVersion = 9L))
        assertTrue(AiPolicyPatchMerger.isWardVersionAcknowledged(savedVersion = 10L, acknowledgedVersion = 10L))
        assertTrue(AiPolicyPatchMerger.isWardVersionAcknowledged(savedVersion = 10L, acknowledgedVersion = 11L))
    }

    @Test
    fun r14_threeWayMerge_preservesIndependentWardSensitivityAndGuardianLevel() {
        val base = DevicePolicyBundle(
            isSupervised = true,
            guardianUid = "g-1",
            isSelfControlAllowed = true,
            screenAiProtectionLevel = AiProtectionLevel.WIRE_BALANCED,
            screenAiSensitivity = AiSensitivity.WIRE_BALANCED,
            version = 10L,
            updatedAt = 1_000L
        )
        val localWithOfflineSensEdit = base.copy(
            screenAiSensitivity = AiSensitivity.WIRE_QUIET,
            guardianPolicySnapshot = base.toJson(),
            version = 10L,
            updatedAt = 2_000L,
            lastSelfModifiedAt = 2_000L
        )
        val remoteWithGuardianLevelEdit = base.copy(
            screenAiProtectionLevel = AiProtectionLevel.WIRE_STRICT,
            version = 11L,
            updatedAt = 3_000L,
            lastSelfModifiedAt = null
        )

        val result = PolicyCloudReconciler.preserveWardSelfEditableFieldsOnEqualVersion(
            current = localWithOfflineSensEdit,
            effectiveCloudPolicy = remoteWithGuardianLevelEdit,
            candidateCloudVersion = remoteWithGuardianLevelEdit.version,
            isFromGuardian = true
        )
        assertEquals("Guardian's independent level edit must be kept", AiProtectionLevel.WIRE_STRICT, result.policy.screenAiProtectionLevel)
        assertEquals("Ward's independent offline sensitivity edit must be kept", AiSensitivity.WIRE_QUIET, result.policy.screenAiSensitivity)
        assertTrue(result.preservedAiTuning)
    }

    @Test
    fun r15_precautionaryCurtainFlagAlias_matchesEngineV2FlagAndPreservesConfiguredLevel() {
        val prev = com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled
        try {
            com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled = false
            assertFalse(com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isEngineV2Enabled)
            val policy = DevicePolicyBundle(
                isScreenAiEnabledGlobally = true,
                screenAiProtectionLevel = AiProtectionLevel.WIRE_MAXIMUM,
                screenAiSensitivity = AiSensitivity.WIRE_BALANCED,
                version = 5L
            )
            val snap = AiEnginePolicySnapshot.fromPolicy(policy)
            assertEquals(AiProtectionLevel.MAXIMUM, snap.configuredLevel)
            assertEquals(AiProtectionLevel.STRICT, snap.effectiveLevel)
            assertEquals(AiSensitivity.BALANCED, snap.sensitivity)
        } finally {
            com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled = prev
        }
    }

    @Test
    fun r15_pipelineModeSwitch_usesSingleStageLegacyOverviewAndDisablesCache() {
        val prevMode = com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.activePipelineMode
        val prevCurtain = com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled
        try {
            com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.activePipelineMode =
                com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V1_SAFE_LEGACY
            com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled = false
            assertFalse(com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isEngineV2Enabled)

            val (legacyStages, _) = com.drmohammed.antiporn.ai.service.ProjectionSweepScheduler.planStages(
                width = 416,
                height = 924,
                tileSize = 924,
                includeOverview = true
            )
            assertEquals("V1_SAFE_LEGACY single-stage plan must emit exactly 1 full-frame stage", 1, legacyStages.size)
            assertEquals(416, legacyStages[0].width)
            assertEquals(924, legacyStages[0].height)
        } finally {
            com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.activePipelineMode = prevMode
            com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled = prevCurtain
        }
    }

    private class FakeAppContext : ContextWrapper(null) {
        private val prefsMap = ConcurrentHashMap<String, InMemorySharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefsMap.getOrPut(name ?: "default") { InMemorySharedPreferences() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = ConcurrentHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = apply { if (key != null) data[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
            override fun putInt(key: String?, value: Int) = apply { if (key != null) data[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) data[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) data[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) data[key] = value }
            override fun remove(key: String?) = apply { if (key != null) data.remove(key) }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean = true
            override fun apply() {}
        }
    }

    private class FakeDevicePolicyDao : DevicePolicyDao {
        @Volatile
        private var entity: DevicePolicyEntity? = null
        private val flow = MutableStateFlow<DevicePolicyEntity?>(null)
        override fun getDevicePolicyFlow(): Flow<DevicePolicyEntity?> = flow
        override suspend fun getDevicePolicy(): DevicePolicyEntity? = entity
        override fun getDevicePolicyBlocking(): DevicePolicyEntity? = entity
        override suspend fun saveDevicePolicy(entity: DevicePolicyEntity) { this.entity = entity; flow.value = entity }
        override fun saveDevicePolicyBlocking(entity: DevicePolicyEntity) { this.entity = entity; flow.value = entity }
    }

    private class FakePartnerDao : PartnerDao {
        override fun getAllPartnersFlow(): Flow<List<PartnerEntity>> = MutableStateFlow(emptyList())
        override suspend fun getAllPartners(): List<PartnerEntity> = emptyList()
        override fun getAllPartnersBlocking(): List<PartnerEntity> = emptyList()
        override fun getPartnersByRoleFlow(role: String): Flow<List<PartnerEntity>> = MutableStateFlow(emptyList())
        override suspend fun getPartnersByRole(role: String): List<PartnerEntity> = emptyList()
        override fun getPartnersByRoleBlocking(role: String): List<PartnerEntity> = emptyList()
        override suspend fun getPartnersById(id: String): List<PartnerEntity> = emptyList()
        override fun getPartnersByIdBlocking(id: String): List<PartnerEntity> = emptyList()
        override suspend fun getPartnerByIdAndRole(id: String, role: String): PartnerEntity? = null
        override fun getPartnerByIdAndRoleBlocking(id: String, role: String): PartnerEntity? = null
        override suspend fun savePartner(partner: PartnerEntity) {}
        override fun savePartnerBlocking(partner: PartnerEntity) {}
        override fun savePartnersBlocking(partners: List<PartnerEntity>) {}
        override suspend fun deletePartnerByIdAndRole(id: String, role: String): Int = 0
        override fun deletePartnerByIdAndRoleBlocking(id: String, role: String): Int = 0
        override suspend fun updatePartnerDisplayNameByRole(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
        override fun updatePartnerDisplayNameByRoleBlocking(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
    }
}
