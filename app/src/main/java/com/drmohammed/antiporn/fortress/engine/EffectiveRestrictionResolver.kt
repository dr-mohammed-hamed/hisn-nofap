package com.drmohammed.antiporn.fortress.engine

import android.content.Context
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewExtensionStore
import com.drmohammed.antiporn.curfew.CurfewScheduleExt
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.model.ActiveModesSnapshot
import com.drmohammed.antiporn.fortress.model.EffectiveAppPolicy
import com.drmohammed.antiporn.fortress.model.EffectiveRestrictionProfile
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import java.security.MessageDigest
import java.util.Calendar

/**
 * Resolves the active protection modes and computes the effective restriction profile
 * using Strictest-Wins intersection across Night Curfew and Active Fortress.
 */
object EffectiveRestrictionResolver {

    private data class RestrictionLayer(
        val cutInternet: Boolean,
        val appPolicy: EffectiveAppPolicy,
        val vpnBypass: Set<String>
    )

    fun resolve(
        context: Context,
        calendar: Calendar? = null,
        policy: DevicePolicyBundle? = null
    ): EffectiveRestrictionProfile {
        val resolvedPolicy = policy ?: PolicyRepository.getInstance(context).getCurrentPolicy()
        val resolvedCalendar = resolveCalendar(context, calendar, resolvedPolicy, hasExplicitPolicy = policy != null)
        val snapshot = getActiveModesSnapshot(context, resolvedCalendar, resolvedPolicy)

        val activeLayers = mutableListOf<RestrictionLayer>()
        if (snapshot.isNightCurfewActive) {
            if (resolvedPolicy.curfewAppMode == FortressAppMode.BLOCK_LIST) {
                activeLayers.add(
                    RestrictionLayer(
                        cutInternet = false,
                        appPolicy = EffectiveAppPolicy.BlockList(resolvedPolicy.customCurfewBlacklistPackages),
                        vpnBypass = emptySet()
                    )
                )
            } else {
                val vpnBlackhole = resolvedPolicy.isVpnBlackholeEnabled
                activeLayers.add(
                    RestrictionLayer(
                        cutInternet = vpnBlackhole,
                        appPolicy = EffectiveAppPolicy.AllowList(resolvedPolicy.customCurfewWhitelistPackages),
                        vpnBypass = if (vpnBlackhole) resolvedPolicy.curfewVpnBypassPackages else emptySet()
                    )
                )
            }
        }

        snapshot.activeFortress?.let { session ->
            val profile = (resolvedPolicy.fortressesConfig.findById(session.fortressId)
                ?: FortressProfile(
                    id = session.fortressId,
                    name = session.fortressName,
                    durationMinutes = session.durationMinutes,
                    isEmergency = session.isEmergency,
                    isInternetCutEnabled = true,
                    allowedPackages = emptySet(),
                    vpnBypassPackages = emptySet()
                )).normalized()

            if (!profile.isEmergency && profile.appMode == FortressAppMode.BLOCK_LIST) {
                activeLayers.add(
                    RestrictionLayer(
                        cutInternet = false,
                        appPolicy = EffectiveAppPolicy.BlockList(profile.blockedPackages),
                        vpnBypass = emptySet()
                    )
                )
            } else {
                activeLayers.add(
                    RestrictionLayer(
                        cutInternet = profile.isInternetCutEnabled,
                        appPolicy = EffectiveAppPolicy.AllowList(profile.allowedPackages),
                        vpnBypass = if (profile.isEmergency || !profile.isInternetCutEnabled) {
                            emptySet()
                        } else {
                            profile.vpnBypassPackages
                        }
                    )
                )
            }
        }

        val isBlockActive = activeLayers.isNotEmpty()
        val shouldCutInternet = activeLayers.any { it.cutInternet }

        val resolvedAppPolicy = intersectAppPolicies(activeLayers, resolvedPolicy.customBlacklistPackages)
        val effectiveAllowedUserApps = (resolvedAppPolicy as? EffectiveAppPolicy.AllowList)?.allowedApps ?: emptySet()
        val shouldRestrictAppStoresAndSearch = isBlockActive && resolvedAppPolicy is EffectiveAppPolicy.AllowList

        val effectiveVpnBypassPackages = when {
            !shouldCutInternet -> setOf(context.packageName)
            else -> {
                val cuttingLayers = activeLayers.filter { it.cutInternet }
                if (cuttingLayers.isEmpty()) {
                    setOf(context.packageName)
                } else {
                    var bypassIntersection = cuttingLayers.first().vpnBypass
                    for (i in 1 until cuttingLayers.size) {
                        bypassIntersection = bypassIntersection.intersect(cuttingLayers[i].vpnBypass)
                    }
                    bypassIntersection.filterNot { pkg ->
                        resolvedPolicy.customBlacklistPackages.contains(pkg) ||
                            AppPolicyRegistry.isRestrictedBrowser(pkg)
                    }.toSet() + context.packageName
                }
            }
        }

        val signature = computeSignature(
            isBlockActive = isBlockActive,
            shouldCutInternet = shouldCutInternet,
            appPolicy = resolvedAppPolicy,
            vpnBypassPackages = effectiveVpnBypassPackages
        )

        return EffectiveRestrictionProfile(
            isBlockActive = isBlockActive,
            shouldCutInternet = shouldCutInternet,
            effectiveAllowedUserApps = effectiveAllowedUserApps,
            effectiveVpnBypassPackages = effectiveVpnBypassPackages,
            isNightCurfewActive = snapshot.isNightCurfewActive,
            activeFortress = snapshot.activeFortress,
            signature = signature,
            appPolicy = resolvedAppPolicy,
            shouldRestrictAppStoresAndSearch = shouldRestrictAppStoresAndSearch
        )
    }

    private fun intersectAppPolicies(
        layers: List<RestrictionLayer>,
        customBlacklist: Set<String>
    ): EffectiveAppPolicy {
        if (layers.isEmpty()) return EffectiveAppPolicy.AllowList(emptySet())

        var acc = layers.first().appPolicy
        for (i in 1 until layers.size) {
            val next = layers[i].appPolicy
            acc = when (acc) {
                is EffectiveAppPolicy.AllowList -> when (next) {
                    is EffectiveAppPolicy.AllowList ->
                        EffectiveAppPolicy.AllowList(acc.allowedApps.intersect(next.allowedApps))
                    is EffectiveAppPolicy.BlockList ->
                        EffectiveAppPolicy.AllowList(acc.allowedApps - next.blockedApps)
                }
                is EffectiveAppPolicy.BlockList -> when (next) {
                    is EffectiveAppPolicy.AllowList ->
                        EffectiveAppPolicy.AllowList(next.allowedApps - acc.blockedApps)
                    is EffectiveAppPolicy.BlockList ->
                        EffectiveAppPolicy.BlockList(acc.blockedApps + next.blockedApps)
                }
            }
        }

        return when (acc) {
            is EffectiveAppPolicy.AllowList -> EffectiveAppPolicy.AllowList(
                acc.allowedApps.filterNot { pkg ->
                    customBlacklist.contains(pkg) || AppPolicyRegistry.isRestrictedBrowser(pkg)
                }.toSet()
            )
            is EffectiveAppPolicy.BlockList -> EffectiveAppPolicy.BlockList(
                acc.blockedApps.asSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toSet()
            )
        }
    }

    fun getActiveModesSnapshot(
        context: Context,
        calendar: Calendar? = null,
        policy: DevicePolicyBundle? = null
    ): ActiveModesSnapshot {
        val resolvedPolicy = policy ?: PolicyRepository.getInstance(context).getCurrentPolicy()
        val resolvedCalendar = resolveCalendar(context, calendar, resolvedPolicy, hasExplicitPolicy = policy != null)
        val isScheduleWindow = resolvedPolicy.isCurfewEnabled && CurfewEnforcer.isScheduleWindowActive(
            calendar = resolvedCalendar,
            startHour = resolvedPolicy.curfewStartHour,
            startMinute = resolvedPolicy.curfewStartMinute,
            endHour = resolvedPolicy.curfewEndHour,
            endMinute = resolvedPolicy.curfewEndMinute,
            isWeekendCurfewEnabled = resolvedPolicy.isWeekendCurfewEnabled,
            weekendStartHour = resolvedPolicy.weekendCurfewStartHour,
            weekendStartMinute = resolvedPolicy.weekendCurfewStartMinute,
            weekendEndHour = resolvedPolicy.weekendCurfewEndHour,
            weekendEndMinute = resolvedPolicy.weekendCurfewEndMinute
        )
        val nowWallMs = TrustedTimeProvider.currentTimeMillis(context)
        val isManualTest = resolvedPolicy.isCurfewEnabled && CurfewEnforcer.isManualTestActive(context)
        val isExtensionActive = resolvedPolicy.isCurfewEnabled && CurfewExtensionStore.isExtensionActive(context, nowWallMs)
        val isWindowActiveNow = isScheduleWindow || isManualTest || isExtensionActive
        val isSnoozed = CurfewEnforcer.isSnoozeActive(context)
        val isOverridden = CurfewWindowOverrideStore.isWindowOverridden(context, nowWallMs)
        val isNightCurfewActive = isWindowActiveNow && !isSnoozed && !isOverridden
        val scheduledEndWallMs = if (isScheduleWindow) computeNextCurfewEndWallMs(resolvedCalendar, resolvedPolicy) else 0L
        val windowEndWallMs = if (isNightCurfewActive) {
            CurfewExtensionStore.getEffectiveEndWallMs(context, scheduledEndWallMs)
        } else {
            scheduledEndWallMs
        }
        val activeFortress = FortressSessionController.getActiveSession(context)

        return ActiveModesSnapshot(
            isNightCurfewActive = isNightCurfewActive,
            isNightCurfewWindowActiveNow = isWindowActiveNow,
            isNightCurfewOverriddenForWindow = isOverridden,
            nightCurfewWindowEndWallMs = windowEndWallMs,
            activeFortress = activeFortress
        )
    }

    private fun resolveCalendar(
        context: Context,
        explicitCalendar: Calendar?,
        resolvedPolicy: DevicePolicyBundle,
        hasExplicitPolicy: Boolean
    ): Calendar {
        if (explicitCalendar != null) return explicitCalendar
        if (!hasExplicitPolicy || resolvedPolicy.timeZoneId.isBlank()) {
            return CurfewConfig.getCurfewCalendar(context)
        }
        val tz = java.util.TimeZone.getTimeZone(resolvedPolicy.timeZoneId)
        return Calendar.getInstance(tz).apply {
            timeInMillis = TrustedTimeProvider.currentTimeMillis(context)
        }
    }

    private fun computeNextCurfewEndWallMs(calendar: Calendar, policy: DevicePolicyBundle): Long {
        for (dayOffset in 0..7) {
            val dayBase = (calendar.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, dayOffset)
            }
            val dayOfWeek = dayBase.get(Calendar.DAY_OF_WEEK)
            val endTimes = CurfewScheduleExt.getCurfewEndTimesForDay(
                dayOfWeek = dayOfWeek,
                startHour = policy.curfewStartHour,
                startMinute = policy.curfewStartMinute,
                endHour = policy.curfewEndHour,
                endMinute = policy.curfewEndMinute,
                isWeekendCurfewEnabled = policy.isWeekendCurfewEnabled,
                weekendStartHour = policy.weekendCurfewStartHour,
                weekendStartMinute = policy.weekendCurfewStartMinute,
                weekendEndHour = policy.weekendCurfewEndHour,
                weekendEndMinute = policy.weekendCurfewEndMinute
            )
            for ((hour, minute) in endTimes) {
                val candidate = (dayBase.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (candidate.timeInMillis > calendar.timeInMillis) {
                    return candidate.timeInMillis
                }
            }
        }
        return 0L
    }

    private fun computeSignature(
        isBlockActive: Boolean,
        shouldCutInternet: Boolean,
        appPolicy: EffectiveAppPolicy,
        vpnBypassPackages: Set<String>
    ): String {
        val (policyMode, policyPackages) = when (appPolicy) {
            is EffectiveAppPolicy.AllowList -> "ALLOW" to appPolicy.allowedApps
            is EffectiveAppPolicy.BlockList -> "BLOCK" to appPolicy.blockedApps
        }
        val canonical = buildString {
            append(isBlockActive)
            append('|')
            append(shouldCutInternet)
            append('|')
            append(policyMode)
            append('|')
            append(policyPackages.sorted().joinToString(","))
            append('|')
            append(vpnBypassPackages.sorted().joinToString(","))
        }
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            canonical
        }
    }
}
