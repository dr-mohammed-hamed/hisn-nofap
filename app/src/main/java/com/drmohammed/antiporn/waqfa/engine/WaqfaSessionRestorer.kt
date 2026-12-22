package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import timber.log.Timber

internal data class WaqfaRestoreResult(
    val restoredByPackage: Map<String, WaqfaSession>,
    val pendingDbClosures: List<Pair<Long, String>>
)

/**
 * مساعد استعادة الإعدادات والجلسات السارية عند إنشاء [WaqfaSessionManager].
 * يُبقي قراءة الجلسات الصالحة متزامنة للذاكرة الفورية ويؤجل تنظيف الصفوف المنتهية/المكررة للخلفية.
 */
internal object WaqfaSessionRestorer {

    private const val TAG = "AntiPorn_WaqfaSessionMgr"

    fun loadInitialConfig(context: Context): WaqfaConfig {
        return try {
            PolicyRepository.getInstance(context).getCurrentPolicy().waqfaConfig
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading initial policy for Waqfa, using defaults")
            WaqfaConfig()
        }
    }

    fun restoreActiveSessions(
        context: Context,
        repository: WaqfaRepository,
        notificationBridge: WaqfaSessionNotificationBridge
    ): WaqfaRestoreResult {
        return try {
            val now = TrustedTimeProvider.currentTimeMillis(context)
            val allActive = repository.getAllActiveSessionsBlocking()
            val restoredByPackage = mutableMapOf<String, WaqfaSession>()
            val pendingDbClosures = mutableListOf<Pair<Long, String>>()

            for (session in allActive) {
                if (session.isExpired(now)) {
                    val action = if (session.isPaused && session.isIdleExpired(now)) {
                        WaqfaSession.ACTION_IDLE_EXPIRED
                    } else {
                        WaqfaSession.ACTION_USER_EARLY_EXIT
                    }
                    notificationBridge.cancelSessionAlarmsAndWarning(session.packageName)
                    pendingDbClosures.add(session.id to action)
                } else {
                    val existing = restoredByPackage[session.packageName]
                    if (existing == null) {
                        restoredByPackage[session.packageName] = session
                    } else if (session.startedAtTrustedMs >= existing.startedAtTrustedMs) {
                        pendingDbClosures.add(existing.id to WaqfaSession.ACTION_USER_EARLY_EXIT)
                        restoredByPackage[session.packageName] = session
                    } else {
                        pendingDbClosures.add(session.id to WaqfaSession.ACTION_USER_EARLY_EXIT)
                    }
                }
            }

            for (session in restoredByPackage.values) {
                if (!session.isOpenSession) {
                    if (session.isPaused) {
                        WaqfaAlarmScheduler.schedulePausedIdleExpiryAlarm(context, session)
                    } else {
                        WaqfaAlarmScheduler.scheduleSessionTimeoutAlarm(context, session)
                        WaqfaAlarmScheduler.schedulePreTimeoutWarningAlarm(context, session)
                    }
                }
                Timber.tag(TAG).i(
                    "Restored active Waqfa session from DB for ${session.packageName} (isOpen=${session.isOpenSession}, isPaused=${session.isPaused})"
                )
            }

            WaqfaRestoreResult(
                restoredByPackage = restoredByPackage,
                pendingDbClosures = pendingDbClosures
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed restoring initial active Waqfa sessions from DB")
            WaqfaRestoreResult(emptyMap(), emptyList())
        }
    }
}
