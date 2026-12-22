package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import android.os.PowerManager
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import timber.log.Timber

/**
 * جسر اختيار الجلسة الأساسية ومزامنة الإشعار المستمر وإلغاء منبهات/تنبيهات الجلسة.
 */
internal class WaqfaSessionNotificationBridge(
    private val context: Context
) {

    @Volatile
    private var lastPostedKey: OngoingNotificationKey? = null

    fun readForegroundSnapshot(): Pair<String?, Set<String>> {
        val bus = runCatching { ForegroundAppEventBus.getInstance(context) }
            .onFailure { Timber.tag(TAG).w(it, "ForegroundAppEventBus unavailable while reading foreground snapshot") }
            .getOrNull()
        return bus?.activePackage?.value to (bus?.visiblePackages?.value ?: emptySet())
    }

    fun selectPrimarySession(
        sessions: Map<String, WaqfaSession>,
        preferredForegroundPackage: String? = null
    ): WaqfaSession? {
        if (sessions.isEmpty()) return null
        val foregroundPkg = preferredForegroundPackage
            ?: runCatching { ForegroundAppEventBus.getInstance(context).activePackage.value }
                .onFailure { Timber.tag(TAG).w(it, "ForegroundAppEventBus unavailable while selecting primary session") }
                .getOrNull()
        if (!foregroundPkg.isNullOrBlank()) {
            sessions[foregroundPkg]?.let { return it }
        }
        return sessions.values
            .filter { !it.isPaused }
            .maxByOrNull { it.startedAtTrustedMs }
            ?: sessions.values.maxByOrNull { it.pausedAtTrustedMs ?: it.startedAtTrustedMs }
    }

    fun syncOngoingNotification(
        sessions: Map<String, WaqfaSession>,
        preferredForegroundPackage: String? = null,
        force: Boolean = false
    ) {
        val primary = selectPrimarySession(sessions, preferredForegroundPackage)
        if (primary == null) {
            if (force || lastPostedKey != null) {
                lastPostedKey = null
                WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
            }
            return
        }
        val nextKey = OngoingNotificationKey(
            id = primary.id,
            packageName = primary.packageName,
            isPaused = primary.isPaused,
            plannedEndAtTrustedMs = primary.plannedEndAtTrustedMs,
            remainingActiveMs = if (primary.isPaused) primary.remainingActiveMs else 0L
        )
        if (!force && nextKey == lastPostedKey) return
        lastPostedKey = nextKey
        WaqfaNotificationHelper.postOngoingSessionNotification(context, primary)
    }

    fun cancelAllOngoingAndWarnings() {
        lastPostedKey = null
        WaqfaNotificationHelper.cancelOngoingSessionNotification(context)
        WaqfaNotificationHelper.cancelPreTimeoutWarningNotification(context)
    }

    fun cancelSessionAlarmsAndWarning(packageName: String) {
        WaqfaAlarmScheduler.cancelSessionTimeoutAlarm(context, packageName)
        WaqfaAlarmScheduler.cancelPreTimeoutWarningAlarm(context, packageName)
        WaqfaAlarmScheduler.cancelPausedIdleExpiryAlarm(context, packageName)
        WaqfaNotificationHelper.cancelPreTimeoutWarningNotification(context, packageName)
    }

    fun isPackageCurrentlyVisible(packageName: String): Boolean {
        val (activePkg, visiblePkgs) = readForegroundSnapshot()
        return activePkg == packageName || visiblePkgs.contains(packageName)
    }

    fun isPackageCurrentlyActiveOnScreen(packageName: String): Boolean {
        if (!isPackageCurrentlyVisible(packageName)) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive ?: true
    }

    private data class OngoingNotificationKey(
        val id: Long,
        val packageName: String,
        val isPaused: Boolean,
        val plannedEndAtTrustedMs: Long,
        val remainingActiveMs: Long
    )

    companion object {
        private const val TAG = "AntiPorn_WaqfaSessionMgr"
    }
}
