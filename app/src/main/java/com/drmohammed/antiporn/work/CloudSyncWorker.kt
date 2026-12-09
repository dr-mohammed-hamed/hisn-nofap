package com.drmohammed.antiporn.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Scheduled background worker for periodic Cloud Heartbeat, Partner Sync, and Supervision Self-Healing.
 * Runs on a 24-hour periodic interval under network connectivity constraints.
 * Real-time watchdog observation remains in Foreground Service; this worker guarantees eventual consistency.
 */
class CloudSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val accountabilityRepository: AccountabilityRepository,
    private val policyRepository: PolicyRepository
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (isStopped) return@withContext Result.retry()
        if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(applicationContext)) {
            Timber.d("Cloud sync is disabled; skipping CloudSyncWorker (offline mode)")
            return@withContext Result.success()
        }
        val startTime = TrustedTimeProvider.currentTimeMillis(applicationContext)
        Timber.i("CloudSyncWorker started at $startTime (Run attempt: $runAttemptCount)")

        try {
            // 0. Flush any pending post-teardown cloud completion ack before running normal sync
            com.drmohammed.antiporn.core.engine.DeviceOwnerTeardownManager
                .flushPendingCloudTeardownAckIfNeeded(applicationContext)
            if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(applicationContext)) {
                return@withContext Result.success()
            }

            if (isStopped) return@withContext Result.retry()

            // 1. Update cloud heartbeat only for active supervised wards
            val heartbeatRes = if (accountabilityRepository.isSupervised()) {
                accountabilityRepository.updateHeartbeat()
            } else {
                kotlin.Result.success(Unit)
            }

            if (isStopped) return@withContext Result.retry()

            // 2. Sync partner relationships from Firestore to local Room database
            val partnerRes = accountabilityRepository.syncPartnersFromCloud()

            if (isStopped) return@withContext Result.retry()

            // 3. Reconcile supervision status only if partner sync failed (syncPartnersFromCloud already runs it on success)
            if (partnerRes.isFailure) {
                accountabilityRepository.checkAndSelfHealSupervisionStatus()
            }

            // 4. Reconcile Guardian Supervision listeners for active wards
            try {
                com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator
                    .getInstance(applicationContext).reconcileWardListeners(
                        accountabilityRepository.getWards()
                    )
            } catch (e: Exception) {
                Timber.w(e, "Guardian coordinator reconciliation error in CloudSyncWorker")
            }

            val duration = TrustedTimeProvider.currentTimeMillis(applicationContext) - startTime
            val isSuccess = heartbeatRes.isSuccess && partnerRes.isSuccess

            BlackBoxRecorder.recordCloudSync(
                context = applicationContext,
                action = "PERIODIC_CLOUD_SYNC",
                isSuccess = isSuccess,
                details = "heartbeat=${heartbeatRes.isSuccess}, partnersSynced=${partnerRes.getOrNull()?.size ?: 0}",
                error = if (!isSuccess) "heartbeat: ${heartbeatRes.exceptionOrNull()?.message}, sync: ${partnerRes.exceptionOrNull()?.message}" else null,
                executionTimeMs = duration
            )

            if (isSuccess) {
                Result.success()
            } else {
                if (runAttemptCount < 3) Result.retry() else Result.failure()
            }
        } catch (ce: CancellationException) {
            Timber.i("Worker cancelled cleanly")
            throw ce
        } catch (e: Exception) {
            val duration = TrustedTimeProvider.currentTimeMillis(applicationContext) - startTime
            Timber.w(e, "CloudSyncWorker failed after ${duration}ms")
            BlackBoxRecorder.recordCloudSync(
                context = applicationContext,
                action = "PERIODIC_CLOUD_SYNC_ERROR",
                isSuccess = false,
                error = e.message,
                executionTimeMs = duration
            )
            if (runAttemptCount < 3) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }

    companion object {
        const val WORK_NAME = "hisn_periodic_cloud_sync_work"
        private const val REPEAT_INTERVAL_HOURS = 24L

        /**
         * Schedules the periodic cloud sync worker with network constraints and KEEP policy.
         */
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<CloudSyncWorker>(
                REPEAT_INTERVAL_HOURS, TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
            Timber.i("Scheduled periodic Cloud Sync worker ($WORK_NAME) every $REPEAT_INTERVAL_HOURS hours with KEEP policy")
        }
    }
}
