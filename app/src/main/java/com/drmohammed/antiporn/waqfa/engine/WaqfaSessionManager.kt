package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * مدير دورة حياة جلسات «وَقْفَة» في الذاكرة (Waqfa Session Manager).
 * يضمن تزامن الجلسات المتعددة مع التنقل بين التطبيقات، حفظ الرصيد المتبقي، ومنع تعارض المنبهات.
 */
class WaqfaSessionManager(
    private val context: Context,
    private val repository: WaqfaRepository = WaqfaRepository.getInstance(context)
) {

    private val mutex = Mutex()
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.tag(TAG).e(throwable, "Uncaught exception in WaqfaSessionManager coroutine")
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private val managerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1) + scopeExceptionHandler
    )
    private val notificationBridge = WaqfaSessionNotificationBridge(context)
    private val exitGraceJobs = mutableMapOf<String, Job>()
    private val activeSessions = ConcurrentHashMap<String, WaqfaSession>()
    private val cleanupInFlightPackages = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var cachedConfig: WaqfaConfig = WaqfaConfig()

    private val expiryHandler = WaqfaSessionExpiryHandler(
        context = context,
        repository = repository,
        notificationBridge = notificationBridge,
        configProvider = { cachedConfig }
    )

    init {
        cachedConfig = WaqfaSessionRestorer.loadInitialConfig(context)
        val restored = WaqfaSessionRestorer.restoreActiveSessions(context, repository, notificationBridge)
        activeSessions.putAll(restored.restoredByPackage)
        notificationBridge.syncOngoingNotification(activeSessions, force = true)
        if (restored.pendingDbClosures.isNotEmpty()) {
            managerScope.launch {
                for ((sessionId, action) in restored.pendingDbClosures) {
                    expiryHandler.endSessionSafely(sessionId, action, "init cleanup")
                }
            }
        }
    }

    fun updateConfig(config: WaqfaConfig) {
        cachedConfig = config
        Timber.tag(TAG).i("WaqfaConfig updated: isEnabled=%b, targets=%d", config.isEnabled, config.targetPackages.size)
        try {
            WaqfaForegroundWatcher.getInstance(context).notifyConfigChanged()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not notify WaqfaForegroundWatcher of config update")
        }
    }

    fun getConfig(): WaqfaConfig = cachedConfig

    suspend fun getActiveSession(packageName: String): WaqfaSession? = mutex.withLock {
        activeSessions[packageName]
    }

    suspend fun getActiveSession(): WaqfaSession? = mutex.withLock {
        notificationBridge.selectPrimarySession(activeSessions)
    }

    suspend fun getAllActiveSessionsSnapshot(): List<WaqfaSession> = mutex.withLock {
        activeSessions.values.toList()
    }

    suspend fun hasActiveValidSession(packageName: String): Boolean = mutex.withLock {
        val session = activeSessions[packageName] ?: return@withLock false
        !session.isExpired(TrustedTimeProvider.currentTimeMillis(context))
    }

    fun hasActiveValidSessionBlocking(packageName: String): Boolean {
        val currentSession = activeSessions[packageName] ?: return false
        val valid = !currentSession.isExpired(TrustedTimeProvider.currentTimeMillis(context))
        if (!valid && cleanupInFlightPackages.add(packageName)) {
            managerScope.launch {
                try {
                    mutex.withLock {
                        val locked = activeSessions[packageName]
                        if (locked != null && locked.id == currentSession.id &&
                            locked.isExpired(TrustedTimeProvider.currentTimeMillis(context))
                        ) {
                            val endAction = if (locked.isPaused) WaqfaSession.ACTION_IDLE_EXPIRED else WaqfaSession.ACTION_EXIT_ONLY
                            notificationBridge.cancelSessionAlarmsAndWarning(locked.packageName)
                            expiryHandler.endSessionSafely(locked.id, endAction, "expired session")
                            activeSessions.remove(packageName)
                            notificationBridge.syncOngoingNotification(activeSessions)
                        }
                    }
                } finally {
                    cleanupInFlightPackages.remove(packageName)
                }
            }
        }
        return valid
    }

    suspend fun startSession(
        packageName: String,
        appName: String,
        intentType: WaqfaIntentType,
        reasonOrFeeling: String?,
        durationMinutes: Int
    ): WaqfaSession = mutex.withLock {
        val previousSamePackage = activeSessions[packageName]
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        val (activePkg, visiblePkgs) = notificationBridge.readForegroundSnapshot()

        for (other in activeSessions.values.toList()) {
            if (other.packageName == packageName) continue
            if (!other.isOpenSession && !other.isPaused) {
                val isOtherVisible = activePkg == other.packageName || visiblePkgs.contains(other.packageName)
                if (!isOtherVisible) {
                    expiryHandler.pauseTimedSession(activeSessions, other, nowTrusted, syncNotification = false)
                }
            }
        }

        // تنفيذ الإنشاء في قاعدة البيانات قبل إلغاء منبهات الجلسة السابقة لضمان عدم ترك أي جلسة بلا مراقبة
        withContext(NonCancellable) {
            val newSession = repository.startSession(
                packageName = packageName,
                appName = appName,
                intentType = intentType,
                reasonOrFeeling = reasonOrFeeling,
                durationMinutes = durationMinutes
            )

            exitGraceJobs.remove(packageName)?.cancel()
            if (previousSamePackage != null) {
                notificationBridge.cancelSessionAlarmsAndWarning(previousSamePackage.packageName)
            }

            activeSessions[packageName] = newSession
            if (!newSession.isOpenSession) {
                WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, newSession)
                WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, newSession)
            }
            notificationBridge.syncOngoingNotification(activeSessions, preferredForegroundPackage = packageName)
            Timber.tag(TAG).i("Active session registered for %s (%dm)", packageName, newSession.durationMinutes)
            newSession
        }
    }

    private fun isHomeLauncher(packageName: String): Boolean {
        return LauncherPackageCache.isDefaultLauncher(context, packageName)
    }

    /**
     * يُستدعى فور رصد تغير التطبيق النشط في الواجهة.
     * الجلسات المحددة بوقت تُوقف مؤقتاً وتُحفظ ميزانيتها عند المغادرة؛ الجلسات المفتوحة تُنهى بعد مهلة 60 ثانية.
     */
    fun onForegroundPackageChanged(
        newForegroundPackage: String,
        visiblePackages: Set<String> = emptySet()
    ) {
        if (newForegroundPackage.isBlank() || newForegroundPackage == context.packageName) return
        val isLauncher = isHomeLauncher(newForegroundPackage)
        if (!isLauncher && CurfewAppResolver.isSystemCriticalOrImmune(context, newForegroundPackage)) return

        managerScope.launch {
            mutex.withLock {
                val sessionsSnapshot = activeSessions.values.toList()
                if (sessionsSnapshot.isEmpty()) {
                    exitGraceJobs.values.forEach { it.cancel() }
                    exitGraceJobs.clear()
                    return@withLock
                }

                val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
                var stateChanged = false
                for (session in sessionsSnapshot) {
                    val isTargetStillVisible = session.packageName == newForegroundPackage ||
                        visiblePackages.contains(session.packageName)

                    if (isTargetStillVisible) {
                        exitGraceJobs.remove(session.packageName)?.cancel()
                        if (!session.isOpenSession && session.isPaused) {
                            if (expiryHandler.resumeTimedSession(activeSessions, session, nowTrusted, syncNotification = false)) {
                                stateChanged = true
                            }
                        }
                    } else if (!session.isOpenSession) {
                        exitGraceJobs.remove(session.packageName)?.cancel()
                        if (!session.isPaused) {
                            if (expiryHandler.pauseTimedSession(activeSessions, session, nowTrusted, syncNotification = false)) {
                                stateChanged = true
                            }
                        }
                    } else if (exitGraceJobs[session.packageName]?.isActive != true) {
                        scheduleOpenSessionExitGraceLocked(session, newForegroundPackage, isLauncher)
                    }
                }
                if (stateChanged || activeSessions.containsKey(newForegroundPackage)) {
                    notificationBridge.syncOngoingNotification(activeSessions, preferredForegroundPackage = newForegroundPackage)
                }
            }
        }
    }

    private fun scheduleOpenSessionExitGraceLocked(
        sessionToTerminate: WaqfaSession,
        lastForegroundPackage: String,
        isLauncher: Boolean
    ) {
        val graceDelayMs = OPEN_SESSION_EXIT_GRACE_MS
        val pkg = sessionToTerminate.packageName
        exitGraceJobs[pkg] = managerScope.launch {
            delay(graceDelayMs)
            val currentJob = coroutineContext[Job]
            mutex.withLock {
                if (exitGraceJobs[pkg] !== currentJob) return@withLock
                val stillActive = activeSessions[pkg]
                if (stillActive == null || stillActive.id != sessionToTerminate.id || !stillActive.isOpenSession) {
                    exitGraceJobs.remove(pkg)
                    return@withLock
                }
                if (notificationBridge.isPackageCurrentlyVisible(pkg)) {
                    Timber.tag(TAG).d("Open session %s is visible again on grace expiry; keeping active.", pkg)
                    exitGraceJobs.remove(pkg)
                    return@withLock
                }

                Timber.tag(TAG).i(
                    "User exited open session %s -> switched to %s (isLauncher=%b). Grace period (%d ms) elapsed. Terminating Waqfa session.",
                    stillActive.packageName, lastForegroundPackage, isLauncher, graceDelayMs
                )
                notificationBridge.cancelSessionAlarmsAndWarning(stillActive.packageName)
                expiryHandler.endSessionSafely(stillActive.id, WaqfaSession.ACTION_USER_EARLY_EXIT, "open session after grace")
                activeSessions.remove(stillActive.packageName)
                exitGraceJobs.remove(pkg)
                notificationBridge.syncOngoingNotification(activeSessions)
            }
        }
    }

    fun onScreenStateChanged(isInteractiveUnlocked: Boolean) {
        managerScope.launch {
            mutex.withLock {
                val sessionsSnapshot = activeSessions.values.toList()
                if (sessionsSnapshot.isEmpty()) return@withLock
                val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
                val (activePkg, visiblePkgs) = notificationBridge.readForegroundSnapshot()
                var stateChanged = false
                for (session in sessionsSnapshot) {
                    if (session.isOpenSession) continue
                    val isTargetVisible = activePkg == session.packageName || visiblePkgs.contains(session.packageName)
                    if (!isInteractiveUnlocked) {
                        if (!session.isPaused && expiryHandler.pauseTimedSession(activeSessions, session, nowTrusted, syncNotification = false)) {
                            stateChanged = true
                        }
                    } else if (session.isPaused && isTargetVisible) {
                        if (expiryHandler.resumeTimedSession(activeSessions, session, nowTrusted, syncNotification = false)) {
                            stateChanged = true
                        }
                    }
                }
                if (stateChanged) notificationBridge.syncOngoingNotification(activeSessions)
            }
        }
    }

    internal fun isPackageCurrentlyActiveOnScreen(packageName: String): Boolean =
        notificationBridge.isPackageCurrentlyActiveOnScreen(packageName)

    suspend fun onSessionTimeout(packageName: String, sessionId: Long) = mutex.withLock {
        expiryHandler.handleSessionTimeout(activeSessions, packageName, sessionId) {
            exitGraceJobs.remove(packageName)?.cancel()
        }
    }

    suspend fun onPausedSessionIdleExpired(packageName: String, sessionId: Long) = mutex.withLock {
        expiryHandler.handlePausedIdleExpired(activeSessions, packageName, sessionId)
    }

    suspend fun cancelActiveSession(
        endAction: String = WaqfaSession.ACTION_USER_EARLY_EXIT,
        expectedPackageName: String? = null,
        expectedSessionId: Long = 0L,
        requirePaused: Boolean = false
    ): Boolean = mutex.withLock {
        if (expectedPackageName == null && expectedSessionId == 0L) {
            val toCancel = if (requirePaused) {
                activeSessions.values.filter { !it.isOpenSession && it.isPaused }
            } else {
                activeSessions.values.toList()
            }
            if (toCancel.isEmpty()) {
                if (!requirePaused) notificationBridge.cancelAllOngoingAndWarnings()
                return@withLock false
            }
            Timber.tag(TAG).i("Cancelling ${toCancel.size} active sessions with action: $endAction")
            for (session in toCancel) {
                exitGraceJobs.remove(session.packageName)?.cancel()
                notificationBridge.cancelSessionAlarmsAndWarning(session.packageName)
                expiryHandler.endSessionSafely(session.id, endAction, "cancelling session")
                activeSessions.remove(session.packageName)
            }
            if (!requirePaused && activeSessions.isEmpty()) {
                notificationBridge.cancelAllOngoingAndWarnings()
            } else {
                notificationBridge.syncOngoingNotification(activeSessions)
            }
            return@withLock true
        }

        val current = if (expectedPackageName != null) {
            activeSessions[expectedPackageName] ?: run {
                Timber.tag(TAG).d("Ignoring cancel for %s; no active session for package", expectedPackageName)
                return@withLock false
            }
        } else {
            activeSessions.values.firstOrNull { it.id == expectedSessionId } ?: return@withLock false
        }
        if (expectedSessionId != 0L && current.id != expectedSessionId) {
            Timber.tag(TAG).d("Ignoring stale cancel for session #$expectedSessionId; active is #${current.id}")
            return@withLock false
        }
        if (requirePaused && (current.isOpenSession || !current.isPaused)) {
            Timber.tag(TAG).d("Ignoring paused-only cancel for #${current.id} (isPaused=${current.isPaused})")
            return@withLock false
        }
        Timber.tag(TAG).i("Cancelling active session #${current.id} with action: $endAction")
        exitGraceJobs.remove(current.packageName)?.cancel()
        notificationBridge.cancelSessionAlarmsAndWarning(current.packageName)
        expiryHandler.endSessionSafely(current.id, endAction, "cancelling session")
        activeSessions.remove(current.packageName)
        notificationBridge.syncOngoingNotification(activeSessions)
        true
    }

    /**
     * تمديد الجلسة النشطة استثنائياً (+2 دقيقة) لمرة واحدة فقط لإنقاذ العمل والرسائل غير المحفوظة.
     */
    suspend fun extendActiveSession(
        extraMinutes: Int = 2,
        packageName: String? = null,
        expectedSessionId: Long = 0L
    ): Boolean = mutex.withLock {
        if (extraMinutes <= 0) {
            Timber.tag(TAG).w("Invalid extraMinutes=%d for session extension. Refusing.", extraMinutes)
            return@withLock false
        }
        val current = when {
            packageName != null -> {
                if (packageName.isBlank()) return@withLock false
                activeSessions[packageName] ?: return@withLock false
            }
            expectedSessionId != 0L ->
                activeSessions.values.firstOrNull { it.id == expectedSessionId } ?: return@withLock false
            else -> notificationBridge.selectPrimarySession(activeSessions) ?: return@withLock false
        }
        if (expectedSessionId != 0L && current.id != expectedSessionId) {
            Timber.tag(TAG).d("Ignoring stale extend for session #%d; active is #%d", expectedSessionId, current.id)
            return@withLock false
        }
        if (current.isOpenSession || current.isExtended) return@withLock false
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        if (current.isExpired(nowTrusted)) return@withLock false

        val updated = WaqfaSessionBudgetMath.extend(current, extraMinutes, nowTrusted)
        try {
            repository.updateSessionExtended(updated.id, updated.plannedEndAtTrustedMs, updated.durationMinutes, updated.remainingActiveMs)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed updating extended state in DB for session #${updated.id}")
            return@withLock false
        }

        activeSessions[updated.packageName] = updated
        WaqfaNotificationHelper.cancelPreTimeoutWarningNotification(context, updated.packageName)
        if (!updated.isPaused) {
            WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, updated)
            WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, updated)
        }
        notificationBridge.syncOngoingNotification(
            activeSessions,
            preferredForegroundPackage = if (!updated.isPaused) updated.packageName else null
        )
        Timber.tag(TAG).i("Extended active session for %s by %d min (isPaused=%b)", updated.packageName, extraMinutes, updated.isPaused)
        true
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaSessionMgr"
        internal const val OPEN_SESSION_EXIT_GRACE_MS = 60_000L

        @Volatile
        private var instance: WaqfaSessionManager? = null

        fun getInstance(context: Context): WaqfaSessionManager {
            return instance ?: synchronized(this) {
                instance ?: WaqfaSessionManager(context.applicationContext).also { instance = it }
            }
        }

        fun setInstance(mgr: WaqfaSessionManager?) {
            instance = mgr
        }
    }
}
