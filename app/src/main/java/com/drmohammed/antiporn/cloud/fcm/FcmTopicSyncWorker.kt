package com.drmohammed.antiporn.cloud.fcm

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import timber.log.Timber

/**
 * WorkManager retry worker that ensures FCM topic subscriptions eventually succeed
 * when network connectivity is restored.
 */
class FcmTopicSyncWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val synced = FcmTopicSubscriptionManager.syncTopicsSuspend(
            context = applicationContext,
            force = false
        )
        return if (synced) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "AntiPorn_FcmTopicWorker"
        const val WORK_NAME = "antiporn_fcm_topic_sync"

        /**
         * Enqueues a unique network-constrained [FcmTopicSyncWorker] with exponential backoff.
         */
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<FcmTopicSyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
            Timber.tag(TAG).d("Scheduled FcmTopicSyncWorker")
        }
    }
}
