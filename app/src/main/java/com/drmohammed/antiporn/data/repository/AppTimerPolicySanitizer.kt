package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Enforces Monotonic Tightening for supervised Wards' App Timer rules both locally
 * and during equal-version cloud synchronization.
 */
object AppTimerPolicySanitizer {

    /**
     * Sanitizes [candidate]'s `appTimerConfig` against [current]:
     * - If `!current.selfControlAppsAllowed`: reverts completely to `current.appTimerConfig`.
     * - If `current.selfControlAppsAllowed`: prevents weakening or removing Guardian-locked limits
     *   (from `guardianFloorLimitsMinutes` + `guardianPolicySnapshot`) while permitting Ward to
     *   add new self-timers or tighten limits further.
     */
    fun sanitizeForWard(
        candidate: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): AppTimerConfig {
        val currentCfg = current.appTimerConfig.normalized()
        if (!current.selfControlAppsAllowed) {
            return currentCfg
        }

        val wardCfg = candidate.appTimerConfig.normalized()
        val snapshotCfg = current.guardianPolicySnapshot
            ?.let { DevicePolicyBundle.fromJsonOrNull(it)?.appTimerConfig?.normalized() }

        val effectiveFloor = linkedMapOf<String, Int>()
        snapshotCfg?.dailyLimitsMinutes?.forEach { (pkg, mins) ->
            effectiveFloor[pkg] = effectiveFloor[pkg]?.let { minOf(it, mins) } ?: mins
        }
        currentCfg.guardianFloorLimitsMinutes.forEach { (pkg, mins) ->
            effectiveFloor[pkg] = effectiveFloor[pkg]?.let { minOf(it, mins) } ?: mins
        }

        val mergedDaily = linkedMapOf<String, Int>()
        mergedDaily.putAll(wardCfg.dailyLimitsMinutes)
        for ((pkg, floorMin) in effectiveFloor) {
            val wardMin = mergedDaily[pkg]
            mergedDaily[pkg] = if (wardMin != null) minOf(wardMin, floorMin) else floorMin
        }

        val floorActive = effectiveFloor.isNotEmpty()
        val baselineEnabled = (snapshotCfg?.isEnabled ?: currentCfg.isEnabled) && floorActive
        val finalEnabled = if (baselineEnabled) true else wardCfg.isEnabled
        val finalWarn5 = if ((snapshotCfg?.warnAt5Minutes == true || currentCfg.warnAt5Minutes) && floorActive) {
            true
        } else {
            wardCfg.warnAt5Minutes
        }
        val finalWarn1 = if ((snapshotCfg?.warnAt1Minute == true || currentCfg.warnAt1Minute) && floorActive) {
            true
        } else {
            wardCfg.warnAt1Minute
        }

        return AppTimerConfig(
            isEnabled = finalEnabled,
            dailyLimitsMinutes = mergedDaily,
            guardianFloorLimitsMinutes = currentCfg.guardianFloorLimitsMinutes,
            warnAt5Minutes = finalWarn5,
            warnAt1Minute = finalWarn1
        ).normalized()
    }

    /**
     * During equal/stale-version guardian snapshots when Ward self-control is active,
     * preserves Ward-added self-timers while strictly applying Guardian's floor limits.
     */
    fun preserveWardTimersOnEqualVersion(
        current: DevicePolicyBundle,
        effectiveCloudPolicy: DevicePolicyBundle,
        candidateCloudVersion: Long,
        isFromGuardian: Boolean
    ): AppTimerConfig? {
        val isNotReset = effectiveCloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        if (!isFromGuardian ||
            !isNotReset ||
            !current.isSelfControlAllowed ||
            !current.selfControlAppsAllowed ||
            candidateCloudVersion > current.version
        ) {
            return null
        }

        val currentCfg = current.appTimerConfig.normalized()
        val cloudCfg = effectiveCloudPolicy.appTimerConfig.normalized()
        if (currentCfg.dailyLimitsMinutes == cloudCfg.dailyLimitsMinutes) return null

        val merged = linkedMapOf<String, Int>()
        // Keep ward self-timers for non-blacklisted packages not overridden looser than guardian limits
        for ((pkg, wardMin) in currentCfg.dailyLimitsMinutes) {
            if (pkg in effectiveCloudPolicy.customBlacklistPackages) continue
            val guardianMin = cloudCfg.dailyLimitsMinutes[pkg]
            merged[pkg] = if (guardianMin != null) minOf(wardMin, guardianMin) else wardMin
        }
        for ((pkg, guardianMin) in cloudCfg.dailyLimitsMinutes) {
            if (pkg in effectiveCloudPolicy.customBlacklistPackages) continue
            val existing = merged[pkg]
            merged[pkg] = if (existing != null) minOf(existing, guardianMin) else guardianMin
        }

        val mergedIsEnabled = cloudCfg.isEnabled || (currentCfg.isEnabled && merged.isNotEmpty())
        val mergedWarn5 = cloudCfg.warnAt5Minutes || (currentCfg.warnAt5Minutes && merged.isNotEmpty())
        val mergedWarn1 = cloudCfg.warnAt1Minute || (currentCfg.warnAt1Minute && merged.isNotEmpty())
        val preserved = cloudCfg.copy(
            isEnabled = mergedIsEnabled,
            dailyLimitsMinutes = merged,
            warnAt5Minutes = mergedWarn5,
            warnAt1Minute = mergedWarn1
        ).normalized()
        return if (preserved == cloudCfg) null else preserved
    }
}
