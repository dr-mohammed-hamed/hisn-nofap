package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import android.os.PowerManager
import timber.log.Timber
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * مدير دورة حياة جلسات «وَقْفَة» في الذاكرة (Waqfa Session Manager).
 * يضمن تزامن الجلسة مع التنقل بين التطبيقات وإنهاء الجلسة فور مغادرة التطبيق إلى تطبيق آخر أو الشاشة الرئيسية.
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
    private var exitGraceJob: Job? = null

    @Volatile
    private var activeSession: WaqfaSession? = null

    @Volatile
    private var cachedConfig: WaqfaConfig = WaqfaConfig()

    init {
        // تحميل الإعدادات المبدئية من السياسة
        try {
            cachedConfig = PolicyRepository.getInstance(context).getCurrentPolicy().waqfaConfig
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading initial policy for Waqfa, using defaults")
        }
        // استعادة أي جلسة سارية غير منتهية من قاعدة البيانات عند إعادة إقلاع العملية
        try {
            val now = TrustedTimeProvider.currentTimeMillis(context)
            val allActive = repository.getAllActiveSessionsBlocking()
            var restored: WaqfaSession? = null
            for (session in allActive) {
                if (session.isExpired(now)) {
                    val action = if (session.isPaused && session.isIdleExpired(now)) {
                        WaqfaSession.ACTION_IDLE_EXPIRED
                    } else {
                        WaqfaSession.ACTION_USER_EARLY_EXIT
                    }
                    cancelSessionAlarmsAndWarning(session.packageName)
                    runCatching { runBlocking { repository.endSession(session.id, action) } }
                        .onFailure { Timber.tag(TAG).w(it, "Failed closing expired session #%d on init", session.id) }
                } else if (restored == null) {
                    restored = session
                }
            }
            restored?.let { session ->
                activeSession = session
                WaqfaNotificationHelper.postOngoingSessionNotification(context, session)
                if (!session.isOpenSession) {
                    if (session.isPaused) {
                        WaqfaAlarmScheduler.schedulePausedIdleExpiryAlarm(context, session)
                    } else {
                        WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, session)
                        WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, session)
                    }
                }
                Timber.tag(TAG).i("Restored active Waqfa session from DB for ${session.packageName} (isOpen=${session.isOpenSession}, isPaused=${session.isPaused})")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed restoring initial active Waqfa session from DB")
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

    suspend fun getActiveSession(): WaqfaSession? = mutex.withLock {
        activeSession
    }

    suspend fun hasActiveValidSession(packageName: String): Boolean = mutex.withLock {
        val session = activeSession ?: return@withLock false
        if (session.packageName != packageName) return@withLock false
        val now = TrustedTimeProvider.currentTimeMillis(context)
        !session.isExpired(now)
    }

    fun hasActiveValidSessionBlocking(packageName: String): Boolean {
        val currentSession = activeSession ?: return false
        if (currentSession.packageName != packageName) return false
        val now = TrustedTimeProvider.currentTimeMillis(context)
        val valid = !currentSession.isExpired(now)
        if (!valid) {
            val endAction = if (currentSession.isPaused) {
                WaqfaSession.ACTION_IDLE_EXPIRED
            } else {
                WaqfaSession.ACTION_EXIT_ONLY
            }
            managerScope.launch {
                mutex.withLock {
                    val locked = activeSession
                    if (locked != null && locked.id == currentSession.id &&
                        locked.isExpired(TrustedTimeProvider.currentTimeMillis(context))
                    ) {
                        WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
                        cancelSessionAlarmsAndWarning(locked.packageName)
                        runCatching { repository.endSession(locked.id, endAction) }
                            .onFailure { Timber.tag(TAG).e(it, "Failed ending expired session #%d", locked.id) }
                        activeSession = null
                    }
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
        exitGraceJob?.cancel()
        exitGraceJob = null

        val previous = activeSession
        if (previous != null) {
            cancelSessionAlarmsAndWarning(previous.packageName)
            if (previous.packageName != packageName) {
                runCatching { repository.endSession(previous.id, WaqfaSession.ACTION_USER_EARLY_EXIT) }
                    .onFailure { Timber.tag(TAG).e(it, "Failed closing previous session #%d", previous.id) }
                Timber.tag(TAG).i(
                    "Closed previous active Waqfa session #%d for %s before starting new session for %s",
                    previous.id,
                    previous.packageName,
                    packageName
                )
            }
        }

        // 1-4. تنفيذ الإنشاء في قاعدة البيانات وتحديث الذاكرة والمنبهات داخل سياق غير قابل للإلغاء لمنع عدم التزامن
        withContext(NonCancellable) {
            val newSession = repository.startSession(
                packageName = packageName,
                appName = appName,
                intentType = intentType,
                reasonOrFeeling = reasonOrFeeling,
                durationMinutes = durationMinutes
            )

            activeSession = newSession

            if (!newSession.isOpenSession) {
                WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, newSession)
                WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, newSession)
            }

            WaqfaNotificationHelper.postOngoingSessionNotification(context, newSession)

            Timber.tag(TAG).i("Active session registered for %s (%dm)", packageName, newSession.durationMinutes)
            newSession
        }
    }

    private fun isHomeLauncher(packageName: String): Boolean {
        return LauncherPackageCache.isDefaultLauncher(context, packageName)
    }

    /**
     * يُستدعى فور رصد تغير التطبيق النشط في الواجهة.
     * الجلسات المحددة بوقت تبقى سارية طوال مدتها المحددة ولا تُلغى عند قفل الشاشة أو التبديل المؤقت.
     * الجلسات المفتوحة فقط تُنهى تلقائياً بعد مهلة سماح 60 ثانية عند مغادرة التطبيق.
     */
    fun onForegroundPackageChanged(
        newForegroundPackage: String,
        visiblePackages: Set<String> = emptySet()
    ) {
        if (newForegroundPackage.isBlank()) return
        if (newForegroundPackage == context.packageName) return

        val isLauncher = isHomeLauncher(newForegroundPackage)

        // إذا كان التطبيق نظامياً أو محصناً (مثل المكالمات الهاتفية) وليس المشغل، لا نقاطع الجلسة
        if (!isLauncher && CurfewAppResolver.isSystemCriticalOrImmune(context, newForegroundPackage)) {
            return
        }

        managerScope.launch {
            mutex.withLock {
                val current = activeSession
                if (current == null) {
                    exitGraceJob?.cancel()
                    exitGraceJob = null
                    return@withLock
                }

                val isTargetStillVisible = current.packageName == newForegroundPackage ||
                    visiblePackages.contains(current.packageName)

                if (isTargetStillVisible) {
                    exitGraceJob?.cancel()
                    exitGraceJob = null
                    if (!current.isOpenSession && current.isPaused) {
                        resumeTimedSessionLocked(current, TrustedTimeProvider.currentTimeMillis(context))
                    }
                    return@withLock
                }

                if (!current.isOpenSession) {
                    exitGraceJob?.cancel()
                    exitGraceJob = null
                    pauseTimedSessionLocked(current, TrustedTimeProvider.currentTimeMillis(context))
                    return@withLock
                }

                // 2. الجلسة المفتوحة فقط تُنهى بعد مهلة سماح 60 ثانية لمنع بقائها نشطة للأبد
                //    مع السماح بالتبديل السريع بين التطبيقات أو إطفاء الشاشة المؤقت.
                val graceDelayMs = OPEN_SESSION_EXIT_GRACE_MS
                exitGraceJob?.cancel()
                val sessionToTerminate = current
                exitGraceJob = managerScope.launch {
                    delay(graceDelayMs)
                    mutex.withLock {
                        val stillActive = activeSession
                        if (stillActive != null && stillActive.id == sessionToTerminate.id && stillActive.isOpenSession) {
                            Timber.tag(TAG).i(
                                "User exited open session %s -> switched to %s (isLauncher=%b). Grace period (%d ms) elapsed. Terminating Waqfa session.",
                                stillActive.packageName,
                                newForegroundPackage,
                                isLauncher,
                                graceDelayMs
                            )

                            WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
                            cancelSessionAlarmsAndWarning(stillActive.packageName)

                            runCatching { repository.endSession(stillActive.id, WaqfaSession.ACTION_USER_EARLY_EXIT) }
                                .onFailure { Timber.tag(TAG).e(it, "Failed ending open session #%d after grace", stillActive.id) }
                            activeSession = null
                        }
                    }
                }
            }
        }
    }

    fun onScreenStateChanged(isInteractiveUnlocked: Boolean) {
        managerScope.launch {
            mutex.withLock {
                val current = activeSession ?: return@withLock
                if (current.isOpenSession) return@withLock
                val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
                val bus = ForegroundAppEventBus.getInstance(context)
                val isTargetVisible = bus.activePackage.value == current.packageName ||
                    bus.visiblePackages.value.contains(current.packageName)
                if (!isInteractiveUnlocked) {
                    pauseTimedSessionLocked(current, nowTrusted)
                } else if (current.isPaused && isTargetVisible) {
                    resumeTimedSessionLocked(current, nowTrusted)
                }
            }
        }
    }

    private suspend fun pauseTimedSessionLocked(session: WaqfaSession, nowTrusted: Long) {
        if (session.isOpenSession || session.isPaused) return
        val paused = WaqfaSessionBudgetMath.pause(session, nowTrusted)
        if (paused.remainingActiveMs <= 0L) {
            WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
            cancelSessionAlarmsAndWarning(session.packageName)
            val config = cachedConfig
            val reactionType = config.timeoutReactionType
            WaqfaReactionExecutor.executeTimeout(
                context = context,
                session = session,
                reactionType = reactionType,
                cooldownMinutes = config.cooldownMinutes,
                isTargetInForeground = false
            )
            runCatching { repository.endSession(session.id, reactionType.name) }
                .onFailure { Timber.tag(TAG).e(it, "Failed ending timed-out session #%d on pause", session.id) }
            activeSession = null
            return
        }
        try {
            repository.updateSessionBudgetState(
                paused.id,
                paused.remainingActiveMs,
                paused.pausedAtTrustedMs,
                paused.plannedEndAtTrustedMs
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed persisting paused budget state for session #%d", paused.id)
            return
        }
        activeSession = paused
        cancelSessionAlarmsAndWarning(paused.packageName)
        WaqfaAlarmScheduler.schedulePausedIdleExpiryAlarm(context, paused)
        WaqfaNotificationHelper.postOngoingSessionNotification(context, paused)
        Timber.tag(TAG).i("Paused Waqfa session #%d (%s), remaining=%dms", paused.id, paused.packageName, paused.remainingActiveMs)
    }

    private suspend fun resumeTimedSessionLocked(session: WaqfaSession, nowTrusted: Long) {
        if (session.isOpenSession || !session.isPaused) return
        if (session.isExpired(nowTrusted)) {
            WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
            cancelSessionAlarmsAndWarning(session.packageName)
            runCatching { repository.endSession(session.id, WaqfaSession.ACTION_IDLE_EXPIRED) }
                .onFailure { Timber.tag(TAG).e(it, "Failed ending idle-expired session #%d", session.id) }
            activeSession = null
            Timber.tag(TAG).i("Paused Waqfa session #%d (%s) idle-expired", session.id, session.packageName)
            return
        }
        val resumed = WaqfaSessionBudgetMath.resume(session, nowTrusted)
        try {
            repository.updateSessionBudgetState(
                resumed.id,
                resumed.remainingActiveMs,
                null,
                resumed.plannedEndAtTrustedMs
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed persisting resumed budget state for session #%d", resumed.id)
            return
        }
        activeSession = resumed
        WaqfaAlarmScheduler.cancelPausedIdleExpiryAlarm(context, resumed.packageName)
        WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, resumed)
        WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, resumed)
        WaqfaNotificationHelper.postOngoingSessionNotification(context, resumed)
        Timber.tag(TAG).i("Resumed Waqfa session #%d (%s), remaining=%dms", resumed.id, resumed.packageName, resumed.remainingActiveMs)
    }

    private fun cancelSessionAlarmsAndWarning(packageName: String) {
        WaqfaAlarmScheduler.cancelSessionTimeoutAlarm(context, packageName)
        WaqfaAlarmScheduler.cancelPreTimeoutWarningAlarm(context, packageName)
        WaqfaAlarmScheduler.cancelPausedIdleExpiryAlarm(context, packageName)
        WaqfaNotificationHelper.cancelPreTimeoutWarningNotification(context)
    }

    internal fun isPackageCurrentlyActiveOnScreen(packageName: String): Boolean {
        val bus = ForegroundAppEventBus.getInstance(context)
        val isVisible = bus.activePackage.value == packageName ||
            bus.visiblePackages.value.contains(packageName)
        if (!isVisible) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive ?: true
    }

    /**
     * يُستدعى من المنبه الدقيق فور انتهاء وقت الجلسة.
     */
    suspend fun onSessionTimeout(packageName: String, sessionId: Long) = mutex.withLock {
        exitGraceJob?.cancel()
        exitGraceJob = null

        val current = activeSession
        val targetSession = if (current != null && ((sessionId == 0L && current.packageName == packageName) || current.id == sessionId)) {
            current
        } else {
            repository.getActiveSession(packageName)
        }

        if (targetSession == null) {
            Timber.tag(TAG).d("No active session found for timeout on %s", packageName)
            return@withLock
        }

        if (targetSession.isOpenSession) {
            Timber.tag(TAG).d("Active session for %s is an open session. Spurious timeout ignored.", packageName)
            return@withLock
        }

        if (targetSession.isPaused) {
            Timber.tag(TAG).d("Active session for %s is paused; ignoring stale timeout alarm.", packageName)
            return@withLock
        }

        // إلغاء الإشعارات والمنبه التحذيري
        WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
        WaqfaNotificationHelper.cancelPreTimeoutWarningNotification(context)
        WaqfaAlarmScheduler.cancelPreTimeoutWarningAlarm(context, packageName)

        val config = cachedConfig
        val reactionType = config.timeoutReactionType
        val cooldown = config.cooldownMinutes

        val isTargetInForeground = isPackageCurrentlyActiveOnScreen(targetSession.packageName)

        // تنفيذ استراتيجية رد الفعل (مع تجنب طرد المستخدم إذا كان خارج التطبيق أو الشاشة مطفأة)
        WaqfaReactionExecutor.executeTimeout(
            context = context,
            session = targetSession,
            reactionType = reactionType,
            cooldownMinutes = cooldown,
            isTargetInForeground = isTargetInForeground
        )

        // إنهاء الجلسة في قاعدة البيانات وتسجيل الإجراء المنفذ
        runCatching { repository.endSession(targetSession.id, reactionType.name) }
            .onFailure { Timber.tag(TAG).e(it, "Failed ending timed-out session #%d", targetSession.id) }

        if (activeSession?.id == targetSession.id) {
            activeSession = null
        }
    }

    suspend fun onPausedSessionIdleExpired(packageName: String, sessionId: Long) = mutex.withLock {
        val current = activeSession
        if (current != null && sessionId != 0L && current.packageName == packageName && current.id != sessionId) {
            Timber.tag(TAG).d("Ignoring stale idle-expiry alarm #%d for %s; active is #%d", sessionId, packageName, current.id)
            return@withLock
        }
        val targetSession = if (current != null && ((sessionId == 0L && current.packageName == packageName) || current.id == sessionId)) {
            current
        } else {
            repository.getActiveSession(packageName)
        } ?: return@withLock
        if (sessionId != 0L && targetSession.id != sessionId) {
            Timber.tag(TAG).d("Ignoring stale idle-expiry alarm #%d; DB active session is #%d", sessionId, targetSession.id)
            return@withLock
        }

        if (targetSession.isOpenSession || !targetSession.isPaused) {
            Timber.tag(TAG).d("Session for %s is not paused; ignoring idle-expiry alarm.", packageName)
            return@withLock
        }

        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        if (!targetSession.isIdleExpired(nowTrusted)) {
            Timber.tag(TAG).d("Paused session for %s not yet idle-expired; rescheduling alarm.", packageName)
            WaqfaAlarmScheduler.schedulePausedIdleExpiryAlarm(context, targetSession)
            return@withLock
        }

        WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
        cancelSessionAlarmsAndWarning(targetSession.packageName)
        runCatching { repository.endSession(targetSession.id, WaqfaSession.ACTION_IDLE_EXPIRED) }
            .onFailure { Timber.tag(TAG).e(it, "Failed ending idle-expired session #%d", targetSession.id) }

        if (activeSession?.id == targetSession.id) {
            activeSession = null
        }
        Timber.tag(TAG).i("Closed paused Waqfa session #%d (%s) after 30m idle expiry.", targetSession.id, targetSession.packageName)
    }

    suspend fun cancelActiveSession(
        endAction: String = WaqfaSession.ACTION_USER_EARLY_EXIT,
        expectedPackageName: String? = null,
        expectedSessionId: Long = 0L,
        requirePaused: Boolean = false
    ): Boolean = mutex.withLock {
        val current = activeSession ?: return@withLock false
        if (expectedPackageName != null && current.packageName != expectedPackageName) {
            Timber.tag(TAG).d("Ignoring cancel for %s; active session is %s", expectedPackageName, current.packageName)
            return@withLock false
        }
        if (expectedSessionId != 0L && current.id != expectedSessionId) {
            Timber.tag(TAG).d("Ignoring stale cancel for session #%d; active is #%d", expectedSessionId, current.id)
            return@withLock false
        }
        if (requirePaused && (current.isOpenSession || !current.isPaused)) {
            Timber.tag(TAG).d("Ignoring paused-only cancel for #%d (isPaused=%b)", current.id, current.isPaused)
            return@withLock false
        }
        Timber.tag(TAG).i("Cancelling active session #%d with action: %s", current.id, endAction)
        exitGraceJob?.cancel()
        exitGraceJob = null

        WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
        cancelSessionAlarmsAndWarning(current.packageName)
        runCatching { repository.endSession(current.id, endAction) }
            .onFailure { Timber.tag(TAG).e(it, "Failed cancelling session #%d", current.id) }
        activeSession = null
        true
    }

    /**
     * تمديد الجلسة النشطة استثنائياً (+2 دقيقة) لمرة واحدة فقط لإنقاذ العمل والرسائل غير المحفوظة.
     */
    suspend fun extendActiveSession(extraMinutes: Int = 2): Boolean = mutex.withLock {
        if (extraMinutes <= 0) {
            Timber.tag(TAG).w("Invalid extraMinutes=%d for session extension. Refusing.", extraMinutes)
            return@withLock false
        }
        val current = activeSession ?: return@withLock false
        if (current.isOpenSession) {
            Timber.tag(TAG).d("Session for %s is an open session. Extension not applicable.", current.packageName)
            return@withLock false
        }
        if (current.isExtended) {
            Timber.tag(TAG).w("Active session for %s is already extended. Refusing.", current.packageName)
            return@withLock false
        }
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        if (current.isExpired(nowTrusted)) {
            Timber.tag(TAG).w("Active session for %s has already expired. Cannot extend.", current.packageName)
            return@withLock false
        }

        val updated = WaqfaSessionBudgetMath.extend(current, extraMinutes, nowTrusted)

        try {
            repository.updateSessionExtended(
                updated.id,
                updated.plannedEndAtTrustedMs,
                updated.durationMinutes,
                updated.remainingActiveMs
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed updating extended state in DB for session #${updated.id}")
            return@withLock false
        }

        activeSession = updated

        WaqfaNotificationHelper.cancelPreTimeoutWarningNotification(context)
        if (!updated.isPaused) {
            WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, updated)
            WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, updated)
        }
        WaqfaNotificationHelper.postOngoingSessionNotification(context, updated)

        Timber.tag(TAG).i("Extended active session for %s by %d min (isPaused=%b)", updated.packageName, extraMinutes, updated.isPaused)
        true
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaSessionMgr"

        /**
         * مهلة السماح عند مغادرة التطبيق في الجلسة المفتوحة (60 ثانية) لدعم التبديل السريع
         * أو إطفاء الشاشة المؤقت دون إظهار شاشة وقفة مجدداً، مع ضمان عدم بقاء الجلسة المفتوحة للأبد.
         */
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
