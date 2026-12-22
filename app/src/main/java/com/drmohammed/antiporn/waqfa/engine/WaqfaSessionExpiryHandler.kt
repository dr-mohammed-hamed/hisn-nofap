package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * معالج إيقاف واستئناف وانتهاء صلاحية جلسات «وَقْفَة» (يُستدعى حصراً تحت قفل الـ Mutex في [WaqfaSessionManager]).
 */
internal class WaqfaSessionExpiryHandler(
    private val context: Context,
    private val repository: WaqfaRepository,
    private val notificationBridge: WaqfaSessionNotificationBridge,
    private val configProvider: () -> WaqfaConfig
) {

    suspend fun pauseTimedSession(
        activeSessions: MutableMap<String, WaqfaSession>,
        session: WaqfaSession,
        nowTrusted: Long,
        syncNotification: Boolean = true
    ): Boolean {
        if (session.isOpenSession || session.isPaused) return false
        val paused = WaqfaSessionBudgetMath.pause(session, nowTrusted)
        if (paused.remainingActiveMs <= 0L) {
            notificationBridge.cancelSessionAlarmsAndWarning(session.packageName)
            val config = configProvider()
            val reactionType = config.timeoutReactionType
            executeTimeoutSafely(session, reactionType, config.cooldownMinutes, isTargetInForeground = false)
            endSessionSafely(session.id, reactionType.name, "timed-out session on pause")
            activeSessions.remove(session.packageName)
            if (syncNotification) notificationBridge.syncOngoingNotification(activeSessions)
            return true
        }
        try {
            repository.updateSessionBudgetState(
                paused.id,
                paused.remainingActiveMs,
                paused.pausedAtTrustedMs,
                paused.plannedEndAtTrustedMs
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed persisting paused budget state for session #%d", paused.id)
            return false
        }
        activeSessions[paused.packageName] = paused
        notificationBridge.cancelSessionAlarmsAndWarning(paused.packageName)
        WaqfaAlarmScheduler.schedulePausedIdleExpiryAlarm(context, paused)
        if (syncNotification) notificationBridge.syncOngoingNotification(activeSessions)
        Timber.tag(TAG).i("Paused Waqfa session #%d (%s), remaining=%dms", paused.id, paused.packageName, paused.remainingActiveMs)
        return true
    }

    suspend fun resumeTimedSession(
        activeSessions: MutableMap<String, WaqfaSession>,
        session: WaqfaSession,
        nowTrusted: Long,
        syncNotification: Boolean = true
    ): Boolean {
        if (session.isOpenSession || !session.isPaused) return false
        if (session.isExpired(nowTrusted)) {
            notificationBridge.cancelSessionAlarmsAndWarning(session.packageName)
            endSessionSafely(session.id, WaqfaSession.ACTION_IDLE_EXPIRED, "idle-expired session")
            activeSessions.remove(session.packageName)
            if (syncNotification) notificationBridge.syncOngoingNotification(activeSessions)
            Timber.tag(TAG).i("Paused Waqfa session #%d (%s) idle-expired", session.id, session.packageName)
            return true
        }
        val resumed = WaqfaSessionBudgetMath.resume(session, nowTrusted)
        try {
            repository.updateSessionBudgetState(
                resumed.id,
                resumed.remainingActiveMs,
                null,
                resumed.plannedEndAtTrustedMs
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed persisting resumed budget state for session #%d", resumed.id)
            return false
        }
        activeSessions[resumed.packageName] = resumed
        WaqfaAlarmScheduler.cancelPausedIdleExpiryAlarm(context, resumed.packageName)
        WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, resumed)
        WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, resumed)
        if (syncNotification) notificationBridge.syncOngoingNotification(activeSessions)
        Timber.tag(TAG).i("Resumed Waqfa session #%d (%s), remaining=%dms", resumed.id, resumed.packageName, resumed.remainingActiveMs)
        return true
    }

    suspend fun handleSessionTimeout(
        activeSessions: MutableMap<String, WaqfaSession>,
        packageName: String,
        sessionId: Long,
        onConfirmedTimeout: () -> Unit
    ) {
        val current = activeSessions[packageName]
        if (current != null && sessionId != 0L && current.id != sessionId) {
            Timber.tag(TAG).d("Ignoring stale timeout alarm #%d for %s; active is #%d", sessionId, packageName, current.id)
            return
        }
        val targetSession = if (current != null && ((sessionId == 0L && current.packageName == packageName) || current.id == sessionId)) {
            current
        } else {
            repository.getActiveSession(packageName)
        }

        if (targetSession == null) {
            Timber.tag(TAG).d("No active session found for timeout on %s", packageName)
            return
        }
        if (sessionId != 0L && targetSession.id != sessionId) {
            Timber.tag(TAG).d("Ignoring stale timeout alarm #%d; DB active session is #%d", sessionId, targetSession.id)
            return
        }
        if (targetSession.isOpenSession) {
            Timber.tag(TAG).d("Active session for %s is an open session. Spurious timeout ignored.", packageName)
            return
        }
        if (targetSession.isPaused) {
            Timber.tag(TAG).d("Active session for %s is paused; ignoring stale timeout alarm.", packageName)
            return
        }
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        if (!targetSession.isExpired(nowTrusted)) {
            Timber.tag(TAG).d("Session #%d for %s not yet expired; rescheduling timeout alarm.", targetSession.id, packageName)
            WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, targetSession)
            WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, targetSession)
            return
        }

        onConfirmedTimeout()
        notificationBridge.cancelSessionAlarmsAndWarning(packageName)

        val config = configProvider()
        val reactionType = config.timeoutReactionType
        val isTargetInForeground = notificationBridge.isPackageCurrentlyActiveOnScreen(targetSession.packageName)

        executeTimeoutSafely(targetSession, reactionType, config.cooldownMinutes, isTargetInForeground)
        endSessionSafely(targetSession.id, reactionType.name, "timed-out session")

        if (activeSessions[packageName]?.id == targetSession.id) {
            activeSessions.remove(packageName)
        }
        notificationBridge.syncOngoingNotification(activeSessions)
    }

    suspend fun handlePausedIdleExpired(
        activeSessions: MutableMap<String, WaqfaSession>,
        packageName: String,
        sessionId: Long
    ) {
        val current = activeSessions[packageName]
        if (current != null && sessionId != 0L && current.id != sessionId) {
            Timber.tag(TAG).d("Ignoring stale idle-expiry alarm #%d for %s; active is #%d", sessionId, packageName, current.id)
            return
        }
        val targetSession = if (current != null && ((sessionId == 0L && current.packageName == packageName) || current.id == sessionId)) {
            current
        } else {
            repository.getActiveSession(packageName)
        } ?: return
        if (sessionId != 0L && targetSession.id != sessionId) {
            Timber.tag(TAG).d("Ignoring stale idle-expiry alarm #%d; DB active session is #%d", sessionId, targetSession.id)
            return
        }
        if (targetSession.isOpenSession || !targetSession.isPaused) {
            Timber.tag(TAG).d("Session for %s is not paused; ignoring idle-expiry alarm.", packageName)
            return
        }
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        if (!targetSession.isIdleExpired(nowTrusted)) {
            Timber.tag(TAG).d("Paused session for %s not yet idle-expired; rescheduling alarm.", packageName)
            WaqfaAlarmScheduler.schedulePausedIdleExpiryAlarm(context, targetSession)
            return
        }

        notificationBridge.cancelSessionAlarmsAndWarning(targetSession.packageName)
        endSessionSafely(targetSession.id, WaqfaSession.ACTION_IDLE_EXPIRED, "idle-expired session")

        if (activeSessions[packageName]?.id == targetSession.id) {
            activeSessions.remove(packageName)
        }
        notificationBridge.syncOngoingNotification(activeSessions)
        Timber.tag(TAG).i("Closed paused Waqfa session #%d (%s) after 30m idle expiry.", targetSession.id, targetSession.packageName)
    }

    suspend fun executeTimeoutSafely(
        session: WaqfaSession,
        reactionType: WaqfaTimeoutReactionType,
        cooldownMinutes: Int,
        isTargetInForeground: Boolean
    ) {
        try {
            WaqfaReactionExecutor.executeTimeout(
                context = context,
                session = session,
                reactionType = reactionType,
                cooldownMinutes = cooldownMinutes,
                isTargetInForeground = isTargetInForeground
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed executing timeout reaction for session #%d (%s)", session.id, session.packageName)
        }
    }

    suspend fun endSessionSafely(sessionId: Long, endAction: String, reason: String): Boolean {
        return try {
            repository.endSession(sessionId, endAction)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed ending session #%d (%s)", sessionId, reason)
            false
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaSessionMgr"
    }
}
