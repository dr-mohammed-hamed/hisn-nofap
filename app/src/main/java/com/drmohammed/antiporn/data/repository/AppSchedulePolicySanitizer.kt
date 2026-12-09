package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Enforces Monotonic Tightening for supervised Wards' App Schedule rules both locally
 * and during equal-version cloud synchronization.
 */
object AppSchedulePolicySanitizer {

    /**
     * Sanitizes [candidate]'s `appScheduleConfig` against [current]:
     * - If `!current.selfControlAppsAllowed`: reverts completely to `current.appScheduleConfig`.
     * - If `current.selfControlAppsAllowed`: prevents removing or disabling Guardian-locked windows
     *   (from `guardianLockedSchedules` + `guardianPolicySnapshot`) while permitting Ward to
     *   add new personal schedules.
     */
    fun sanitizeForWard(
        candidate: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): AppScheduleConfig {
        val currentCfg = current.appScheduleConfig.normalized()
        if (!current.selfControlAppsAllowed) {
            return currentCfg
        }

        val wardCfg = candidate.appScheduleConfig.normalized()
        val snapshotCfg = current.guardianPolicySnapshot
            ?.let { DevicePolicyBundle.fromJsonOrNull(it)?.appScheduleConfig?.normalized() }

        val effectiveLocked = linkedMapOf<String, MutableList<AppScheduleWindow>>()
        if (snapshotCfg?.isEnabled == true) {
            snapshotCfg.appSchedules.forEach { (pkg, windows) ->
                val enabled = windows.filter { it.isEnabled && it.isValid() }
                if (enabled.isNotEmpty()) {
                    effectiveLocked.getOrPut(pkg) { mutableListOf() }.addAll(enabled)
                }
            }
        }
        currentCfg.guardianLockedSchedules.forEach { (pkg, windows) ->
            val enabled = windows.filter { it.isEnabled && it.isValid() }
            if (enabled.isNotEmpty()) {
                effectiveLocked.getOrPut(pkg) { mutableListOf() }.addAll(enabled)
            }
        }

        val mergedSchedules = linkedMapOf<String, List<AppScheduleWindow>>()
        mergedSchedules.putAll(wardCfg.appSchedules)

        for ((pkg, lockedWindows) in effectiveLocked) {
            val cleanLocked = lockedWindows.distinct()
            val wardWindows = mergedSchedules[pkg].orEmpty()
                .filterNot { w -> cleanLocked.any { it.startMinuteOfDay == w.startMinuteOfDay && it.endMinuteOfDay == w.endMinuteOfDay && it.daysOfWeekMask == w.daysOfWeekMask } }
            // Guardian-locked windows come first so they cannot be evicted by MAX_WINDOWS_PER_APP cap.
            val combined = (cleanLocked + wardWindows)
                .distinct()
                .take(AppScheduleConfig.MAX_WINDOWS_PER_APP)
            if (combined.isNotEmpty()) {
                mergedSchedules[pkg] = combined
            }
        }

        val hasLocked = effectiveLocked.isNotEmpty()
        val finalEnabled = if (hasLocked) true else wardCfg.isEnabled

        return AppScheduleConfig(
            isEnabled = finalEnabled,
            appSchedules = mergedSchedules,
            guardianLockedSchedules = currentCfg.guardianLockedSchedules
        ).normalized()
    }

    /**
     * During equal/stale-version guardian snapshots when Ward self-control is active,
     * preserves Ward-added personal schedules while strictly keeping Guardian's locked schedules.
     */
    fun preserveWardSchedulesOnEqualVersion(
        current: DevicePolicyBundle,
        effectiveCloudPolicy: DevicePolicyBundle,
        candidateCloudVersion: Long,
        isFromGuardian: Boolean
    ): AppScheduleConfig? {
        val isNotReset = effectiveCloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        if (!isFromGuardian ||
            !isNotReset ||
            !current.isSelfControlAllowed ||
            !current.selfControlAppsAllowed ||
            candidateCloudVersion > current.version
        ) {
            return null
        }

        val currentCfg = current.appScheduleConfig.normalized()
        val cloudCfg = effectiveCloudPolicy.appScheduleConfig.normalized()
        if (currentCfg.appSchedules == cloudCfg.appSchedules) return null

        val merged = linkedMapOf<String, List<AppScheduleWindow>>()
        val allPackages = (cloudCfg.appSchedules.keys + currentCfg.appSchedules.keys).distinct()
        for (pkg in allPackages) {
            if (pkg in effectiveCloudPolicy.customBlacklistPackages) continue
            val guardianWindows = cloudCfg.appSchedules[pkg].orEmpty()
            val wardWindows = currentCfg.appSchedules[pkg].orEmpty()
            // Guardian windows prioritized first, then non-duplicate Ward windows.
            val combined = (guardianWindows + wardWindows)
                .distinct()
                .take(AppScheduleConfig.MAX_WINDOWS_PER_APP)
            if (combined.isNotEmpty()) {
                merged[pkg] = combined
            }
        }

        val mergedIsEnabled = cloudCfg.isEnabled || (currentCfg.isEnabled && merged.isNotEmpty())
        val preserved = cloudCfg.copy(
            isEnabled = mergedIsEnabled,
            appSchedules = merged
        ).normalized()
        return if (preserved == cloudCfg) null else preserved
    }
}
