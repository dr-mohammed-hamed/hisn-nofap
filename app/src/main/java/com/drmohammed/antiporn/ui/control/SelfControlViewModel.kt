package com.drmohammed.antiporn.ui.control

import android.app.Application
import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.accessibility.control.resolveAccessibilityShieldStatus
import com.drmohammed.antiporn.accessibility.control.resolveWaqfaRuntimeStatus
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewForegroundWatcher
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.fortress.model.ActiveModesSnapshot
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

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
    private var hubSummariesJob: Job? = null
    private var activeModesJob: Job? = null
    private var loadPolicyJob: Job? = null
    private var pendingApprovalsJob: Job? = null
    private val deferredRejectionTracker = DeferredRejectionTracker()
    private val committingPackages: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val commitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
                refreshHubSummaries()
            }
        }
    }

    private fun observeActiveFortressFlow() {
        viewModelScope.launch {
            FortressSessionController.activeSessionFlow.collect {
                refreshHubSummaries()
            }
        }
    }

    fun refreshActiveModesSnapshot() {
        val app = getApplication<Application>()
        activeModesJob?.cancel()
        activeModesJob = viewModelScope.launch(Dispatchers.IO) {
            val policy = policyRepository.getCurrentPolicy()
            val snapshot = EffectiveRestrictionResolver.getActiveModesSnapshot(
                context = app,
                policy = policy
            )
            _uiState.update { it.copy(activeModesSnapshot = snapshot) }
        }
    }

    /**
     * Recomputes all hub tile live status summaries and active modes snapshot off the main thread.
     * Cancels any previous in-flight aggregation to handle rapid `onResume()` or policy bursts.
     */
    fun refreshHubSummaries() {
        val app = getApplication<Application>()
        activeModesJob?.cancel()
        hubSummariesJob?.cancel()
        hubSummariesJob = viewModelScope.launch(Dispatchers.IO) {
            val policy = policyRepository.getCurrentPolicy()
            val snapshot = EffectiveRestrictionResolver.getActiveModesSnapshot(
                context = app,
                policy = policy
            )
            val isDeviceOwner = DeviceOwnerSaveGate.isDeviceOwner(app)
            val isA11yBound = HisnAccessibilityService.instance != null
            val isA11yEnabledInSettings = AccessibilitySelfActivator.isServiceEnabledInSettings(app)
            val isStandbyHealthy = OnDemandA11yController.isStandbyHealthy(app)
            val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(app)
            val hasUsageStats = CurfewForegroundWatcher.hasUsageStatsPermission(app)
            val strings = HubSummaryStrings.fromContext(app)
            val summaries = withContext(Dispatchers.Default) {
                buildHubSummaries(
                    policy = policy,
                    activeModesSnapshot = snapshot,
                    strings = strings,
                    isDeviceOwner = isDeviceOwner,
                    isA11yBound = isA11yBound,
                    isA11yEnabledInSettings = isA11yEnabledInSettings,
                    isStandbyHealthy = isStandbyHealthy,
                    canWriteSecureSettings = canWriteSecure,
                    hasUsageStats = hasUsageStats
                )
            }
            _uiState.update {
                it.copy(
                    activeModesSnapshot = snapshot,
                    hubSummaries = summaries
                )
            }
        }
    }

    fun checkGateAndRefresh() {
        val app = getApplication<Application>()
        val isLocked = !SelfControlAccessGateRegistry.isSelfControlPermitted(app)

        _uiState.update { it.copy(isLocked = isLocked) }

        if (!isLocked) {
            loadCurrentPolicy()
            loadPendingApprovals()
        }
    }

    fun loadCurrentPolicy() {
        loadPolicyJob?.cancel()
        loadPolicyJob = viewModelScope.launch(Dispatchers.IO) {
            val policy = policyRepository.getCurrentPolicy()
            withContext(Dispatchers.Main) {
                _uiState.update { current ->
                    current.copy(
                        policy = policy,
                        initialSnapshot = policy,
                        hasUnsavedChanges = false
                    )
                }
                refreshHubSummaries()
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
        pendingApprovalsJob?.cancel()
        pendingApprovalsJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val allPending = approvalRepository.getActualLocalPendingApprovals()
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        val liveHidden = deferredRejectionTracker.snapshot() + committingPackages
                        it.copy(
                            pendingRejectedPackages = liveHidden,
                            pendingApprovalsCount = allPending.count { p -> p.packageName !in liveHidden }
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error fetching pending approvals")
            }
        }
    }

    fun hasPendingDeferredRejections(): Boolean = deferredRejectionTracker.snapshot().isNotEmpty()

    /**
     * Marks [packageName] as deferred-rejected locally while the Undo Snackbar is displayed.
     * No DB or Firestore write occurs until the Snackbar dismisses or the screen flushes.
     */
    fun deferAppRejection(packageName: String) {
        if (!deferredRejectionTracker.defer(packageName)) return
        val hidden = deferredRejectionTracker.snapshot() + committingPackages
        _uiState.update { current ->
            current.copy(
                pendingRejectedPackages = hidden,
                pendingApprovalsCount = (current.pendingApprovalsCount - 1).coerceAtLeast(0)
            )
        }
    }

    /**
     * Cancels a deferred rejection when the user taps Undo — zero DB or Firestore churn.
     */
    fun undoAppRejection(packageName: String) {
        if (!deferredRejectionTracker.undo(packageName)) return
        val hidden = deferredRejectionTracker.snapshot() + committingPackages
        _uiState.update { it.copy(pendingRejectedPackages = hidden) }
        loadPendingApprovals()
    }

    /**
     * Atomically commits a single deferred rejection to DB + Firestore on a non-cancelling scope.
     * Safe to invoke from Snackbar dismissal or teardown; guarantees at-most-once execution.
     */
    fun commitDeferredRejection(
        packageName: String,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        if (!deferredRejectionTracker.consumeForCommit(packageName)) return
        committingPackages.add(packageName)
        val hidden = deferredRejectionTracker.snapshot() + committingPackages
        _uiState.update { it.copy(pendingRejectedPackages = hidden) }
        commitScope.launch {
            val ok = try {
                withContext(NonCancellable) {
                    approvalRepository.recordRejection(packageName, "SELF", syncToCloud = true)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Deferred rejection commit failed for %s", packageName)
                false
            } finally {
                committingPackages.remove(packageName)
            }
            loadPendingApprovals()
            if (onResult != null) {
                withContext(Dispatchers.Main) {
                    onResult(ok)
                }
            }
        }
    }

    /**
     * Flushes all remaining deferred rejections immediately (e.g., on `onStop()` or `onCleared()`).
     */
    fun flushPendingRejections(onFailure: ((String) -> Unit)? = null) {
        val packages = deferredRejectionTracker.drainAllForCommit()
        if (packages.isEmpty()) return
        committingPackages.addAll(packages)
        _uiState.update { it.copy(pendingRejectedPackages = committingPackages.toSet()) }
        packages.forEach { pkg ->
            commitScope.launch {
                val ok = try {
                    withContext(NonCancellable) {
                        approvalRepository.recordRejection(pkg, "SELF", syncToCloud = true)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Flushed rejection commit failed for %s", pkg)
                    false
                } finally {
                    committingPackages.remove(pkg)
                }
                loadPendingApprovals()
                if (!ok && onFailure != null) {
                    withContext(Dispatchers.Main) {
                        onFailure(pkg)
                    }
                }
            }
        }
    }

    override fun onCleared() {
        flushPendingRejections()
        super.onCleared()
    }

    fun setQrLoading(isLoading: Boolean) {
        _uiState.update { it.copy(isQrLoading = isLoading) }
    }

    /**
     * Thread-safe tracker guaranteeing deferred rejections are committed at most once
     * and never committed after an Undo.
     */
    internal class DeferredRejectionTracker {
        private val lock = Any()
        private val pending = linkedSetOf<String>()

        fun defer(packageName: String): Boolean = synchronized(lock) {
            pending.add(packageName)
        }

        fun undo(packageName: String): Boolean = synchronized(lock) {
            pending.remove(packageName)
        }

        fun consumeForCommit(packageName: String): Boolean = synchronized(lock) {
            pending.remove(packageName)
        }

        fun drainAllForCommit(): List<String> = synchronized(lock) {
            if (pending.isEmpty()) return emptyList()
            val drained = pending.toList()
            pending.clear()
            drained
        }

        fun snapshot(): Set<String> = synchronized(lock) {
            pending.toSet()
        }
    }

    internal data class HubSummaryStrings(
        val enabled: String,
        val disabled: String,
        val preview: String = disabled,
        val previewDraft: String = preview,
        val savedPendingPermission: String = enabled,
        val sensitivityStrict: String,
        val sensitivityBalanced: String,
        val sensitivityQuiet: String,
        val webActive: (dnsLabel: String, ruleCount: Int) -> String,
        val appsCounts: (frozenCount: Int, timedCount: Int) -> String,
        val fortressesCounts: (totalCount: Int, activeCount: Int) -> String,
        val curfewActive: (startTime: String, endTime: String) -> String,
        val waqfaActive: (appsCount: Int) -> String,
        val pageShieldActive: (pagesCount: Int) -> String,
        val wordShieldActive: (wordsCount: Int) -> String,
        val aiShieldActive: (sensitivityLabel: String) -> String
    ) {
        companion object {
            fun fromContext(context: Context): HubSummaryStrings {
                val localized = context.withAppLocale()
                val balancedShort = localized.getString(R.string.ai_sensitivity_balanced)
                    .substringBefore('(')
                    .trim()
                return HubSummaryStrings(
                    enabled = localized.getString(R.string.self_control_status_enabled),
                    disabled = localized.getString(R.string.self_control_status_disabled),
                    preview = localized.getString(R.string.self_control_status_preview),
                    previewDraft = localized.getString(R.string.self_control_status_preview_draft),
                    savedPendingPermission = localized.getString(R.string.self_control_summary_saved_pending_perm),
                    sensitivityStrict = localized.getString(R.string.ai_sensitivity_strict),
                    sensitivityBalanced = balancedShort.ifEmpty { localized.getString(R.string.ai_sensitivity_balanced) },
                    sensitivityQuiet = localized.getString(R.string.ai_sensitivity_quiet),
                    webActive = { dns, count ->
                        if (count == 0) {
                            localized.getString(R.string.self_control_summary_web_active_none, dns)
                        } else {
                            localized.resources.getQuantityString(
                                R.plurals.self_control_summary_web_active_plural,
                                count,
                                dns,
                                count
                            )
                        }
                    },
                    appsCounts = { frozen, timed ->
                        localized.getString(R.string.self_control_summary_apps_counts, frozen, timed)
                    },
                    fortressesCounts = { total, active ->
                        localized.resources.getQuantityString(
                            R.plurals.self_control_summary_fortresses_counts_plural,
                            total,
                            total,
                            active
                        )
                    },
                    curfewActive = { start, end ->
                        localized.getString(R.string.self_control_summary_curfew_active, start, end)
                    },
                    waqfaActive = { count ->
                        localized.resources.getQuantityString(
                            R.plurals.self_control_summary_waqfa_active_plural,
                            count,
                            count
                        )
                    },
                    pageShieldActive = { count ->
                        localized.resources.getQuantityString(
                            R.plurals.self_control_summary_page_shield_active_plural,
                            count,
                            count
                        )
                    },
                    wordShieldActive = { count ->
                        localized.resources.getQuantityString(
                            R.plurals.self_control_summary_word_shield_active_plural,
                            count,
                            count
                        )
                    },
                    aiShieldActive = { sensitivity ->
                        localized.getString(R.string.self_control_summary_ai_shield_active, sensitivity)
                    }
                )
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_SelfCtrlVM"
        private const val MAX_SUMMARY_LENGTH = 40

        private fun capSummary(text: String): String =
            if (text.length <= MAX_SUMMARY_LENGTH) text else text.take(MAX_SUMMARY_LENGTH - 1) + "…"

        private fun resolveShortDnsLabel(dnsHost: String, fallbackDisabled: String): String {
            val host = dnsHost.trim().lowercase(Locale.ROOT)
            return when {
                host.isEmpty() -> fallbackDisabled
                host == DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST ||
                    host == DevicePolicyBundle.CONTROLD_NO_ADS_PORN_DNS_HOST ||
                    host.contains("controld") -> "ControlD"
                host == DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST ||
                    host.contains("adguard") -> "AdGuard"
                host == DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST ||
                    host.contains("cloudflare") -> "Cloudflare"
                host == DevicePolicyBundle.CLEANBROWSING_FAMILY_DNS_HOST ||
                    host.contains("cleanbrowsing") -> "CleanBrowsing"
                else -> host.take(14)
            }
        }

        private fun formatHourMinute(hour: Int, minute: Int): String =
            String.format(Locale.US, "%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))

        /**
         * Pure, unit-testable builder for [SelfControlHubSummaries].
         * All strings are concise (<= 40 chars) and safe for empty/default policies.
         */
        internal fun buildHubSummaries(
            policy: DevicePolicyBundle,
            activeModesSnapshot: ActiveModesSnapshot,
            strings: HubSummaryStrings,
            isDeviceOwner: Boolean = true,
            isA11yBound: Boolean = true,
            isA11yEnabledInSettings: Boolean = true,
            isStandbyHealthy: Boolean = false,
            canWriteSecureSettings: Boolean = false,
            hasUsageStats: Boolean = true
        ): SelfControlHubSummaries {
            fun previewLabel(hasLocalConfig: Boolean): String =
                if (hasLocalConfig) strings.previewDraft else strings.preview

            val webRuleCount = policy.customBlockedUrls.size + policy.customAllowedUrls.size
            val isWebActive = policy.browserFilterMode != DevicePolicyBundle.BROWSER_FILTER_OFF ||
                policy.isFullSystemFilteringEnabled ||
                webRuleCount > 0 ||
                policy.isYouTubeRestrictedModeEnabled ||
                policy.isAdBlockingEnabled
            val webSummary = when {
                !isDeviceOwner -> previewLabel(isWebActive)
                isWebActive -> strings.webActive(resolveShortDnsLabel(policy.dnsHost, strings.disabled), webRuleCount)
                else -> strings.disabled
            }

            val frozenCount = policy.customBlacklistPackages.size
            val timedCount = policy.appTimerConfig.trackedPackages().size
            val appSummary = when {
                !isDeviceOwner -> previewLabel(frozenCount > 0 || timedCount > 0)
                frozenCount == 0 && timedCount == 0 -> strings.disabled
                else -> strings.appsCounts(frozenCount, timedCount)
            }

            val isScreenTimeActive = policy.appTimerConfig.isEffectivelyActive() ||
                policy.appScheduleConfig.isEffectivelyActive()
            val screenTimeSummary = when {
                !isDeviceOwner -> previewLabel(isScreenTimeActive)
                isScreenTimeActive -> strings.enabled
                else -> strings.disabled
            }

            val customFortressesCount = policy.fortressesConfig.getCustomFortresses().size
            val totalFortressesCount = policy.fortressesConfig.getAllOrdered().size
            val activeFortressesCount = if (activeModesSnapshot.activeFortress != null) 1 else 0
            val fortressesSummary = when {
                !isDeviceOwner -> previewLabel(customFortressesCount > 0 || activeFortressesCount > 0)
                customFortressesCount == 0 && activeFortressesCount == 0 -> strings.disabled
                else -> strings.fortressesCounts(totalFortressesCount, activeFortressesCount)
            }

            val curfewSummary = when {
                !isDeviceOwner -> previewLabel(policy.isCurfewEnabled)
                policy.isCurfewEnabled -> {
                    val start = formatHourMinute(policy.curfewStartHour, policy.curfewStartMinute)
                    val end = formatHourMinute(policy.curfewEndHour, policy.curfewEndMinute)
                    strings.curfewActive(start, end)
                }
                else -> strings.disabled
            }

            val isA11yReadyOnDemand = isA11yEnabledInSettings || isStandbyHealthy || canWriteSecureSettings

            val waqfaAppsCount = policy.waqfaConfig.targetPackages.size
            val waqfaStatus = resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = policy.waqfaConfig.isEnabled,
                hasApps = waqfaAppsCount > 0,
                isA11yActive = isA11yBound,
                isA11yReadyOnDemand = isA11yReadyOnDemand,
                hasUsageStats = hasUsageStats
            )
            val waqfaSummary = when {
                !isDeviceOwner -> previewLabel(policy.waqfaConfig.isEnabled && waqfaAppsCount > 0)
                waqfaStatus == ShieldRuntimeStatus.SAVED_PENDING_PERMISSION -> strings.savedPendingPermission
                waqfaStatus != ShieldRuntimeStatus.OFF -> strings.waqfaActive(waqfaAppsCount)
                else -> strings.disabled
            }

            val enabledPagesCount = policy.pageShieldConfig.appPolicies.values.sumOf { it.enabledPageIds.size }
            val pageShieldStatus = resolveAccessibilityShieldStatus(
                isEnabledInPolicy = policy.pageShieldConfig.isEnabled,
                hasRules = enabledPagesCount > 0,
                isServiceBoundNow = isA11yBound,
                isEnabledInSystemSettings = isA11yEnabledInSettings,
                isStandbyHealthy = isStandbyHealthy,
                canWriteSecureSettings = canWriteSecureSettings
            )
            val pageShieldSummary = when {
                !isDeviceOwner -> previewLabel(policy.pageShieldConfig.isEnabled && enabledPagesCount > 0)
                pageShieldStatus == ShieldRuntimeStatus.SAVED_PENDING_PERMISSION -> strings.savedPendingPermission
                pageShieldStatus != ShieldRuntimeStatus.OFF -> strings.pageShieldActive(enabledPagesCount)
                else -> strings.disabled
            }

            val blockedWordsCount = policy.wordShieldConfig.blockedWords.count { it.isNotBlank() }
            val wordShieldStatus = resolveAccessibilityShieldStatus(
                isEnabledInPolicy = policy.wordShieldConfig.isEnabled,
                hasRules = blockedWordsCount > 0,
                isServiceBoundNow = isA11yBound,
                isEnabledInSystemSettings = isA11yEnabledInSettings,
                isStandbyHealthy = isStandbyHealthy,
                canWriteSecureSettings = canWriteSecureSettings
            )
            val wordShieldSummary = when {
                !isDeviceOwner -> previewLabel(policy.wordShieldConfig.isEnabled && blockedWordsCount > 0)
                wordShieldStatus == ShieldRuntimeStatus.SAVED_PENDING_PERMISSION -> strings.savedPendingPermission
                wordShieldStatus != ShieldRuntimeStatus.OFF -> strings.wordShieldActive(blockedWordsCount)
                else -> strings.disabled
            }

            val aiShieldSummary = when {
                !isDeviceOwner -> previewLabel(policy.isScreenAiEnabledGlobally)
                policy.isScreenAiEnabledGlobally -> {
                    val sensLabel = when (DevicePolicyBundle.normalizeScreenAiSensitivity(policy.screenAiSensitivity)) {
                        DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT -> strings.sensitivityStrict
                        DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET -> strings.sensitivityQuiet
                        else -> strings.sensitivityBalanced
                    }
                    strings.aiShieldActive(sensLabel)
                }
                else -> strings.disabled
            }

            val hasOtherSettingsActive = policy.isDateTimeLocked ||
                !policy.isClearAppDataAllowed ||
                !policy.isDualAppsAllowed ||
                policy.isTetheringBlocked ||
                policy.isBackgroundKeepAliveEnabled ||
                policy.isRecentsLockGuardEnabled
            val otherSettingsSummary = when {
                !isDeviceOwner -> previewLabel(hasOtherSettingsActive)
                hasOtherSettingsActive -> strings.enabled
                else -> strings.disabled
            }

            return SelfControlHubSummaries(
                webFilterSummary = capSummary(webSummary),
                appManagerSummary = capSummary(appSummary),
                screenTimeSummary = capSummary(screenTimeSummary),
                fortressesSummary = capSummary(fortressesSummary),
                curfewSummary = capSummary(curfewSummary),
                waqfaSummary = capSummary(waqfaSummary),
                pageShieldSummary = capSummary(pageShieldSummary),
                wordShieldSummary = capSummary(wordShieldSummary),
                aiShieldSummary = capSummary(aiShieldSummary),
                otherSettingsSummary = capSummary(otherSettingsSummary)
            )
        }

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
