package com.drmohammed.antiporn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.notification.manager.NotificationPrivacyHelper
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.watchdog.ProtectionWatchdogRuntime
import com.drmohammed.antiporn.watchdog.WatchdogOrchestrator
import timber.log.Timber

/**
 * Watchdog Service host.
 *
 * On Android 8.0+ (API 26+), this service acts exclusively as an emergency fallback host
 * ([ProtectionWatchdogRuntime.WatchdogHost.FGS_FALLBACK]) if [HisnDeviceAdminService] cannot be bound.
 *
 * On Android 7.0–7.1 (API 24–25), this service acts as a standard quiet background service
 * ([ProtectionWatchdogRuntime.WatchdogHost.LEGACY_BG_SERVICE]) with ZERO notifications.
 */
class DnsWatchdogService : Service() {

    companion object {
        private const val TAG = "AntiPorn_WatchdogService"
        const val ACTION_EMERGENCY_FALLBACK = "com.drmohammed.antiporn.ACTION_EMERGENCY_FALLBACK"
        const val ACTION_KEEP_ALIVE_FGS = "com.drmohammed.antiporn.ACTION_KEEP_ALIVE_FGS"

        const val CHANNEL_ID = NotificationRegistry.CHANNEL_ID_WATCHDOG_FALLBACK
        const val NOTIFICATION_ID = NotificationRegistry.FGS_WATCHDOG_ID

        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * Legacy bridge: redirects external callers directly to [WatchdogOrchestrator.ensureActive].
         */
        fun startService(context: Context) {
            WatchdogOrchestrator.ensureActive(context)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Timber.tag(TAG).i("DnsWatchdogService created")
        isRunning = true

        val appContext = applicationContext ?: this

        // ==========================================
        // 1. Android 7.0–7.1 (API 24–25): Pure Background Service (Zero Notification)
        // ==========================================
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            ProtectionWatchdogRuntime.attach(
                context = appContext,
                host = ProtectionWatchdogRuntime.WatchdogHost.LEGACY_BG_SERVICE
            )
            return
        }

        // ==========================================
        // 2. Android 8.0+ (API 26+): Emergency FGS Contract Compliance
        // ==========================================
        // If HisnDeviceAdminService bound while this service was being started by the system,
        // or if teardown is in progress, we MUST satisfy the FGS start contract before stopping
        // to prevent ForegroundServiceDidNotStartInTimeException.
        val allowKeepAlive = WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(appContext)
        if (ProtectionTransitionGuard.isTeardownInProgress || (HisnDeviceAdminService.isBound && !allowKeepAlive)) {
            Timber.tag(TAG).i("DeviceAdminService is bound (keepAlive=$allowKeepAlive) or teardown active; stopping safely with FGS contract.")
            stopSafelyWithFgsContract()
            return
        }

        // Start fallback foreground notification with lazy channel creation
        val promoted = startForegroundFallbackNotification()
        if (promoted && !HisnDeviceAdminService.isBound) {
            ProtectionWatchdogRuntime.attach(
                context = appContext,
                host = ProtectionWatchdogRuntime.WatchdogHost.FGS_FALLBACK
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        Timber.tag(TAG).i("DnsWatchdogService started (action=${intent?.action})")

        val appContext = applicationContext ?: this

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val allowKeepAlive = WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(appContext)
            if (ProtectionTransitionGuard.isTeardownInProgress || (HisnDeviceAdminService.isBound && !allowKeepAlive)) {
                stopSafelyWithFgsContract()
                return START_NOT_STICKY
            }
            val promoted = if (isForegroundPromoted) true else startForegroundFallbackNotification()
            if (!promoted) {
                return START_NOT_STICKY
            }
            if (!HisnDeviceAdminService.isBound) {
                ProtectionWatchdogRuntime.attach(
                    context = appContext,
                    host = ProtectionWatchdogRuntime.WatchdogHost.FGS_FALLBACK
                )
            }
        } else {
            ProtectionWatchdogRuntime.attach(
                context = appContext,
                host = ProtectionWatchdogRuntime.WatchdogHost.LEGACY_BG_SERVICE
            )
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val appContext = applicationContext ?: this
        if (ProtectionTransitionGuard.isTeardownInProgress) return
        Timber.tag(TAG).i("Task removed from Recents; re-verifying watchdog & keep-alive persistence")
        WatchdogOrchestrator.ensureActive(appContext)
        ProtectionWatchdogRuntime.scheduleCheck(500L)
    }

    private var isForegroundPromoted = false

    override fun onDestroy() {
        Timber.tag(TAG).w("DnsWatchdogService destroyed")
        isRunning = false
        isForegroundPromoted = false

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            ProtectionWatchdogRuntime.detach(ProtectionWatchdogRuntime.WatchdogHost.LEGACY_BG_SERVICE)
        } else {
            ProtectionWatchdogRuntime.detach(ProtectionWatchdogRuntime.WatchdogHost.FGS_FALLBACK)
        }

        super.onDestroy()
    }

    /**
     * Satisfies Android OS Foreground Service startup requirements then immediately terminates
     * cleanly when primary [HisnDeviceAdminService] is active.
     */
    private fun stopSafelyWithFgsContract() {
        if (!isForegroundPromoted) {
            try {
                startForegroundFallbackNotification()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed startForeground fallback before stopping")
            }
        }
        isRunning = false
        isForegroundPromoted = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed stopForeground fallback")
        }
        stopSelf()
    }

    /**
     * Lazily creates the fallback notification channel with [NotificationManager.IMPORTANCE_DEFAULT]
     * (silent) and displays the fallback ongoing notification.
     */
    private fun startForegroundFallbackNotification(): Boolean {
        val appContext = applicationContext ?: this
        try {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: run {
                Timber.tag(TAG).e("NotificationManager unavailable; stopping DnsWatchdogService")
                isRunning = false
                stopSelf()
                return false
            }

            val localized = withAppLocale()
            val channelTitle = localized.getString(R.string.watchdog_notification_title)
            val channelDesc = localized.getString(R.string.watchdog_notification_desc)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    channelTitle,
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = channelDesc
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                    setShowBadge(false)
                }
                notificationManager.createNotificationChannel(channel)
                runCatching {
                    notificationManager.deleteNotificationChannel(NotificationRegistry.LEGACY_CHANNEL_ID_WATCHDOG_FALLBACK)
                }.onFailure { e ->
                    Timber.tag(TAG).w(e, "Failed deleting legacy watchdog fallback channel")
                }
            }

            val openAppIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val contentPendingIntent = PendingIntent.getActivity(this, NOTIFICATION_ID, openAppIntent, piFlags)

            val builder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(channelTitle)
                .setContentText(channelDesc)
                .setContentIntent(contentPendingIntent)
                .setSmallIcon(R.drawable.ic_shield_dns)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            val notification = NotificationPrivacyHelper.applyLockScreenPrivacy(
                this,
                builder,
                CHANNEL_ID,
                R.drawable.ic_shield_dns
            ).build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
                } catch (se: SecurityException) {
                    Timber.tag(TAG).w(se, "systemExempted FGS denied for DnsWatchdogService; falling back to specialUse")
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundPromoted = true
            return true
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed promoting DnsWatchdogService to foreground")
            runCatching {
                BlackBoxRecorder.record(
                    context = appContext,
                    tag = BlackBoxRecorder.TAG_SHIELD,
                    actionName = "WATCHDOG_KEEP_ALIVE_FGS_PROMOTE_FAILED",
                    isSuccess = false,
                    errorDetails = "${e.javaClass.simpleName}: ${e.message}"
                )
            }.onFailure { Timber.tag(TAG).d(it, "BlackBox WATCHDOG_KEEP_ALIVE_FGS_PROMOTE_FAILED record skipped") }
            isRunning = false
            isForegroundPromoted = false
            stopSelf()
            return false
        }
    }
}
