package com.drmohammed.antiporn.ota.repository

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import androidx.core.content.pm.PackageInfoCompat
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.SocketBlockClassifier
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker
import com.drmohammed.antiporn.ota.installer.OtaPackageInstaller
import com.drmohammed.antiporn.ota.installer.PreOtaVpnSafeShutdownCoordinator
import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import com.drmohammed.antiporn.ota.notification.OtaNotificationManager
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ota.receiver.OtaInstallReceiver
import com.drmohammed.antiporn.ota.remote.OtaRemoteSource
import com.drmohammed.antiporn.ota.security.OtaIntegrityVerifier
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Central orchestrator and repository for Over-The-Air (OTA) updates.
 *
 * Coordinates version checking, background streaming downloads, cryptographic verification,
 * seamless package installer submission, user notifications, and reactive UI state publication.
 */
class OtaRepository(private val appContext: Context) {

    private val repositoryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val checkMutex = Mutex()
    private val downloadMutex = Mutex()

    private val _updateState = MutableStateFlow<OtaUpdateState>(OtaUpdateState.Idle)
    val updateState: StateFlow<OtaUpdateState> = _updateState.asStateFlow()

    @Volatile
    private var lastTargetVersionName: String? = null

    @Volatile
    private var activeDownloadVersionCode: Long? = null

    @Volatile
    private var stagedInstallVersionCode: Long? = null

    @Volatile
    private var installTimeoutJob: Job? = null

    @VisibleForTesting
    @Volatile
    internal var lastFailedCheckElapsedMs: Long = -FAILED_CHECK_COOLDOWN_MS

    @VisibleForTesting
    internal var elapsedClockMs: () -> Long = {
        try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }
    }

    @VisibleForTesting
    internal fun isBackgroundCheckInCooldown(isBackground: Boolean): Boolean {
        if (!isBackground) return false
        val sinceLastFailure = elapsedClockMs() - lastFailedCheckElapsedMs
        val inCooldown = sinceLastFailure in 0 until FAILED_CHECK_COOLDOWN_MS
        if (inCooldown) {
            runCatching {
                Log.d(TAG, "Skipping background OTA check during ${FAILED_CHECK_COOLDOWN_MS}ms failure cooldown (${sinceLastFailure}ms elapsed)")
            }
        }
        return inCooldown
    }

    init {
        OtaInstallReceiver.statusListener = object : OtaInstallReceiver.Companion.InstallStatusListener {
            override fun onInstallSuccess() {
                installTimeoutJob?.cancel()
                stagedInstallVersionCode = null
                Log.i(TAG, "OTA self-update installed successfully via receiver")
            }

            override fun onPendingUserAction() {
                installTimeoutJob?.cancel()
                stagedInstallVersionCode = null
                Log.i(TAG, "OTA update requires user confirmation prompt")
                OtaNotificationManager.cancelNotification(appContext)
                _updateState.value = OtaUpdateState.Error(
                    appContext.getString(
                        R.string.ota_error_install_failed,
                        appContext.getString(R.string.ota_install_missing_intent_reason)
                    )
                )
            }

            override fun onPendingUserAction(confirmIntent: Intent?, versionName: String?) {
                installTimeoutJob?.cancel()
                if (confirmIntent != null) {
                    _updateState.value = OtaUpdateState.PendingUserAction(
                        actionIntent = confirmIntent,
                        versionName = versionName ?: lastTargetVersionName,
                        isFallbackAfterFailure = false
                    )
                }
            }

            override fun onManualInstallFallbackAvailable(
                fallbackIntent: Intent,
                versionName: String?,
                status: Int,
                message: String?
            ) {
                installTimeoutJob?.cancel()
                OtaNotificationManager.cancelNotification(appContext)
                _updateState.value = OtaUpdateState.PendingUserAction(
                    actionIntent = fallbackIntent,
                    versionName = versionName ?: lastTargetVersionName,
                    isFallbackAfterFailure = true
                )
            }

            override fun onInstallFailure(status: Int, message: String?) {
                installTimeoutJob?.cancel()
                stagedInstallVersionCode = null
                Log.e(TAG, "OTA installation failed with status $status: $message")
                OtaNotificationManager.cancelNotification(appContext)
                _updateState.value = OtaUpdateState.Error(
                    appContext.getString(R.string.ota_error_install_failed, message ?: status.toString())
                )
            }
        }
    }

    /** Checks remote server for available updates against the local application version. */
    suspend fun checkForUpdates(
        context: Context,
        isBackground: Boolean = false
    ): Result<OtaVersionInfo?> = withContext(Dispatchers.IO) {
        if (!checkMutex.tryLock()) {
            return@withContext Result.success(null)
        }
        try {
            if (isBackgroundCheckInCooldown(isBackground)) {
                return@withContext Result.success(null)
            }
            val currentState = _updateState.value
            if (downloadMutex.isLocked ||
                currentState is OtaUpdateState.Checking ||
                currentState is OtaUpdateState.Downloading ||
                currentState is OtaUpdateState.Verifying ||
                currentState is OtaUpdateState.Installing ||
                currentState is OtaUpdateState.PendingUserAction
            ) {
                return@withContext Result.success(null)
            }
            _updateState.value = OtaUpdateState.Checking
            val checkStartMs = elapsedClockMs()
            try {
                val isBeta = OtaChannelManager.isBetaEnabled(context)
                val remoteResult = if (isBeta) {
                    coroutineScope {
                        val stableDeferred = async {
                            OtaRemoteSource.fetchLatestVersion(OtaRemoteSource.DEFAULT_VERSION_URL)
                        }
                        val betaDeferred = async {
                            OtaRemoteSource.fetchLatestVersion(OtaRemoteSource.BETA_VERSION_URL)
                        }
                        selectLatestVersion(
                            stableResult = stableDeferred.await(),
                            betaResult = betaDeferred.await()
                        )
                    }
                } else {
                    OtaRemoteSource.fetchLatestVersion(OtaRemoteSource.DEFAULT_VERSION_URL)
                }
                val info = remoteResult.getOrThrow()

                val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0)
                }

                val currentVersionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
                val currentVersionName = packageInfo.versionName ?: "1.0"

                AppNetworkHealthMonitor.reportOutboundSuccess("ota_check", context)
                if (info.isNewerThan(currentVersionCode)) {
                    Log.i(TAG, "New OTA version found: ${info.versionName} (code: ${info.versionCode}) > current: $currentVersionCode")
                    logOtaEvent(context, "OTA_CHECK_AVAILABLE", true, metadata = "local=$currentVersionCode, remote=${info.versionCode}, beta=$isBeta")
                    _updateState.value = OtaUpdateState.UpdateAvailable(info)
                    Result.success(info)
                } else {
                    Log.i(TAG, "App is up to date: local code $currentVersionCode, remote code ${info.versionCode}")
                    logOtaEvent(context, "OTA_CHECK_UP_TO_DATE", true, metadata = "local=$currentVersionCode, remote=${info.versionCode}")
                    _updateState.value = OtaUpdateState.NoUpdateAvailable(currentVersionCode, currentVersionName)
                    Result.success(null)
                }
            } catch (ce: CancellationException) {
                _updateState.value = OtaUpdateState.Idle
                throw ce
            } catch (e: Exception) {
                val elapsedMs = (elapsedClockMs() - checkStartMs).coerceAtLeast(0L)
                lastFailedCheckElapsedMs = elapsedClockMs()
                val errno = SocketBlockClassifier.extractErrnoLabel(e)
                Log.e(TAG, "Failed to check for OTA updates", e)
                logOtaEvent(
                    context,
                    "OTA_CHECK_FAILED",
                    false,
                    errorDetails = e.message,
                    metadata = "errno=${errno ?: "NONE"}, elapsedMs=$elapsedMs"
                )
                AppNetworkHealthMonitor.reportOutboundFailure(context, "ota_check", e, elapsedMs, host = "r2.dev")
                _updateState.value = OtaUpdateState.Error(
                    appContext.getString(R.string.ota_error_check_failed, e.message ?: ""),
                    e
                )
                Result.failure(e)
            }
        } finally {
            checkMutex.unlock()
        }
    }

    /** Downloads, verifies, and installs the specified OTA update package. */
    suspend fun downloadAndInstall(
        context: Context,
        info: OtaVersionInfo,
        showNotification: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_updateState.value is OtaUpdateState.Installing || stagedInstallVersionCode != null) {
            Log.w(TAG, "OTA installation session already in progress. Ignoring duplicate trigger.")
            return@withContext Result.success(Unit)
        }
        if (!downloadMutex.tryLock()) {
            Log.w(TAG, "OTA download/installation is already in progress. Ignoring duplicate trigger.")
            return@withContext Result.success(Unit)
        }

        lastTargetVersionName = info.versionName
        activeDownloadVersionCode = info.versionCode
        var pendingInstallRecorded = false

        try {
            // Proactively purge obsolete APKs and transient files before starting download to prevent ENOSPC
            purgeOtaCache(context)

            val otaCacheDir = File(context.cacheDir, "ota").apply {
                if (!exists()) mkdirs()
            }
            val apkFile = File(otaCacheDir, "antiporn_update_${info.versionCode}.apk")

            Log.i(TAG, "Starting OTA package download from ${info.downloadUrl} to ${apkFile.absolutePath}")
            _updateState.value = OtaUpdateState.Downloading(0, 0L, info.fileSizeBytes)
            if (showNotification) {
                OtaNotificationManager.showProgressNotification(context, 0, info)
            }

            val downloadResult = OtaRemoteSource.downloadApk(info.downloadUrl, apkFile) { downloaded, total, percent ->
                _updateState.value = OtaUpdateState.Downloading(percent, downloaded, total)
                if (showNotification) {
                    OtaNotificationManager.showProgressNotification(context, percent, info)
                }
            }

            val downloadedFile = downloadResult.getOrThrow()

            // Verification phase
            _updateState.value = OtaUpdateState.Verifying
            Log.i(TAG, "Verifying downloaded APK integrity: ${downloadedFile.absolutePath}")

            val isVerified = OtaIntegrityVerifier.verifyApkIntegrity(context, downloadedFile, info)
            if (!isVerified) {
                if (downloadedFile.exists()) {
                    downloadedFile.delete()
                }
                val verifyError = IllegalStateException("APK integrity check failed (hash, size, or package mismatch)")
                Log.e(TAG, "Integrity verification rejected APK", verifyError)
                _updateState.value = OtaUpdateState.Error(
                    appContext.getString(R.string.ota_error_corrupted_package),
                    verifyError
                )
                if (showNotification) {
                    OtaNotificationManager.cancelNotification(context)
                }
                return@withContext Result.failure(verifyError)
            }

            // Installation phase
            _updateState.value = OtaUpdateState.Installing
            if (showNotification) {
                OtaNotificationManager.showInstallingNotification(context, info)
            }

            Log.i(TAG, "Integrity verified. Initiating package installation session...")
            OtaInstallCompletionTracker.recordPendingInstall(
                context = context,
                targetVersionCode = info.versionCode,
                targetVersionName = info.versionName,
                apkPath = downloadedFile.absolutePath,
                showResultNotifications = showNotification
            )
            pendingInstallRecorded = true
            PreOtaVpnSafeShutdownCoordinator.prepareForOtaInstall(context)
            val installResult = OtaPackageInstaller.installApk(context, downloadedFile, showNotification, info.versionName)
            if (installResult.isSuccess) {
                stagedInstallVersionCode = info.versionCode
                val sessionId = installResult.getOrNull()
                Log.i(TAG, "PackageInstaller session successfully committed (sessionId=$sessionId)")
                logOtaEvent(context, "OTA_SESSION_COMMITTED", true, metadata = "sessionId=$sessionId, targetCode=${info.versionCode}")
                startInstallTimeoutJob(showNotification)
                Result.success(Unit)
            } else {
                OtaInstallCompletionTracker.clearPendingInstall(context)
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(context, "OTA_INSTALL_COMMIT_FAILED")
                val installEx = installResult.exceptionOrNull() ?: Exception("Package installation session failed")
                Log.e(TAG, "PackageInstaller installation failed to commit", installEx)
                logOtaEvent(context, "OTA_SESSION_COMMIT_FAILED", false, errorDetails = installEx.message, metadata = "targetCode=${info.versionCode}")
                _updateState.value = OtaUpdateState.Error(
                    appContext.getString(R.string.ota_error_install_failed, installEx.message ?: ""),
                    installEx
                )
                if (showNotification) {
                    OtaNotificationManager.cancelNotification(context)
                }
                postOtaFailureNotification(
                    context = context,
                    title = context.getString(R.string.notif_ota_repo_fail_title),
                    message = context.getString(
                        R.string.notif_ota_repo_fail_msg,
                        OtaInstallCompletionTracker.formatVersionLtr(info.versionName),
                        installEx.message ?: ""
                    ),
                    dedupKey = "ota_install_failed_${info.versionCode}",
                    showNotification = showNotification
                )
                Result.failure(installEx)
            }
        } catch (ce: CancellationException) {
            if (pendingInstallRecorded && stagedInstallVersionCode == null) {
                OtaInstallCompletionTracker.clearPendingInstall(context)
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(context, "OTA_INSTALL_CANCELLED")
            }
            if (showNotification) {
                OtaNotificationManager.cancelNotification(context)
            }
            _updateState.value = OtaUpdateState.Idle
            throw ce
        } catch (e: Exception) {
            if (pendingInstallRecorded && stagedInstallVersionCode == null) {
                OtaInstallCompletionTracker.clearPendingInstall(context)
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(context, "OTA_INSTALL_EXCEPTION")
            }
            Log.e(TAG, "Unexpected error during OTA download and install", e)
            logOtaEvent(context, "OTA_DOWNLOAD_FAILED", false, errorDetails = e.message, metadata = "targetCode=${info.versionCode}")
            _updateState.value = OtaUpdateState.Error(
                appContext.getString(R.string.ota_error_unexpected, e.message ?: ""),
                e
            )
            if (showNotification) {
                OtaNotificationManager.cancelNotification(context)
            }
            if (shouldPostDownloadFailureToNotificationCenter(showNotification, e)) {
                postOtaFailureNotification(
                    context = context,
                    title = context.getString(R.string.notif_ota_repo_download_fail_title),
                    message = context.getString(
                        R.string.notif_ota_repo_download_fail_msg,
                        OtaInstallCompletionTracker.formatVersionLtr(info.versionName)
                    ),
                    dedupKey = "ota_download_failed_${info.versionCode}",
                    showNotification = showNotification
                )
            }
            Result.failure(e)
        } finally {
            activeDownloadVersionCode = null
            downloadMutex.unlock()
        }
    }

    /** Autonomous update workflow for scheduled or background triggers (Watchdog and FCM). */
    suspend fun checkForUpdatesAndAutoInstall(context: Context): Result<Unit> {
        Log.i(TAG, "Autonomous background OTA check initiated")
        val checkResult = checkForUpdates(context, isBackground = true)
        if (checkResult.isFailure) {
            val ex = checkResult.exceptionOrNull() ?: Exception("Failed to check for updates")
            return Result.failure(ex)
        }
        val info = checkResult.getOrNull()
        return if (info != null) {
            if (com.drmohammed.antiporn.banking.BankingCloakManager.isCloaked(context)) {
                Log.i(TAG, "New OTA version ${info.versionName} detected, but deferring auto-install because banking cloak is currently active")
                return Result.success(Unit)
            }
            Log.i(TAG, "New OTA version ${info.versionName} detected in background. Executing auto-install...")
            downloadAndInstall(context, info, showNotification = false)
        } else {
            Log.d(TAG, "Autonomous OTA check finished: no newer updates available")
            Result.success(Unit)
        }
    }

    /** Non-blocking trigger executing autonomous OTA check & download on the repository scope. */
    fun checkForUpdatesAndAutoInstallAsync(context: Context) {
        repositoryScope.launch {
            try {
                checkForUpdatesAndAutoInstall(context)
            } catch (e: Exception) {
                Log.e(TAG, "Error in checkForUpdatesAndAutoInstallAsync", e)
            }
        }
    }

    /** Purges OTA APK binaries and transient .tmp artifacts from the internal cache directory. */
    fun purgeOtaCache(context: Context, excludeVersionCode: Long? = null): Int {
        return OtaCachePurger.purge(context, excludeVersionCode ?: activeDownloadVersionCode ?: stagedInstallVersionCode)
    }

    private fun postOtaFailureNotification(context: Context, title: String, message: String, dedupKey: String, showNotification: Boolean) {
        try {
            AppNotificationManager.getInstance(context).postEventNotification(
                category = NotificationCategory.OTA,
                title = title,
                message = message,
                dedupKey = dedupKey,
                cooldownMs = 60 * 60 * 1000L,
                actionType = NotificationActionType.NONE,
                systemNotificationId = NotificationRegistry.EVENT_OTA_FAILED_ID,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = showNotification,
                importance = 2
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error posting OTA failure notification", e)
        }
    }

    private fun startInstallTimeoutJob(showNotification: Boolean) {
        installTimeoutJob?.cancel()
        installTimeoutJob = repositoryScope.launch {
            delay(INSTALL_SESSION_TIMEOUT_MS)
            if (_updateState.value is OtaUpdateState.Installing) {
                stagedInstallVersionCode = null
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(appContext, "OTA_INSTALL_TIMEOUT")
                if (showNotification) OtaNotificationManager.cancelNotification(appContext)
                _updateState.value = OtaUpdateState.Error(
                    appContext.getString(
                        R.string.ota_error_install_failed,
                        appContext.getString(R.string.ota_install_timeout_reason)
                    )
                )
            }
        }
    }

    private fun logOtaEvent(context: Context, action: String, isSuccess: Boolean, errorDetails: String? = null, metadata: String? = null) {
        runCatching { BlackBoxRecorder.recordOta(context, action, isSuccess, errorDetails = errorDetails, metadata = metadata) }
            .onFailure { Log.w(TAG, "Failed recording OTA blackbox event", it) }
    }

    companion object {
        private const val TAG = "AntiPorn_OtaRepo"
        private const val INSTALL_SESSION_TIMEOUT_MS = 3 * 60 * 1000L
        private const val FAILED_CHECK_COOLDOWN_MS = 10_000L

        @Volatile
        private var instance: OtaRepository? = null

        /** Selects newest version across Stable/Beta, preferring Stable on equal codes. */
        internal fun selectLatestVersion(stableResult: Result<OtaVersionInfo>, betaResult: Result<OtaVersionInfo>): Result<OtaVersionInfo> {
            val stable = stableResult.getOrNull()
            val beta = betaResult.getOrNull()
            return when {
                stable != null && beta != null -> if (beta.versionCode > stable.versionCode) Result.success(beta) else Result.success(stable)
                beta != null -> Result.success(beta)
                stable != null -> Result.success(stable)
                else -> betaResult
            }
        }

        internal fun shouldPostDownloadFailureToNotificationCenter(
            showNotification: Boolean,
            error: Throwable
        ): Boolean {
            if (showNotification) return true
            return error !is java.io.IOException
        }

        /** Returns thread-safe singleton instance of [OtaRepository]. */
        fun getInstance(context: Context): OtaRepository =
            instance ?: synchronized(this) { instance ?: OtaRepository(context.applicationContext).also { instance = it } }
    }
}
