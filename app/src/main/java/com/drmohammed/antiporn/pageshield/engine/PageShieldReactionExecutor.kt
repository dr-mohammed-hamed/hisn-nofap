package com.drmohammed.antiporn.pageshield.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val pendingReactions = ConcurrentHashMap<String, Job>()

    private fun trackReactionJob(packageName: String, block: suspend () -> Unit) {
        val key = packageName.lowercase()
        val job = executorScope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error in delayed PageShield reaction for %s", packageName)
            }
        }
        job.invokeOnCompletion { pendingReactions.remove(key, job) }
        pendingReactions.put(key, job)?.cancel()
        job.start()
    }

    fun cancelPendingForServiceDisconnect() {
        for ((pkg, job) in pendingReactions) {
            if (pendingReactions.remove(pkg, job)) {
                job.cancel()
            }
        }
    }

    fun executeReaction(
        service: AccessibilityService,
        packageName: String,
        pageId: String,
        policy: AppPageShieldPolicy
    ) {
        val appContext = service.applicationContext ?: return

        // Immunity check: Never touch AntiPorn or critical system immune apps
        if (packageName == appContext.packageName || AppPolicyRegistry.isImmune(packageName)) {
            Timber.tag(TAG).w("Immunity Guard: Refusing to execute PageShield reaction on immune package %s", packageName)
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
                handleExitOnly(service, appContext, packageName, pageId)
            }
            PageShieldReaction.EXIT_AND_FREEZE -> {
                handleExitAndFreeze(service, appContext, packageName, pageId, appName, policy.freezeDurationMinutes)
            }
        }
    }

    /**
     * Dispatches a media pause key event when music is active. Note: without active session
     * inspection via NotificationListenerService, this can pause background audio if the blocked
     * page opened muted.
     */
    private fun requestMediaPause(context: Context) {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return
            if (!audioManager.isMusicActive) return
            val down = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
            val up = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Optional media pause dispatch failed")
        }
    }

    private fun handleExitOnly(
        service: AccessibilityService,
        appContext: Context,
        packageName: String,
        pageId: String
    ) {
        Timber.tag(TAG).i("Executing EXIT_ONLY for %s (page: %s). Performing BACK...", packageName, pageId)
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

        BlackBoxRecorder.recordPageShield(
            context = appContext,
            action = "EXIT_ONLY_BACK_TRIGGERED",
            isSuccess = true,
            details = "pkg=$packageName, page=$pageId"
        )

        trackReactionJob(packageName) {
            delay(300L)
            if (ProtectionTransitionGuard.isTeardownInProgress) return@trackReactionJob
            if (HisnAccessibilityService.instance !== service) return@trackReactionJob
            if (!PageShieldAccessibilityHook.getInstance().isPackageInForeground(packageName)) return@trackReactionJob
            val metrics = try {
                service.resources?.displayMetrics
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading displayMetrics during EXIT_ONLY verify")
                null
            } ?: return@trackReactionJob
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return@trackReactionJob

            val pageDef = PageShieldRegistry.findPage(packageName, pageId)
            val isStillBlocked = pageDef?.detectorStrategy?.isPageDetected(
                service = service,
                event = null,
                screenWidth = metrics.widthPixels,
                screenHeight = metrics.heightPixels
            ) == true

            if (isStillBlocked &&
                !ProtectionTransitionGuard.isTeardownInProgress &&
                HisnAccessibilityService.instance === service &&
                PageShieldAccessibilityHook.getInstance().isPackageInForeground(packageName)
            ) {
                Timber.tag(TAG).w("Blocked page %s still visible after BACK; escalating to HOME.", pageId)
                requestMediaPause(appContext)
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                BlackBoxRecorder.recordPageShield(
                    context = appContext,
                    action = "EXIT_ONLY_ESCALATED_HOME",
                    isSuccess = true,
                    details = "pkg=$packageName, page=$pageId"
                )
            }
        }
    }

    private fun handleExitAndFreeze(
        service: AccessibilityService,
        appContext: Context,
        packageName: String,
        pageId: String,
        appName: String,
        durationMinutes: Int
    ) {
        Timber.tag(TAG).i("Executing EXIT_AND_FREEZE for %s (page: %s, freeze: %dm)...", packageName, pageId, durationMinutes)
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

        trackReactionJob(packageName) {
            delay(250L)
            if (ProtectionTransitionGuard.isTeardownInProgress) return@trackReactionJob
            if (HisnAccessibilityService.instance !== service) return@trackReactionJob
            if (PageShieldAccessibilityHook.getInstance().isPackageInForeground(packageName)) {
                requestMediaPause(appContext)
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }
            if (ProtectionTransitionGuard.isTeardownInProgress) return@trackReactionJob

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
        cancelPendingForServiceDisconnect()
        executorScope.coroutineContext.cancelChildren()
        val appContext = context.applicationContext ?: context
        Timber.tag(TAG).i("Executing PageShield teardown: clearing PageShield freeze leases...")
        val leases = FreezeLeaseStore.getAllLeases(appContext)
            .filter { it.ownerShieldId == FreezeLeaseStore.SHIELD_PAGE_SHIELD }
        for (lease in leases) {
            AppFreezeLeaseManager.releaseFreezeLease(
                context = appContext,
                ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
                packageName = lease.packageName
            )
        }
    }
}
