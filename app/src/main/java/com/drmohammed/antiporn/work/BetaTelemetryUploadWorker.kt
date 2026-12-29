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
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.local.db.dao.DiagnosticEventDao
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import com.drmohammed.antiporn.telemetry.GlobalCrashHandler
import com.drmohammed.antiporn.telemetry.TelemetryCloudUploader
import com.drmohammed.antiporn.telemetry.TelemetryCloudUploader.UploadTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Periodic background worker for Beta channel users that automatically uploads
 * anonymized diagnostic reports when a new crash or diagnostic failure occurs.
 */
class BetaTelemetryUploadWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (isStopped) return@withContext Result.retry()

        if (!OtaChannelManager.isBetaEnabled(applicationContext)) {
            Timber.i("Beta channel disabled; cancelling BetaTelemetryUploadWorker")
            cancel(applicationContext)
            return@withContext Result.success()
        }

        try {
            val crashFile = File(applicationContext.filesDir, GlobalCrashHandler.DUMP_FILE_TXT)
            val lastUploadedCrashMs = OtaChannelManager.getLastUploadedCrashTimeMs(applicationContext)
            val crashModifiedMs = if (crashFile.exists() && crashFile.length() > 0L) {
                crashFile.lastModified()
            } else {
                0L
            }
            val hasNewCrash = crashModifiedMs > lastUploadedCrashMs

            val dao = HisnRoomDatabase.getInstance(applicationContext).diagnosticEventDao()
            val lastUploadedFailureId = OtaChannelManager.getLastUploadedFailureEventId(applicationContext)
            val latestFailureId = dao.getLatestFailureEventId()
            val actionableFailuresCount = if (latestFailureId != null && latestFailureId > lastUploadedFailureId) {
                dao.countActionableBetaFailuresSince(
                    lastUploadedId = lastUploadedFailureId,
                    maxId = latestFailureId,
                    minSlowA11yMs = DiagnosticEventDao.ACTIONABLE_BETA_A11Y_SLOW_MS
                )
            } else {
                0
            }
            val hasActionableFailures = actionableFailuresCount > 0

            if (!hasNewCrash && !hasActionableFailures) {
                if (latestFailureId != null && latestFailureId > lastUploadedFailureId) {
                    OtaChannelManager.setLastUploadedFailureEventId(applicationContext, latestFailureId)
                    Timber.d(
                        "BetaTelemetryUploadWorker: Skipped non-actionable failures; advanced watermark $lastUploadedFailureId -> $latestFailureId"
                    )
                } else {
                    Timber.d("BetaTelemetryUploadWorker: No new crash or actionable failure events to upload")
                }
                return@withContext Result.success()
            }

            val uploadResult = TelemetryCloudUploader.uploadCurrentReport(
                context = applicationContext,
                trigger = UploadTrigger.AUTO_BETA
            )

            if (uploadResult.isSuccess) {
                if (hasNewCrash) {
                    OtaChannelManager.setLastUploadedCrashTimeMs(applicationContext, crashModifiedMs)
                }
                if (latestFailureId != null && latestFailureId > lastUploadedFailureId) {
                    OtaChannelManager.setLastUploadedFailureEventId(applicationContext, latestFailureId)
                }
                Timber.i("BetaTelemetryUploadWorker: Uploaded successfully (ref=${uploadResult.getOrNull()?.referenceCode})")
                Result.success()
            } else {
                Timber.w(uploadResult.exceptionOrNull(), "BetaTelemetryUploadWorker: Upload failed (attempt $runAttemptCount)")
                if (runAttemptCount < 3) Result.retry() else Result.failure()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.w(e, "BetaTelemetryUploadWorker: Unexpected error (attempt $runAttemptCount)")
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val WORK_NAME = "hisn_periodic_beta_telemetry_upload"
        private const val REPEAT_INTERVAL_HOURS = 24L

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<BetaTelemetryUploadWorker>(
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
            Timber.i("Scheduled BetaTelemetryUploadWorker ($WORK_NAME) every $REPEAT_INTERVAL_HOURS hours")
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            Timber.i("Cancelled BetaTelemetryUploadWorker ($WORK_NAME)")
        }
    }
}
