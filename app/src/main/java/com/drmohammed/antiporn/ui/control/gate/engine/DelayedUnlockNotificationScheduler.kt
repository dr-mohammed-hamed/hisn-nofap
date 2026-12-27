package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import timber.log.Timber
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Schedules and cancels unique WorkManager alerts that notify the user when
 * a per-target Delayed Unlock countdown finishes and transitions to Ready.
 * All WorkManager IPC is serialized off the main thread to avoid races and jank.
 */
object DelayedUnlockNotificationScheduler {

    private const val WORK_PREFIX = "delayed_unlock_ready_"
    private const val PREFS_NAME = "hisn_delayed_unlock_notif_state"
    private const val KEY_NOTIFIED_PREFIX = "notified_token_"
    private const val KEY_TRACKED_TARGETS = "tracked_target_ids"

    private val schedulerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DelayedUnlockScheduler").apply { isDaemon = true }
    }

    fun schedule(context: Context, targetId: String, delayMs: Long) {
        if (targetId.isBlank()) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            clearNotifiedToken(appContext, targetId)
            scheduleInternal(appContext, targetId, delayMs, ExistingWorkPolicy.REPLACE)
        }
    }

    /**
     * Enqueues a follow-up check from inside an executing worker without cancelling
     * the currently running work instance.
     */
    fun rescheduleFromWorker(context: Context, targetId: String, delayMs: Long) {
        if (targetId.isBlank()) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            scheduleInternal(appContext, targetId, delayMs, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
    }

    fun cancel(context: Context, targetId: String) {
        if (targetId.isBlank()) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            cancelInternal(appContext, targetId)
        }
    }

    internal sealed interface ReconcileAction {
        data class Schedule(val delayMs: Long, val policy: ExistingWorkPolicy) : ReconcileAction
        data object Cancel : ReconcileAction
        data object NoOp : ReconcileAction
    }

    internal fun resolveReconcileAction(
        status: DelayedUnlockEvaluator.DelayedUnlockStatus,
        alreadyNotified: Boolean = false
    ): ReconcileAction = when (status) {
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending ->
            ReconcileAction.Schedule(status.remainingMs, ExistingWorkPolicy.REPLACE)
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready ->
            if (alreadyNotified) ReconcileAction.NoOp
            else ReconcileAction.Schedule(1_000L, ExistingWorkPolicy.KEEP)
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle,
        DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled ->
            ReconcileAction.Cancel
    }

    /**
     * Re-evaluates the live status on the serial scheduler thread right before
     * enqueuing or cancelling, eliminating schedule/cancel races.
     */
    fun reconcile(
        context: Context,
        targetId: String,
        statusProvider: () -> DelayedUnlockEvaluator.DelayedUnlockStatus
    ) {
        reconcile(context, targetId, tokenProvider = { null }, statusProvider = statusProvider)
    }

    fun reconcile(
        context: Context,
        targetId: String,
        tokenProvider: () -> String?,
        statusProvider: () -> DelayedUnlockEvaluator.DelayedUnlockStatus
    ) {
        if (targetId.isBlank()) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            val status = statusProvider()
            val token = if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready) {
                tokenProvider()
            } else {
                null
            }
            val alreadyNotified = status is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready &&
                token != null &&
                isTokenNotified(appContext, targetId, token)
            when (val action = resolveReconcileAction(status, alreadyNotified = alreadyNotified)) {
                is ReconcileAction.Schedule -> {
                    scheduleInternal(appContext, targetId, action.delayMs, action.policy)
                }
                ReconcileAction.Cancel -> cancelInternal(appContext, targetId)
                ReconcileAction.NoOp -> Unit
            }
        }
    }

    /**
     * Reconciles scheduled delayed-unlock notifications for all targets currently
     * using Delayed Unlock in [lockStore].
     */
    fun reconcileAll(context: Context, lockStore: SelfControlLockStore) {
        val appContext = context.applicationContext ?: context
        val activeTargets = lockStore.getTargetIdsWithDelayedUnlock()
        schedulerExecutor.execute {
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val tracked = prefs.getStringSet(KEY_TRACKED_TARGETS, emptySet()).orEmpty().toSet()
            val orphans = tracked - activeTargets
            orphans.forEach { orphanId -> cancelInternal(appContext, orphanId) }
        }
        activeTargets.forEach { targetId ->
            reconcile(
                appContext,
                targetId,
                tokenProvider = { lockStore.getDelayedUnlockRequestToken(targetId) }
            ) {
                lockStore.getDelayedUnlockStatus(targetId)
            }
        }
    }

    internal fun isTokenNotified(context: Context, targetId: String, token: String): Boolean {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(tokenKeyFor(targetId), null) == token
    }

    internal fun markTokenNotified(context: Context, targetId: String, token: String) {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tracked = prefs.getStringSet(KEY_TRACKED_TARGETS, emptySet()).orEmpty().toMutableSet()
        tracked.add(targetId)
        prefs.edit()
            .putString(tokenKeyFor(targetId), token)
            .putStringSet(KEY_TRACKED_TARGETS, tracked)
            .commit()
    }

    internal fun clearNotifiedToken(appContext: Context, targetId: String) {
        val prefs = (appContext.applicationContext ?: appContext)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tracked = prefs.getStringSet(KEY_TRACKED_TARGETS, emptySet()).orEmpty().toMutableSet()
        tracked.remove(targetId)
        prefs.edit()
            .remove(tokenKeyFor(targetId))
            .putStringSet(KEY_TRACKED_TARGETS, tracked)
            .commit()
    }

    private fun markTargetTracked(appContext: Context, targetId: String) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tracked = prefs.getStringSet(KEY_TRACKED_TARGETS, emptySet()).orEmpty().toMutableSet()
        if (tracked.add(targetId)) {
            prefs.edit().putStringSet(KEY_TRACKED_TARGETS, tracked).commit()
        }
    }

    private fun tokenKeyFor(targetId: String): String =
        "$KEY_NOTIFIED_PREFIX${workNameFor(targetId)}"

    private fun scheduleInternal(
        appContext: Context,
        targetId: String,
        delayMs: Long,
        policy: ExistingWorkPolicy
    ) {
        markTargetTracked(appContext, targetId)
        val safeDelayMs = delayMs.coerceAtLeast(1_000L)
        val workName = workNameFor(targetId)
        val request = OneTimeWorkRequestBuilder<DelayedUnlockReadyWorker>()
            .setInitialDelay(safeDelayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(DelayedUnlockReadyWorker.KEY_TARGET_ID to targetId))
            .build()
        runCatching {
            WorkManager.getInstance(appContext).enqueueUniqueWork(workName, policy, request)
        }.onFailure { error ->
            Timber.e(error, "Unable to schedule delayed unlock notification for %s", targetId)
        }
    }

    private fun cancelInternal(appContext: Context, targetId: String) {
        clearNotifiedToken(appContext, targetId)
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(workNameFor(targetId))
        }.onFailure { error ->
            Timber.e(error, "Unable to cancel delayed unlock notification for %s", targetId)
        }
        runCatching {
            NotificationManagerCompat.from(appContext)
                .cancel(targetId, DelayedUnlockReadyWorker.computeNotificationId(targetId))
        }.onFailure { error ->
            Timber.w(error, "Unable to dismiss delayed unlock notification for %s", targetId)
        }
    }

    internal fun workNameFor(targetId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(targetId.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { byte -> "%02x".format(byte) }
        return "$WORK_PREFIX$hex"
    }
}
