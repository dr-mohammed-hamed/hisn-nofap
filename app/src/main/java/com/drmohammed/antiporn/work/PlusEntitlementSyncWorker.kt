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
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.plus.data.PlusConfigRepository
import com.drmohammed.antiporn.plus.data.PlusEntitlementStore
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Periodic background worker (24h interval) that refreshes signed Hisn Plus entitlement
 * status and prefetches signed remote config when stale.
 */
class PlusEntitlementSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val entitlementManager: PlusEntitlementManager,
    private val configRepository: PlusConfigRepository
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (isStopped) return@withContext Result.retry()
        try {
            val configOk = configRepository.prefetchIfStale()
            val previousActiveKey = (entitlementManager.snapshot.value.state as? PlusEntitlementState.Active)
                ?.let { PlusEntitlementStore.activationWelcomeKey(it.payload.licenseId, it.payload.epoch) }
            val entitlementOk = entitlementManager.refreshFromServer(force = true).isSuccess

            val unwelcomed = entitlementManager.getUnwelcomedActivation()
            if (unwelcomed != null) {
                val newActiveKey = PlusEntitlementStore.activationWelcomeKey(
                    unwelcomed.payload.licenseId,
                    unwelcomed.payload.epoch
                )
                if (newActiveKey != previousActiveKey) {
                    try {
                        AppNotificationManager.getInstance(applicationContext).postEventNotificationAndAwait(
                            category = NotificationCategory.ANNOUNCEMENTS,
                            title = applicationContext.getString(R.string.plus_notif_activated_title),
                            message = applicationContext.resources.getQuantityString(
                                R.plurals.plus_notif_activated_body,
                                unwelcomed.daysRemaining,
                                unwelcomed.daysRemaining
                            ),
                            dedupKey = "plus_activated:$newActiveKey",
                            cooldownMs = Long.MAX_VALUE,
                            actionType = NotificationActionType.OPEN_HISN_PLUS,
                            systemNotificationId = NotificationRegistry.EVENT_PLUS_ACTIVATED_ID,
                            channelId = NotificationRegistry.CHANNEL_ID_ANNOUNCEMENTS,
                            postSystemNotification = true
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Exception) {
                        Timber.tag(TAG).w(t, "Failed posting Hisn Plus activation notification")
                    }
                }
            }

            val snapshot = entitlementManager.snapshot.value
            val isPending = !snapshot.isPlusActive && entitlementManager.hasPendingPaymentRequest()
            val submittedAtMs = entitlementManager.getMeterBaseline().submittedAtMs
            val nowMs = com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis(applicationContext)
            if (!isPending || isPendingPollExpired(submittedAtMs, nowMs)) {
                cancelPendingFastPoll(applicationContext)
            }

            if (configOk && entitlementOk) {
                Result.success()
            } else {
                Timber.tag(TAG).w(
                    "PlusEntitlementSyncWorker incomplete sync (configOk=%s, entitlementOk=%s, attempt=%d)",
                    configOk,
                    entitlementOk,
                    runAttemptCount
                )
                if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "PlusEntitlementSyncWorker failed (attempt=%d)", runAttemptCount)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "Hisn_PlusSyncWorker"
        const val WORK_NAME = "hisn_plus_entitlement_sync_work"
        const val WORK_NAME_PENDING_POLL = "hisn_plus_pending_poll_work"
        private const val REPEAT_INTERVAL_HOURS = 24L
        const val PENDING_POLL_INTERVAL_MINUTES = 15L
        const val MAX_PENDING_POLL_AGE_MS = 48L * 3_600_000L
        private const val MAX_RETRIES = 3

        fun isPendingPollExpired(submittedAtMs: Long, nowMs: Long): Boolean {
            if (submittedAtMs <= 0L) return true
            val elapsed = nowMs - submittedAtMs
            return elapsed > MAX_PENDING_POLL_AGE_MS || elapsed < -MAX_PENDING_POLL_AGE_MS
        }

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<PlusEntitlementSyncWorker>(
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
                workRequest
            )
            Timber.tag(TAG).i("Scheduled periodic Plus sync worker (%s) every %dh", WORK_NAME, REPEAT_INTERVAL_HOURS)
        }

        fun schedulePendingFastPoll(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<PlusEntitlementSyncWorker>(
                PENDING_POLL_INTERVAL_MINUTES,
                TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME_PENDING_POLL,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
            Timber.tag(TAG).i("Scheduled pending fast poll worker (%s) every %dm", WORK_NAME_PENDING_POLL, PENDING_POLL_INTERVAL_MINUTES)
        }

        fun cancelPendingFastPoll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME_PENDING_POLL)
            Timber.tag(TAG).i("Cancelled pending fast poll worker (%s)", WORK_NAME_PENDING_POLL)
        }
    }
}
