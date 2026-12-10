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

        val baselineMaxSession = snapshotCfg?.maxSessionMinutes ?: emptyMap()
        val mergedMaxSession = linkedMapOf<String, Int>().apply { putAll(wardCfg.maxSessionMinutes) }
        baselineMaxSession.forEach { (pkg, floorSession) ->
            mergedMaxSession[pkg] = mergedMaxSession[pkg]?.let { minOf(it, floorSession) } ?: floorSession
        }

        val baselineGroups = snapshotCfg?.appGroups ?: emptyList()
        val mergedGroups = wardCfg.appGroups.toMutableList()
        for (baseGroup in baselineGroups.filter { it.isEnabled }) {
            val idx = mergedGroups.indexOfFirst { it.id == baseGroup.id }
            if (idx < 0) {
                mergedGroups.add(baseGroup)
            } else {
                val wardGroup = mergedGroups[idx]
                mergedGroups[idx] = wardGroup.copy(
                    isEnabled = true,
                    packages = wardGroup.packages + baseGroup.packages,
                    dailyLimitMinutes = minOf(wardGroup.dailyLimitMinutes, baseGroup.dailyLimitMinutes)
                )
            }
        }

        val baselineCooldown = snapshotCfg?.sessionCooldownMinutes ?: currentCfg.sessionCooldownMinutes
        val mergedCooldown = if (baselineMaxSession.isNotEmpty()) {
            maxOf(wardCfg.sessionCooldownMinutes, baselineCooldown)
        } else {
            wardCfg.sessionCooldownMinutes
        }

        val floorActive = effectiveFloor.isNotEmpty() ||
            baselineMaxSession.isNotEmpty() ||
            baselineGroups.any { it.isEnabled }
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
            warnAt1Minute = finalWarn1,
            appGroups = mergedGroups,
            maxSessionMinutes = mergedMaxSession,
            sessionCooldownMinutes = mergedCooldown,
            excludedAnalyticsPackages = wardCfg.excludedAnalyticsPackages,
            customBlockMessage = wardCfg.customBlockMessage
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
        if (currentCfg == cloudCfg) return null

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

        val mergedMaxSession = linkedMapOf<String, Int>()
        for ((pkg, wardMin) in currentCfg.maxSessionMinutes) {
            if (pkg in effectiveCloudPolicy.customBlacklistPackages) continue
            val guardianMin = cloudCfg.maxSessionMinutes[pkg]
            mergedMaxSession[pkg] = if (guardianMin != null) minOf(wardMin, guardianMin) else wardMin
        }
        for ((pkg, guardianMin) in cloudCfg.maxSessionMinutes) {
            if (pkg in effectiveCloudPolicy.customBlacklistPackages) continue
            val existing = mergedMaxSession[pkg]
            mergedMaxSession[pkg] = if (existing != null) minOf(existing, guardianMin) else guardianMin
        }

        val mergedGroups = cloudCfg.appGroups.toMutableList()
        for (rawWardGroup in currentCfg.appGroups) {
            val filteredPackages = rawWardGroup.packages - effectiveCloudPolicy.customBlacklistPackages
            if (filteredPackages.isEmpty()) continue
            val wardGroup = rawWardGroup.copy(packages = filteredPackages)
            val idx = mergedGroups.indexOfFirst { it.id == wardGroup.id }
            if (idx < 0) {
                mergedGroups.add(wardGroup)
            } else if (wardGroup.isEnabled) {
                val gGroup = mergedGroups[idx]
                mergedGroups[idx] = gGroup.copy(
                    isEnabled = true,
                    packages = (gGroup.packages + wardGroup.packages) - effectiveCloudPolicy.customBlacklistPackages,
                    dailyLimitMinutes = minOf(gGroup.dailyLimitMinutes, wardGroup.dailyLimitMinutes)
                )
            }
        }

        val hasWardExtensions = merged.isNotEmpty() || mergedMaxSession.isNotEmpty() || mergedGroups.any { it.isEnabled }
        val mergedIsEnabled = cloudCfg.isEnabled || (currentCfg.isEnabled && hasWardExtensions)
        val mergedWarn5 = cloudCfg.warnAt5Minutes || (currentCfg.warnAt5Minutes && hasWardExtensions)
        val mergedWarn1 = cloudCfg.warnAt1Minute || (currentCfg.warnAt1Minute && hasWardExtensions)
        val preserved = cloudCfg.copy(
            isEnabled = mergedIsEnabled,
            dailyLimitsMinutes = merged,
            warnAt5Minutes = mergedWarn5,
            warnAt1Minute = mergedWarn1,
            appGroups = mergedGroups,
            maxSessionMinutes = mergedMaxSession,
            sessionCooldownMinutes = maxOf(currentCfg.sessionCooldownMinutes, cloudCfg.sessionCooldownMinutes),
            excludedAnalyticsPackages = currentCfg.excludedAnalyticsPackages + cloudCfg.excludedAnalyticsPackages,
            customBlockMessage = currentCfg.customBlockMessage.ifBlank { cloudCfg.customBlockMessage }
        ).normalized()
        return if (preserved == cloudCfg) null else preserved
    }
}
