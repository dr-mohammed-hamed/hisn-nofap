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
import com.drmohammed.antiporn.pageshield.rules.PageShieldRuleStore
import com.drmohammed.antiporn.pageshield.rules.PageShieldRulesRemoteSource
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.TimeUnit

class PageShieldRulesSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (isStopped) return@withContext Result.retry()
        if (BuildConfig.PAGE_SHIELD_RULES_PUBLIC_KEY_B64.isBlank()) {
            Timber.tag(TAG).d("Skipping Page Shield remote rules sync: public key not configured")
            return@withContext Result.success()
        }
        try {
            val fetchResult = PageShieldRulesRemoteSource.fetchSignedEnvelope()
            if (fetchResult.isFailure) {
                val err = fetchResult.exceptionOrNull()
                Timber.tag(TAG).w(err, "Failed fetching Page Shield rules (attempt=%d)", runAttemptCount)
                return@withContext if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }
            val rawEnvelope = fetchResult.getOrThrow()
            val applied = PageShieldRuleStore.verifyAndApplyRemoteEnvelope(
                context = applicationContext,
                rawEnvelopeJson = rawEnvelope
            )
            BlackBoxRecorder.record(
                context = applicationContext,
                tag = TAG,
                actionName = if (applied) "RULES_SYNC_APPLIED" else "RULES_SYNC_REJECTED_OR_UNCHANGED",
                isSuccess = applied,
                metadata = "version=${PageShieldRuleStore.currentRulesVersion()},tier=${PageShieldRuleStore.currentSourceTier()}"
            )
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "PageShieldRulesSyncWorker error (attempt=%d)", runAttemptCount)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "PageShieldRulesSync"
        const val WORK_NAME = "hisn_periodic_page_shield_rules_sync"
        private const val REPEAT_INTERVAL_HOURS = 24L
        private const val MAX_RETRIES = 3

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<PageShieldRulesSyncWorker>(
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
