package com.drmohammed.antiporn.ui.control.other

import android.content.Context
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.core.util.RecentsExclusionController
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Off-main persistence & side-effect coordinator for [OtherSettingsActivity]
 * to keep the Activity lean and under the Constitution 3.4 file-size ceiling.
 */
internal object OtherSettingsPersistenceRunner {
    private const val TAG = "OtherSettingsPersist"

    data class DraftSnapshot(
        val isRemote: Boolean,
        val wardId: String,
        val initialPolicy: DevicePolicyBundle,
        val dateTimeLocked: Boolean,
        val clearAppDataAllowed: Boolean,
        val dualAppsAllowed: Boolean,
        val backgroundKeepAliveEnabled: Boolean,
        val recentsLockGuardEnabled: Boolean,
        val tetheringBlocked: Boolean,
        val timeZoneId: String,
        val draftGuardianLocks: Map<String, String>
    )

    data class SaveOutcome(
        val savedPolicy: DevicePolicyBundle?,
        val isOwner: Boolean,
        val needsA11yOnboarding: Boolean
    )

    suspend fun persistAndReconcile(
        appContext: Context,
        snapshot: DraftSnapshot
    ): SaveOutcome {
        val policyRepo = PolicyRepository.getInstance(appContext)
        val prevRecentsLockGuard = snapshot.initialPolicy.isRecentsLockGuardEnabled

        val finalSavedPolicy = withContext(NonCancellable) {
            if (snapshot.isRemote) {
                if (snapshot.wardId.isBlank()) {
                    Timber.tag(TAG).e("Refusing remote push: wardId is blank")
                    null
                } else {
                    val accountRepo = AccountabilityRepository.getInstance(appContext)
                    policyRepo.mergeAndPushRemotePolicyPatch(
                        wardUid = snapshot.wardId,
                        fallbackPolicy = snapshot.initialPolicy,
                        guardianUidFallback = accountRepo.getCachedUid(),
                        guardianNameFallback = accountRepo.getMyDisplayName()
                    ) { latest ->
                        latest.copy(
                            isDateTimeLocked = snapshot.dateTimeLocked,
                            isClearAppDataAllowed = snapshot.clearAppDataAllowed,
                            isDualAppsAllowed = snapshot.dualAppsAllowed,
                            isGalaxyStoreVisible = latest.isGalaxyStoreVisible,
                            isBackgroundKeepAliveEnabled = snapshot.backgroundKeepAliveEnabled,
                            isRecentsLockGuardEnabled = snapshot.recentsLockGuardEnabled,
                            isTetheringBlocked = snapshot.tetheringBlocked,
                            timeZoneId = snapshot.timeZoneId,
                            guardianLockedTargets = PolicyMergeUtils.mergeMap(
                                latest = latest.guardianLockedTargets,
                                base = snapshot.initialPolicy.guardianLockedTargets,
                                draft = snapshot.draftGuardianLocks
                            ),
                            version = latest.version + 1,
                            updatedAt = TrustedTimeProvider.currentTimeMillis(appContext)
                        )
                    }
                }
            } else {
                policyRepo.mergeAndSaveSelfPolicyPatch { latest ->
                    latest.copy(
                        isDateTimeLocked = snapshot.dateTimeLocked,
                        isClearAppDataAllowed = snapshot.clearAppDataAllowed,
                        isDualAppsAllowed = snapshot.dualAppsAllowed,
                        isGalaxyStoreVisible = latest.isGalaxyStoreVisible,
                        isBackgroundKeepAliveEnabled = snapshot.backgroundKeepAliveEnabled,
                        isRecentsLockGuardEnabled = snapshot.recentsLockGuardEnabled,
                        isTetheringBlocked = snapshot.tetheringBlocked,
                        timeZoneId = snapshot.timeZoneId
                    )
                }?.also {
                    BatteryExemptionHelper.clearPendingRemotePrompt(appContext)
                }
            }
        }

        val isOwner = if (finalSavedPolicy != null && !snapshot.isRemote) {
            ProtectionEngine.isDeviceOwner(appContext)
        } else {
            false
        }
        val needsA11yOnboarding = if (
            finalSavedPolicy != null &&
            !snapshot.isRemote &&
            !prevRecentsLockGuard &&
            finalSavedPolicy.isRecentsLockGuardEnabled
        ) {
            !AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(appContext)
        } else {
            false
        }

        if (finalSavedPolicy != null && !snapshot.isRemote) {
            val excludeFromRecents = RecentsExclusionController.shouldExcludeFromRecents(
                isDeviceOwner = isOwner,
                isTeardownInProgress = ProtectionTransitionGuard.isTeardownInProgress,
                isBackgroundKeepAliveEnabled = finalSavedPolicy.isBackgroundKeepAliveEnabled,
                isRecentsLockGuardEnabled = finalSavedPolicy.isRecentsLockGuardEnabled
            )
            RecentsExclusionController.syncTaskExclusionOffMain(appContext, excludeFromRecents)
        }

        return SaveOutcome(
            savedPolicy = finalSavedPolicy,
            isOwner = isOwner,
            needsA11yOnboarding = needsA11yOnboarding
        )
    }
}
