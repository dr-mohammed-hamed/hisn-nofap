package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Serializes local instant-save mutations for [RemoteAppManagerViewModel], ensuring:
 * - Rapid consecutive taps run sequentially on top of the latest committed state via [mutationMutex].
 * - Remote-mode draft edits apply atomically via `_uiState.update`.
 * - Caller-provided `onResult` callbacks always execute on [mainDispatcher] outside [mutationMutex].
 */
internal class RemoteAppManagerLocalCommitDelegate(
    private val application: Application,
    private val uiState: MutableStateFlow<RemoteAppManagerUiState>,
    private val events: Channel<RemoteAppManagerEvent>,
    private val aggregator: ManagedAppStateAggregator,
    private val saveUseCase: RemoteAppManagerSaveUseCase,
    private val mutationMutex: Mutex,
    private val activeScopeProvider: () -> CoroutineScope,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
    private val mainDispatcherProvider: () -> CoroutineDispatcher
) {

    sealed interface LocalCandidate {
        data class Apply(val candidate: RemoteAppManagerUiState) : LocalCandidate
        data class Rejected(val errorResId: Int? = null, val errorMessage: String? = null) : LocalCandidate
    }

    fun commit(
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null,
        buildCandidate: (RemoteAppManagerUiState) -> LocalCandidate
    ) {
        val initialCheck = uiState.value
        if (initialCheck.isLoading || initialCheck.isRepairing) {
            onResult?.invoke(
                LocalInstantSaveOutcome(
                    status = LocalInstantSaveStatus.FAILED_PERSIST,
                    errorResId = R.string.toast_app_manager_save_failed
                )
            )
            return
        }
        activeScopeProvider().launch(ioDispatcherProvider()) {
            val outcome = mutationMutex.withLock {
                val latest = uiState.value
                if (!latest.isLocalMode) {
                    var remoteOutcome = LocalInstantSaveOutcome(status = LocalInstantSaveStatus.NO_OP)
                    uiState.update { current ->
                        when (val built = buildCandidate(current)) {
                            is LocalCandidate.Apply -> {
                                remoteOutcome = LocalInstantSaveOutcome(
                                    status = if (built.candidate.hasUnsavedChanges) {
                                        LocalInstantSaveStatus.SAVED
                                    } else {
                                        LocalInstantSaveStatus.NO_OP
                                    }
                                )
                                built.candidate
                            }
                            is LocalCandidate.Rejected -> {
                                remoteOutcome = LocalInstantSaveOutcome(
                                    status = LocalInstantSaveStatus.REJECTED_WITH_MESSAGE,
                                    errorResId = built.errorResId,
                                    errorMessage = built.errorMessage
                                )
                                current
                            }
                        }
                    }
                    return@withLock remoteOutcome
                }
                if (latest.isLoading || latest.isRepairing) {
                    return@withLock LocalInstantSaveOutcome(
                        status = LocalInstantSaveStatus.FAILED_PERSIST,
                        errorResId = R.string.toast_app_manager_save_failed
                    )
                }
                val candidate = when (val built = buildCandidate(latest)) {
                    is LocalCandidate.Apply -> built.candidate
                    is LocalCandidate.Rejected -> {
                        return@withLock LocalInstantSaveOutcome(
                            status = LocalInstantSaveStatus.REJECTED_WITH_MESSAGE,
                            errorResId = built.errorResId,
                            errorMessage = built.errorMessage
                        )
                    }
                }
                if (!candidate.hasUnsavedChanges) {
                    return@withLock LocalInstantSaveOutcome(status = LocalInstantSaveStatus.NO_OP)
                }
                persistLocalCandidate(previousPolicy = latest.currentPolicy, candidate = candidate)
            }
            notifyOnMain(onResult, outcome)
        }
    }

    private suspend fun persistLocalCandidate(
        previousPolicy: com.drmohammed.antiporn.core.model.DevicePolicyBundle,
        candidate: RemoteAppManagerUiState
    ): LocalInstantSaveOutcome {
        uiState.update { candidate.copy(isSaving = true) }
        return try {
            when (val result = saveUseCase.saveChanges(application, candidate)) {
                is SaveChangesOutcome.Success -> {
                    val addedToBlacklist = candidate.customBlacklist - previousPolicy.customBlacklistPackages
                    val removedFromBlacklist = previousPolicy.customBlacklistPackages - candidate.customBlacklist
                    if (addedToBlacklist.isNotEmpty() || removedFromBlacklist.isNotEmpty()) {
                        kotlinx.coroutines.withTimeoutOrNull(3_000L) {
                            com.drmohammed.antiporn.data.repository.PolicyRepository
                                .getInstance(application)
                                .awaitLatestEnforcement()
                        }
                    }
                    val hiddenFallbackAdded = addedToBlacklist.any { pkg ->
                        com.drmohammed.antiporn.core.freeze.FallbackHiddenPackageStore.contains(application, pkg)
                    }
                    uiState.update { current ->
                        val updatedApps = if (addedToBlacklist.isEmpty() && removedFromBlacklist.isEmpty()) {
                            current.allApps
                        } else {
                            current.allApps.map { dto ->
                                val isHiddenNow = com.drmohammed.antiporn.core.freeze.FallbackHiddenPackageStore
                                    .contains(application, dto.packageName)
                                if (dto.isHiddenFallback != isHiddenNow) {
                                    val stillBlacklisted = candidate.customBlacklist.any { it.equals(dto.packageName, ignoreCase = true) }
                                    val nextSuspended = if (dto.isHiddenFallback && !isHiddenNow) {
                                        stillBlacklisted || dto.activeFreezeOwners.isNotEmpty()
                                    } else {
                                        dto.isSuspended || isHiddenNow
                                    }
                                    dto.copy(
                                        isHiddenFallback = isHiddenNow,
                                        isSuspended = nextSuspended
                                    )
                                } else {
                                    dto
                                }
                            }
                        }
                        RemoteAppManagerStateReducer.applyPolicyBaselines(
                            current.copy(isSaving = false, allApps = updatedApps),
                            result.updatedPolicy,
                            aggregator
                        )
                    }
                    events.send(RemoteAppManagerEvent.InstantSaveResult(success = true))
                    LocalInstantSaveOutcome(
                        status = LocalInstantSaveStatus.SAVED,
                        messageResId = if (hiddenFallbackAdded) R.string.app_control_saved_hidden_fallback else null
                    )
                }
                is SaveChangesOutcome.PartialApprovalFailure -> {
                    uiState.update {
                        RemoteAppManagerStateReducer.applyPolicyBaselines(
                            it.copy(isSaving = false),
                            result.updatedPolicy,
                            aggregator
                        )
                    }
                    events.send(
                        RemoteAppManagerEvent.InstantSaveResult(
                            success = false,
                            errorResId = R.string.toast_app_manager_save_failed
                        )
                    )
                    LocalInstantSaveOutcome(
                        status = LocalInstantSaveStatus.FAILED_PERSIST,
                        errorResId = R.string.toast_app_manager_save_failed
                    )
                }
                SaveChangesOutcome.PartialOrFailed -> {
                    rollbackToPrevious(previousPolicy)
                    LocalInstantSaveOutcome(
                        status = LocalInstantSaveStatus.FAILED_PERSIST,
                        errorResId = R.string.toast_app_manager_save_failed
                    )
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Error persisting local instant change in RemoteAppManagerViewModel")
            rollbackToPrevious(previousPolicy)
            LocalInstantSaveOutcome(
                status = LocalInstantSaveStatus.FAILED_PERSIST,
                errorResId = R.string.toast_app_manager_save_failed
            )
        }
    }

    private suspend fun rollbackToPrevious(
        previousPolicy: com.drmohammed.antiporn.core.model.DevicePolicyBundle
    ) {
        uiState.update {
            RemoteAppManagerStateReducer.applyPolicyBaselines(
                it.copy(isSaving = false),
                previousPolicy,
                aggregator
            )
        }
        events.send(
            RemoteAppManagerEvent.InstantSaveResult(
                success = false,
                errorResId = R.string.toast_app_manager_save_failed
            )
        )
    }

    private suspend fun notifyOnMain(
        onResult: ((LocalInstantSaveOutcome) -> Unit)?,
        outcome: LocalInstantSaveOutcome
    ) {
        if (onResult == null) return
        withContext(mainDispatcherProvider()) {
            onResult(outcome)
        }
    }

    private companion object {
        const val TAG = "AntiPorn_RemoteAppMgrCommit"
    }
}
