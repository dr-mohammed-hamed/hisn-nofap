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
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.core.policy.FreezeCatalogApplyResult
import com.drmohammed.antiporn.core.policy.FreezeCatalogRemoteSource
import com.drmohammed.antiporn.core.policy.FreezeCatalogSourceTier
import com.drmohammed.antiporn.core.policy.FreezeCatalogStore
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.TimeUnit

class FreezeCatalogSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (isStopped) return@withContext Result.retry()
        if (BuildConfig.FREEZE_CATALOG_PUBLIC_KEY_B64.isBlank()) {
            Timber.tag(TAG).d("Skipping Freeze Catalog remote sync: public key not configured")
            return@withContext Result.success()
        }
        try {
            val fetchResult = FreezeCatalogRemoteSource.fetchSignedEnvelope()
            if (fetchResult.isFailure) {
                val err = fetchResult.exceptionOrNull()
                Timber.tag(TAG).w(err, "Failed fetching Freeze Catalog (attempt=%d)", runAttemptCount)
                return@withContext if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }
            val rawEnvelope = fetchResult.getOrThrow()
            val result = FreezeCatalogStore.verifyAndApplyRemoteEnvelope(
                context = applicationContext,
                rawEnvelopeJson = rawEnvelope
            )
            val snapshot = FreezeCatalogStore.activeCatalog()
            val version = snapshot?.catalogVersion ?: 0
            val tier = snapshot?.sourceTier ?: FreezeCatalogSourceTier.KOTLIN_FALLBACK
            val actionName = when (result) {
                FreezeCatalogApplyResult.APPLIED -> "CATALOG_SYNC_APPLIED"
                FreezeCatalogApplyResult.UNCHANGED -> "CATALOG_SYNC_UNCHANGED"
                FreezeCatalogApplyResult.REJECTED -> "CATALOG_SYNC_REJECTED"
                FreezeCatalogApplyResult.PERSIST_FAILED -> "CATALOG_SYNC_PERSIST_FAILED"
            }
            BlackBoxRecorder.record(
                context = applicationContext,
                tag = TAG,
                actionName = actionName,
                isSuccess = result == FreezeCatalogApplyResult.APPLIED || result == FreezeCatalogApplyResult.UNCHANGED,
                metadata = "version=$version,tier=$tier"
            )
            if (result == FreezeCatalogApplyResult.PERSIST_FAILED && runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "FreezeCatalogSyncWorker error (attempt=%d)", runAttemptCount)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "FreezeCatalogSync"
        const val WORK_NAME = "hisn_periodic_freeze_catalog_sync"
        private const val REPEAT_INTERVAL_HOURS = 24L
        private const val MAX_RETRIES = 3

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<FreezeCatalogSyncWorker>(
                REPEAT_INTERVAL_HOURS,
                TimeUnit.HOURS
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
                request
            )
        }
    }
}
