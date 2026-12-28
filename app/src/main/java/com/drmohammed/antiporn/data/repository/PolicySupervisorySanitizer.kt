package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Sanitizes supervised self-policy edits against per-section permissions and guardian target locks,
 * and handles consumption/remote acknowledgment of authorized guardian approval grants.
 */
internal object PolicySupervisorySanitizer {
    private const val TAG = "AntiPorn_PolicyRepo"

    internal data class SanitizeResult(
        val policy: DevicePolicyBundle,
        val blockedTargetIds: Set<String>
    )

    fun sanitizeSupervisedSelfPolicy(
        bundle: DevicePolicyBundle,
        current: DevicePolicyBundle,
        grantStore: GuardianApprovalGrantStore?
    ): SanitizeResult {
        var sanitized = bundle.copy(
            screenAiSchemaVersion = maxOf(
                current.screenAiSchemaVersion,
                bundle.screenAiSchemaVersion,
                DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
            ),
            screenAiProtectionLevel = if (bundle.screenAiProtectionLevel != current.screenAiProtectionLevel &&
                !AiProtectionLevel.isSupportedWireValue(bundle.screenAiProtectionLevel)
            ) {
                current.screenAiProtectionLevel
            } else {
                AiProtectionLevel.normalizeForRoundTrip(bundle.screenAiProtectionLevel)
            },
            screenAiSensitivity = if (bundle.screenAiSensitivity != current.screenAiSensitivity &&
                !AiSensitivity.isSupportedWireValue(bundle.screenAiSensitivity)
            ) {
                current.screenAiSensitivity
            } else {
                AiSensitivity.normalizeForRoundTrip(bundle.screenAiSensitivity)
            },
            breakoutStatus = current.breakoutStatus,
            breakoutRequestedAt = current.breakoutRequestedAt,
            breakoutUnlockAt = current.breakoutUnlockAt,
            deactivationStatus = current.deactivationStatus,
            deactivationRequestedAt = current.deactivationRequestedAt,
            deactivationUnlockAt = current.deactivationUnlockAt,
            deactivationHasQr = current.deactivationHasQr,
            remoteSelfControlResetRequestedAt = current.remoteSelfControlResetRequestedAt,
            remoteSelfControlResetTarget = current.remoteSelfControlResetTarget,
            remoteTeardownRequestedAt = current.remoteTeardownRequestedAt,
            remoteModeUnlockTarget = current.remoteModeUnlockTarget,
            remoteModeUnlockRequestedAt = current.remoteModeUnlockRequestedAt
        )
        if (!current.selfControlOtherSettingsAllowed) {
            sanitized = sanitized.copy(
                isDateTimeLocked = current.isDateTimeLocked,
                isClearAppDataAllowed = current.isClearAppDataAllowed,
                isDualAppsAllowed = current.isDualAppsAllowed,
                isGalaxyStoreVisible = current.isGalaxyStoreVisible,
                isBackgroundKeepAliveEnabled = current.isBackgroundKeepAliveEnabled,
                isRecentsLockGuardEnabled = current.isRecentsLockGuardEnabled,
                isTetheringBlocked = current.isTetheringBlocked,
                timeZoneId = current.timeZoneId
            )
        }
        if (!current.selfControlCurfewAllowed) {
            sanitized = sanitized.copy(
                curfewStartHour = current.curfewStartHour,
                curfewStartMinute = current.curfewStartMinute,
                curfewEndHour = current.curfewEndHour,
                curfewEndMinute = current.curfewEndMinute,
                isCurfewEnabled = current.isCurfewEnabled,
                isWeekendCurfewEnabled = current.isWeekendCurfewEnabled,
                weekendCurfewStartHour = current.weekendCurfewStartHour,
                weekendCurfewStartMinute = current.weekendCurfewStartMinute,
                weekendCurfewEndHour = current.weekendCurfewEndHour,
                weekendCurfewEndMinute = current.weekendCurfewEndMinute,
                isVpnBlackholeEnabled = current.isVpnBlackholeEnabled,
                customCurfewWhitelistPackages = current.customCurfewWhitelistPackages,
                curfewVpnBypassPackages = current.curfewVpnBypassPackages,
                curfewAppMode = current.curfewAppMode,
                customCurfewBlacklistPackages = current.customCurfewBlacklistPackages
            )
        }
        if (!current.selfControlWebAllowed) {
            sanitized = sanitized.copy(
                browserFilterMode = current.browserFilterMode,
                isFullSystemFilteringEnabled = current.isFullSystemFilteringEnabled,
                customBlockedUrls = current.customBlockedUrls,
                customAllowedUrls = current.customAllowedUrls,
                dnsHost = current.dnsHost,
                isYouTubeRestrictedModeEnabled = current.isYouTubeRestrictedModeEnabled,
                isForceGoogleSearchEnabled = current.isForceGoogleSearchEnabled,
                isAdBlockingEnabled = current.isAdBlockingEnabled,
                isLocalVpnFallbackEnabled = current.isLocalVpnFallbackEnabled,
                isTelegramWebBlocked = current.isTelegramWebBlocked,
                isIncognitoBlocked = current.isIncognitoBlocked,
                isBlockExternalVpnEnabled = current.isBlockExternalVpnEnabled,
                unmanagedBrowserGuardConfig = current.unmanagedBrowserGuardConfig
            )
        }
        if (!current.selfControlAppsAllowed) {
            sanitized = sanitized.copy(
                isScreenAiEnabledGlobally = current.isScreenAiEnabledGlobally,
                customBlacklistPackages = current.customBlacklistPackages,
                customAiScanPackages = current.customAiScanPackages,
                excludedAiScanPackages = current.excludedAiScanPackages,
                protectedAppPackages = current.protectedAppPackages
            )
        }
        sanitized = sanitized.copy(
            appTimerConfig = AppTimerPolicySanitizer.sanitizeForWard(sanitized, current),
            appScheduleConfig = AppSchedulePolicySanitizer.sanitizeForWard(sanitized, current)
        )
        if (!current.selfControlWaqfaAllowed) {
            sanitized = sanitized.copy(waqfaConfig = current.waqfaConfig)
        }
        if (!current.selfControlPageShieldAllowed) {
            sanitized = sanitized.copy(pageShieldConfig = current.pageShieldConfig)
        }
        if (!current.selfControlWordShieldAllowed) {
            sanitized = sanitized.copy(wordShieldConfig = current.wordShieldConfig)
        }
        if (!current.selfControlHiddenBrowserAllowed) {
            sanitized = sanitized.copy(hiddenBrowserShieldConfig = current.hiddenBrowserShieldConfig)
        }
        if (!current.selfControlNewAppsAllowed) {
            val tightenedConfig = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.tightenMerge(
                current = current.effectiveNewInstallFreezeConfig(),
                proposed = sanitized.effectiveNewInstallFreezeConfig()
            )
            sanitized = sanitized.copy(
                lockNewInstallsUntilApproved = (tightenedConfig.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL),
                newInstallFreezeConfig = tightenedConfig
            )
        }
        if (!current.selfControlFortressesAllowed) {
            sanitized = sanitized.copy(fortressesConfig = current.fortressesConfig)
        }
        val lockSanitization = GuardianLockedTargetSanitizer.sanitize(
            sanitized = sanitized,
            current = current,
            hasValidReadyGrant = { targetId -> grantStore?.hasValidReadyGrant(targetId) == true }
        )
        if (lockSanitization.blockedTargetIds.isNotEmpty()) {
            Timber.tag(TAG).w(
                "Blocked weakening of guardian-locked targets: %s",
                lockSanitization.blockedTargetIds.joinToString()
            )
        }
        return SanitizeResult(
            policy = lockSanitization.policy,
            blockedTargetIds = lockSanitization.blockedTargetIds
        )
    }

    fun consumeAuthorizedGuardianGrantsLocked(
        previous: DevicePolicyBundle,
        updated: DevicePolicyBundle,
        grantStore: GuardianApprovalGrantStore?,
        lockStore: SelfControlLockStore?
    ): List<String> {
        if (!previous.isEffectivelySupervised) return emptyList()
        if (grantStore == null) return emptyList()
        val localGuardianTargets = lockStore?.let { store ->
            store.getAllLockedTargetIds().filterTo(mutableSetOf()) { targetId ->
                com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType.GUARDIAN_APPROVAL in
                    store.getRuleFor(targetId).activeLocks
            }
        }.orEmpty()
        val toConsume = GuardianLockedTargetSanitizer.findTargetsToConsumeAfterSave(
            previous = previous,
            updated = updated,
            candidateTargetIds = localGuardianTargets,
            hasValidReadyGrant = { targetId -> grantStore.hasValidReadyGrant(targetId) }
        )
        if (toConsume.isEmpty()) return emptyList()
        val consumed = mutableListOf<String>()
        toConsume.forEach { targetId ->
            try {
                if (grantStore.consumeGrant(targetId) != null) {
                    consumed += targetId
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed consuming local guardian grant for target=%s", targetId)
            }
        }
        return consumed
    }

    suspend fun ackConsumedGuardianGrantsRemotely(
        unlockRepo: UnlockRequestRepository?,
        consumedTargetIds: List<String>
    ) {
        if (consumedTargetIds.isEmpty() || unlockRepo == null) return
        withContext(NonCancellable) {
            consumedTargetIds.forEach { targetId ->
                try {
                    unlockRepo.markRemoteConsumed(targetId)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed marking remote guardian grant consumed for target=%s", targetId)
                }
            }
        }
    }
}
