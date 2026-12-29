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
import com.drmohammed.antiporn.ota.remote.OtaRemoteSource
import com.drmohammed.antiporn.ota.repository.OtaRepository
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Scheduled background worker for periodic Over-The-Air (OTA) update checking and silent installation.
 * Runs strictly on deferred intervals (24 hours) with network constraints, keeping foreground real-time
 * watchdog loops free of long-running network operations.
 */
class OtaUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val otaRepository: OtaRepository
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (isStopped) return@withContext Result.retry()
        val startTime = TrustedTimeProvider.currentTimeMillis(applicationContext)
        Timber.i("OtaUpdateWorker started at $startTime (Run attempt: $runAttemptCount)")

        try {
            if (isStopped) return@withContext Result.retry()
            val otaResult = otaRepository.checkForUpdatesAndAutoInstall(applicationContext)
            val duration = TrustedTimeProvider.currentTimeMillis(applicationContext) - startTime
            if (otaResult.isFailure) {
                val error = otaResult.exceptionOrNull()
                Timber.w(error, "OTA auto-install failed after ${duration}ms (attempt $runAttemptCount)")
                BlackBoxRecorder.record(
                    context = applicationContext,
                    tag = BlackBoxRecorder.TAG_OTA,
                    actionName = "PERIODIC_CHECK_FAILURE",
                    isSuccess = false,
                    executionTimeMs = duration,
                    errorDetails = error?.message,
                    metadata = "runAttempt=$runAttemptCount"
                )
                val isRetryable = shouldRetryFailure(error)
                return@withContext if (isRetryable && runAttemptCount < 3) Result.retry() else Result.failure()
            }
            BlackBoxRecorder.record(
                context = applicationContext,
                tag = "OTA_WORKER",
                actionName = "PERIODIC_CHECK_SUCCESS",
                isSuccess = true,
                executionTimeMs = duration,
                metadata = "runAttempt=$runAttemptCount"
            )
            Result.success()
        } catch (ce: CancellationException) {
            Timber.i("Worker cancelled cleanly")
            throw ce
        } catch (e: Exception) {
            val duration = TrustedTimeProvider.currentTimeMillis(applicationContext) - startTime
            Timber.w(e, "OtaUpdateWorker failed after ${duration}ms")
            BlackBoxRecorder.record(
                context = applicationContext,
                tag = "OTA_WORKER",
                actionName = "PERIODIC_CHECK_FAILURE",
                isSuccess = false,
                executionTimeMs = duration,
                errorDetails = e.message,
                metadata = "runAttempt=$runAttemptCount"
            )
            if (shouldRetryFailure(e) && runAttemptCount < 3) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }

    companion object {
        const val WORK_NAME = "hisn_periodic_ota_update_work"
        private const val REPEAT_INTERVAL_HOURS = 24L

        internal fun shouldRetryFailure(error: Throwable?): Boolean {
            if (error == null) return false
            val chain = generateSequence(error) { it.cause }.take(5).toList()
            for (throwable in chain) {
                val msg = throwable.message.orEmpty()
                if (msg.contains("UNTRUSTED_SIGNER_CERT", ignoreCase = true) ||
                    msg.contains("PACKAGE_MISMATCH", ignoreCase = true) ||
                    msg.contains("VERSION_CODE_MISMATCH", ignoreCase = true) ||
                    msg.contains("MISSING_SHA256", ignoreCase = true) ||
                    msg.contains("quarantined", ignoreCase = true)
                ) {
                    return false
                }
                if (msg.contains("SHA256_MISMATCH", ignoreCase = true) ||
                    msg.contains("SIZE_MISMATCH", ignoreCase = true) ||
                    msg.contains("INVALID_ARCHIVE", ignoreCase = true) ||
                    msg.contains("FILE_MISSING_OR_EMPTY", ignoreCase = true)
                ) {
                    return true
                }
                if (throwable is IOException) {
                    return OtaRemoteSource.isRetryableDownloadFailure(throwable)
                }
            }
            return false
        }

        /**
         * Schedules the periodic OTA update worker with network constraints and KEEP policy.
         */
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<OtaUpdateWorker>(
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
            Timber.i("Scheduled periodic OTA worker ($WORK_NAME) every $REPEAT_INTERVAL_HOURS hours with KEEP policy")
        }
    }
}
