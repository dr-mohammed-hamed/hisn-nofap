package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import timber.log.Timber

/**
 * Pure policy reconciliation helpers extracted from [PolicyCloudSyncBridge]
 * to keep file size well below the project ceiling.
 */
internal object PolicyCloudReconciler {
    private const val TAG = "AntiPorn_PolicyRepo"

    internal fun reconcileTransitionRules(
        current: DevicePolicyBundle,
        cloudPolicy: DevicePolicyBundle,
        isTransitionToSupervised: Boolean,
        cloudFieldPresence: PolicyCloudSyncBridge.CloudFieldPresence = PolicyCloudSyncBridge.CloudFieldPresence()
    ): DevicePolicyBundle {
        if (!isTransitionToSupervised) return cloudPolicy
        val preserveBlocked = cloudPolicy.customBlockedUrls.isEmpty() && current.customBlockedUrls.isNotEmpty()
        val preserveAllowed = cloudPolicy.customAllowedUrls.isEmpty() && current.customAllowedUrls.isNotEmpty()
        val preserveCurfewWhitelist = !cloudFieldPresence.hasCurfewWhitelist &&
            current.customCurfewWhitelistPackages.isNotEmpty()
        val preserveCurfewVpnBypass = !cloudFieldPresence.hasCurfewVpnBypass &&
            current.curfewVpnBypassPackages.isNotEmpty()
        val preserveCurfewAppMode = !cloudFieldPresence.hasCurfewAppMode &&
            current.curfewAppMode != cloudPolicy.curfewAppMode
        val preserveCurfewBlacklist = !cloudFieldPresence.hasCurfewBlacklist &&
            current.customCurfewBlacklistPackages.isNotEmpty()
        val preserveFortresses = !cloudFieldPresence.hasFortressesConfig &&
            current.fortressesConfig.getCustomFortresses().isNotEmpty()
        val preserveCurfewSchedule = !cloudFieldPresence.hasCurfewSchedule && current.isCurfewEnabled
        val preserveAppTimer = !cloudFieldPresence.hasAppTimerConfig &&
            current.appTimerConfig.dailyLimitsMinutes.isNotEmpty()
        val preserveAppSchedule = !cloudFieldPresence.hasAppScheduleConfig &&
            current.appScheduleConfig.appSchedules.isNotEmpty()

        if (!preserveBlocked &&
            !preserveAllowed &&
            !preserveCurfewWhitelist &&
            !preserveCurfewVpnBypass &&
            !preserveCurfewAppMode &&
            !preserveCurfewBlacklist &&
            !preserveFortresses &&
            !preserveCurfewSchedule &&
            !preserveAppTimer &&
            !preserveAppSchedule
        ) {
            return cloudPolicy
        }

        val restoredBlocked = if (preserveBlocked) current.customBlockedUrls else cloudPolicy.customBlockedUrls
        val restoredAllowed = if (preserveAllowed) current.customAllowedUrls else cloudPolicy.customAllowedUrls
        val restoredFilterMode = if (cloudPolicy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_OFF && current.browserFilterMode != DevicePolicyBundle.BROWSER_FILTER_OFF) {
            current.browserFilterMode
        } else if (cloudPolicy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_OFF && (restoredBlocked.isNotEmpty() || restoredAllowed.isNotEmpty())) {
            DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST
        } else {
            cloudPolicy.browserFilterMode
        }
        val restoredWhitelist = if (!cloudFieldPresence.hasCurfewWhitelist) {
            current.customCurfewWhitelistPackages
        } else {
            cloudPolicy.customCurfewWhitelistPackages
        }
        val restoredVpnBypass = if (!cloudFieldPresence.hasCurfewVpnBypass) {
            current.curfewVpnBypassPackages
        } else {
            cloudPolicy.curfewVpnBypassPackages
        }
        val restoredCurfewAppMode = if (!cloudFieldPresence.hasCurfewAppMode) {
            current.curfewAppMode
        } else {
            cloudPolicy.curfewAppMode
        }
        val restoredCurfewBlacklist = if (!cloudFieldPresence.hasCurfewBlacklist) {
            current.customCurfewBlacklistPackages
        } else {
            cloudPolicy.customCurfewBlacklistPackages
        }
        val restoredFortresses = if (preserveFortresses) {
            current.fortressesConfig.normalized()
        } else {
            cloudPolicy.fortressesConfig
        }
        Timber.tag(TAG).i(
            "[PairingSync] Reconciled initial supervised policy: preserving %d blocked URLs, %d allowed URLs (mode=%d), curfewWl=%b, vpnBypass=%b, curfewMode=%b, curfewBl=%b, fortresses=%b, curfewSchedule=%b",
            restoredBlocked.size,
            restoredAllowed.size,
            restoredFilterMode,
            preserveCurfewWhitelist,
            preserveCurfewVpnBypass,
            preserveCurfewAppMode,
            preserveCurfewBlacklist,
            preserveFortresses,
            preserveCurfewSchedule
        )
        return cloudPolicy.copy(
            customBlockedUrls = restoredBlocked,
            customAllowedUrls = restoredAllowed,
            browserFilterMode = restoredFilterMode,
            customCurfewWhitelistPackages = restoredWhitelist,
            curfewVpnBypassPackages = restoredVpnBypass,
            curfewAppMode = restoredCurfewAppMode,
            customCurfewBlacklistPackages = restoredCurfewBlacklist,
            fortressesConfig = restoredFortresses,
            isCurfewEnabled = if (preserveCurfewSchedule) current.isCurfewEnabled else cloudPolicy.isCurfewEnabled,
            curfewStartHour = if (preserveCurfewSchedule) current.curfewStartHour else cloudPolicy.curfewStartHour,
            curfewStartMinute = if (preserveCurfewSchedule) current.curfewStartMinute else cloudPolicy.curfewStartMinute,
            curfewEndHour = if (preserveCurfewSchedule) current.curfewEndHour else cloudPolicy.curfewEndHour,
            curfewEndMinute = if (preserveCurfewSchedule) current.curfewEndMinute else cloudPolicy.curfewEndMinute,
            isWeekendCurfewEnabled = if (preserveCurfewSchedule) current.isWeekendCurfewEnabled else cloudPolicy.isWeekendCurfewEnabled,
            weekendCurfewStartHour = if (preserveCurfewSchedule) current.weekendCurfewStartHour else cloudPolicy.weekendCurfewStartHour,
            weekendCurfewStartMinute = if (preserveCurfewSchedule) current.weekendCurfewStartMinute else cloudPolicy.weekendCurfewStartMinute,
            weekendCurfewEndHour = if (preserveCurfewSchedule) current.weekendCurfewEndHour else cloudPolicy.weekendCurfewEndHour,
            weekendCurfewEndMinute = if (preserveCurfewSchedule) current.weekendCurfewEndMinute else cloudPolicy.weekendCurfewEndMinute,
            isVpnBlackholeEnabled = if (preserveCurfewSchedule) current.isVpnBlackholeEnabled else cloudPolicy.isVpnBlackholeEnabled,
            appTimerConfig = if (preserveAppTimer) current.appTimerConfig else cloudPolicy.appTimerConfig,
            appScheduleConfig = if (preserveAppSchedule) current.appScheduleConfig else cloudPolicy.appScheduleConfig
        )
    }

    internal fun preserveWardSelfEditableFieldsOnEqualVersion(
        current: DevicePolicyBundle,
        effectiveCloudPolicy: DevicePolicyBundle,
        candidateCloudVersion: Long,
        isFromGuardian: Boolean,
        migratedExemptPackages: Set<String> = emptySet()
    ): PolicyCloudSyncBridge.EqualVersionPreservationResult {
        val isNotReset = effectiveCloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val shouldPreserveWardCustomFortresses = isFromGuardian &&
            isNotReset &&
            current.isSelfControlAllowed &&
            current.selfControlFortressesAllowed &&
            candidateCloudVersion <= current.version &&
            effectiveCloudPolicy.fortressesConfig.getCustomFortresses().isEmpty() &&
            current.fortressesConfig.getCustomFortresses().isNotEmpty()

        val shouldPreserveWardCurfewLists = isFromGuardian &&
            isNotReset &&
            current.isSelfControlAllowed &&
            current.selfControlCurfewAllowed &&
            candidateCloudVersion <= current.version &&
            (current.customCurfewWhitelistPackages != effectiveCloudPolicy.customCurfewWhitelistPackages ||
                current.curfewVpnBypassPackages != effectiveCloudPolicy.curfewVpnBypassPackages ||
                current.curfewAppMode != effectiveCloudPolicy.curfewAppMode ||
                current.customCurfewBlacklistPackages != effectiveCloudPolicy.customCurfewBlacklistPackages)

        val preservedMigratedExempt = if (isFromGuardian &&
            isNotReset &&
            candidateCloudVersion <= current.version &&
            migratedExemptPackages.isNotEmpty()
        ) {
            migratedExemptPackages.filterTo(linkedSetOf()) { pkg ->
                pkg in current.customCurfewWhitelistPackages &&
                    AppPolicyRegistry.isExemptFromCurfew(pkg) &&
                    pkg !in effectiveCloudPolicy.customBlacklistPackages
            }
        } else {
            emptySet()
        }

        var updatedPolicy = effectiveCloudPolicy
        if (shouldPreserveWardCustomFortresses) {
            updatedPolicy = updatedPolicy.copy(
                fortressesConfig = FortressesConfig(
                    profiles = listOf(effectiveCloudPolicy.fortressesConfig.getEmergencyFortress()) +
                        current.fortressesConfig.getCustomFortresses()
                ).normalized()
            )
        }

        var actuallyPreservedCurfewLists = false
        if (shouldPreserveWardCurfewLists) {
            val preservedWhitelist = current.customCurfewWhitelistPackages - effectiveCloudPolicy.customBlacklistPackages
            val preservedVpnBypass = current.curfewVpnBypassPackages - effectiveCloudPolicy.customBlacklistPackages
            val preservedAppMode = current.curfewAppMode
            val preservedBlacklist = current.customCurfewBlacklistPackages
            if (preservedWhitelist != updatedPolicy.customCurfewWhitelistPackages ||
                preservedVpnBypass != updatedPolicy.curfewVpnBypassPackages ||
                preservedAppMode != updatedPolicy.curfewAppMode ||
                preservedBlacklist != updatedPolicy.customCurfewBlacklistPackages
            ) {
                updatedPolicy = updatedPolicy.copy(
                    customCurfewWhitelistPackages = preservedWhitelist,
                    curfewVpnBypassPackages = preservedVpnBypass,
                    curfewAppMode = preservedAppMode,
                    customCurfewBlacklistPackages = preservedBlacklist
                )
                actuallyPreservedCurfewLists = true
            }
        } else if (preservedMigratedExempt.isNotEmpty()) {
            val mergedWhitelist = updatedPolicy.customCurfewWhitelistPackages + preservedMigratedExempt
            if (mergedWhitelist != updatedPolicy.customCurfewWhitelistPackages) {
                updatedPolicy = updatedPolicy.copy(customCurfewWhitelistPackages = mergedWhitelist)
                actuallyPreservedCurfewLists = true
            }
        }

        val preservedTimersConfig = AppTimerPolicySanitizer.preserveWardTimersOnEqualVersion(
            current = current,
            effectiveCloudPolicy = updatedPolicy,
            candidateCloudVersion = candidateCloudVersion,
            isFromGuardian = isFromGuardian
        )
        var preservedTimers = false
        if (preservedTimersConfig != null) {
            updatedPolicy = updatedPolicy.copy(appTimerConfig = preservedTimersConfig)
            preservedTimers = true
        }

        val preservedSchedulesConfig = AppSchedulePolicySanitizer.preserveWardSchedulesOnEqualVersion(
            current = current,
            effectiveCloudPolicy = updatedPolicy,
            candidateCloudVersion = candidateCloudVersion,
            isFromGuardian = isFromGuardian
        )
        var preservedSchedules = false
        if (preservedSchedulesConfig != null) {
            updatedPolicy = updatedPolicy.copy(appScheduleConfig = preservedSchedulesConfig)
            preservedSchedules = true
        }

        val currentFreeze = current.effectiveNewInstallFreezeConfig()
        val updatedFreeze = updatedPolicy.effectiveNewInstallFreezeConfig()
        val shouldPreserveLockNewInstalls = isFromGuardian &&
            isNotReset &&
            candidateCloudVersion <= current.version &&
            com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isWeakening(currentFreeze, updatedFreeze) &&
            ((current.isSelfControlAllowed && current.selfControlNewAppsAllowed) ||
                (current.lastSelfModifiedAt != null && current.lastSelfModifiedAt >= updatedPolicy.updatedAt))
        if (shouldPreserveLockNewInstalls) {
            val mergedFreeze = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
                .tightenMerge(currentFreeze, updatedFreeze)
            updatedPolicy = updatedPolicy.copy(
                lockNewInstallsUntilApproved = (mergedFreeze.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL),
                newInstallFreezeConfig = mergedFreeze
            )
        }

        val baseline = current.guardianPolicySnapshot?.takeIf { it.isNotBlank() }
            ?.let { DevicePolicyBundle.fromJsonOrNull(it) }
        val wardAiEditNotOlderThanCloud =
            (current.lastSelfModifiedAt == null || current.lastSelfModifiedAt >= updatedPolicy.updatedAt) &&
                updatedPolicy.updatedAt <= current.updatedAt
        var preservedAiTuning = false
        if (isFromGuardian && isNotReset && current.isSelfControlAllowed && updatedPolicy.isSelfControlAllowed) {
            if (baseline != null) {
                // Three-way per-field merge against last guardian-acked baseline so independent
                // local & remote edits (e.g., sensitivity vs protection level) never clobber each other.
                val wardChangedLevel = current.screenAiProtectionLevel != baseline.screenAiProtectionLevel
                val remoteChangedLevel = updatedPolicy.screenAiProtectionLevel != baseline.screenAiProtectionLevel
                if (wardChangedLevel && !remoteChangedLevel) {
                    updatedPolicy = updatedPolicy.copy(screenAiProtectionLevel = current.screenAiProtectionLevel)
                    preservedAiTuning = true
                } else if (wardChangedLevel && remoteChangedLevel &&
                    candidateCloudVersion <= current.version && wardAiEditNotOlderThanCloud
                ) {
                    updatedPolicy = updatedPolicy.copy(screenAiProtectionLevel = current.screenAiProtectionLevel)
                    preservedAiTuning = true
                }

                val wardChangedSens = current.screenAiSensitivity != baseline.screenAiSensitivity
                val remoteChangedSens = updatedPolicy.screenAiSensitivity != baseline.screenAiSensitivity
                if (wardChangedSens && !remoteChangedSens) {
                    updatedPolicy = updatedPolicy.copy(screenAiSensitivity = current.screenAiSensitivity)
                    preservedAiTuning = true
                } else if (wardChangedSens && remoteChangedSens &&
                    candidateCloudVersion <= current.version && wardAiEditNotOlderThanCloud
                ) {
                    updatedPolicy = updatedPolicy.copy(screenAiSensitivity = current.screenAiSensitivity)
                    preservedAiTuning = true
                }
            } else if (candidateCloudVersion <= current.version &&
                wardAiEditNotOlderThanCloud &&
                (current.screenAiProtectionLevel != updatedPolicy.screenAiProtectionLevel ||
                    current.screenAiSensitivity != updatedPolicy.screenAiSensitivity)
            ) {
                updatedPolicy = updatedPolicy.copy(
                    screenAiProtectionLevel = current.screenAiProtectionLevel,
                    screenAiSensitivity = current.screenAiSensitivity
                )
                preservedAiTuning = true
            }
        }
        val shouldPreserveWardAiTuning = preservedAiTuning

        if (current.screenAiSchemaVersion > updatedPolicy.screenAiSchemaVersion) {
            updatedPolicy = updatedPolicy.copy(screenAiSchemaVersion = current.screenAiSchemaVersion)
        }

        return PolicyCloudSyncBridge.EqualVersionPreservationResult(
            policy = updatedPolicy,
            preservedCustomFortresses = shouldPreserveWardCustomFortresses,
            preservedCurfewLists = actuallyPreservedCurfewLists,
            preservedAppTimers = preservedTimers,
            preservedAppSchedules = preservedSchedules,
            preservedAiTuning = shouldPreserveWardAiTuning
        )
    }
}
