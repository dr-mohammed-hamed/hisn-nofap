package com.drmohammed.antiporn.ota.installer

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.content.pm.PackageInfoCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ota.notification.OtaNotificationManager
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Tracks in-flight OTA self-updates across process restarts and reconciles completion
 * idempotently across [com.drmohammed.antiporn.ota.receiver.OtaInstallReceiver],
 * `ACTION_MY_PACKAGE_REPLACED`, and application cold start.
 */
object OtaInstallCompletionTracker {

    private const val TAG = "AntiPorn_OtaComplete"
    private const val PREFS_NAME = "hisn_ota_install_state"
    private const val KEY_PENDING_TARGET_CODE = "pending_target_version_code"
    private const val KEY_PENDING_TARGET_NAME = "pending_target_version_name"
    private const val KEY_PENDING_APK_PATH = "pending_apk_path"
    private const val KEY_PENDING_SHOW_NOTIF = "pending_show_result_notifications"
    private const val KEY_LAST_COMPLETED_CODE = "last_completed_version_code"
    private const val KEY_PENDING_VPN_RESTORE_AFTER_OTA = "pending_vpn_restore_after_ota"
    private const val KEY_PRE_OTA_HAD_ALWAYS_ON = "pre_ota_had_always_on"
    private const val KEY_PRE_OTA_PAUSED_AT_MS = "pre_ota_paused_at_ms"

    data class PreOtaVpnState(
        val pendingRestore: Boolean,
        val hadAlwaysOn: Boolean,
        val pausedAtMs: Long
    )

    const val SOURCE_INSTALL_RECEIVER = "INSTALL_RECEIVER"
    const val SOURCE_MY_PACKAGE_REPLACED = "MY_PACKAGE_REPLACED"
    const val SOURCE_APP_STARTUP = "APP_STARTUP"

    private val lock = Any()
    private val completionMutex = Mutex()

    @VisibleForTesting
    @Volatile
    internal var installedVersionProviderForTesting: ((Context) -> Pair<Long, String>)? = null

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Wraps a version string with Unicode Left-to-Right Isolate (LRI ... PDI) so
     * prerelease versions like "1.99.6-beta.1" render properly inside Arabic RTL sentences.
     */
    fun formatVersionLtr(version: String): String {
        val trimmed = version.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("\u2066") && trimmed.endsWith("\u2069")) return trimmed
        return "\u2066$trimmed\u2069"
    }

    /**
     * Persists metadata for a committed PackageInstaller session before Android
     * potentially terminates the process during self-update.
     */
    fun recordPendingInstall(
        context: Context,
        targetVersionCode: Long,
        targetVersionName: String,
        apkPath: String?,
        showResultNotifications: Boolean
    ) {
        synchronized(lock) {
            prefs(context).edit()
                .putLong(KEY_PENDING_TARGET_CODE, targetVersionCode)
                .putString(KEY_PENDING_TARGET_NAME, targetVersionName)
                .putString(KEY_PENDING_APK_PATH, apkPath)
                .putBoolean(KEY_PENDING_SHOW_NOTIF, showResultNotifications)
                .commit()
        }
        Timber.tag(TAG).i(
            "Recorded pending OTA install: targetCode=%d, targetName=%s",
            targetVersionCode,
            targetVersionName
        )
    }

    /** Clears pending OTA install state after a terminal (non-fallback) installation failure. */
    fun clearPendingInstall(context: Context) {
        synchronized(lock) {
            prefs(context).edit()
                .remove(KEY_PENDING_TARGET_CODE)
                .remove(KEY_PENDING_TARGET_NAME)
                .remove(KEY_PENDING_APK_PATH)
                .remove(KEY_PENDING_SHOW_NOTIF)
                .commit()
        }
    }

    /** Returns `true` when an OTA install session is currently recorded as pending. */
    fun hasPendingInstall(context: Context): Boolean = synchronized(lock) {
        prefs(context).getLong(KEY_PENDING_TARGET_CODE, -1L) > 0L
    }

    /** Persists pre-OTA VPN shutdown state so VPN & Always-On can be restored after update. */
    fun savePreOtaVpnState(
        context: Context,
        pendingRestore: Boolean,
        hadAlwaysOn: Boolean,
        pausedAtMs: Long
    ) {
        synchronized(lock) {
            prefs(context).edit()
                .putBoolean(KEY_PENDING_VPN_RESTORE_AFTER_OTA, pendingRestore)
                .putBoolean(KEY_PRE_OTA_HAD_ALWAYS_ON, hadAlwaysOn)
                .putLong(KEY_PRE_OTA_PAUSED_AT_MS, pausedAtMs)
                .commit()
        }
    }

    /** Reads the persisted pre-OTA VPN shutdown state. */
    fun getPreOtaVpnState(context: Context): PreOtaVpnState = synchronized(lock) {
        val sharedPrefs = prefs(context)
        PreOtaVpnState(
            pendingRestore = sharedPrefs.getBoolean(KEY_PENDING_VPN_RESTORE_AFTER_OTA, false),
            hadAlwaysOn = sharedPrefs.getBoolean(KEY_PRE_OTA_HAD_ALWAYS_ON, false),
            pausedAtMs = sharedPrefs.getLong(KEY_PRE_OTA_PAUSED_AT_MS, 0L)
        )
    }

    /** Clears persisted pre-OTA VPN shutdown state after restoration has been triggered. */
    fun clearPreOtaVpnState(context: Context) {
        synchronized(lock) {
            prefs(context).edit()
                .putBoolean(KEY_PENDING_VPN_RESTORE_AFTER_OTA, false)
                .remove(KEY_PRE_OTA_HAD_ALWAYS_ON)
                .remove(KEY_PRE_OTA_PAUSED_AT_MS)
                .commit()
        }
    }

    /**
     * Pure eligibility check for whether a completion event should be emitted.
     * Exposed as `internal` for deterministic JVM unit testing.
     */
    internal fun shouldEmitCompletion(
        source: String,
        installedVersionCode: Long,
        pendingTargetCode: Long,
        lastCompletedCode: Long
    ): Boolean {
        if (installedVersionCode <= 0L) return false
        if (lastCompletedCode >= installedVersionCode) return false
        return when (source) {
            SOURCE_INSTALL_RECEIVER -> true
            else -> pendingTargetCode > 0L && installedVersionCode >= pendingTargetCode
        }
    }

    /**
     * Builds the list of stale failure notification dedup keys to dismiss upon update success.
     */
    internal fun staleFailureDedupKeys(
        installedVersionCode: Long,
        pendingTargetCode: Long
    ): List<String> {
        val codes = linkedSetOf(installedVersionCode).apply {
            if (pendingTargetCode > 0L) add(pendingTargetCode)
        }
        val keys = mutableListOf<String>()
        for (code in codes) {
            keys.add("ota_download_failed_$code")
            keys.add("ota_install_failed_$code")
        }
        for (status in 1..7) {
            keys.add("ota_install_status_fail_$status")
        }
        return keys
    }

    /**
     * Reconciles OTA self-update completion idempotently.
     *
     * @return `true` if completion was recorded in this call; `false` if already handled
     *         or if no matching pending OTA install existed.
     */
    suspend fun markInstallCompletedIfNeeded(
        context: Context,
        source: String,
        apkPathOverride: String? = null,
        showSystemNotificationOverride: Boolean? = null
    ): Boolean = completionMutex.withLock {
        val appContext = context.applicationContext
        val (installedCode, installedName) = readInstalledVersion(appContext)

        val pendingTargetCode: Long
        val apkPathToDelete: String?
        val shouldShowSystemNotif: Boolean

        synchronized(lock) {
            val sharedPrefs = prefs(appContext)
            pendingTargetCode = sharedPrefs.getLong(KEY_PENDING_TARGET_CODE, -1L)
            val lastCompletedCode = sharedPrefs.getLong(KEY_LAST_COMPLETED_CODE, -1L)

            if (!shouldEmitCompletion(source, installedCode, pendingTargetCode, lastCompletedCode)) {
                return@withLock false
            }

            apkPathToDelete = apkPathOverride ?: sharedPrefs.getString(KEY_PENDING_APK_PATH, null)
            shouldShowSystemNotif = showSystemNotificationOverride
                ?: sharedPrefs.getBoolean(KEY_PENDING_SHOW_NOTIF, false)
        }

        Timber.tag(TAG).i(
            "OTA self-update completion reconciled via %s (version=%s, code=%d)",
            source,
            installedName,
            installedCode
        )

        OtaNotificationManager.cancelNotification(appContext)
        OtaNotificationManager.cancelActionRequiredNotification(appContext)
        OtaInteractiveFallbackHelper.deleteStagedApkQuietly(apkPathToDelete)

        AppNetworkHealthMonitor.recordOtaInstallBootMarker(appContext)

        runCatching {
            BlackBoxRecorder.recordOta(
                context = appContext,
                actionName = "INSTALL_SUCCESS",
                isSuccess = true,
                metadata = "version=$installedName, code=$installedCode, source=$source"
            )
        }.onFailure { Timber.tag(TAG).w(it, "Failed recording OTA INSTALL_SUCCESS blackbox event") }

        val formattedVersion = formatVersionLtr(installedName)
        if (shouldShowSystemNotif) {
            OtaNotificationManager.showSuccessNotification(appContext, formattedVersion)
        }

        var dbPersistenceSucceeded = false
        try {
            val appNotifManager = AppNotificationManager.getInstance(appContext)
            appNotifManager.cancelSystemNotification(NotificationRegistry.EVENT_OTA_FAILED_ID)
            appNotifManager.dismissNotificationsByDedupKeysAndAwait(
                staleFailureDedupKeys(installedCode, pendingTargetCode)
            )
            val localizedCtx = appContext.withAppLocale()
            appNotifManager.postEventNotificationAndAwait(
                category = NotificationCategory.OTA,
                title = localizedCtx.getString(R.string.notif_ota_success_title),
                message = localizedCtx.getString(R.string.notif_ota_success_msg, formattedVersion),
                dedupKey = "ota_success_$installedName",
                cooldownMs = 24 * 60 * 60 * 1000L,
                actionType = NotificationActionType.NONE,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = false,
                importance = 1
            )
            dbPersistenceSucceeded = true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error posting OTA success notification or clearing stale failures")
        }

        if (dbPersistenceSucceeded) {
            synchronized(lock) {
                prefs(appContext).edit()
                    .putLong(KEY_LAST_COMPLETED_CODE, installedCode)
                    .remove(KEY_PENDING_TARGET_CODE)
                    .remove(KEY_PENDING_TARGET_NAME)
                    .remove(KEY_PENDING_APK_PATH)
                    .remove(KEY_PENDING_SHOW_NOTIF)
                    .commit()
            }
        }

        // Restore any VPN / Always-On pause immediately once the new build is verified installed
        // (strictly idempotent; clears pending_vpn_restore_after_ota before re-arming protection).
        runCatching {
            PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(
                appContext,
                "OTA_COMPLETE_$source"
            )
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed restoring VPN after OTA completion (source=%s)", source)
        }

        return@withLock dbPersistenceSucceeded
    }

    private fun readInstalledVersion(context: Context): Pair<Long, String> {
        installedVersionProviderForTesting?.let { return it(context) }
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = PackageInfoCompat.getLongVersionCode(packageInfo)
            val name = packageInfo.versionName ?: "1.0"
            Pair(code, name)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading installed version; defaulting to 0 / 1.0")
            Pair(0L, "1.0")
        }
    }
}
