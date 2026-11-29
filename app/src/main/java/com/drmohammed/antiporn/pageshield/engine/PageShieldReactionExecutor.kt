package com.drmohammed.antiporn.pageshield.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * منفذ ردود الفعل الذكي لدرع الصفحات.
 * ينفذ الخروج المدروس والتجميد المؤقت المحصن ضد حلقة التكرار ومصائد الـ Backstack.
 */
object PageShieldReactionExecutor {

    private const val TAG = "AntiPorn_PageShieldExec"
    private val executorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun executeReaction(
        service: AccessibilityService,
        packageName: String,
        pageId: String,
        policy: AppPageShieldPolicy
    ) {
        val appContext = service.applicationContext

        // Immunity check: Never touch AntiPorn or critical system immune apps
        if (packageName == appContext.packageName || AppPolicyRegistry.isImmune(packageName)) {
            Timber.tag(TAG).w("Immunity Guard: Refusing to execute PageShield reaction on immune package $packageName")
            return
        }

        val appName = try {
            val pm = appContext.packageManager
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            packageName
        }

        when (policy.reaction) {
            PageShieldReaction.EXIT_ONLY -> {
                handleExitOnly(service, packageName, pageId, appName)
            }
            PageShieldReaction.EXIT_AND_FREEZE -> {
                handleExitAndFreeze(service, packageName, pageId, appName, policy.freezeDurationMinutes)
            }
        }
    }

    private fun handleExitOnly(
        service: AccessibilityService,
        packageName: String,
        pageId: String,
        appName: String
    ) {
        Timber.tag(TAG).i("Executing EXIT_ONLY for $packageName (page: $pageId). Performing BACK...")
        // 1. First step: send BACK to return user to previous safe tab/feed in the app
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

        BlackBoxRecorder.recordPageShield(
            context = service.applicationContext,
            action = "EXIT_ONLY_BACK_TRIGGERED",
            isSuccess = true,
            details = "pkg=$packageName, page=$pageId"
        )

        // 2. Second step: Verify after 300ms; if blocked page is still present (e.g. opened via deep link), escalate to HOME
        executorScope.launch {
            delay(300L)
            val pageDef = PageShieldRegistry.findPage(packageName, pageId)
            val displayMetrics = service.resources.displayMetrics
            val isStillBlocked = pageDef?.detectorStrategy?.isPageDetected(
                service = service,
                event = null,
                screenWidth = displayMetrics.widthPixels,
                screenHeight = displayMetrics.heightPixels
            ) == true

            if (isStillBlocked) {
                Timber.tag(TAG).w("Blocked page $pageId still visible after BACK; escalating to HOME.")
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                BlackBoxRecorder.recordPageShield(
                    context = service.applicationContext,
                    action = "EXIT_ONLY_ESCALATED_HOME",
                    isSuccess = true,
                    details = "pkg=$packageName, page=$pageId"
                )
            }
        }
    }

    private fun handleExitAndFreeze(
        service: AccessibilityService,
        packageName: String,
        pageId: String,
        appName: String,
        durationMinutes: Int
    ) {
        Timber.tag(TAG).i("Executing EXIT_AND_FREEZE for $packageName (page: $pageId, freeze: ${durationMinutes}m)...")
        val appContext = service.applicationContext

        // Step 1: Perform BACK first to dismiss the Shorts player from YouTube's backstack
        // This ensures YouTube will not reopen onto Shorts when unfrozen later.
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

        executorScope.launch {
            // Step 2: Allow YouTube UI to pop the backstack
            delay(250L)
            if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) return@launch

            // Step 3: Exit to Home Screen
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) return@launch

            // Step 4: Acquire unified temporary freeze lease (suspends via SafeDpmGateway & schedules alarm)
            val lease = AppFreezeLeaseManager.acquireFreezeLease(
                context = appContext,
                ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
                packageName = packageName,
                appName = appName,
                durationMinutes = durationMinutes
            )
            if (lease != null) {
                PageShieldNotificationHelper.postFreezeStartedNotification(appContext, appName, durationMinutes)
                BlackBoxRecorder.recordPageShield(
                    context = appContext,
                    action = "APP_FROZEN",
                    isSuccess = true,
                    details = "pkg=$packageName, duration=$durationMinutes min, endEpoch=${lease.freezeEndEpochMs}"
                )
            }
        }
    }

    /**
     * تفكيك آمن لكافة تجميدات درع الصفحات عند إلغاء تنصيب مسؤول الجهاز.
     */
    suspend fun teardown(context: Context) {
        executorScope.coroutineContext.cancelChildren()
        val appContext = context.applicationContext
        Timber.tag(TAG).i("Executing PageShield teardown: clearing PageShield freeze leases...")
        val leases = FreezeLeaseStore.getAllLeases(appContext)
            .filter { it.ownerShieldId == FreezeLeaseStore.SHIELD_PAGE_SHIELD }
        for (lease in leases) {
            PageShieldAlarmScheduler.cancelUnfreezeAlarm(appContext, lease.packageName)
            AppFreezeLeaseManager.releaseFreezeLease(
                context = appContext,
                ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
                packageName = lease.packageName
            )
        }
    }
}
