package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Schedules and cancels unique WorkManager alerts that notify the user when
 * an Emergency Recovery countdown completes and becomes ready to finalize.
 * All WorkManager IPC is serialized off the main thread to avoid races and jank.
 */
object EmergencyRecoveryNotificationScheduler {

    private const val WORK_PREFIX = "emergency_recovery_ready_"
    private const val PREFS_NAME = "hisn_emergency_recovery_notif_state"
    private const val KEY_NOTIFIED_PREFIX = "notified_token_"

    private val schedulerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmergencyRecoveryScheduler").apply { isDaemon = true }
    }

    fun schedule(context: Context, type: SelfControlLockType, delayMs: Long) {
        if (!type.supportsEmergencyDelay) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            clearNotifiedToken(appContext, type)
            scheduleInternal(appContext, type, delayMs, ExistingWorkPolicy.REPLACE)
        }
    }

    /**
     * Enqueues a follow-up check from inside an executing worker without cancelling
     * the currently running work instance.
     */
    fun rescheduleFromWorker(context: Context, type: SelfControlLockType, delayMs: Long) {
        if (!type.supportsEmergencyDelay) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            scheduleInternal(appContext, type, delayMs, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
    }

    fun cancel(context: Context, type: SelfControlLockType) {
        if (!type.supportsEmergencyDelay) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            cancelInternal(appContext, type)
        }
    }

    internal sealed interface ReconcileAction {
        data class Schedule(val delayMs: Long, val policy: ExistingWorkPolicy) : ReconcileAction
        data object Cancel : ReconcileAction
        data object NoOp : ReconcileAction
    }

    internal fun resolveReconcileAction(
        isRequested: Boolean,
        isElapsed: Boolean,
        remainingMs: Long,
        alreadyNotified: Boolean = false
    ): ReconcileAction = when {
        !isRequested -> ReconcileAction.Cancel
        !isElapsed -> ReconcileAction.Schedule(remainingMs, ExistingWorkPolicy.REPLACE)
        alreadyNotified -> ReconcileAction.NoOp
        else -> ReconcileAction.Schedule(1_000L, ExistingWorkPolicy.KEEP)
    }

    /**
     * Re-evaluates live emergency recovery state on the serial scheduler thread
     * right before enqueuing or cancelling, eliminating schedule/cancel races.
     */
    fun reconcile(context: Context, type: SelfControlLockType, lockStore: SelfControlLockStore) {
        if (!type.supportsEmergencyDelay) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            val isRequested = lockStore.isEmergencyRecoveryRequested(type)
            val action = if (!isRequested) {
                ReconcileAction.Cancel
            } else {
                val isElapsed = lockStore.isEmergencyRecoveryElapsed(type)
                val remainingMs = if (isElapsed) 0L else lockStore.getEmergencyRecoveryRemainingMs(type)
                val token = lockStore.getEmergencyRecoveryRequestToken(type)
                val alreadyNotified = isElapsed && token != null && isTokenNotified(appContext, type, token)
                resolveReconcileAction(
                    isRequested = true,
                    isElapsed = isElapsed,
                    remainingMs = remainingMs,
                    alreadyNotified = alreadyNotified
                )
            }
            when (action) {
                is ReconcileAction.Schedule -> {
                    scheduleInternal(appContext, type, action.delayMs, action.policy)
                }
                ReconcileAction.Cancel -> cancelInternal(appContext, type)
                ReconcileAction.NoOp -> Unit
            }
        }
    }

    internal fun isTokenNotified(context: Context, type: SelfControlLockType, token: String): Boolean {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString("$KEY_NOTIFIED_PREFIX${type.storageKey}", null) == token
    }

    internal fun markTokenNotified(context: Context, type: SelfControlLockType, token: String) {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("$KEY_NOTIFIED_PREFIX${type.storageKey}", token).commit()
    }

    internal fun clearNotifiedToken(appContext: Context, type: SelfControlLockType) {
        (appContext.applicationContext ?: appContext)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("$KEY_NOTIFIED_PREFIX${type.storageKey}")
            .commit()
    }

    /**
     * Reconciles scheduled alerts for all lock types that support emergency delay.
     */
    fun reconcileAll(context: Context, lockStore: SelfControlLockStore) {
        val appContext = context.applicationContext ?: context
        SelfControlLockType.entries
            .filter { it.supportsEmergencyDelay }
            .forEach { type -> reconcile(appContext, type, lockStore) }
    }

    private fun scheduleInternal(
        appContext: Context,
        type: SelfControlLockType,
        delayMs: Long,
        policy: ExistingWorkPolicy
    ) {
        val safeDelayMs = delayMs.coerceAtLeast(1_000L)
        val request = OneTimeWorkRequestBuilder<EmergencyRecoveryReadyWorker>()
            .setInitialDelay(safeDelayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(EmergencyRecoveryReadyWorker.KEY_LOCK_TYPE to type.storageKey))
            .build()
        runCatching {
            WorkManager.getInstance(appContext).enqueueUniqueWork(workNameFor(type), policy, request)
        }.onFailure { error ->
            Timber.e(error, "Unable to schedule emergency recovery notification for %s", type.storageKey)
        }
    }

    private fun cancelInternal(appContext: Context, type: SelfControlLockType) {
        clearNotifiedToken(appContext, type)
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(workNameFor(type))
        }.onFailure { error ->
            Timber.e(error, "Unable to cancel emergency recovery notification for %s", type.storageKey)
        }
        runCatching {
            NotificationManagerCompat.from(appContext)
                .cancel(type.storageKey, EmergencyRecoveryReadyWorker.computeNotificationId(type))
        }.onFailure { error ->
            Timber.w(error, "Unable to dismiss emergency recovery notification for %s", type.storageKey)
        }
    }

    internal fun workNameFor(type: SelfControlLockType): String = "$WORK_PREFIX${type.storageKey}"
}
