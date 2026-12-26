package com.drmohammed.antiporn.plus.domain

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.plus.model.PlusIconId
import timber.log.Timber

/**
 * Safely switches between Hisn's 8 `<activity-alias>` launcher entries while keeping
 * `.MainActivity` permanently enabled.
 *
 * Safety invariant: ALWAYS enables the target alias FIRST (`DONT_KILL_APP`), and ONLY THEN
 * disables all other 7 aliases so the launcher never loses an active entry point mid-switch.
 */
class PlusIconSwitcher(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val packageName: String = appContext.packageName
    private val switchLock = Any()

    @VisibleForTesting
    internal var componentSetter: (packageName: String, className: String, newState: Int, flags: Int) -> Unit =
        { pkg, cls, newState, flags ->
            appContext.packageManager.setComponentEnabledSetting(
                ComponentName(pkg, cls),
                newState,
                flags
            )
        }

    @VisibleForTesting
    internal var componentStateGetter: (packageName: String, className: String) -> Int = { pkg, cls ->
        appContext.packageManager.getComponentEnabledSetting(ComponentName(pkg, cls))
    }

    fun applyIcon(target: PlusIconId): Boolean = synchronized(switchLock) {
        val targetAlias = aliasClassName(target)
        val currentTargetState = runCatching { componentStateGetter(packageName, targetAlias) }.getOrNull()
        var targetEnabled = currentTargetState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        if (!targetEnabled) {
            try {
                componentSetter(
                    packageName,
                    targetAlias,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
                targetEnabled = true
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Failed enabling target launcher alias: %s", targetAlias)
            }
        }
        if (!targetEnabled) return@synchronized false

        var allDisabled = true
        for (iconId in PlusIconId.entries) {
            if (iconId == target) continue
            val otherAlias = aliasClassName(iconId)
            val otherState = runCatching { componentStateGetter(packageName, otherAlias) }.getOrNull()
            if (otherState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) continue
            try {
                componentSetter(
                    packageName,
                    otherAlias,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            } catch (t: Throwable) {
                allDisabled = false
                Timber.tag(TAG).w(t, "Failed disabling launcher alias: %s", otherAlias)
            }
        }
        allDisabled
    }

    fun currentActiveIcon(): PlusIconId = synchronized(switchLock) {
        for (iconId in PlusIconId.entries) {
            val aliasName = aliasClassName(iconId)
            val state = try {
                componentStateGetter(packageName, aliasName)
            } catch (t: Throwable) {
                Timber.tag(TAG).d(t, "Failed reading state for launcher alias: %s", aliasName)
                continue
            }
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return@synchronized iconId
            }
        }
        PlusIconId.DEFAULT
    }

    fun reconcileIconForEntitlement(isPlusActive: Boolean, savedIcon: PlusIconId): Boolean =
        synchronized(switchLock) {
            val active = currentActiveIcon()
            if (!isPlusActive) {
                return@synchronized if (active != PlusIconId.DEFAULT) {
                    applyIcon(PlusIconId.DEFAULT)
                } else {
                    true
                }
            }
            if (active != savedIcon) {
                applyIcon(savedIcon)
            } else {
                true
            }
        }

    companion object {
        private const val TAG = "Hisn_PlusIconSwitcher"
        private const val ALIAS_PREFIX = "com.drmohammed.antiporn."

        val ALIAS_MAP: Map<PlusIconId, String> = mapOf(
            PlusIconId.DEFAULT to "${ALIAS_PREFIX}LauncherDefault",
            PlusIconId.PLUS_GOLD to "${ALIAS_PREFIX}LauncherPlusGold",
            PlusIconId.PLUS_MIDNIGHT to "${ALIAS_PREFIX}LauncherPlusMidnight",
            PlusIconId.PLUS_EMERALD to "${ALIAS_PREFIX}LauncherPlusEmerald",
            PlusIconId.STEALTH_NOTES to "${ALIAS_PREFIX}LauncherStealthNotes",
            PlusIconId.STEALTH_CALCULATOR to "${ALIAS_PREFIX}LauncherStealthCalculator",
            PlusIconId.STEALTH_UTILITY to "${ALIAS_PREFIX}LauncherStealthUtility",
            PlusIconId.STEALTH_WEATHER to "${ALIAS_PREFIX}LauncherStealthWeather"
        )

        fun aliasClassName(iconId: PlusIconId): String =
            ALIAS_MAP[iconId] ?: "${ALIAS_PREFIX}LauncherDefault"
    }
}
