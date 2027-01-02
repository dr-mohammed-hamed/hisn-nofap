package com.drmohammed.antiporn.ui.control.other

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.core.util.RecentsExclusionController
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CancellationException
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
        val needsA11yOnboarding: Boolean,
        val showRecentsBankingHint: Boolean = false
    )

    suspend fun persistAndReconcile(
        appContext: Context,
        snapshot: DraftSnapshot
    ): SaveOutcome {
        val policyRepo = PolicyRepository.getInstance(appContext)
        val prevRecentsLockGuard = snapshot.initialPolicy.isRecentsLockGuardEnabled
        val wasProtectedBeforeSave = if (
            !snapshot.isRemote &&
            !prevRecentsLockGuard &&
            snapshot.recentsLockGuardEnabled
        ) {
            AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(appContext)
        } else {
            true
        }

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
        val needsA11yOnboarding = if (finalSavedPolicy != null) {
            resolveNeedsA11yOnboardingForRecentsChange(
                isRemote = snapshot.isRemote,
                prevRecentsLockGuard = prevRecentsLockGuard,
                newRecentsLockGuard = finalSavedPolicy.isRecentsLockGuardEnabled,
                wasProtectedBeforeSave = wasProtectedBeforeSave,
                reconcileAction = { wasProtected ->
                    AccessibilityPolicyCoordinator.reconcileAfterPolicyChange(
                        context = appContext,
                        policy = finalSavedPolicy,
                        wasProtectedBeforeChange = wasProtected
                    )
                }
            )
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

        val showRecentsBankingHint = if (finalSavedPolicy != null) {
            resolveShowRecentsBankingHint(
                isRemote = snapshot.isRemote,
                prevRecentsLockGuard = prevRecentsLockGuard,
                newRecentsLockGuard = finalSavedPolicy.isRecentsLockGuardEnabled,
                hasInstalledBankingApps = {
                    BankingAppRegistry.getInstalledPureBankingPackages(appContext).isNotEmpty()
                }
            )
        } else {
            false
        }

        return SaveOutcome(
            savedPolicy = finalSavedPolicy,
            isOwner = isOwner,
            needsA11yOnboarding = needsA11yOnboarding,
            showRecentsBankingHint = showRecentsBankingHint
        )
    }

    @VisibleForTesting
    internal fun resolveShowRecentsBankingHint(
        isRemote: Boolean,
        prevRecentsLockGuard: Boolean,
        newRecentsLockGuard: Boolean,
        hasInstalledBankingApps: () -> Boolean
    ): Boolean {
        if (isRemote || prevRecentsLockGuard || !newRecentsLockGuard) return false
        return runCatching { hasInstalledBankingApps() }.getOrDefault(false)
    }

    @VisibleForTesting
    internal fun resolveNeedsA11yOnboardingForRecentsChange(
        isRemote: Boolean,
        prevRecentsLockGuard: Boolean,
        newRecentsLockGuard: Boolean,
        wasProtectedBeforeSave: Boolean,
        reconcileAction: (wasProtectedBeforeChange: Boolean) -> AccessibilityReconcileResult
    ): Boolean {
        if (isRemote || prevRecentsLockGuard == newRecentsLockGuard) {
            return false
        }
        val reconcileResult = try {
            reconcileAction(wasProtectedBeforeSave)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Post-save RecentsLockGuard a11y reconcile failed; policy already persisted")
            return !prevRecentsLockGuard && newRecentsLockGuard && !wasProtectedBeforeSave
        }
        return !prevRecentsLockGuard &&
            newRecentsLockGuard &&
            reconcileResult is AccessibilityReconcileResult.NeedsManualActivation
    }
}
