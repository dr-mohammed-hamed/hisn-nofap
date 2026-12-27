package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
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

    private val schedulerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DelayedUnlockScheduler").apply { isDaemon = true }
    }

    fun schedule(context: Context, targetId: String, delayMs: Long) {
        if (targetId.isBlank()) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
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

    /**
     * Re-evaluates the live status on the serial scheduler thread right before
     * enqueuing or cancelling, eliminating schedule/cancel races.
     */
    fun reconcile(
        context: Context,
        targetId: String,
        statusProvider: () -> DelayedUnlockEvaluator.DelayedUnlockStatus
    ) {
        if (targetId.isBlank()) return
        val appContext = context.applicationContext ?: context
        schedulerExecutor.execute {
            when (val status = statusProvider()) {
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                    scheduleInternal(appContext, targetId, status.remainingMs, ExistingWorkPolicy.REPLACE)
                }
                else -> cancelInternal(appContext, targetId)
            }
        }
    }

    private fun scheduleInternal(
        appContext: Context,
        targetId: String,
        delayMs: Long,
        policy: ExistingWorkPolicy
    ) {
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
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(workNameFor(targetId))
        }.onFailure { error ->
            Timber.e(error, "Unable to cancel delayed unlock notification for %s", targetId)
        }
    }

    internal fun workNameFor(targetId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(targetId.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { byte -> "%02x".format(byte) }
        return "$WORK_PREFIX$hex"
    }
}
