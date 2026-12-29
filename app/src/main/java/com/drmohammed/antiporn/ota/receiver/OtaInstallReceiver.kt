package com.drmohammed.antiporn.ota.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker
import com.drmohammed.antiporn.ota.installer.OtaInteractiveFallbackHelper
import com.drmohammed.antiporn.ota.installer.OtaPackageInstaller
import com.drmohammed.antiporn.ota.installer.PreOtaVpnSafeShutdownCoordinator
import com.drmohammed.antiporn.ota.notification.OtaNotificationManager
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * BroadcastReceiver listening for PackageInstaller session status callbacks.
 *
 * Handles:
 * - [PackageInstaller.STATUS_SUCCESS]: Self-update applied successfully (process replacement occurs).
 * - [PackageInstaller.STATUS_PENDING_USER_ACTION]: Non-Device Owner fallback mode, prompting user confirmation.
 * - Other failure statuses: Logging error codes and messages, notifying internal listeners.
 */
class OtaInstallReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AntiPorn_OtaReceiver"

        const val ACTION_OTA_INSTALL_RESULT = "com.drmohammed.antiporn.ACTION_OTA_INSTALL_RESULT"
        const val EXTRA_RESULT_STATUS = "com.drmohammed.antiporn.EXTRA_RESULT_STATUS"
        const val EXTRA_RESULT_MESSAGE = "com.drmohammed.antiporn.EXTRA_RESULT_MESSAGE"

        /**
         * Optional listener interface for reactive observation by UI or workers.
         */
        interface InstallStatusListener {
            fun onInstallSuccess()
            fun onPendingUserAction()
            fun onInstallFailure(status: Int, message: String?)
            fun onPendingUserAction(confirmIntent: Intent?, versionName: String?) {
                onPendingUserAction()
            }
            fun onManualInstallFallbackAvailable(
                fallbackIntent: Intent,
                versionName: String?,
                status: Int,
                message: String?
            ) {
                onInstallFailure(status, message)
            }
        }

        @Volatile
        var statusListener: InstallStatusListener? = null
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return

        if (intent.action != OtaPackageInstaller.ACTION_OTA_INSTALL_STATUS) {
            return
        }

        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val apkPath = intent.getStringExtra(OtaPackageInstaller.EXTRA_APK_PATH)
        val versionName = intent.getStringExtra(OtaPackageInstaller.EXTRA_VERSION_NAME)
        val legacyStatus = intent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", Int.MIN_VALUE)
        val cleanMessage = message?.trim()?.takeIf { it.isNotBlank() }
        val shouldShowResultNotifications = intent.getBooleanExtra(
            OtaPackageInstaller.EXTRA_SHOW_RESULT_NOTIFICATIONS,
            false
        )

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                Timber.tag(TAG).i("OTA Self-update installed successfully")
                val appContext = context.applicationContext ?: context
                val pendingResult = try {
                    goAsync()
                } catch (e: RuntimeException) {
                    Timber.tag(TAG).d(e, "goAsync() unavailable in OtaInstallReceiver STATUS_SUCCESS")
                    null
                }
                val appScope = (appContext as? AntiPornApplication)?.applicationScope
                if (pendingResult != null && appScope != null) {
                    appScope.launch(Dispatchers.IO) {
                        try {
                            executeSuccessWork(appContext, apkPath, shouldShowResultNotifications)
                            withContext(Dispatchers.Main.immediate) {
                                runCatching { statusListener?.onInstallSuccess() }
                                    .onFailure { Timber.tag(TAG).w(it, "statusListener.onInstallSuccess failed") }
                            }
                            notifyInternalResult(appContext, status, message)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            Timber.tag(TAG).e(e, "Error handling STATUS_SUCCESS in OtaInstallReceiver")
                        } finally {
                            finishPendingResultSafely(pendingResult)
                        }
                    }
                } else if (pendingResult != null) {
                    kotlin.concurrent.thread(name = "OtaInstallSuccessFallback", isDaemon = true) {
                        try {
                            runBlocking {
                                executeSuccessWork(appContext, apkPath, shouldShowResultNotifications)
                            }
                            Handler(Looper.getMainLooper()).post {
                                runCatching { statusListener?.onInstallSuccess() }
                                    .onFailure { Timber.tag(TAG).w(it, "statusListener.onInstallSuccess failed") }
                            }
                            notifyInternalResult(appContext, status, message)
                        } catch (e: Exception) {
                            Timber.tag(TAG).e(e, "Error handling STATUS_SUCCESS in OtaInstallReceiver fallback")
                        } finally {
                            finishPendingResultSafely(pendingResult)
                        }
                    }
                } else {
                    Timber.tag(TAG).w("Skipping blocking OTA STATUS_SUCCESS cleanup because goAsync() returned null")
                    runCatching { statusListener?.onInstallSuccess() }
                        .onFailure { Timber.tag(TAG).w(it, "statusListener.onInstallSuccess failed") }
                    notifyInternalResult(appContext, status, message)
                }
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Timber.tag(TAG).i("User confirmation required (fallback mode)")
                runCatching {
                    BlackBoxRecorder.recordOta(
                        context = context,
                        actionName = "INSTALL_PENDING_USER_ACTION",
                        isSuccess = true,
                        metadata = "version=${versionName.orEmpty()}"
                    )
                }.onFailure { Timber.tag(TAG).w(it, "Failed recording OTA blackbox event") }

                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                }

                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    OtaNotificationManager.showActionRequiredNotification(
                        context = context,
                        actionIntent = confirmIntent,
                        requestCode = NotificationRegistry.REQUEST_CODE_OTA_USER_ACTION,
                        versionName = versionName,
                        isFallbackAfterFailure = false
                    )
                    statusListener?.onPendingUserAction(confirmIntent, versionName)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        runCatching { context.startActivity(confirmIntent) }
                            .onFailure { Timber.tag(TAG).w("Failed launching confirmation intent: %s", it.message) }
                    }
                } else {
                    Timber.tag(TAG).e("STATUS_PENDING_USER_ACTION received but Intent.EXTRA_INTENT is null")
                    statusListener?.onPendingUserAction()
                }
                notifyInternalResult(context, status, message)
            }
            else -> {
                Timber.tag(TAG).e(
                    "OTA installation failed with status %d (legacy=%d): %s",
                    status,
                    legacyStatus,
                    cleanMessage
                )
                val appContext = context.applicationContext ?: context
                val pendingResult = try {
                    goAsync()
                } catch (e: RuntimeException) {
                    Timber.tag(TAG).d(e, "goAsync() unavailable in OtaInstallReceiver failure path")
                    null
                }
                val appScope = (appContext as? AntiPornApplication)?.applicationScope
                if (pendingResult != null && appScope != null) {
                    appScope.launch(Dispatchers.IO) {
                        var fallbackIntent: Intent? = null
                        try {
                            fallbackIntent = executeFailureWork(
                                appContext = appContext,
                                status = status,
                                legacyStatus = legacyStatus,
                                cleanMessage = cleanMessage,
                                apkPath = apkPath,
                                versionName = versionName,
                                shouldShowResultNotifications = shouldShowResultNotifications
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            Timber.tag(TAG).e(e, "Error handling install failure in OtaInstallReceiver")
                        } finally {
                            try {
                                withContext(Dispatchers.Main.immediate) {
                                    dispatchFailureCallback(fallbackIntent, versionName, status, cleanMessage)
                                }
                                notifyInternalResult(appContext, status, message)
                            } catch (ce: CancellationException) {
                                Timber.tag(TAG).d(ce, "Coroutine cancelled while dispatching OTA failure result")
                            } finally {
                                finishPendingResultSafely(pendingResult)
                            }
                        }
                    }
                } else if (pendingResult != null) {
                    kotlin.concurrent.thread(name = "OtaInstallFailureFallback", isDaemon = true) {
                        var fallbackIntent: Intent? = null
                        try {
                            fallbackIntent = executeFailureWork(
                                appContext = appContext,
                                status = status,
                                legacyStatus = legacyStatus,
                                cleanMessage = cleanMessage,
                                apkPath = apkPath,
                                versionName = versionName,
                                shouldShowResultNotifications = shouldShowResultNotifications
                            )
                        } catch (e: Exception) {
                            Timber.tag(TAG).e(e, "Error handling install failure in OtaInstallReceiver fallback")
                        } finally {
                            Handler(Looper.getMainLooper()).post {
                                dispatchFailureCallback(fallbackIntent, versionName, status, cleanMessage)
                            }
                            notifyInternalResult(appContext, status, message)
                            finishPendingResultSafely(pendingResult)
                        }
                    }
                } else {
                    Timber.tag(TAG).w("Skipping blocking OTA failure cleanup because goAsync() returned null")
                    dispatchFailureCallback(null, versionName, status, cleanMessage)
                    notifyInternalResult(appContext, status, message)
                }
            }
        }
    }

    private suspend fun executeSuccessWork(
        appContext: Context,
        apkPath: String?,
        shouldShowResultNotifications: Boolean
    ) {
        OtaInstallCompletionTracker.markInstallCompletedIfNeeded(
            context = appContext,
            source = OtaInstallCompletionTracker.SOURCE_INSTALL_RECEIVER,
            apkPathOverride = apkPath,
            showSystemNotificationOverride = shouldShowResultNotifications
        )
        PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(
            appContext,
            "OTA_INSTALL_RECEIVER_SUCCESS"
        )
    }

    private fun executeFailureWork(
        appContext: Context,
        status: Int,
        legacyStatus: Int,
        cleanMessage: String?,
        apkPath: String?,
        versionName: String?,
        shouldShowResultNotifications: Boolean
    ): Intent? {
        runCatching { OtaNotificationManager.cancelNotification(appContext) }
            .onFailure { Timber.tag(TAG).w(it, "Error cancelling OTA notification") }
        runCatching {
            BlackBoxRecorder.recordOta(
                context = appContext,
                actionName = "INSTALL_FAILURE",
                isSuccess = false,
                errorDetails = cleanMessage ?: "status=$status",
                metadata = "status=$status, legacyStatus=$legacyStatus, version=${versionName.orEmpty()}"
            )
        }.onFailure { Timber.tag(TAG).w(it, "Failed recording OTA blackbox event") }
        val failureBody = if (cleanMessage != null) {
            appContext.getString(R.string.notif_ota_fail_msg_with_reason, status, cleanMessage.take(140))
        } else {
            appContext.getString(R.string.notif_ota_fail_msg, status)
        }
        try {
            AppNotificationManager.getInstance(appContext).postEventNotification(
                category = NotificationCategory.OTA,
                title = appContext.getString(R.string.notif_ota_fail_title),
                message = failureBody,
                dedupKey = "ota_install_status_fail_$status",
                cooldownMs = 60 * 60 * 1000L,
                actionType = NotificationActionType.NONE,
                systemNotificationId = NotificationRegistry.EVENT_OTA_FAILED_ID,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = shouldShowResultNotifications,
                importance = 2
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error posting OTA failure notification")
        }
        val fallbackIntent = if (
            OtaInteractiveFallbackHelper.shouldOfferInteractiveFallback(status) &&
            !apkPath.isNullOrBlank()
        ) {
            runCatching {
                OtaInteractiveFallbackHelper.buildInteractiveInstallIntent(appContext, File(apkPath))
            }.onFailure { Timber.tag(TAG).w(it, "Error building interactive fallback intent") }
                .getOrNull()
        } else {
            null
        }
        if (fallbackIntent != null) {
            runCatching {
                OtaNotificationManager.showActionRequiredNotification(
                    context = appContext,
                    actionIntent = fallbackIntent,
                    requestCode = NotificationRegistry.REQUEST_CODE_OTA_MANUAL_FALLBACK,
                    versionName = versionName,
                    isFallbackAfterFailure = true
                )
            }.onFailure { Timber.tag(TAG).w(it, "Error showing OTA fallback notification") }
        } else {
            runCatching { OtaInstallCompletionTracker.clearPendingInstall(appContext) }
                .onFailure { Timber.tag(TAG).w(it, "Error clearing pending OTA install") }
            runCatching {
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(
                    appContext,
                    "OTA_INSTALL_RECEIVER_FAILURE_$status"
                )
            }.onFailure { Timber.tag(TAG).w(it, "Error restoring VPN after OTA failure") }
            val shouldDeleteStagedApk =
                status == PackageInstaller.STATUS_FAILURE_STORAGE ||
                    status == PackageInstaller.STATUS_FAILURE_INVALID ||
                    status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
            if (shouldDeleteStagedApk) {
                runCatching { OtaInteractiveFallbackHelper.deleteStagedApkQuietly(apkPath) }
                    .onFailure { Timber.tag(TAG).w(it, "Error deleting staged OTA APK after status %d", status) }
            }
            // For transient/aborted failures, keep the verified staged APK so the user can retry
            // installation without re-downloading. Obsolete/corrupt APKs are cleaned up on
            // STATUS_SUCCESS, newer version, or explicit re-download.
        }
        return fallbackIntent
    }

    private fun finishPendingResultSafely(pendingResult: PendingResult) {
        try {
            pendingResult.finish()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error finishing PendingResult in OtaInstallReceiver")
        }
    }

    private fun dispatchFailureCallback(
        fallbackIntent: Intent?,
        versionName: String?,
        status: Int,
        cleanMessage: String?
    ) {
        runCatching {
            if (fallbackIntent != null) {
                statusListener?.onManualInstallFallbackAvailable(fallbackIntent, versionName, status, cleanMessage)
            } else {
                statusListener?.onInstallFailure(status, cleanMessage)
            }
        }.onFailure { Timber.tag(TAG).w(it, "statusListener failure callback threw") }
    }

    private fun notifyInternalResult(context: Context, status: Int, message: String?) {
        try {
            val resultIntent = Intent(ACTION_OTA_INSTALL_RESULT).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_RESULT_STATUS, status)
                putExtra(EXTRA_RESULT_MESSAGE, message.orEmpty())
            }
            context.sendBroadcast(resultIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).w("Failed to broadcast internal OTA result: %s", e.message)
        }
    }
}
