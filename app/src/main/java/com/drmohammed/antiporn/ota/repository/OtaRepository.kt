package com.drmohammed.antiporn.ota.repository

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import timber.log.Timber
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
    private var lastTargetVersionInfo: OtaVersionInfo? = null

    @Volatile
    private var activeDownloadVersionCode: Long? = null

    private val _hasCachedApkForTarget = MutableStateFlow(false)
    val hasCachedApkForTarget: StateFlow<Boolean> = _hasCachedApkForTarget.asStateFlow()

    private val _hasTempDownloadForTarget = MutableStateFlow(false)
    val hasTempDownloadForTarget: StateFlow<Boolean> = _hasTempDownloadForTarget.asStateFlow()

    fun getLastTargetVersionInfo(): OtaVersionInfo? = lastTargetVersionInfo

    private fun persistLastTargetVersionInfo(context: Context, info: OtaVersionInfo?) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_OTA_STATE, Context.MODE_PRIVATE)
            if (info == null) {
                prefs.edit().remove(KEY_LAST_TARGET_INFO_JSON).apply()
            } else {
                prefs.edit().putString(KEY_LAST_TARGET_INFO_JSON, info.toJson(indentSpaces = 0)).apply()
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed persisting last target OTA version info")
        }
    }

    private fun refreshCachedArtifactFlags(context: Context, info: OtaVersionInfo? = lastTargetVersionInfo) {
        if (info == null) {
            _hasCachedApkForTarget.value = false
            _hasTempDownloadForTarget.value = false
            return
        }
        val apkFile = getCachedApkFile(context, info.versionCode)
        val tempFile = File(apkFile.parentFile, "${apkFile.name}.tmp")
        val quarantined = OtaVerificationFailureStore.isQuarantined(context, info.versionCode, info.sha256ApkHash)
        _hasCachedApkForTarget.value = !quarantined && apkFile.exists() && apkFile.length() > 0L
        _hasTempDownloadForTarget.value = tempFile.exists() && tempFile.length() > 0L
    }

    /**
     * Returns the expected local cache path for the given OTA [versionCode].
     */
    fun getCachedApkFile(context: Context, versionCode: Long): File =
        File(File(context.cacheDir, "ota"), "antiporn_update_${versionCode}.apk")

    /**
     * Checks whether a valid cached APK already exists on disk for [info].
     * Never records failure telemetry during opportunistic cache checks.
     */
    fun findValidCachedApk(context: Context, info: OtaVersionInfo): File? {
        val candidate = getCachedApkFile(context, info.versionCode)
        if (!candidate.exists() || candidate.length() <= 0L) return null
        val check = OtaIntegrityVerifier.verifyApkIntegrityDetailed(
            context = context,
            apkFile = candidate,
            info = info,
            recordFailureEvent = false
        )
        return if (check.isValid) candidate else null
    }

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
                Timber.tag(TAG).d("Skipping background OTA check during %dms failure cooldown (%dms elapsed)", FAILED_CHECK_COOLDOWN_MS, sinceLastFailure)
            }
        }
        return inCooldown
    }

    init {
        repositoryScope.launch {
            runCatching {
                val prefs = appContext.getSharedPreferences(PREFS_OTA_STATE, Context.MODE_PRIVATE)
                val raw = prefs.getString(KEY_LAST_TARGET_INFO_JSON, null)
                if (!raw.isNullOrBlank()) {
                    val info = OtaVersionInfo.fromJson(raw)
                    val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        appContext.packageManager.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        appContext.packageManager.getPackageInfo(appContext.packageName, 0)
                    }
                    val currentVersionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
                    if (info.isNewerThan(currentVersionCode)) {
                        if (lastTargetVersionInfo == null) {
                            lastTargetVersionInfo = info
                            lastTargetVersionName = info.versionName
                        }
                        refreshCachedArtifactFlags(appContext, info)
                        if (_updateState.value is OtaUpdateState.Idle) {
                            val cached = findValidCachedApk(appContext, info)
                            if (cached != null) {
                                _updateState.value = OtaUpdateState.ReadyToInstall(cached, info)
                            }
                        }
                    } else {
                        persistLastTargetVersionInfo(appContext, null)
                        refreshCachedArtifactFlags(appContext, null)
                    }
                }
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed hydrating cached OTA target version info")
            }
        }
        OtaInstallReceiver.statusListener = object : OtaInstallReceiver.Companion.InstallStatusListener {
            override fun onInstallSuccess() {
                installTimeoutJob?.cancel()
                stagedInstallVersionCode = null
                lastTargetVersionInfo = null
                persistLastTargetVersionInfo(appContext, null)
                refreshCachedArtifactFlags(appContext, null)
                Timber.tag(TAG).i("OTA self-update installed successfully via receiver")
            }

            override fun onPendingUserAction() {
                installTimeoutJob?.cancel()
                stagedInstallVersionCode = null
                Timber.tag(TAG).i("OTA update requires user confirmation prompt")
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
                stagedInstallVersionCode = null
                if (confirmIntent != null) {
                    _updateState.value = OtaUpdateState.PendingUserAction(
                        actionIntent = confirmIntent,
                        versionName = versionName ?: lastTargetVersionName,
                        isFallbackAfterFailure = false
                    )
                } else {
                    onPendingUserAction()
                }
            }

            override fun onManualInstallFallbackAvailable(
                fallbackIntent: Intent,
                versionName: String?,
                status: Int,
                message: String?
            ) {
                installTimeoutJob?.cancel()
                stagedInstallVersionCode = null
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
                Timber.tag(TAG).e("OTA installation failed with status %d: %s", status, message)
                OtaNotificationManager.cancelNotification(appContext)
                repositoryScope.launch {
                    refreshCachedArtifactFlags(appContext)
                }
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
                if (downloadMutex.isLocked || stagedInstallVersionCode != null) {
                    return@withContext Result.success(info.takeIf { it.isNewerThan(currentVersionCode) })
                }
                if (info.isNewerThan(currentVersionCode)) {
                    lastTargetVersionInfo = info
                    lastTargetVersionName = info.versionName
                    persistLastTargetVersionInfo(context, info)
                    Timber.tag(TAG).i("New OTA version found: %s (code: %d) > current: %d", info.versionName, info.versionCode, currentVersionCode)
                    logOtaEvent(context, "OTA_CHECK_AVAILABLE", true, metadata = "local=$currentVersionCode, remote=${info.versionCode}, beta=$isBeta")
                    val cachedValidApk = findValidCachedApk(context, info)
                    refreshCachedArtifactFlags(context, info)
                    if (cachedValidApk != null) {
                        Timber.tag(TAG).i("Reusing valid cached OTA APK for versionCode=%d", info.versionCode)
                        _updateState.value = OtaUpdateState.ReadyToInstall(cachedValidApk, info)
                    } else {
                        _updateState.value = OtaUpdateState.UpdateAvailable(info)
                    }
                    Result.success(info)
                } else {
                    lastTargetVersionInfo = null
                    persistLastTargetVersionInfo(context, null)
                    refreshCachedArtifactFlags(context, null)
                    Timber.tag(TAG).i("App is up to date: local code %d, remote code %d", currentVersionCode, info.versionCode)
                    logOtaEvent(context, "OTA_CHECK_UP_TO_DATE", true, metadata = "local=$currentVersionCode, remote=${info.versionCode}")
                    _updateState.value = OtaUpdateState.NoUpdateAvailable(currentVersionCode, currentVersionName)
                    Result.success(null)
                }
            } catch (ce: CancellationException) {
                if (!downloadMutex.isLocked && stagedInstallVersionCode == null) {
                    _updateState.value = OtaUpdateState.Idle
                }
                throw ce
            } catch (e: Exception) {
                val elapsedMs = (elapsedClockMs() - checkStartMs).coerceAtLeast(0L)
                lastFailedCheckElapsedMs = elapsedClockMs()
                val errno = SocketBlockClassifier.extractErrnoLabel(e)
                Timber.tag(TAG).e(e, "Failed to check for OTA updates")
                logOtaEvent(
                    context,
                    "OTA_CHECK_FAILED",
                    false,
                    errorDetails = e.message,
                    metadata = "errno=${errno ?: "NONE"}, elapsedMs=$elapsedMs"
                )
                AppNetworkHealthMonitor.reportOutboundFailure(context, "ota_check", e, elapsedMs, host = "r2.dev")
                refreshCachedArtifactFlags(context)
                if (!downloadMutex.isLocked && stagedInstallVersionCode == null) {
                    _updateState.value = OtaUpdateState.Error(
                        appContext.getString(R.string.ota_error_check_failed, e.message ?: ""),
                        e
                    )
                }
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
        showNotification: Boolean = true,
        forceRedownload: Boolean = false
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_updateState.value is OtaUpdateState.Installing || stagedInstallVersionCode != null) {
            Timber.tag(TAG).w("OTA installation session already in progress. Ignoring duplicate trigger.")
            return@withContext Result.success(Unit)
        }
        if (checkMutex.isLocked) {
            Timber.tag(TAG).w("OTA update check already in progress. Deferring download trigger.")
            return@withContext Result.success(Unit)
        }
        if (!downloadMutex.tryLock()) {
            Timber.tag(TAG).w("OTA download/installation is already in progress. Ignoring duplicate trigger.")
            return@withContext Result.success(Unit)
        }

        lastTargetVersionName = info.versionName
        lastTargetVersionInfo = info
        persistLastTargetVersionInfo(context, info)
        activeDownloadVersionCode = info.versionCode
        var pendingInstallRecorded = false

        try {
            val otaCacheDir = File(context.cacheDir, "ota").apply {
                if (!exists()) mkdirs()
            }
            val apkFile = File(otaCacheDir, "antiporn_update_${info.versionCode}.apk")
            val tempFile = File(otaCacheDir, "${apkFile.name}.tmp")

            if (forceRedownload) {
                OtaVerificationFailureStore.clear(context)
                if (apkFile.exists()) apkFile.delete()
                if (tempFile.exists()) tempFile.delete()
                OtaCachePurger.purge(context, excludeVersionCode = null)
            } else {
                // Purge only obsolete versions, keeping this target version's APK and .tmp resume file
                purgeOtaCache(context, excludeVersionCode = info.versionCode)
                if (showNotification) {
                    // Clear prior quarantine when user explicitly initiates an action
                    OtaVerificationFailureStore.clear(context)
                }
            }

            val cachedValidApk = if (!forceRedownload) {
                val cachedCheck = if (apkFile.exists() && apkFile.length() > 0L) {
                    OtaIntegrityVerifier.verifyApkIntegrityDetailed(
                        context = context,
                        apkFile = apkFile,
                        info = info,
                        recordFailureEvent = false
                    )
                } else {
                    null
                }
                if (cachedCheck?.isValid == true) apkFile else {
                    if (cachedCheck?.shouldDeleteFile == true && apkFile.exists()) {
                        apkFile.delete()
                    }
                    null
                }
            } else {
                null
            }

            val verifiedFile = if (cachedValidApk != null) {
                Timber.tag(TAG).i("Skipping download; reusing verified cached APK: %s", cachedValidApk.absolutePath)
                cachedValidApk
            } else {
                Timber.tag(TAG).i("Starting OTA package download from %s to %s", info.downloadUrl, apkFile.absolutePath)
                _updateState.value = OtaUpdateState.Downloading(0, 0L, info.fileSizeBytes)
                if (showNotification) {
                    OtaNotificationManager.showProgressNotification(context, 0, info)
                }

                val downloadResult = OtaRemoteSource.downloadApk(
                    downloadUrl = info.downloadUrl,
                    destinationFile = apkFile,
                    forceRestart = forceRedownload
                ) { downloaded, total, percent ->
                    _updateState.value = OtaUpdateState.Downloading(percent, downloaded, total)
                    if (showNotification) {
                        OtaNotificationManager.showProgressNotification(context, percent, info)
                    }
                }

                val downloadedFile = downloadResult.getOrThrow()

                // Verification phase
                _updateState.value = OtaUpdateState.Verifying
                Timber.tag(TAG).i("Verifying downloaded APK integrity: %s", downloadedFile.absolutePath)

                val verifyOutcome = OtaIntegrityVerifier.verifyApkIntegrityDetailed(context, downloadedFile, info)
                if (!verifyOutcome.isValid) {
                    if (verifyOutcome.shouldDeleteFile && downloadedFile.exists()) {
                        downloadedFile.delete()
                    }
                    if (verifyOutcome.isTerminalFailure) {
                        OtaVerificationFailureStore.recordFailure(
                            context = context,
                            versionCode = info.versionCode,
                            expectedSha256 = info.sha256ApkHash,
                            reason = verifyOutcome.failureCode ?: "VERIFY_FAILED"
                        )
                    }
                    refreshCachedArtifactFlags(context, info)
                    val reasonLabel = verifyOutcome.failureCode ?: "VERIFY_FAILED"
                    val verifyError = IllegalStateException("APK integrity check failed ($reasonLabel)")
                    Timber.tag(TAG).e(verifyError, "Integrity verification rejected APK: %s (%s)", reasonLabel, verifyOutcome.detail)
                    _updateState.value = OtaUpdateState.Error(
                        appContext.getString(R.string.ota_error_verify_failed_reason, reasonLabel),
                        verifyError
                    )
                    if (showNotification) {
                        OtaNotificationManager.cancelNotification(context)
                    }
                    return@withContext Result.failure(verifyError)
                }
                OtaVerificationFailureStore.clear(context)
                refreshCachedArtifactFlags(context, info)
                downloadedFile
            }

            // Installation phase
            _updateState.value = OtaUpdateState.Installing
            if (showNotification) {
                OtaNotificationManager.showInstallingNotification(context, info)
            }

            Timber.tag(TAG).i("Integrity verified. Initiating package installation session...")
            OtaInstallCompletionTracker.recordPendingInstall(
                context = context,
                targetVersionCode = info.versionCode,
                targetVersionName = info.versionName,
                apkPath = verifiedFile.absolutePath,
                showResultNotifications = showNotification
            )
            pendingInstallRecorded = true
            PreOtaVpnSafeShutdownCoordinator.prepareForOtaInstall(context)
            // Arm stagedInstallVersionCode and timeout BEFORE commit to prevent fast receiver callbacks from racing.
            stagedInstallVersionCode = info.versionCode
            startInstallTimeoutJob(showNotification)
            val installResult = OtaPackageInstaller.installApk(context, verifiedFile, showNotification, info.versionName)
            if (installResult.isSuccess) {
                val sessionId = installResult.getOrNull()
                Timber.tag(TAG).i("PackageInstaller session successfully committed (sessionId=%s)", sessionId)
                logOtaEvent(context, "OTA_SESSION_COMMITTED", true, metadata = "sessionId=$sessionId, targetCode=${info.versionCode}")
                Result.success(Unit)
            } else {
                stagedInstallVersionCode = null
                installTimeoutJob?.cancel()
                OtaInstallCompletionTracker.clearPendingInstall(context)
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(context, "OTA_INSTALL_COMMIT_FAILED")
                refreshCachedArtifactFlags(context, info)
                val installEx = installResult.exceptionOrNull() ?: Exception("Package installation session failed")
                Timber.tag(TAG).e(installEx, "PackageInstaller installation failed to commit")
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
            if (pendingInstallRecorded) {
                stagedInstallVersionCode = null
                installTimeoutJob?.cancel()
                OtaInstallCompletionTracker.clearPendingInstall(context)
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(context, "OTA_INSTALL_CANCELLED")
            }
            refreshCachedArtifactFlags(context, info)
            if (showNotification) {
                OtaNotificationManager.cancelNotification(context)
            }
            _updateState.value = OtaUpdateState.Idle
            throw ce
        } catch (e: Exception) {
            if (pendingInstallRecorded) {
                stagedInstallVersionCode = null
                installTimeoutJob?.cancel()
                OtaInstallCompletionTracker.clearPendingInstall(context)
                PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(context, "OTA_INSTALL_EXCEPTION")
            }
            refreshCachedArtifactFlags(context, info)
            Timber.tag(TAG).e(e, "Unexpected error during OTA download and install")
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
        Timber.tag(TAG).i("Autonomous background OTA check initiated")
        val checkResult = checkForUpdates(context, isBackground = true)
        if (checkResult.isFailure) {
            val ex = checkResult.exceptionOrNull() ?: Exception("Failed to check for updates")
            return Result.failure(ex)
        }
        val info = checkResult.getOrNull()
        return if (info != null) {
            if (com.drmohammed.antiporn.banking.BankingCloakManager.isCloaked(context)) {
                Timber.tag(TAG).i("New OTA version %s detected, but deferring auto-install because banking cloak is currently active", info.versionName)
                return Result.success(Unit)
            }
            if (OtaVerificationFailureStore.isQuarantined(context, info.versionCode, info.sha256ApkHash)) {
                val failure = OtaVerificationFailureStore.getFailure(context)
                Timber.tag(TAG).i(
                    "Skipping background OTA auto-install for versionCode=%d during 12h verification failure quarantine (reason=%s)",
                    info.versionCode,
                    failure?.reason
                )
                return Result.success(Unit)
            }
            Timber.tag(TAG).i("New OTA version %s detected in background. Executing auto-install...", info.versionName)
            downloadAndInstall(context, info, showNotification = false)
        } else {
            Timber.tag(TAG).d("Autonomous OTA check finished: no newer updates available")
            Result.success(Unit)
        }
    }

    /** Non-blocking trigger executing autonomous OTA check & download on the repository scope. */
    fun checkForUpdatesAndAutoInstallAsync(context: Context) {
        repositoryScope.launch {
            try {
                checkForUpdatesAndAutoInstall(context)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error in checkForUpdatesAndAutoInstallAsync")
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
            Timber.tag(TAG).e(e, "Error posting OTA failure notification")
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
            .onFailure { Timber.tag(TAG).w(it, "Failed recording OTA blackbox event") }
    }

    companion object {
        private const val TAG = "AntiPorn_OtaRepo"
        private const val PREFS_OTA_STATE = "hisn_ota_install_state"
        private const val KEY_LAST_TARGET_INFO_JSON = "last_target_version_info_json"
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
