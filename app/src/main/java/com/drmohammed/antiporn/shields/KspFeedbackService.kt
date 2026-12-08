package com.drmohammed.antiporn.shields

import androidx.enterprise.feedback.KeyedAppState
import androidx.enterprise.feedback.KeyedAppStatesService
import androidx.enterprise.feedback.ReceivedKeyedAppState
import com.drmohammed.antiporn.core.engine.SystemAppsHealingManager
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber

/**
 * Receives Android Enterprise Keyed App States feedback from Samsung Knox Service Plugin (KSP)
 * and records exact policy results and numeric error codes into the Black Box diagnostic log.
 */
class KspFeedbackService : KeyedAppStatesService() {

    override fun onReceive(states: Collection<ReceivedKeyedAppState>, requestSync: Boolean) {
        val safeContext = applicationContext ?: this
        val recordedCount = processStates(states, requestSync) { isError, formatted ->
            if (isError) {
                Timber.tag(TAG).e("KSP feedback error received: %s", formatted)
            } else {
                Timber.tag(TAG).i("KSP feedback received: %s", formatted)
            }
            BlackBoxRecorder.record(
                context = safeContext,
                tag = BlackBoxRecorder.TAG_DPM,
                actionName = "KSP_FEEDBACK_STATE",
                isSuccess = !isError,
                errorDetails = if (isError) formatted else null,
                metadata = formatted
            )
        }
        if (recordedCount == 0) {
            Timber.tag(TAG).d("Ignored %d non-KSP feedback state(s)", states.size)
            return
        }

        val kspStates = states.filter { it.packageName == SamsungGalaxyStoreHelper.KSP_PACKAGE }
            .take(MAX_STATES_PER_BATCH)
        val firstError = kspStates.firstOrNull { it.severity == KeyedAppState.SEVERITY_ERROR }
        val galaxyStoreSuccessState = if (firstError == null) {
            kspStates.lastOrNull {
                KspFeedbackStore.isSuccessForGalaxyStore(it.severity, it.key, it.message)
            }
        } else {
            null
        }
        val stateToPersist = firstError ?: galaxyStoreSuccessState
        if (stateToPersist != null) {
            KspFeedbackStore.recordState(
                context = safeContext,
                severity = stateToPersist.severity,
                key = stateToPersist.key,
                message = stateToPersist.message,
                data = stateToPersist.data
            )
        }

        if (galaxyStoreSuccessState != null) {
            KspDnsBypassManager.clear(safeContext, reconcileVpn = true)
            val storeLaunchable = runCatching {
                safeContext.packageManager?.getLaunchIntentForPackage(SamsungGalaxyStoreHelper.GALAXY_STORE_PACKAGE) != null
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed checking Galaxy Store launch intent")
            }.getOrDefault(false)
            if (!storeLaunchable) {
                SystemAppsHealingManager.healPreInstalledStoresAsync(safeContext, force = true)
            }
        }
    }

    companion object {
        private const val TAG = "KspFeedbackService"
        internal const val MAX_STATES_PER_BATCH = 25

        internal fun processStates(
            states: Collection<ReceivedKeyedAppState>,
            requestSync: Boolean,
            onRecord: (isError: Boolean, formatted: String) -> Unit
        ): Int {
            val kspStates = states.filter { it.packageName == SamsungGalaxyStoreHelper.KSP_PACKAGE }
            if (kspStates.isEmpty()) return 0

            val cappedStates = if (kspStates.size > MAX_STATES_PER_BATCH) {
                Timber.tag(TAG).w(
                    "Truncating KSP feedback batch from %d to %d states",
                    kspStates.size,
                    MAX_STATES_PER_BATCH
                )
                kspStates.take(MAX_STATES_PER_BATCH)
            } else {
                kspStates
            }

            for (state in cappedStates) {
                val isError = state.severity == KeyedAppState.SEVERITY_ERROR
                val formatted = KspFeedbackFormatter.formatState(
                    key = state.key,
                    severity = state.severity,
                    message = state.message,
                    data = state.data,
                    requestSync = requestSync
                )
                onRecord(isError, formatted)
            }
            return cappedStates.size
        }
    }
}

internal object KspFeedbackFormatter {
    private const val MAX_FIELD_LEN = 300

    fun formatState(
        key: String?,
        severity: Int,
        message: String?,
        data: String?,
        requestSync: Boolean
    ): String {
        val severityLabel = when (severity) {
            KeyedAppState.SEVERITY_ERROR -> "ERROR"
            KeyedAppState.SEVERITY_INFO -> "INFO"
            else -> "UNKNOWN($severity)"
        }
        val safeKey = sanitize(key, 100)
        val safeMsg = sanitize(message, MAX_FIELD_LEN)
        val safeData = sanitize(data, MAX_FIELD_LEN)
        return "severity=$severityLabel, sync=$requestSync, key=$safeKey, msg=$safeMsg, data=$safeData"
    }

    private fun sanitize(raw: String?, maxLen: Int): String {
        val cleaned = raw
            ?.replace("\r", " ")
            ?.replace("\n", " ")
            ?.replace("|", "/")
            ?.trim()
            .orEmpty()
        if (cleaned.isEmpty()) return "-"
        return if (cleaned.length > maxLen) cleaned.take(maxLen) + "..." else cleaned
    }
}
