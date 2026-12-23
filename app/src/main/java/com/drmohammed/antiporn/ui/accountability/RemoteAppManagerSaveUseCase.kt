package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalDecisionResult
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber

sealed interface QuickUnsuspendOutcome {
    data class SuccessLocal(val appName: String) : QuickUnsuspendOutcome
    data class SuccessRemote(val updatedPolicy: DevicePolicyBundle, val approvalResolved: Boolean) : QuickUnsuspendOutcome
    data class InfoDeferredCurfew(val appName: String) : QuickUnsuspendOutcome
    data class ErrorRes(val resId: Int, val isLong: Boolean = true) : QuickUnsuspendOutcome
    data class ErrorString(val message: String, val isLong: Boolean = true) : QuickUnsuspendOutcome
}

sealed interface SaveChangesOutcome {
    data class Success(val updatedPolicy: DevicePolicyBundle) : SaveChangesOutcome
    data class PartialApprovalFailure(val updatedPolicy: DevicePolicyBundle) : SaveChangesOutcome
    object PartialOrFailed : SaveChangesOutcome
}

/**
 * Encapsulates policy merge/persist logic and quick-unsuspend execution for [RemoteAppManagerViewModel].
 */
class RemoteAppManagerSaveUseCase(
    private val policyRepository: PolicyRepository,
    private val accountabilityRepository: AccountabilityRepository,
    private val approvalRepository: ApprovalRepository
) {

    suspend fun saveChanges(context: Context, state: RemoteAppManagerUiState): SaveChangesOutcome {
        val myUid = if (!state.isLocalMode) accountabilityRepository.getCachedUid() else null
        val myName = if (!state.isLocalMode) accountabilityRepository.getMyDisplayName() else null
        val unFrozenPackages = state.initialBlacklist - state.customBlacklist

        val updatedPolicy: DevicePolicyBundle? = withContext(NonCancellable) {
            if (state.isLocalMode) {
                policyRepository.mergeAndSaveSelfPolicyPatch(awaitCloudSync = unFrozenPackages.isNotEmpty()) { current ->
                    applyDiffOntoLatest(current, state)
                }
            } else {
                policyRepository.mergeAndPushRemotePolicyPatch(
                    wardUid = state.wardId,
                    fallbackPolicy = state.currentPolicy,
                    guardianUidFallback = myUid,
                    guardianNameFallback = myName
                ) { latest ->
                    applyDiffOntoLatest(latest, state).copy(
                        version = latest.version + 1,
                        updatedAt = TrustedTimeProvider.currentTimeMillis(context)
                    )
                }
            }
        }

        if (updatedPolicy == null) return SaveChangesOutcome.PartialOrFailed

        var allResolved = true
        for (pkg in unFrozenPackages) {
            try {
                val resolved = if (state.isLocalMode) {
                    val res = approvalRepository.unsuspendAndApprove(pkg, decidedBy = "SELF", overrideRejected = true)
                    res == ApprovalDecisionResult.APPROVED || res == ApprovalDecisionResult.APPROVED_CURFEW_DEFERRED
                } else {
                    approvalRepository.resolveWardApproval(
                        state.wardId,
                        pkg,
                        approve = true,
                        guardianName = myName ?: "GUARDIAN"
                    )
                }
                if (!resolved) allResolved = false
                Timber.tag(TAG).i("saveChanges: auto-approved '%s' (resolved=%s)", pkg, resolved)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                allResolved = false
                Timber.tag(TAG).e(e, "saveChanges: error auto-approving '%s'", pkg)
            }
        }

        return if (allResolved) {
            SaveChangesOutcome.Success(updatedPolicy)
        } else {
            SaveChangesOutcome.PartialApprovalFailure(updatedPolicy)
        }
    }

    suspend fun executeQuickUnsuspend(
        context: Context,
        state: RemoteAppManagerUiState,
        app: InstalledAppDto
    ): QuickUnsuspendOutcome {
        val pkg = app.packageName
        val displayName = app.appName.ifBlank { pkg }

        // Guard: temporary shield leases (especially daily app timers) must never be bypassed by quick-unsuspend.
        val blockedByLease = checkTemporaryLeaseBlock(context, state.isLocalMode, app)
        if (blockedByLease != null) return blockedByLease

        return if (state.isLocalMode) {
            val decision = withContext(NonCancellable) {
                approvalRepository.unsuspendAndApprove(pkg, decidedBy = "SELF", overrideRejected = true)
            }
            mapLocalDecisionOutcome(context, decision, displayName)
        } else {
            executeRemoteQuickUnsuspend(context, state, pkg)
        }
    }

    private fun checkTemporaryLeaseBlock(
        context: Context,
        isLocalMode: Boolean,
        app: InstalledAppDto
    ): QuickUnsuspendOutcome? {
        val pkg = app.packageName
        val isTimerFrozen = if (isLocalMode) {
            AppFreezeLeaseManager.isFrozenByShield(context, FreezeLeaseStore.SHIELD_APP_TIMER, pkg)
        } else {
            FreezeLeaseStore.SHIELD_APP_TIMER in app.activeFreezeOwners
        }
        if (isTimerFrozen) {
            return QuickUnsuspendOutcome.ErrorRes(R.string.toast_quick_unsuspend_blocked_by_timer)
        }
        val isScheduleFrozen = if (isLocalMode) {
            AppFreezeLeaseManager.isFrozenByShield(context, FreezeLeaseStore.SHIELD_APP_SCHEDULE, pkg)
        } else {
            FreezeLeaseStore.SHIELD_APP_SCHEDULE in app.activeFreezeOwners
        }
        if (isScheduleFrozen) {
            return QuickUnsuspendOutcome.ErrorRes(R.string.toast_quick_unsuspend_blocked_by_schedule)
        }
        val isAnyTempFrozen = if (isLocalMode) {
            AppFreezeLeaseManager.isTemporarilyFrozen(context, pkg)
        } else {
            app.activeFreezeOwners.isNotEmpty()
        }
        if (isAnyTempFrozen) {
            return QuickUnsuspendOutcome.ErrorRes(R.string.toast_quick_unsuspend_blocked_by_lease)
        }
        return null
    }

    private fun mapLocalDecisionOutcome(
        context: Context,
        decision: ApprovalDecisionResult,
        displayName: String
    ): QuickUnsuspendOutcome = when (decision) {
        ApprovalDecisionResult.APPROVED -> QuickUnsuspendOutcome.SuccessLocal(displayName)
        ApprovalDecisionResult.APPROVED_CURFEW_DEFERRED -> QuickUnsuspendOutcome.InfoDeferredCurfew(displayName)
        ApprovalDecisionResult.BLOCKED_REJECTED -> QuickUnsuspendOutcome.ErrorRes(R.string.toast_quick_unsuspend_rejected)
        ApprovalDecisionResult.BLOCKED_BLACKLISTED -> QuickUnsuspendOutcome.ErrorRes(R.string.toast_quick_unsuspend_blacklisted)
        ApprovalDecisionResult.BLOCKED_SELF_CONTROL_FORBIDDEN -> QuickUnsuspendOutcome.ErrorRes(R.string.toast_quick_unsuspend_forbidden)
        ApprovalDecisionResult.FAILED_NOT_DEVICE_OWNER -> QuickUnsuspendOutcome.ErrorString(
            context.getString(R.string.toast_quick_unsuspend_failed, context.getString(R.string.toast_not_device_owner))
        )
        ApprovalDecisionResult.FAILED_DPM_ERROR -> QuickUnsuspendOutcome.ErrorString(
            context.getString(R.string.toast_quick_unsuspend_failed, context.getString(R.string.error_unknown))
        )
    }

    private suspend fun executeRemoteQuickUnsuspend(
        context: Context,
        state: RemoteAppManagerUiState,
        pkg: String
    ): QuickUnsuspendOutcome {
        val myUid = accountabilityRepository.getCachedUid()
        val myName = accountabilityRepository.getMyDisplayName() ?: context.getString(R.string.guardian_default_name)

        val pushedPolicy = withContext(NonCancellable) {
            policyRepository.mergeAndPushRemotePolicyPatch(
                wardUid = state.wardId,
                fallbackPolicy = state.currentPolicy,
                guardianUidFallback = myUid,
                guardianNameFallback = myName
            ) { latest ->
                latest.copy(
                    customBlacklistPackages = latest.customBlacklistPackages - pkg,
                    version = latest.version + 1,
                    updatedAt = TrustedTimeProvider.currentTimeMillis(context)
                )
            }
        } ?: return QuickUnsuspendOutcome.ErrorString(
            context.getString(R.string.toast_quick_unsuspend_failed, context.getString(R.string.error_unknown))
        )

        val approvalSuccess = try {
            withContext(NonCancellable) {
                approvalRepository.resolveWardApproval(
                    wardUid = state.wardId,
                    packageName = pkg,
                    approve = true,
                    guardianName = myName
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Quick unsuspend: Error resolving ward approval for %s", pkg)
            false
        }
        return QuickUnsuspendOutcome.SuccessRemote(pushedPolicy, approvalSuccess)
    }

    companion object {
        private const val TAG = "AntiPorn_AppMgrSave"

        fun applyDiffOntoLatest(
            latest: DevicePolicyBundle,
            state: RemoteAppManagerUiState
        ): DevicePolicyBundle {
            val latestTimer = latest.appTimerConfig.normalized()
            val mergedMaxSessions = PolicyMergeUtils.mergeMap(
                latest = latestTimer.maxSessionMinutes,
                base = state.initialMaxSessionMinutes,
                draft = state.maxSessionMinutes
            )
            val mergedCooldown = PolicyMergeUtils.pickIfChanged(
                latestVal = latestTimer.sessionCooldownMinutes,
                baseVal = state.initialSessionCooldownMinutes,
                draftVal = state.sessionCooldownMinutes
            )
            val mergedTimer = if (state.isLocalMode) {
                val mergedDaily = PolicyMergeUtils.mergeMap(
                    latest = latestTimer.dailyLimitsMinutes,
                    base = state.initialAppTimersMinutes,
                    draft = state.appTimersMinutes
                )
                latestTimer.copy(
                    isEnabled = if (mergedDaily.isNotEmpty() || mergedMaxSessions.isNotEmpty()) true else latestTimer.isEnabled,
                    dailyLimitsMinutes = mergedDaily,
                    maxSessionMinutes = mergedMaxSessions,
                    sessionCooldownMinutes = mergedCooldown
                ).normalized()
            } else {
                val addedOrChanged = state.appTimersMinutes.filter { (pkg, mins) ->
                    state.initialAppTimersMinutes[pkg] != mins
                }
                val removedByGuardian = state.initialAppTimersMinutes.keys - state.appTimersMinutes.keys
                val mergedDaily = (latestTimer.dailyLimitsMinutes - removedByGuardian) + addedOrChanged
                val mergedFloor = (latestTimer.guardianFloorLimitsMinutes - removedByGuardian) + addedOrChanged
                latestTimer.copy(
                    isEnabled = if (mergedDaily.isNotEmpty() || mergedMaxSessions.isNotEmpty()) true else latestTimer.isEnabled,
                    dailyLimitsMinutes = mergedDaily,
                    guardianFloorLimitsMinutes = mergedFloor,
                    maxSessionMinutes = mergedMaxSessions,
                    sessionCooldownMinutes = mergedCooldown
                ).normalized()
            }

            val latestSchedule = latest.appScheduleConfig.normalized()
            val mergedSchedule = if (state.isLocalMode) {
                val mergedMap = PolicyMergeUtils.mergeMap(
                    latest = latestSchedule.appSchedules,
                    base = state.initialAppSchedules,
                    draft = state.appSchedules
                )
                latestSchedule.copy(
                    isEnabled = if (mergedMap.isNotEmpty()) true else latestSchedule.isEnabled,
                    appSchedules = mergedMap
                ).normalized()
            } else {
                val addedOrChanged = state.appSchedules.filter { (pkg, windows) ->
                    state.initialAppSchedules[pkg] != windows
                }
                val removedByGuardian = state.initialAppSchedules.keys - state.appSchedules.keys
                val mergedMap = (latestSchedule.appSchedules - removedByGuardian) + addedOrChanged
                val mergedLocked = (latestSchedule.guardianLockedSchedules - removedByGuardian) + addedOrChanged
                latestSchedule.copy(
                    isEnabled = if (mergedMap.isNotEmpty()) true else latestSchedule.isEnabled,
                    appSchedules = mergedMap,
                    guardianLockedSchedules = mergedLocked
                ).normalized()
            }

            val mergedFreezeConfig = PolicyMergeUtils.pickIfChanged(
                latest.effectiveNewInstallFreezeConfig(),
                state.initialNewInstallFreezeConfig.normalized(),
                state.newInstallFreezeConfig.normalized()
            ).normalized()

            val waqfaChanged = state.waqfaTargetPackages != state.initialWaqfaTargetPackages
            val mergedWaqfa = if (waqfaChanged) {
                val baseTargets = if (latest.waqfaConfig.isEnabled) latest.waqfaConfig.targetPackages else emptySet()
                val mergedTargets = PolicyMergeUtils.mergeSet(
                    baseTargets,
                    state.initialWaqfaTargetPackages,
                    state.waqfaTargetPackages
                )
                latest.waqfaConfig.copy(
                    isEnabled = if (mergedTargets.isNotEmpty()) true else latest.waqfaConfig.isEnabled,
                    targetPackages = mergedTargets
                )
            } else {
                latest.waqfaConfig
            }

            val pageShieldChanged = state.pageShieldEnabledPages != state.initialPageShieldEnabledPages
            val mergedPageShield = if (pageShieldChanged) {
                val updatedPolicies = LinkedHashMap<String, com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy>()
                if (latest.pageShieldConfig.isEnabled) {
                    for ((rawPkg, rawPolicy) in latest.pageShieldConfig.appPolicies) {
                        val canonical = com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry.canonicalPackageName(rawPkg)
                        val existing = updatedPolicies[canonical]
                        updatedPolicies[canonical] = if (existing == null) {
                            rawPolicy.copy(packageName = canonical)
                        } else {
                            existing.copy(enabledPageIds = existing.enabledPageIds + rawPolicy.enabledPageIds)
                        }
                    }
                }
                val touchedPkgs = state.initialPageShieldEnabledPages.keys + state.pageShieldEnabledPages.keys
                for (pkg in touchedPkgs) {
                    val canonical = com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry.canonicalPackageName(pkg)
                    val initSet = state.initialPageShieldEnabledPages[pkg].orEmpty()
                    val draftSet = state.pageShieldEnabledPages[pkg].orEmpty()
                    if (initSet == draftSet) continue
                    val existingPolicy = updatedPolicies[canonical]
                    val mergedPages = PolicyMergeUtils.mergeSet(
                        existingPolicy?.enabledPageIds.orEmpty(),
                        initSet,
                        draftSet
                    )
                    if (mergedPages.isEmpty()) {
                        updatedPolicies.remove(canonical)
                    } else {
                        updatedPolicies[canonical] = (existingPolicy ?: com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy(packageName = canonical))
                            .copy(enabledPageIds = mergedPages)
                    }
                }
                latest.pageShieldConfig.copy(
                    isEnabled = if (updatedPolicies.isNotEmpty()) true else latest.pageShieldConfig.isEnabled,
                    appPolicies = updatedPolicies
                )
            } else {
                latest.pageShieldConfig
            }

            val hiddenBrowserChanged = state.hiddenBrowserPackages != state.initialHiddenBrowserPackages
            val mergedHiddenBrowser = if (hiddenBrowserChanged) {
                val latestNorm = latest.hiddenBrowserShieldConfig.normalized()
                val baseKeys = if (latestNorm.isEnabled) latestNorm.appRules.keys else emptySet()
                val mergedKeys = PolicyMergeUtils.mergeSet(
                    baseKeys,
                    state.initialHiddenBrowserPackages,
                    state.hiddenBrowserPackages
                )
                val nextRules = LinkedHashMap<String, com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode>()
                for (pkg in mergedKeys) {
                    nextRules[pkg] = latestNorm.appRules[pkg]
                        ?: com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.BOTH
                }
                latestNorm.copy(
                    isEnabled = if (nextRules.isNotEmpty()) true else latestNorm.isEnabled,
                    appRules = nextRules
                ).normalized()
            } else {
                latest.hiddenBrowserShieldConfig
            }

            return latest.copy(
                customBlacklistPackages = PolicyMergeUtils.mergeSet(
                    latest.customBlacklistPackages,
                    state.initialBlacklist,
                    state.customBlacklist
                ),
                customCurfewWhitelistPackages = PolicyMergeUtils.mergeSet(
                    latest.customCurfewWhitelistPackages,
                    state.initialCurfewWhitelist,
                    state.customCurfewWhitelist
                ),
                customAiScanPackages = PolicyMergeUtils.mergeSet(
                    latest.customAiScanPackages,
                    state.initialAiScanPackages,
                    state.customAiScanPackages
                ),
                excludedAiScanPackages = PolicyMergeUtils.mergeSet(
                    latest.excludedAiScanPackages,
                    state.initialExcludedAiScanPackages,
                    state.excludedAiScanPackages
                ),
                curfewVpnBypassPackages = PolicyMergeUtils.mergeSet(
                    latest.curfewVpnBypassPackages,
                    state.initialCurfewVpnBypass,
                    state.curfewVpnBypass
                ),
                protectedAppPackages = PolicyMergeUtils.mergeSet(
                    latest.protectedAppPackages,
                    state.initialProtectedApps,
                    state.protectedApps
                ),
                lockNewInstallsUntilApproved = (mergedFreezeConfig.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL),
                newInstallFreezeConfig = mergedFreezeConfig,
                appTimerConfig = mergedTimer,
                appScheduleConfig = mergedSchedule,
                waqfaConfig = mergedWaqfa,
                pageShieldConfig = mergedPageShield,
                hiddenBrowserShieldConfig = mergedHiddenBrowser,
                guardianLockedTargets = if (!state.isLocalMode) {
                    PolicyMergeUtils.mergeMap(
                        latest = latest.guardianLockedTargets,
                        base = state.initialGuardianLockedTargets,
                        draft = state.guardianLockedTargets
                    )
                } else {
                    latest.guardianLockedTargets
                }
            )
        }
    }
}
