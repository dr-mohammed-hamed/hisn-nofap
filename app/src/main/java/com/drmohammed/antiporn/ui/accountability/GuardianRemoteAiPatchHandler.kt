package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.AiPolicyPatchMerger
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.ai.core.policy.RemoteAiPolicyPatchRequest
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.ui.common.HisnFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Handles remote Screen AI policy draft queuing, conflict resolution, and patch dispatch
 * for [GuardianControlViewModel].
 */
internal class GuardianRemoteAiPatchHandler(
    private val application: Application,
    private val uiState: MutableStateFlow<GuardianControlUiState>,
    private val events: Channel<GuardianControlEvent>,
    private val scopeProvider: () -> CoroutineScope,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
    private val mainDispatcherProvider: () -> CoroutineDispatcher,
    private val isOnlineNowProvider: () -> (Context) -> Boolean,
    private val guardianUidProvider: () -> () -> String?,
    private val guardianNameProvider: () -> () -> String,
    private val remoteAiPatchPusherProvider: () -> suspend (
        RemoteAiPolicyPatchRequest, DevicePolicyBundle, String?, String?
    ) -> AiPolicyMergeOutcome,
    private val scheduleDerivedComputation: (GuardianControlUiState) -> Unit
) {

    private data class QueuedSheetAiResult(
        val wardId: String,
        val enabled: Boolean?,
        val sensitivity: String?,
        val protectionLevel: String?,
        val baseEnabled: Boolean? = null,
        val baseSensitivity: String? = null,
        val baseProtectionLevel: String? = null
    )

    private val pendingAiPatchLock = Any()
    private var pendingRemoteAiPatch: RemoteAiPolicyPatchRequest? = null
    private var queuedSheetAiResult: QueuedSheetAiResult? = null

    fun clearDrafts() {
        synchronized(pendingAiPatchLock) {
            pendingRemoteAiPatch = null
            queuedSheetAiResult = null
        }
    }

    fun consumeHasPendingDrafts(): Boolean = synchronized(pendingAiPatchLock) {
        val had = pendingRemoteAiPatch != null || queuedSheetAiResult != null
        pendingRemoteAiPatch = null
        queuedSheetAiResult = null
        had
    }

    fun pendingRemoteAiPatchForTest(): RemoteAiPolicyPatchRequest? =
        synchronized(pendingAiPatchLock) { pendingRemoteAiPatch }

    fun hasQueuedSheetAiResultForTest(): Boolean =
        synchronized(pendingAiPatchLock) { queuedSheetAiResult != null }

    suspend fun drainPendingAiChangesAfterLoad(
        activeWardId: String,
        baseline: DevicePolicyBundle?,
        isAccessDenied: Boolean
    ) {
        val (queuedSheet, queuedAiPatch) = synchronized(pendingAiPatchLock) {
            val sheet = queuedSheetAiResult
            val patch = pendingRemoteAiPatch
            queuedSheetAiResult = null
            pendingRemoteAiPatch = null
            sheet to patch
        }
        if (queuedSheet != null) {
            if (queuedSheet.wardId != activeWardId) return
            if (baseline != null && !isAccessDenied) {
                updateScreenAiSettingsFromSheet(
                    queuedSheet.enabled,
                    queuedSheet.sensitivity,
                    queuedSheet.protectionLevel,
                    queuedSheet.wardId,
                    queuedSheet.baseEnabled,
                    queuedSheet.baseSensitivity,
                    queuedSheet.baseProtectionLevel
                )
            } else sendSaveFailed()
            return
        }
        if (queuedAiPatch != null) {
            if (queuedAiPatch.wardId != activeWardId) return
            if (baseline != null && !isAccessDenied) replayPendingRemoteAiPatch(queuedAiPatch, baseline)
            else sendSaveFailed()
        }
    }

    private fun replayPendingRemoteAiPatch(
        queued: RemoteAiPolicyPatchRequest,
        latestBaseline: DevicePolicyBundle
    ) {
        if (queued.isNoOp()) return
        val activeWardId = uiState.value.wardId
        if (queued.wardId != activeWardId || activeWardId.isBlank()) return
        var acquired = false
        var previousEnabled = false
        uiState.update { current ->
            if (current.isSaving || current.wardId != queued.wardId) {
                current
            } else {
                acquired = true
                previousEnabled = current.isScreenAiEnabledGlobally
                current.copy(
                    isScreenAiEnabledGlobally = queued.updatedEnabled ?: current.isScreenAiEnabledGlobally,
                    isSaving = true
                )
            }
        }
        if (!acquired) return
        dispatchRemoteAiPatch(queued, latestBaseline, previousEnabled)
    }

    fun updateScreenAiSettingsFromSheet(
        enabled: Boolean?,
        sensitivity: String?,
        protectionLevel: String? = null,
        targetWardIdOverride: String? = null,
        baseEnabledOverride: Boolean? = null,
        baseSensitivityOverride: String? = null,
        baseProtectionLevelOverride: String? = null
    ) {
        val parsedSensitivity = if (sensitivity != null) {
            AiSensitivity.parseStrictOrNull(sensitivity)?.wireValue ?: run {
                scopeProvider().launch { sendInvalidInput() }
                return
            }
        } else {
            null
        }
        var acquired = false
        var shouldQueue = false
        var wasSaving = false
        var wasNoOp = false
        var wardMismatch = false
        var invalidInput = false
        var hasNonBlankWardId = false
        var baseline: DevicePolicyBundle? = null
        var previousEnabled = false
        var targetWardId = ""
        var patchRequest: RemoteAiPolicyPatchRequest? = null

        uiState.update { current ->
            acquired = false
            shouldQueue = false
            wasSaving = false
            wasNoOp = false
            wardMismatch = false
            invalidInput = false
            val currentWardId = current.wardId
            hasNonBlankWardId = currentWardId.isNotBlank()
            baseline = null
            previousEnabled = false
            targetWardId = ""
            patchRequest = null

            when {
                !targetWardIdOverride.isNullOrBlank() && currentWardId.isNotBlank() &&
                    targetWardIdOverride != currentWardId -> {
                    wardMismatch = true
                    current
                }
                currentWardId.isBlank() -> current
                current.isLoading || (current.initialPolicySnapshot == null && !current.isAccessDenied && !current.isOffline) -> {
                    shouldQueue = true
                    targetWardId = currentWardId
                    current
                }
                current.isSaving -> {
                    wasSaving = true
                    current
                }
                current.initialPolicySnapshot == null -> current
                else -> {
                    val base = current.initialPolicySnapshot
                    val effectiveBaseEnabled = baseEnabledOverride ?: base.isScreenAiEnabledGlobally
                    val effectiveBaseSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(
                        baseSensitivityOverride ?: base.screenAiSensitivity
                    )
                    val effectiveBaseLevelRaw = baseProtectionLevelOverride ?: base.screenAiProtectionLevel
                    val effectiveBaseLevelNorm = AiProtectionLevel.normalizeForRoundTrip(effectiveBaseLevelRaw)
                    val normalizedProtectionLevelWrite = if (protectionLevel != null) {
                        val incomingNorm = AiProtectionLevel.normalizeForRoundTrip(protectionLevel)
                        if (incomingNorm == effectiveBaseLevelNorm) null
                        else AiProtectionLevel.parseStrictOrNull(protectionLevel)?.wireValue ?: run {
                            invalidInput = true
                            return@update current
                        }
                    } else null
                    val request = RemoteAiPolicyPatchRequest(
                        wardId = currentWardId,
                        baseEnabled = effectiveBaseEnabled,
                        baseProtectionLevel = effectiveBaseLevelRaw,
                        baseSensitivity = effectiveBaseSensitivity,
                        updatedEnabled = enabled?.takeIf { it != effectiveBaseEnabled },
                        updatedProtectionLevel = normalizedProtectionLevelWrite,
                        updatedSensitivity = parsedSensitivity?.takeIf { it != effectiveBaseSensitivity }
                    )
                    if (request.isNoOp()) {
                        wasNoOp = true
                        current
                    } else {
                        acquired = true
                        baseline = base
                        previousEnabled = current.isScreenAiEnabledGlobally
                        targetWardId = currentWardId
                        patchRequest = request
                        current.copy(
                            isScreenAiEnabledGlobally = request.updatedEnabled ?: current.isScreenAiEnabledGlobally,
                            isSaving = true
                        )
                    }
                }
            }
        }

        if (invalidInput) { scopeProvider().launch { sendInvalidInput() }; return }
        if (wardMismatch) { Timber.tag(TAG).w("Ignored cross-ward AI patch result"); return }
        if (shouldQueue) {
            synchronized(pendingAiPatchLock) {
                queuedSheetAiResult = QueuedSheetAiResult(
                    wardId = targetWardId,
                    enabled = enabled,
                    sensitivity = parsedSensitivity,
                    protectionLevel = protectionLevel,
                    baseEnabled = baseEnabledOverride,
                    baseSensitivity = baseSensitivityOverride,
                    baseProtectionLevel = baseProtectionLevelOverride
                )
            }
            return
        }
        if (wasNoOp) { clearDrafts(); return }
        val safeBaseline = baseline
        val safeRequest = patchRequest
        if (!acquired || safeBaseline == null || safeRequest == null) {
            if (wasSaving) {
                scopeProvider().launch {
                    events.send(GuardianControlEvent.ShowFeedbackRes(R.string.guardian_policy_save_in_progress, HisnFeedback.Severity.WARNING))
                }
            } else if (hasNonBlankWardId) {
                scopeProvider().launch { sendSaveFailed() }
            }
            return
        }
        dispatchRemoteAiPatch(safeRequest, safeBaseline, previousEnabled)
    }

    private fun dispatchRemoteAiPatch(
        safeRequest: RemoteAiPolicyPatchRequest,
        safeBaseline: DevicePolicyBundle,
        previousEnabled: Boolean
    ) {
        scopeProvider().launch(ioDispatcherProvider()) {
            try {
                if (!isOnlineNowProvider()(application)) {
                    storeOfflineDraft(safeRequest)
                    withContext(mainDispatcherProvider()) {
                        if (uiState.value.wardId != safeRequest.wardId) return@withContext
                        revertAiToggle(safeRequest.wardId, previousEnabled)
                        sendOfflineDraftKept()
                    }
                    return@launch
                }
                val outcome = remoteAiPatchPusherProvider()(
                    safeRequest,
                    safeBaseline,
                    guardianUidProvider()(),
                    guardianNameProvider()()
                )
                withContext(mainDispatcherProvider()) {
                    if (uiState.value.wardId != safeRequest.wardId) return@withContext
                    handleMergeOutcome(safeRequest, previousEnabled, outcome)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error updating AI Shield settings from sheet")
                if (uiState.value.wardId == safeRequest.wardId) {
                    revertAiToggle(safeRequest.wardId, previousEnabled)
                    sendSaveFailed()
                }
            } finally {
                uiState.update {
                    if (it.wardId != safeRequest.wardId) it else it.copy(isSaving = false)
                }
            }
        }
    }

    private suspend fun handleMergeOutcome(
        safeRequest: RemoteAiPolicyPatchRequest,
        previousEnabled: Boolean,
        outcome: AiPolicyMergeOutcome
    ) {
        when (outcome) {
            is AiPolicyMergeOutcome.Merged -> {
                clearPendingIfMatches(safeRequest.wardId)
                val pushedPolicy = outcome.policy
                var nextState: GuardianControlUiState? = null
                val ackConfirmed = outcome.wardAckConfirmed ||
                    AiPolicyPatchMerger.isWardVersionAcknowledged(
                        outcome.savedVersion,
                        uiState.value.acknowledgedVersion
                    )
                uiState.update {
                    if (it.wardId != safeRequest.wardId) it
                    else it.copy(
                        currentPolicy = pushedPolicy,
                        initialPolicySnapshot = pushedPolicy.copy(),
                        isScreenAiEnabledGlobally = pushedPolicy.isScreenAiEnabledGlobally,
                        version = pushedPolicy.version,
                        isSaving = false
                    ).also { s -> nextState = s }
                }
                val updatedState = nextState ?: return
                scheduleDerivedComputation(updatedState)
                events.send(
                    GuardianControlEvent.ShowFeedbackRes(
                        if (ackConfirmed) R.string.guardian_ai_sheet_saved_applied
                        else R.string.guardian_ai_sheet_saved_unconfirmed,
                        HisnFeedback.Severity.SUCCESS
                    )
                )
            }
            is AiPolicyMergeOutcome.Conflict -> {
                clearPendingIfMatches(safeRequest.wardId)
                revertAiToggle(safeRequest.wardId, previousEnabled)
                events.send(
                    GuardianControlEvent.ShowActionFeedbackRes(
                        resId = R.string.guardian_ai_sheet_conflict_reload,
                        actionResId = R.string.guardian_ai_sheet_reload_action,
                        severity = HisnFeedback.Severity.WARNING
                    )
                )
            }
            is AiPolicyMergeOutcome.Offline -> {
                storeOfflineDraft(safeRequest)
                revertAiToggle(safeRequest.wardId, previousEnabled)
                sendOfflineDraftKept()
            }
            is AiPolicyMergeOutcome.InvalidInput -> {
                revertAiToggle(safeRequest.wardId, previousEnabled)
                sendInvalidInput()
            }
            is AiPolicyMergeOutcome.Unauthorized,
            is AiPolicyMergeOutcome.Error -> {
                revertAiToggle(safeRequest.wardId, previousEnabled)
                sendSaveFailed()
            }
        }
    }

    private fun storeOfflineDraft(request: RemoteAiPolicyPatchRequest) {
        synchronized(pendingAiPatchLock) {
            if (uiState.value.wardId == request.wardId) pendingRemoteAiPatch = request
        }
    }

    private fun clearPendingIfMatches(wardId: String) {
        synchronized(pendingAiPatchLock) {
            if (pendingRemoteAiPatch?.wardId == wardId) pendingRemoteAiPatch = null
        }
    }

    private fun revertAiToggle(wardId: String, previousEnabled: Boolean) {
        uiState.update {
            if (it.wardId != wardId) it
            else it.copy(isScreenAiEnabledGlobally = previousEnabled, isSaving = false)
        }
    }

    private suspend fun sendInvalidInput() {
        events.send(GuardianControlEvent.ShowFeedbackRes(R.string.guardian_ai_sheet_invalid_input, HisnFeedback.Severity.ERROR))
    }

    private suspend fun sendOfflineDraftKept() {
        events.send(GuardianControlEvent.ShowFeedbackRes(R.string.toast_remote_save_offline_draft_kept, HisnFeedback.Severity.WARNING))
    }

    private suspend fun sendSaveFailed() {
        events.send(GuardianControlEvent.ShowFeedbackRes(R.string.toast_guardian_policy_save_failed, HisnFeedback.Severity.ERROR))
    }

    companion object {
        private const val TAG = "AntiPorn_GuardianVM"
    }
}
