package com.drmohammed.antiporn.apptimer.engine

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppListener
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import timber.log.Timber

/**
 * Side-effect helpers extracted from [AppTimerCoordinator] (device state checks,
 * quota freezing execution, gap syncing, and launcher return) to keep coordinator <= 400 lines.
 */
internal object AppTimerSystemActions {

    private const val TAG = "AntiPorn_AppTimerSys"

    val foregroundListener: ForegroundAppListener = object : ForegroundAppListener {
        override fun onForegroundAppChanged(
            context: Context,
            foregroundPackage: String,
            isPackageChanged: Boolean,
            isFromAccessibility: Boolean,
            visiblePackages: Set<String>
        ) {
            AppTimerCoordinator.getInstance(context).onForegroundChangedAsync(foregroundPackage, visiblePackages)
        }

        override fun onAccessibilityStateChanged(context: Context, isActive: Boolean) {
            AppTimerCoordinator.getInstance(context).onAccessibilityStateChangedAsync(isActive)
        }
    }

    fun checkScreenInteractiveUnlocked(appContext: Context): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return (pm?.isInteractive ?: true) && !(km?.isKeyguardLocked ?: false)
    }

    fun resolveAppLabel(appContext: Context, packageName: String): String = try {
        val pm = appContext.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString().ifBlank { packageName }
    } catch (_: Exception) {
        packageName
    }

    fun launchHomeScreen(appContext: Context) {
        try {
            appContext.startActivity(Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed launching home screen on quota freeze")
        }
    }

    fun syncInventorySafely(appContext: Context) {
        try {
            AppInventoryManager.getInstance(appContext).syncInventoryToCloudAsync(force = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Inventory sync after quota freeze failed")
        }
    }

    fun freezePackageAtQuota(
        appContext: Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        packageName: String,
        limitMins: Int,
        dayKey: String,
        nowEpoch: Long,
        lastObservedForeground: String?,
        lastObservedVisiblePackages: Set<String> = emptySet(),
        appLabelProvider: (String) -> String,
        freezeAcquireProvider: (String, String, Long) -> Boolean,
        notifyFrozenProvider: (String, String, Int, String) -> Unit,
        navigateHomeProvider: () -> Unit,
        inventorySyncProvider: () -> Unit
    ): Boolean {
        if (sessionStore.getActiveSession()?.packageName == packageName) {
            AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
            sessionStore.clearActiveSessionSync()
        }
        val appName = appLabelProvider(packageName)
        val nextMidnight = AppTimerDateBoundaryHelper.nextMidnightEpochMs(appContext, nowEpoch)
        if (freezeAcquireProvider(packageName, appName, nextMidnight)) {
            if (repository.getUsageForPackageBlocking(dayKey, packageName)?.limitFrozenNotified != true) {
                repository.markFrozenNotifiedBlocking(dayKey, packageName, nowEpoch)
                notifyFrozenProvider(packageName, appName, limitMins, dayKey)
            }
            if (lastObservedForeground == packageName || packageName in lastObservedVisiblePackages) {
                navigateHomeProvider()
            }
            try {
                inventorySyncProvider()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Inventory sync after quota freeze failed")
            }
            return true
        }
        return false
    }

    fun freezeGroupAtQuota(
        appContext: Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        group: com.drmohammed.antiporn.core.model.AppTimerGroup,
        dayKey: String,
        nowEpoch: Long,
        lastObservedForeground: String?,
        lastObservedVisiblePackages: Set<String>,
        immunePackageChecker: (String) -> Boolean,
        appLabelProvider: (String) -> String,
        freezeAcquireProvider: (String, String, Long) -> Boolean,
        notifyFrozenProvider: (String, String, Int, String) -> Unit,
        navigateHomeProvider: () -> Unit,
        inventorySyncProvider: () -> Unit
    ) {
        var anyFrozen = false
        for (memberPkg in group.packages) {
            if (immunePackageChecker(memberPkg)) continue
            val frozeMember = freezePackageAtQuota(
                appContext, repository, sessionStore, memberPkg, group.dailyLimitMinutes, dayKey, nowEpoch,
                lastObservedForeground, lastObservedVisiblePackages,
                appLabelProvider, freezeAcquireProvider, notifyFrozenProvider, navigateHomeProvider,
                inventorySyncProvider = {}
            )
            if (frozeMember) anyFrozen = true
        }
        if (anyFrozen) {
            try {
                inventorySyncProvider()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Inventory sync after group quota freeze failed")
            }
        }
    }

    fun freezeSessionLimit(
        appContext: Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        continuousTracker: ContinuousSessionTracker,
        packageName: String,
        cooldownMinutes: Int,
        dayKey: String,
        nowEpoch: Long,
        sessionDurationMs: Long,
        lastObservedForeground: String?,
        lastObservedVisiblePackages: Set<String>,
        appLabelProvider: (String) -> String,
        sessionFreezeAcquireProvider: (String, String, Int) -> Boolean,
        notifySessionFrozenProvider: (String, String, Int, String) -> Unit,
        navigateHomeProvider: () -> Unit,
        inventorySyncProvider: () -> Unit = {}
    ) {
        continuousTracker.clearPackage(packageName)
        AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
        if (sessionStore.getActiveSession()?.packageName == packageName) {
            sessionStore.clearActiveSessionSync()
        }
        repository.incrementLaunchAndSessionBlocking(dayKey, packageName, sessionDurationMs, incrementLaunch = false, updatedEpochMs = nowEpoch)
        val appName = appLabelProvider(packageName)
        if (sessionFreezeAcquireProvider(packageName, appName, cooldownMinutes)) {
            notifySessionFrozenProvider(packageName, appName, cooldownMinutes, dayKey)
            if (lastObservedForeground == packageName || packageName in lastObservedVisiblePackages) navigateHomeProvider()
            try {
                inventorySyncProvider()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Inventory sync after session freeze failed")
            }
        }
    }

    fun scheduleMidnightIfNeeded(
        appContext: Context,
        policy: DevicePolicyBundle,
        hasActiveTimerFreezes: Boolean,
        nowEpoch: Long
    ) {
        if (policy.appTimerConfig.isEffectivelyActive() || hasActiveTimerFreezes) {
            AppTimerAlarmScheduler.scheduleMidnightResetAlarm(
                appContext,
                AppTimerDateBoundaryHelper.nextMidnightEpochMs(appContext, nowEpoch)
            )
        } else {
            AppTimerAlarmScheduler.cancelMidnightResetAlarm(appContext)
        }
    }
}
