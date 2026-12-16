package com.drmohammed.antiporn.ota.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
                Log.i(TAG, "OTA Self-update installed successfully")
                val appContext = context.applicationContext
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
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
                        statusListener?.onInstallSuccess()
                        notifyInternalResult(appContext, status, message)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.e(TAG, "Error handling STATUS_SUCCESS in OtaInstallReceiver", e)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Log.i(TAG, "User confirmation required (fallback mode)")
                runCatching {
                    BlackBoxRecorder.recordOta(
                        context = context,
                        actionName = "INSTALL_PENDING_USER_ACTION",
                        isSuccess = true,
                        metadata = "version=${versionName.orEmpty()}"
                    )
                }.onFailure { Log.w(TAG, "Failed recording OTA blackbox event", it) }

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
                            .onFailure { Log.w(TAG, "Failed launching confirmation intent: ${it.message}") }
                    }
                } else {
                    Log.e(TAG, "STATUS_PENDING_USER_ACTION received but Intent.EXTRA_INTENT is null")
                    statusListener?.onPendingUserAction()
                }
                notifyInternalResult(context, status, message)
            }
            else -> {
                Log.e(TAG, "OTA installation failed with status $status (legacy=$legacyStatus): $cleanMessage")
                OtaNotificationManager.cancelNotification(context)
                runCatching {
                    BlackBoxRecorder.recordOta(
                        context = context,
                        actionName = "INSTALL_FAILURE",
                        isSuccess = false,
                        errorDetails = cleanMessage ?: "status=$status",
                        metadata = "status=$status, legacyStatus=$legacyStatus, version=${versionName.orEmpty()}"
                    )
                }.onFailure { Log.w(TAG, "Failed recording OTA blackbox event", it) }
                val failureBody = if (cleanMessage != null) {
                    context.getString(R.string.notif_ota_fail_msg_with_reason, status, cleanMessage.take(140))
                } else {
                    context.getString(R.string.notif_ota_fail_msg, status)
                }
                try {
                    AppNotificationManager.getInstance(context).postEventNotification(
                        category = NotificationCategory.OTA,
                        title = context.getString(R.string.notif_ota_fail_title),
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
                    Log.e(TAG, "Error posting OTA failure notification", e)
                }
                val fallbackIntent = if (
                    OtaInteractiveFallbackHelper.shouldOfferInteractiveFallback(status) &&
                    !apkPath.isNullOrBlank()
                ) {
                    OtaInteractiveFallbackHelper.buildInteractiveInstallIntent(context, File(apkPath))
                } else {
                    null
                }
                if (fallbackIntent != null) {
                    OtaNotificationManager.showActionRequiredNotification(
                        context = context,
                        actionIntent = fallbackIntent,
                        requestCode = NotificationRegistry.REQUEST_CODE_OTA_MANUAL_FALLBACK,
                        versionName = versionName,
                        isFallbackAfterFailure = true
                    )
                    statusListener?.onManualInstallFallbackAvailable(fallbackIntent, versionName, status, cleanMessage)
                } else {
                    statusListener?.onInstallFailure(status, cleanMessage)
                    val appContext = context.applicationContext
                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            OtaInstallCompletionTracker.clearPendingInstall(appContext)
                            PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(
                                appContext,
                                "OTA_INSTALL_RECEIVER_FAILURE_$status"
                            )
                            OtaInteractiveFallbackHelper.deleteStagedApkQuietly(apkPath)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            Log.e(TAG, "Error handling install failure cleanup in OtaInstallReceiver", e)
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
                notifyInternalResult(context, status, message)
            }
        }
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
            Log.w(TAG, "Failed to broadcast internal OTA result: ${e.message}")
        }
    }
}
