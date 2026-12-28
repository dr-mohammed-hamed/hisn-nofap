package com.drmohammed.antiporn.ai.service

import android.app.Notification
import android.app.NotificationChannel
import com.drmohammed.antiporn.notification.manager.NotificationPrivacyHelper
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import timber.log.Timber
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.banking.BankingShortcutHelper
import com.drmohammed.antiporn.core.locale.withAppLocale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Clean Foreground Service coordinating screen capture and AI modesty/nudity detection.
 * Delegates capture mechanics to [ScreenFrameStreamManager] and AI inference to [AiInferenceCoordinator].
 */
class ScreenAiProjectionService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var lastConsumedProjectionToken: IBinder? = null

    private lateinit var streamManager: ScreenFrameStreamManager
    private lateinit var inferenceCoordinator: AiInferenceCoordinator
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isCoordinatorInitialized: Boolean = false
    private var pendingStartAfterInit: Boolean = false

    companion object {
        private const val TAG = "ScreenAiProjectionSvc"
        private const val EXTRA_MEDIA_PROJECTION_TOKEN = "android.media.projection.extra.EXTRA_MEDIA_PROJECTION"
        private const val CHANNEL_ID = NotificationRegistry.CHANNEL_ID_AI
        private const val NOTIFICATION_ID = NotificationRegistry.FGS_AI_PROJECTION_ID

        const val ACTION_START = "com.drmohammed.antiporn.ai.action.START"
        const val ACTION_STOP = "com.drmohammed.antiporn.ai.action.STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"

        enum class ProjectionState {
            IDLE,
            ACTIVE,
            STOPPED_BY_USER,
            STOPPED_NEEDS_CONSENT,
            ERROR
        }

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var projectionState: ProjectionState = ProjectionState.IDLE
            private set

        private val _projectionStateFlow = MutableStateFlow(ProjectionState.IDLE)
        val projectionStateFlow: StateFlow<ProjectionState> = _projectionStateFlow.asStateFlow()

        private fun updateProjectionState(state: ProjectionState) {
            projectionState = state
            _projectionStateFlow.value = state
        }

        private val _isRunningFlow = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunningFlow.asStateFlow()

        private fun updateRunningState(running: Boolean) {
            isRunning = running
            _isRunningFlow.value = running
            // Least-privilege capabilities depend on this flag; revoke/restore immediately.
            com.drmohammed.antiporn.accessibility.HisnAccessibilityService.instance?.refreshCapabilities()
        }

        @Volatile
        var isStopping: Boolean = false
            private set

        data class LastDetection(val label: String = "", val confidence: Float = 0f)

        @Volatile
        var lastDetection: LastDetection = LastDetection()
            private set

        @Volatile
        var lastDetectedLabel: String = ""
            private set

        @Volatile
        var lastConfidence: Float = 0f
            private set

        @Volatile
        var currentFps: Float = 0f
            internal set

        @Volatile
        var modelName: String = "Halalify v2"
            private set

        @Volatile
        var initError: String = ""
            internal set
    }

    override fun onCreate() {
        super.onCreate()
        initError = ""
        Timber.tag(TAG).i("ScreenAiProjectionService onCreate")

        streamManager = ScreenFrameStreamManager(
            context = applicationContext,
            onFrameAcquired = { image, width, height ->
                currentFps = streamManager.currentFps
                inferenceCoordinator.processFrame(image, width, height)
            },
            onStaticFrameDetected = {
                currentFps = streamManager.currentFps
                inferenceCoordinator.onStaticScreen()
            },
            onHardSceneCutDetected = {
                inferenceCoordinator.onHardSceneCut()
            },
            onSceneChangeRatio = { ratio ->
                inferenceCoordinator.setGeneralChangeRatio(ratio)
            },
            onDisplayMetadataChanged = { displayId, rotation ->
                inferenceCoordinator.onDisplayMetadataChanged(displayId, rotation)
            }
        )

        initializeInferenceCoordinator()
        createNotificationChannel()
    }

    private fun initializeInferenceCoordinator() {
        isCoordinatorInitialized = false
        pendingStartAfterInit = false
        val coordinator = AiInferenceCoordinator(
            context = applicationContext,
            mainHandler = mainHandler,
            onDetectionUpdated = { label, confidence ->
                lastDetection = LastDetection(label, confidence)
                lastDetectedLabel = label
                lastConfidence = confidence
            }
        )
        coordinator.onOverlayMasksDrawn = { masks -> streamManager.setVisibleMasks(masks) }
        inferenceCoordinator = coordinator
        coordinator.initialize { success ->
            if (inferenceCoordinator !== coordinator) return@initialize
            initError = coordinator.initError
            if (success) {
                isCoordinatorInitialized = true
                if (pendingStartAfterInit && isRunning && !isStopping) {
                    pendingStartAfterInit = false
                    val mp = mediaProjection
                    if (mp != null) {
                        coordinator.start()
                        streamManager.start(mp)
                    }
                }
            } else if (isRunning) {
                pendingStartAfterInit = false
                val errorMsg = initError.ifBlank { "AI detectors failed to initialize" }
                Timber.tag(TAG).e("Async detector initialization failed while service is running: %s", errorMsg)
                mainHandler.post {
                    Toast.makeText(applicationContext, errorMsg, Toast.LENGTH_LONG).show()
                    if (isRunning && inferenceCoordinator === coordinator) {
                        handleStopAction(ProjectionState.ERROR)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null) {
            Timber.tag(TAG).w("onStartCommand received null intent/action; satisfying FGS contract and stopping cleanly")
            if (!isRunning) {
                stopSafelyWithFgsContract()
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_STOP) {
            handleStopAction()
            return START_NOT_STICKY
        }

        if (action == ACTION_START) {
            handleStartAction(intent)
        } else {
            Timber.tag(TAG).w("onStartCommand received unknown action=%s; stopping cleanly", action)
            if (!isRunning) {
                stopSafelyWithFgsContract()
            }
        }

        return START_NOT_STICKY
    }

    private fun handleStartAction(intent: Intent) {
        if (isRunning) {
            Timber.tag(TAG).w("Duplicate/reentrant ACTION_START ignored; already running")
            return
        }

        if (isStopping) {
            Timber.tag(TAG).i("ACTION_START received while stopping; resetting state and re-initializing inference coordinator")
            isStopping = false
            initError = ""
            initializeInferenceCoordinator()
        }

        if (initError.isNotEmpty()) {
            Timber.tag(TAG).e("Refusing START: detectors not ready: %s", initError)
            mainHandler.post {
                Toast.makeText(applicationContext, initError, Toast.LENGTH_LONG).show()
            }
            stopSafelyWithFgsContract(ProjectionState.ERROR)
            return
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode == android.app.Activity.RESULT_OK && resultData != null) {
            val projectionToken: IBinder? = try {
                resultData.extras?.getBinder(EXTRA_MEDIA_PROJECTION_TOKEN)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Unable to inspect MediaProjection binder token")
                null
            }
            if (projectionToken != null && projectionToken == lastConsumedProjectionToken) {
                Timber.tag(TAG).w("Refusing already-consumed MediaProjection consent token")
                stopSafelyWithFgsContract(ProjectionState.STOPPED_NEEDS_CONSENT)
                return
            }
            // Unconditionally stop any active or in-flight standalone A11y coordinator before starting projection
            HisnAccessibilityService.instance?.syncStandaloneAiState(false)
            startForegroundWithNotification()
            // Re-assert after isRunning=true so no concurrent init callback can start a second coordinator
            HisnAccessibilityService.instance?.syncStandaloneAiState(false)
            initMediaProjection(resultCode, resultData, projectionToken)
        } else {
            Timber.tag(TAG).e("Invalid projection token parameters")
            stopSafelyWithFgsContract(ProjectionState.STOPPED_NEEDS_CONSENT)
        }
    }

    private fun stopSafelyWithFgsContract(nextState: ProjectionState = ProjectionState.STOPPED_BY_USER) {
        try {
            startForegroundWithNotification(markRunning = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed startForeground fallback before stopping")
        }
        updateRunningState(false)
        updateProjectionState(nextState)
        isStopping = false
        releaseMediaProjectionResources()
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed stopForeground fallback")
        }
        stopSelf()
    }

    private fun handleStopAction(nextState: ProjectionState = ProjectionState.STOPPED_BY_USER) {
        if (isStopping) return
        updateRunningState(false)
        updateProjectionState(nextState)
        isStopping = true
        pendingStartAfterInit = false

        streamManager.stop()
        inferenceCoordinator.stop()
        releaseMediaProjectionResources()

        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseMediaProjectionResources() {
        try {
            projectionCallback?.let { mediaProjection?.unregisterCallback(it) }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "unregisterCallback non-critical")
        }
        projectionCallback = null

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error stopping media projection")
        }
        mediaProjection = null
    }

    private fun startForegroundWithNotification(markRunning: Boolean = true) {
        if (markRunning) {
            lastDetection = LastDetection()
            lastDetectedLabel = ""
            lastConfidence = 0f
        }

        val notification = buildServiceNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (markRunning) {
            updateRunningState(true)
        }
    }

    private fun initMediaProjection(resultCode: Int, resultData: Intent, projectionToken: IBinder?) {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpManager == null) {
            stopSafelyWithFgsContract(ProjectionState.ERROR)
            return
        }

        try {
            val mp = mpManager.getMediaProjection(resultCode, resultData) ?: run {
                Timber.tag(TAG).e("getMediaProjection returned null")
                stopSafelyWithFgsContract(ProjectionState.STOPPED_NEEDS_CONSENT)
                return
            }
            if (projectionToken != null) {
                lastConsumedProjectionToken = projectionToken
            }
            mediaProjection = mp

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    Timber.tag(TAG).w("MediaProjection stopped by system (e.g. screen lock on Android 15+)")
                    com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordShield(
                        context = applicationContext,
                        shieldId = "SCREEN_AI_PROJECTION",
                        isSuccess = false,
                        details = "MediaProjection stopped by system"
                    )
                    showResumeNotificationOnUnlock()
                    handleStopAction(ProjectionState.STOPPED_NEEDS_CONSENT)
                }
            }
            projectionCallback = callback
            mp.registerCallback(callback, mainHandler)
            updateProjectionState(ProjectionState.ACTIVE)

            // Guarantee mutual exclusion even if standalone coordinator was mid-initialization
            HisnAccessibilityService.instance?.syncStandaloneAiState(false)
            if (isCoordinatorInitialized) {
                pendingStartAfterInit = false
                inferenceCoordinator.start()
                streamManager.start(mp)
            } else {
                pendingStartAfterInit = true
            }
        } catch (e: SecurityException) {
            Timber.tag(TAG).e(e, "MediaProjection consent token rejected")
            stopSafelyWithFgsContract(ProjectionState.STOPPED_NEEDS_CONSENT)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to initialize MediaProjection")
            stopSafelyWithFgsContract(ProjectionState.ERROR)
        }
    }

    private fun showResumeNotificationOnUnlock() {
        try {
            val notifyIntent = Intent(applicationContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("EXTRA_REQUEST_AI_TOGGLE", true)
                putExtra(
                    BankingShortcutHelper.EXTRA_LAUNCH_TOKEN,
                    BankingShortcutHelper.getOrCreateLaunchToken(applicationContext)
                )
            }
            val pendingIntent = PendingIntent.getActivity(
                applicationContext,
                1002,
                notifyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val localized = withAppLocale()
            val builder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_hisn)
                .setContentTitle(localized.getString(R.string.ai_service_notification_title))
                .setContentText(localized.getString(R.string.ai_service_resume_prompt))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
            NotificationPrivacyHelper.applyLockScreenPrivacy(this, builder, CHANNEL_ID, R.drawable.ic_stat_hisn)
            val notification = builder.build()

            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(1002, notification)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to show resume notification")
        }
    }

    private fun buildServiceNotification(): Notification {
        val stopIntent = Intent(this, ScreenAiProjectionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(this, MainActivity::class.java)
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val localized = withAppLocale()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(localized.getString(R.string.ai_service_notification_title))
            .setContentText(localized.getString(R.string.ai_service_notification_desc))
            .setSmallIcon(R.drawable.ic_stat_hisn)
            .setContentIntent(openAppPendingIntent)
            .addAction(R.drawable.ic_ai_shield, localized.getString(R.string.ai_service_action_stop), stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
        runCatching {
            NotificationPrivacyHelper.applyLockScreenPrivacy(this, builder, CHANNEL_ID, R.drawable.ic_stat_hisn)
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed applying lock-screen privacy to AI service notification")
        }
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val localized = withAppLocale()
            val channel = NotificationChannel(
                CHANNEL_ID,
                localized.getString(R.string.ai_service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = localized.getString(R.string.ai_service_channel_desc)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Timber.tag(TAG).i("ScreenAiProjectionService onDestroy")
        updateRunningState(false)
        isStopping = false
        lastConsumedProjectionToken = null

        streamManager.stop()
        inferenceCoordinator.stop()
        releaseMediaProjectionResources()
        if (projectionState == ProjectionState.ACTIVE) {
            updateProjectionState(ProjectionState.STOPPED_NEEDS_CONSENT)
        }
        mainHandler.removeCallbacksAndMessages(null)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
