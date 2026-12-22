package com.drmohammed.antiporn.ui.control

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * ViewModel for SelfControlFragment policy editor, gate access, and active-mode unlocking.
 */
class SelfControlViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application),
    private val approvalRepository: ApprovalRepository = ApprovalRepository.getInstance(application),
    private val lockPrefs: com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs =
        org.koin.core.context.GlobalContext.getOrNull()?.get()
            ?: com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs(application),
    private val lockStore: com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore =
        org.koin.core.context.GlobalContext.getOrNull()?.get()
            ?: com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore(application, lockPrefs)
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(
        SelfControlUiState(
            policy = policyRepository.getCurrentPolicy(),
            initialSnapshot = policyRepository.getCurrentPolicy()
        )
    )
    val uiState: StateFlow<SelfControlUiState> = _uiState.asStateFlow()

    init {
        SelfControlAccessGateRegistry.setActiveGate(
            com.drmohammed.antiporn.ui.control.gate.engine.CompositeSelfControlAccessGate(lockStore)
        )
        viewModelScope.launch(Dispatchers.IO) {
            lockStore.migrateFromLegacyIfNeeded()
        }
        checkGateAndRefresh()
        observePolicyFlow()
        observeActiveFortressFlow()
    }

    private fun observePolicyFlow() {
        viewModelScope.launch {
            policyRepository.currentPolicyFlow.collect { freshPolicy ->
                val app = getApplication<Application>()
                val isLocked = !SelfControlAccessGateRegistry.isSelfControlPermitted(app)

                _uiState.update { current ->
                    val newInitial = current.initialSnapshot ?: freshPolicy
                    val hasChanges = current.hasUnsavedChanges && (current.policy != newInitial)
                    val activePolicy = if (hasChanges) current.policy else freshPolicy

                    current.copy(
                        policy = activePolicy,
                        initialSnapshot = if (hasChanges) current.initialSnapshot else freshPolicy,
                        isLocked = isLocked,
                        hasUnsavedChanges = hasChanges
                    )
                }
                refreshActiveModesSnapshot()
            }
        }
    }

    private fun observeActiveFortressFlow() {
        viewModelScope.launch {
            FortressSessionController.activeSessionFlow.collect {
                refreshActiveModesSnapshot()
            }
        }
    }

    fun refreshActiveModesSnapshot() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val policy = policyRepository.getCurrentPolicy()
            val snapshot = EffectiveRestrictionResolver.getActiveModesSnapshot(
                context = app,
                policy = policy
            )
            _uiState.update { it.copy(activeModesSnapshot = snapshot) }
        }
    }

    fun checkGateAndRefresh() {
        val app = getApplication<Application>()
        val isLocked = !SelfControlAccessGateRegistry.isSelfControlPermitted(app)

        _uiState.update { it.copy(isLocked = isLocked) }

        if (!isLocked) {
            loadCurrentPolicy()
            loadPendingApprovals()
            refreshActiveModesSnapshot()
        }
    }

    fun loadCurrentPolicy() {
        viewModelScope.launch(Dispatchers.IO) {
            val policy = policyRepository.getCurrentPolicy()
            val snapshot = EffectiveRestrictionResolver.getActiveModesSnapshot(
                context = getApplication(),
                policy = policy
            )
            withContext(Dispatchers.Main) {
                _uiState.update { current ->
                    current.copy(
                        policy = policy,
                        initialSnapshot = policy,
                        activeModesSnapshot = snapshot,
                        hasUnsavedChanges = false
                    )
                }
            }
        }
    }

    fun updateDraftPolicy(newDraft: DevicePolicyBundle) {
        _uiState.update { current ->
            val hasChanges = current.initialSnapshot?.let { snapshot ->
                newDraft != snapshot
            } ?: false

            current.copy(
                policy = newDraft,
                hasUnsavedChanges = hasChanges
            )
        }
    }

    fun savePolicy(
        policyToSave: DevicePolicyBundle,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        val baselineSnapshot = _uiState.value.initialSnapshot
        _uiState.update { it.copy(isSaving = true) }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                    applyDiffOntoLatest(
                        latest = latest,
                        baseline = baselineSnapshot,
                        draft = policyToSave
                    )
                }

                withContext(Dispatchers.Main) {
                    if (savedPolicy != null) {
                        _uiState.update { current ->
                            current.copy(
                                policy = savedPolicy,
                                initialSnapshot = savedPolicy,
                                isSaving = false,
                                hasUnsavedChanges = false
                            )
                        }
                        onComplete?.invoke(Result.success(Unit))
                    } else {
                        _uiState.update { it.copy(isSaving = false) }
                        onComplete?.invoke(Result.failure(Exception("Failed to enforce policy")))
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to persist policy bundle")
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(isSaving = false, errorMessage = e.message) }
                    onComplete?.invoke(Result.failure(e))
                }
            }
        }
    }

    fun unlockNightCurfewDirect(onResult: (Boolean) -> Unit) {
        executeModeUnlock(isFortress = false, onResult = onResult) { app ->
            CurfewEnforcer.unlockCurfewForCurrentWindowDirect(app)
        }
    }

    fun unlockNightCurfewWithQr(
        rawScannedToken: String,
        isEmergencyBypassCompleted: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        executeModeUnlock(isFortress = false, onResult = onResult) { app ->
            CurfewEnforcer.unlockCurfewForCurrentWindowWithQr(
                context = app,
                rawScannedToken = rawScannedToken,
                isEmergencyBypassCompleted = isEmergencyBypassCompleted
            )
        }
    }

    fun unlockActiveFortressDirect(onResult: (Boolean) -> Unit) {
        executeModeUnlock(isFortress = true, onResult = onResult) { app ->
            FortressSessionController.unlockActiveFortressDirectWhenAllowed(app)
        }
    }

    fun unlockActiveFortressViaVerifiedGate(onResult: (Boolean) -> Unit) {
        executeModeUnlock(isFortress = true, onResult = onResult) { app ->
            FortressSessionController.unlockActiveFortressViaVerifiedGate(app)
        }
    }

    fun unlockActiveFortressWithQr(
        rawScannedToken: String,
        isEmergencyBypassCompleted: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        executeModeUnlock(isFortress = true, onResult = onResult) { app ->
            if (isEmergencyBypassCompleted) {
                FortressSessionController.unlockActiveFortressViaEmergencyBypass(app)
            } else {
                FortressSessionController.unlockActiveFortressWithQrToken(
                    context = app,
                    rawScannedToken = rawScannedToken,
                    isEmergencyBypassCompleted = false
                )
            }
        }
    }

    private fun executeModeUnlock(
        isFortress: Boolean,
        onResult: (Boolean) -> Unit,
        action: (Application) -> Boolean
    ) {
        _uiState.update { it.copy(isModeUnlockInFlight = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val targetId = if (isFortress) {
                com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.FORTRESS_EARLY_UNLOCK
            } else {
                com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.CURFEW_EARLY_UNLOCK
            }
            val grantStore = org.koin.core.context.GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore>()
            val hadReadyGrant = grantStore?.hasValidReadyGrant(targetId) == true
            val unlocked = try {
                action(app).also { ok ->
                    if (ok) {
                        if (hadReadyGrant) {
                            grantStore.consumeGrant(targetId)
                            withContext(kotlinx.coroutines.NonCancellable) {
                                org.koin.core.context.GlobalContext.getOrNull()
                                    ?.getOrNull<com.drmohammed.antiporn.data.repository.UnlockRequestRepository>()
                                    ?.markRemoteConsumed(targetId)
                            }
                        }
                        if (isFortress) {
                            CurfewScheduler.cancelFortressEndAlarm(app)
                        }
                        CurfewEnforcer.syncBlockState(app)
                        CurfewScheduler.scheduleNextAlarms(app)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed unlocking active mode (isFortress=%b)", isFortress)
                false
            }
            val snapshot = EffectiveRestrictionResolver.getActiveModesSnapshot(
                context = app,
                policy = policyRepository.getCurrentPolicy()
            )
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        activeModesSnapshot = snapshot,
                        isModeUnlockInFlight = false
                    )
                }
                onResult(unlocked)
            }
        }
    }

    fun setModeUnlockInFlight(inFlight: Boolean) {
        _uiState.update { it.copy(isModeUnlockInFlight = inFlight) }
    }

    fun setApprovalPackageInFlight(packageName: String, inFlight: Boolean) {
        _uiState.update { current ->
            val updated = if (inFlight) {
                current.inFlightApprovalPackages + packageName
            } else {
                current.inFlightApprovalPackages - packageName
            }
            current.copy(inFlightApprovalPackages = updated)
        }
    }

    fun loadPendingApprovals() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val pending = approvalRepository.getActualLocalPendingApprovals()
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(pendingApprovalsCount = pending.size) }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error fetching pending approvals")
            }
        }
    }

    fun setQrLoading(isLoading: Boolean) {
        _uiState.update { it.copy(isQrLoading = isLoading) }
    }

    sealed interface QuickAddWordResult {
        data class Success(val isWordShieldEnabled: Boolean) : QuickAddWordResult
        data object Failed : QuickAddWordResult
    }

    /**
     * Parses and appends quick-add words to Word Shield under [policyRepository]'s state lock.
     * Runs in [viewModelScope] so configuration changes do not abort an in-flight write.
     */
    fun quickAddWordShieldWords(
        raw: String,
        onResult: (QuickAddWordResult) -> Unit
    ) {
        val parsed = WordShieldConfig.parseQuickAddWords(raw)
        if (parsed.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (!SelfControlAccessGateRegistry.isSectionPermitted(
                        policyRepository.getCurrentPolicy(),
                        SelfControlSection.WORD_SHIELD
                    )
                ) {
                    withContext(Dispatchers.Main) { onResult(QuickAddWordResult.Failed) }
                    return@launch
                }

                var latestBeforeWords: List<String>? = null
                var rejectedByGate = false
                val saved = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                    latestBeforeWords = latest.wordShieldConfig.blockedWords
                    if (!SelfControlAccessGateRegistry.isSectionPermitted(latest, SelfControlSection.WORD_SHIELD)) {
                        rejectedByGate = true
                        latest
                    } else {
                        latest.copy(
                            wordShieldConfig = latest.wordShieldConfig.withQuickAddedWords(raw)
                        )
                    }
                }

                val permitted = !rejectedByGate && saved != null &&
                    SelfControlAccessGateRegistry.isSectionPermitted(saved, SelfControlSection.WORD_SHIELD)
                val changed = saved != null && latestBeforeWords != null &&
                    saved.wordShieldConfig.blockedWords != latestBeforeWords
                val alreadyPresent = saved?.wordShieldConfig?.containsAllWordsIgnoreCase(parsed) == true
                val ok = permitted && (changed || alreadyPresent)

                val result = if (ok) {
                    QuickAddWordResult.Success(isWordShieldEnabled = saved.wordShieldConfig.isEnabled)
                } else {
                    QuickAddWordResult.Failed
                }

                checkGateAndRefresh()
                withContext(Dispatchers.Main) { onResult(result) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed to quick-add WordShield words")
                withContext(Dispatchers.Main) { onResult(QuickAddWordResult.Failed) }
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_SelfCtrlVM"

        @VisibleForTesting
        internal fun applyDiffOntoLatest(
            latest: DevicePolicyBundle,
            baseline: DevicePolicyBundle?,
            draft: DevicePolicyBundle
        ): DevicePolicyBundle {
            if (baseline == null) return draft
            if (baseline == draft) return latest

            fun <T> pick(latestVal: T, baseVal: T, draftVal: T): T =
                PolicyMergeUtils.pickIfChanged(latestVal, baseVal, draftVal)

            fun mergeSet(
                latestVal: Set<String>,
                baseVal: Set<String>,
                draftVal: Set<String>
            ): Set<String> = PolicyMergeUtils.mergeSet(latestVal, baseVal, draftVal)

            val mergedFreezeConfig = pick(
                latest.effectiveNewInstallFreezeConfig(),
                baseline.effectiveNewInstallFreezeConfig(),
                draft.effectiveNewInstallFreezeConfig()
            ).normalized()

            return latest.copy(
                curfewStartHour = pick(latest.curfewStartHour, baseline.curfewStartHour, draft.curfewStartHour),
                curfewStartMinute = pick(latest.curfewStartMinute, baseline.curfewStartMinute, draft.curfewStartMinute),
                curfewEndHour = pick(latest.curfewEndHour, baseline.curfewEndHour, draft.curfewEndHour),
                curfewEndMinute = pick(latest.curfewEndMinute, baseline.curfewEndMinute, draft.curfewEndMinute),
                isCurfewEnabled = pick(latest.isCurfewEnabled, baseline.isCurfewEnabled, draft.isCurfewEnabled),
                isWeekendCurfewEnabled = pick(
                    latest.isWeekendCurfewEnabled,
                    baseline.isWeekendCurfewEnabled,
                    draft.isWeekendCurfewEnabled
                ),
                weekendCurfewStartHour = pick(
                    latest.weekendCurfewStartHour,
                    baseline.weekendCurfewStartHour,
                    draft.weekendCurfewStartHour
                ),
                weekendCurfewStartMinute = pick(
                    latest.weekendCurfewStartMinute,
                    baseline.weekendCurfewStartMinute,
                    draft.weekendCurfewStartMinute
                ),
                weekendCurfewEndHour = pick(
                    latest.weekendCurfewEndHour,
                    baseline.weekendCurfewEndHour,
                    draft.weekendCurfewEndHour
                ),
                weekendCurfewEndMinute = pick(
                    latest.weekendCurfewEndMinute,
                    baseline.weekendCurfewEndMinute,
                    draft.weekendCurfewEndMinute
                ),
                isVpnBlackholeEnabled = pick(
                    latest.isVpnBlackholeEnabled,
                    baseline.isVpnBlackholeEnabled,
                    draft.isVpnBlackholeEnabled
                ),
                isIncognitoBlocked = pick(
                    latest.isIncognitoBlocked,
                    baseline.isIncognitoBlocked,
                    draft.isIncognitoBlocked
                ),
                lockNewInstallsUntilApproved = (mergedFreezeConfig.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL),
                newInstallFreezeConfig = mergedFreezeConfig,
                isScreenAiEnabledGlobally = pick(
                    latest.isScreenAiEnabledGlobally,
                    baseline.isScreenAiEnabledGlobally,
                    draft.isScreenAiEnabledGlobally
                ),
                screenAiSchemaVersion = pick(
                    latest.screenAiSchemaVersion,
                    baseline.screenAiSchemaVersion,
                    draft.screenAiSchemaVersion
                ),
                customBlacklistPackages = mergeSet(
                    latest.customBlacklistPackages,
                    baseline.customBlacklistPackages,
                    draft.customBlacklistPackages
                ),
                customCurfewWhitelistPackages = mergeSet(
                    latest.customCurfewWhitelistPackages,
                    baseline.customCurfewWhitelistPackages,
                    draft.customCurfewWhitelistPackages
                ),
                customAiScanPackages = mergeSet(
                    latest.customAiScanPackages,
                    baseline.customAiScanPackages,
                    draft.customAiScanPackages
                ),
                excludedAiScanPackages = mergeSet(
                    latest.excludedAiScanPackages,
                    baseline.excludedAiScanPackages,
                    draft.excludedAiScanPackages
                ),
                curfewVpnBypassPackages = mergeSet(
                    latest.curfewVpnBypassPackages,
                    baseline.curfewVpnBypassPackages,
                    draft.curfewVpnBypassPackages
                ),
                protectedAppPackages = mergeSet(
                    latest.protectedAppPackages,
                    baseline.protectedAppPackages,
                    draft.protectedAppPackages
                ),
                browserFilterMode = pick(
                    latest.browserFilterMode,
                    baseline.browserFilterMode,
                    draft.browserFilterMode
                ),
                isFullSystemFilteringEnabled = pick(
                    latest.isFullSystemFilteringEnabled,
                    baseline.isFullSystemFilteringEnabled,
                    draft.isFullSystemFilteringEnabled
                ),
                customBlockedUrls = mergeSet(
                    latest.customBlockedUrls,
                    baseline.customBlockedUrls,
                    draft.customBlockedUrls
                ),
                customAllowedUrls = mergeSet(
                    latest.customAllowedUrls,
                    baseline.customAllowedUrls,
                    draft.customAllowedUrls
                ),
                dnsHost = pick(latest.dnsHost, baseline.dnsHost, draft.dnsHost),
                isYouTubeRestrictedModeEnabled = pick(
                    latest.isYouTubeRestrictedModeEnabled,
                    baseline.isYouTubeRestrictedModeEnabled,
                    draft.isYouTubeRestrictedModeEnabled
                ),
                isForceGoogleSearchEnabled = pick(
                    latest.isForceGoogleSearchEnabled,
                    baseline.isForceGoogleSearchEnabled,
                    draft.isForceGoogleSearchEnabled
                ),
                isAdBlockingEnabled = pick(
                    latest.isAdBlockingEnabled,
                    baseline.isAdBlockingEnabled,
                    draft.isAdBlockingEnabled
                ),
                isLocalVpnFallbackEnabled = pick(
                    latest.isLocalVpnFallbackEnabled,
                    baseline.isLocalVpnFallbackEnabled,
                    draft.isLocalVpnFallbackEnabled
                ),
                isTelegramWebBlocked = pick(
                    latest.isTelegramWebBlocked,
                    baseline.isTelegramWebBlocked,
                    draft.isTelegramWebBlocked
                ),
                isBlockExternalVpnEnabled = pick(
                    latest.isBlockExternalVpnEnabled,
                    baseline.isBlockExternalVpnEnabled,
                    draft.isBlockExternalVpnEnabled
                ),
                isDateTimeLocked = pick(
                    latest.isDateTimeLocked,
                    baseline.isDateTimeLocked,
                    draft.isDateTimeLocked
                ),
                isClearAppDataAllowed = pick(
                    latest.isClearAppDataAllowed,
                    baseline.isClearAppDataAllowed,
                    draft.isClearAppDataAllowed
                ),
                isDualAppsAllowed = pick(
                    latest.isDualAppsAllowed,
                    baseline.isDualAppsAllowed,
                    draft.isDualAppsAllowed
                ),
                isGalaxyStoreVisible = pick(
                    latest.isGalaxyStoreVisible,
                    baseline.isGalaxyStoreVisible,
                    draft.isGalaxyStoreVisible
                ),
                isBackgroundKeepAliveEnabled = pick(
                    latest.isBackgroundKeepAliveEnabled,
                    baseline.isBackgroundKeepAliveEnabled,
                    draft.isBackgroundKeepAliveEnabled
                ),
                isRecentsLockGuardEnabled = pick(
                    latest.isRecentsLockGuardEnabled,
                    baseline.isRecentsLockGuardEnabled,
                    draft.isRecentsLockGuardEnabled
                ),
                isTetheringBlocked = pick(
                    latest.isTetheringBlocked,
                    baseline.isTetheringBlocked,
                    draft.isTetheringBlocked
                ),
                timeZoneId = pick(latest.timeZoneId, baseline.timeZoneId, draft.timeZoneId),
                waqfaConfig = pick(latest.waqfaConfig, baseline.waqfaConfig, draft.waqfaConfig),
                pageShieldConfig = pick(latest.pageShieldConfig, baseline.pageShieldConfig, draft.pageShieldConfig),
                wordShieldConfig = pick(latest.wordShieldConfig, baseline.wordShieldConfig, draft.wordShieldConfig),
                hiddenBrowserShieldConfig = pick(latest.hiddenBrowserShieldConfig, baseline.hiddenBrowserShieldConfig, draft.hiddenBrowserShieldConfig),
                unmanagedBrowserGuardConfig = pick(latest.unmanagedBrowserGuardConfig, baseline.unmanagedBrowserGuardConfig, draft.unmanagedBrowserGuardConfig),
                fortressesConfig = pick(latest.fortressesConfig, baseline.fortressesConfig, draft.fortressesConfig)
            )
        }
    }
}
