package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.DialogInterface
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.databinding.BottomSheetOptionLockConfigBinding
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.locks.NfcTagScanBottomSheet
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeSetupDialog
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockBounds
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.QrExportDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.core.context.GlobalContext
import java.util.concurrent.TimeUnit

/**
 * Polished Material 3 BottomSheet for inspecting, configuring, extending, or removing
 * a v3 per-target lock rule (`page:*` or `opt:*`).
 */
class OptionLockConfigBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetOptionLockConfigBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private val timeLockEvaluator = TimeLockVaultEvaluator()
    private val inspectBinder by lazy { OptionLockInspectViewBinder(lockStore, timeLockEvaluator) }
    private val configureBinder by lazy { OptionLockConfigureViewBinder(lockStore) }

    private val targetId: String by lazy { arguments?.getString(EXTRA_TARGET_ID).orEmpty() }
    private val requestKey: String by lazy { arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY }
    private val displayTitle: String by lazy {
        val provided = arguments?.getString(EXTRA_TITLE).orEmpty()
        if (provided.isNotBlank()) provided else LockTargetLabelResolver.resolveTargetLabel(requireContext(), targetId)
    }

    private val selectedLocks = mutableSetOf<SelfControlLockType>()
    private var combinationMode: LockCombinationMode = LockCombinationMode.ALL_REQUIRED
    private var selectedTimeLockHours: Int = 24
    private var selectedDelayHours: Int = DelayedUnlockBounds.DEFAULT_HOURS
    private var customWillpowerConfig: WillpowerWindowConfig? = null
    private var isEditUnlocked: Boolean = false
    private var isSyncingToggle: Boolean = false
    private var isSyncingAdvisoryToggle: Boolean = false
    private var applyToAdvisoryToo: Boolean = false
    private var isSubmitting: Boolean = false
    private var wasLockedInInspect: Boolean = false
    private var lastDelayActionElapsedMs: Long = 0L
    private var inspectPendingEmergencyType: SelfControlLockType? = null
    private var initialSelectedLocks: Set<SelfControlLockType> = emptySet()
    private var initialCombinationMode: LockCombinationMode = LockCombinationMode.ALL_REQUIRED
    private var initialTimeLockHours: Int = 24
    private var initialDelayHours: Int = DelayedUnlockBounds.DEFAULT_HOURS
    private var initialCustomWillpowerConfig: WillpowerWindowConfig? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val configureCallbacks = object : OptionLockConfigureViewBinder.Callbacks {
        override fun onToggleLockType(type: SelfControlLockType, isCredentialReady: Boolean) {
            toggleLockType(type, isCredentialReady)
        }

        override fun onTimeLockHoursSelected(hours: Int) {
            selectedTimeLockHours = hours
            refreshHoldButtonLabel()
            dismissGuard?.syncState()
        }

        override fun onDelayHoursSelected(hours: Int) {
            selectedDelayHours = hours
            refreshHoldButtonLabel()
            dismissGuard?.syncState()
        }

        override fun onCustomizeWillpowerClicked() {
            val initial = customWillpowerConfig ?: lockStore.getWillpowerWindowConfig()
            childFragmentManager.showSafely(WillpowerWindowConfigDialog.TAG) {
                WillpowerWindowConfigDialog.newInstance(
                    requestKey = REQ_CUSTOM_WILLPOWER,
                    initialConfig = initial
                )
            }
        }

        override fun onOpenCredentialSetup(type: SelfControlLockType) {
            openCredentialSetup(type)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetOptionLockConfigBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        if (!SelfControlAccessGateRegistry.isSectionPermitted(requireContext(), SelfControlSection.LOCK_SETTINGS)) {
            showHostFeedback(R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING)
            dismissAllowingStateLoss()
            return
        }

        lockStore.clearExpiredTimeLockIfElapsed()
        restoreOrInitDraft(savedInstanceState)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { hasDraftChanges() },
            isBusy = { isSubmitting },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        binding.tvSheetTargetTitle.text = displayTitle
        registerChildResultListeners(savedInstanceState)
        setupStaticListeners()
        observeLockStoreUpdates()
        renderCurrentMode()
    }

    private fun observeLockStoreUpdates() {
        var lastLockVersion = lockStore.stateVersion.value
        var lastGrantVersion = lockStore.guardianApprovalGrantStore?.stateVersion?.value ?: 0L
        fun handleStoreChange() {
            if (isSubmitting || !isAdded || _binding == null) return
            val latestRule = lockStore.getRuleFor(targetId)
            if (!isEditUnlocked && wasLockedInInspect && !latestRule.isLocked) {
                emitChanged()
                dismissGuard?.markCompletedAndDismiss()
                return
            }
            renderCurrentMode()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    lockStore.stateVersion.collect { version ->
                        if (version != lastLockVersion) {
                            lastLockVersion = version
                            handleStoreChange()
                        }
                    }
                }
                val grantFlow = lockStore.guardianApprovalGrantStore?.stateVersion
                if (grantFlow != null) {
                    launch {
                        grantFlow.collect { version ->
                            if (version != lastGrantVersion) {
                                lastGrantVersion = version
                                handleStoreChange()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun restoreOrInitDraft(savedInstanceState: Bundle?) {
        val existingRule = lockStore.getRuleFor(targetId)
        snapshotInitialRule(existingRule)
        if (savedInstanceState != null) {
            isEditUnlocked = savedInstanceState.getBoolean(STATE_EDIT_UNLOCKED, false)
            savedInstanceState.getStringArrayList(STATE_SELECTED_LOCKS)?.forEach { key ->
                SelfControlLockType.fromKey(key)?.let { selectedLocks.add(it) }
            }
            combinationMode = LockCombinationMode.fromKey(savedInstanceState.getString(STATE_COMBINATION_MODE))
            selectedTimeLockHours = savedInstanceState.getInt(STATE_TIMELOCK_HOURS, 24)
            selectedDelayHours = savedInstanceState.getInt(STATE_DELAY_HOURS, DelayedUnlockBounds.DEFAULT_HOURS)
            if (savedInstanceState.getBoolean(STATE_HAS_CUSTOM_WP, false)) {
                val days = savedInstanceState.getIntArray(STATE_WP_DAYS)?.toSet() ?: WillpowerWindowConfig.ALL_DAYS
                val startMin = savedInstanceState.getInt(STATE_WP_START, 12 * 60)
                val endMin = savedInstanceState.getInt(STATE_WP_END, 13 * 60)
                customWillpowerConfig = WillpowerWindowConfig(days, startMin, endMin)
            }
            applyToAdvisoryToo = savedInstanceState.getBoolean(STATE_APPLY_ADVISORY_TOO, false)
        } else {
            isEditUnlocked = !existingRule.isLocked
            selectedLocks.clear()
            selectedLocks.addAll(existingRule.activeLocks)
            combinationMode = existingRule.combinationMode
            existingRule.delayedUnlockConfig?.let {
                selectedDelayHours = it.delayHours.coerceIn(
                    DelayedUnlockBounds.MIN_HOURS,
                    DelayedUnlockBounds.MAX_HOURS
                )
            }
            existingRule.timeLockConfig?.let {
                val hours = TimeUnit.MILLISECONDS.toHours(it.durationMs).toInt()
                if (hours > 0) selectedTimeLockHours = hours
            }
            customWillpowerConfig = existingRule.customWillpowerConfig
        }
    }

    private fun snapshotInitialRule(rule: TargetLockRule) {
        initialSelectedLocks = rule.activeLocks.toSet()
        initialCombinationMode = rule.combinationMode
        initialTimeLockHours = rule.timeLockConfig
            ?.let { TimeUnit.MILLISECONDS.toHours(it.durationMs).toInt() }
            ?.takeIf { it > 0 }
            ?: 24
        initialDelayHours = rule.delayedUnlockConfig?.delayHours
            ?.coerceIn(DelayedUnlockBounds.MIN_HOURS, DelayedUnlockBounds.MAX_HOURS)
            ?: DelayedUnlockBounds.DEFAULT_HOURS
        initialCustomWillpowerConfig = rule.customWillpowerConfig
    }

    private fun hasDraftChanges(): Boolean {
        if (!isEditUnlocked) return false
        if (selectedLocks != initialSelectedLocks) return true
        if (selectedLocks.size >= 2 && combinationMode != initialCombinationMode) return true
        if (SelfControlLockType.TIME_LOCK_VAULT in selectedLocks && selectedTimeLockHours != initialTimeLockHours) return true
        if (SelfControlLockType.DELAYED_UNLOCK in selectedLocks && selectedDelayHours != initialDelayHours) return true
        if (SelfControlLockType.WILLPOWER_WINDOW in selectedLocks && customWillpowerConfig != initialCustomWillpowerConfig) return true
        if (applyToAdvisoryToo) return true
        return false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_EDIT_UNLOCKED, isEditUnlocked)
        outState.putStringArrayList(STATE_SELECTED_LOCKS, ArrayList(selectedLocks.map { it.storageKey }))
        outState.putString(STATE_COMBINATION_MODE, combinationMode.storageKey)
        outState.putInt(STATE_TIMELOCK_HOURS, selectedTimeLockHours)
        outState.putInt(STATE_DELAY_HOURS, selectedDelayHours)
        outState.putBoolean(STATE_APPLY_ADVISORY_TOO, applyToAdvisoryToo)
        val wp = customWillpowerConfig
        outState.putBoolean(STATE_HAS_CUSTOM_WP, wp != null)
        if (wp != null) {
            outState.putIntArray(STATE_WP_DAYS, wp.allowedDays.toIntArray())
            outState.putInt(STATE_WP_START, wp.startMinuteOfDay)
            outState.putInt(STATE_WP_END, wp.endMinuteOfDay)
        }
        selfControlGuard.exportPendingFlow(reqUnlockToManageKey())?.let {
            outState.putBundle(STATE_PENDING_UNLOCK_FLOW, it)
        }
    }

    private fun passDelayActionDebounce(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDelayActionElapsedMs < DELAY_ACTION_DEBOUNCE_MS) return false
        lastDelayActionElapsedMs = now
        return true
    }

    private fun setupStaticListeners() {
        binding.toggleSheetCombination.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isSyncingToggle || !isChecked) return@addOnButtonCheckedListener
            HisnHaptics.toggle(binding.toggleSheetCombination)
            combinationMode = if (checkedId == R.id.btnSheetModeOr) {
                LockCombinationMode.ANY_ONE
            } else {
                LockCombinationMode.ALL_REQUIRED
            }
            updateCombinationUi()
            dismissGuard?.syncState()
        }

        binding.btnSheetSave.onConfirmed = {
            handleSaveClicked(applyToAdvisoryToo = applyToAdvisoryToo && binding.cardSmartAdvisory.isVisible)
        }
        binding.btnSheetRemove.setOnClickListener { handleRemoveClicked() }
        binding.cbSmartAdvisoryApply.setOnCheckedChangeListener { buttonView, isChecked ->
            if (isSyncingAdvisoryToggle) return@setOnCheckedChangeListener
            HisnHaptics.toggle(buttonView)
            applyToAdvisoryToo = isChecked
            dismissGuard?.syncState()
        }
        binding.btnInspectCancelEmergency.setOnClickListener {
            val emergencyType = inspectPendingEmergencyType ?: return@setOnClickListener
            if (!passDelayActionDebounce() || isSubmitting) return@setOnClickListener
            HisnHaptics.confirm(it)
            isSubmitting = true
            setMutationsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO + NonCancellable) {
                        lockStore.cancelEmergencyRecovery(emergencyType)
                    }
                    if (!isAdded) return@launch
                    emitChanged()
                    if (_binding == null) return@launch
                    HisnFeedback.show(binding.root, R.string.gate_secret_emergency_cancelled_toast, HisnFeedback.Severity.INFO)
                    renderCurrentMode()
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null) {
                        setMutationsEnabled(true)
                    }
                }
            }
        }
        binding.btnInspectRevokeGuardianGrant.setOnClickListener {
            if (!passDelayActionDebounce() || isSubmitting) return@setOnClickListener
            HisnHaptics.confirm(it)
            isSubmitting = true
            setMutationsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val (remoteResult, locallyConsumed) = withContext(Dispatchers.IO + NonCancellable) {
                        val repo = GlobalContext.getOrNull()?.getOrNull<UnlockRequestRepository>()
                        val result = repo?.markGrantConsumed(targetId)
                        val grantStore = lockStore.guardianApprovalGrantStore
                        val consumed = if (result == null || result.isFailure) {
                            grantStore?.consumeGrant(targetId) != null ||
                                grantStore?.getState(targetId)?.requestStatus ==
                                com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus.CONSUMED
                        } else {
                            true
                        }
                        result to consumed
                    }
                    if (remoteResult != null && remoteResult.isFailure) {
                        Timber.w(
                            remoteResult.exceptionOrNull(),
                            "Remote markGrantConsumed failed for %s (locallyConsumed=%s)",
                            targetId,
                            locallyConsumed
                        )
                    }
                    if (!isAdded) return@launch
                    emitChanged()
                    if (_binding == null) return@launch
                    if (locallyConsumed) {
                        HisnFeedback.show(binding.root, R.string.toast_guardian_grant_revoked, HisnFeedback.Severity.INFO)
                    } else {
                        HisnFeedback.show(binding.root, R.string.toast_guardian_unlock_failed, HisnFeedback.Severity.ERROR)
                    }
                    renderCurrentMode()
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null) {
                        setMutationsEnabled(true)
                    }
                }
            }
        }
        binding.btnInspectCancelDelay.setOnClickListener {
            if (!passDelayActionDebounce() || isSubmitting) return@setOnClickListener
            HisnHaptics.confirm(it)
            isSubmitting = true
            setMutationsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO + NonCancellable) {
                        lockStore.cancelDelayedUnlock(targetId)
                    }
                    if (!isAdded) return@launch
                    emitChanged()
                    if (_binding == null) return@launch
                    HisnFeedback.show(binding.root, R.string.lock_sheet_delay_cancelled_toast, HisnFeedback.Severity.INFO)
                    renderCurrentMode()
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null) {
                        setMutationsEnabled(true)
                    }
                }
            }
        }
        binding.btnInspectStartDelay.setOnClickListener {
            if (!passDelayActionDebounce() || isSubmitting) return@setOnClickListener
            HisnHaptics.confirm(it)
            isSubmitting = true
            setMutationsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val started = withContext(Dispatchers.IO + NonCancellable) {
                        lockStore.requestDelayedUnlock(targetId)
                    }
                    if (!isAdded) return@launch
                    if (started) {
                        emitChanged()
                        if (_binding == null) return@launch
                        HisnFeedback.show(binding.root, R.string.lock_sheet_delay_started_toast, HisnFeedback.Severity.SUCCESS)
                        renderCurrentMode()
                    }
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null) {
                        setMutationsEnabled(true)
                    }
                }
            }
        }
        binding.btnInspectExtendTimeLock.setOnClickListener {
            val remaining = currentActiveTimeLockRemainingMs()
            childFragmentManager.showSafely(TimeLockVaultConfigDialog.TAG) {
                TimeLockVaultConfigDialog.newInstance(
                    requestKey = REQ_EXTEND_TIMELOCK,
                    isExtending = true,
                    currentRemainingMs = remaining
                )
            }
        }
        binding.btnInspectManageOrRemove.setOnClickListener {
            val act = activity ?: return@setOnClickListener
            if (!SelfControlAccessGateRegistry.isSectionPermitted(act, SelfControlSection.LOCK_SETTINGS)) {
                HisnFeedback.show(binding.root, R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING)
                return@setOnClickListener
            }
            if (isTimeLockCurrentlyActive(lockStore.getRuleFor(targetId))) {
                enterEditModeFromCurrentRule()
                return@setOnClickListener
            }
            selfControlGuard.requireUnlockForTarget(
                activity = act,
                fragmentManager = childFragmentManager,
                lifecycleOwner = viewLifecycleOwner,
                requestKey = reqUnlockToManageKey(),
                targetId = targetId,
                section = SelfControlSection.LOCK_SETTINGS
            ) { result ->
                if (result.granted && isAdded && _binding != null) {
                    lockStore.consumeVerifiedTargetAccess(targetId)
                    enterEditModeFromCurrentRule()
                }
            }
        }
    }

    private fun registerChildResultListeners(savedInstanceState: Bundle?) {
        val act = activity
        if (act != null) {
            selfControlGuard.reattachPendingUnlock(
                activity = act,
                fragmentManager = childFragmentManager,
                lifecycleOwner = viewLifecycleOwner,
                requestKey = reqUnlockToManageKey(),
                savedPendingBundle = savedInstanceState?.getBundle(STATE_PENDING_UNLOCK_FLOW)
            ) { result ->
                if (result.granted && isAdded && _binding != null) {
                    lockStore.consumeVerifiedTargetAccess(targetId)
                    enterEditModeFromCurrentRule()
                }
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_CUSTOM_WILLPOWER, viewLifecycleOwner) { _, bundle ->
            if (!isAdded || _binding == null) return@setFragmentResultListener
            if (bundle.getBoolean(WillpowerWindowConfigDialog.RESULT_KEY_CANCELLED, false)) return@setFragmentResultListener
            val days = bundle.getIntArray(WillpowerWindowConfigDialog.RESULT_KEY_DAYS)?.toSet()
                ?: WillpowerWindowConfig.ALL_DAYS
            val startMin = bundle.getInt(WillpowerWindowConfigDialog.RESULT_KEY_START_MIN, 12 * 60)
            val endMin = bundle.getInt(WillpowerWindowConfigDialog.RESULT_KEY_END_MIN, 13 * 60)
            customWillpowerConfig = WillpowerWindowConfig(days, startMin, endMin)
            selectedLocks.add(SelfControlLockType.WILLPOWER_WINDOW)
            renderConfigureMode()
        }

        childFragmentManager.setFragmentResultListener(REQ_SECRET_SETUP, viewLifecycleOwner) { _, bundle ->
            if (!isAdded || _binding == null) return@setFragmentResultListener
            if (bundle.getBoolean(SecretCodeSetupDialog.RESULT_KEY_CONFIGURED, false)) {
                selectedLocks.add(SelfControlLockType.RANDOM_SECRET_CODE)
                renderConfigureMode()
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_NFC_REGISTER, viewLifecycleOwner) { _, bundle ->
            if (!isAdded || _binding == null) return@setFragmentResultListener
            if (!bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_CANCELLED, false) && lockStore.hasNfcTagConfigured()) {
                selectedLocks.add(SelfControlLockType.NFC_TAG)
                renderConfigureMode()
            }
        }

        childFragmentManager.setFragmentResultListener(QrExportDialog.REQUEST_KEY_SETUP_COMPLETED, viewLifecycleOwner) { _, bundle ->
            if (!isAdded || _binding == null) return@setFragmentResultListener
            if (bundle.getBoolean(QrExportDialog.RESULT_KEY_ENABLED, false) && lockStore.isQrReadyForUse()) {
                selectedLocks.add(SelfControlLockType.QR_CODE)
                renderConfigureMode()
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_EXTEND_TIMELOCK, viewLifecycleOwner) { _, bundle ->
            if (!isAdded || _binding == null || isSubmitting) return@setFragmentResultListener
            val ctx = context ?: return@setFragmentResultListener
            if (bundle.getBoolean(TimeLockVaultConfigDialog.RESULT_KEY_CANCELLED, false)) return@setFragmentResultListener
            val durationMs = bundle.getLong(TimeLockVaultConfigDialog.RESULT_KEY_DURATION_MS, 0L)
            if (durationMs <= 0L) return@setFragmentResultListener
            val appCtx = ctx.applicationContext ?: ctx
            isSubmitting = true
            setMutationsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val extended = withContext(Dispatchers.IO + NonCancellable) {
                        val nowTrusted = TrustedTimeProvider.currentTimeMillis(appCtx)
                        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
                        val targetUnlock = if (isTrusted) nowTrusted + durationMs else 0L
                        lockStore.extendTimeLockForTarget(targetId, targetUnlock, durationMs)
                    }
                    if (!isAdded) return@launch
                    if (extended) {
                        emitChanged()
                        if (_binding == null) return@launch
                        HisnFeedback.show(binding.root, R.string.lock_sheet_timelock_extended_toast, HisnFeedback.Severity.SUCCESS)
                        renderCurrentMode()
                    } else if (_binding != null) {
                        HisnFeedback.show(binding.root, R.string.lock_timelock_extend_rejected, HisnFeedback.Severity.WARNING)
                    }
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null) {
                        setMutationsEnabled(true)
                    }
                }
            }
        }
    }

    private fun enterEditModeFromCurrentRule() {
        val rule = lockStore.getRuleFor(targetId)
        snapshotInitialRule(rule)
        isEditUnlocked = true
        selectedLocks.clear()
        selectedLocks.addAll(rule.activeLocks)
        combinationMode = rule.combinationMode
        selectedDelayHours = initialDelayHours
        selectedTimeLockHours = initialTimeLockHours
        customWillpowerConfig = rule.customWillpowerConfig
        renderCurrentMode()
        dismissGuard?.syncState()
    }

    private fun currentPolicy(): DevicePolicyBundle? = context?.let { ctx ->
        runCatching { PolicyRepository.getInstance(ctx.applicationContext ?: ctx).getCurrentPolicy() }
            .onFailure { timber.log.Timber.tag(TAG).w(it, "Failed loading current policy") }
            .getOrNull()
    }

    private fun isGuardianControlled(existingRule: TargetLockRule, policy: DevicePolicyBundle?): Boolean =
        policy?.isEffectivelySupervised == true &&
            (SelfControlLockType.GUARDIAN_APPROVAL in existingRule.activeLocks ||
                policy.guardianLockModeFor(targetId) != null)

    private fun renderCurrentMode() {
        val ctx = context ?: return
        if (_binding == null) return
        val existingRule = lockStore.getRuleFor(targetId)
        val policy = currentPolicy()
        val hasActiveTimeLock = isTimeLockCurrentlyActive(existingRule)
        val guardianControlled = isGuardianControlled(existingRule, policy)
        if (!isEditUnlocked && existingRule.isLocked) {
            wasLockedInInspect = true
            binding.tvSheetSubtitle.setText(R.string.lock_sheet_inspect_title)
            binding.ivSheetHeaderIcon.setImageResource(
                if (hasActiveTimeLock) R.drawable.ic_lock_hourglass else R.drawable.ic_lock_closed_rounded
            )
            binding.layoutInspectMode.isVisible = true
            binding.layoutConfigureMode.isVisible = false
            binding.barConfigureActions.isVisible = false
            val inspectState = inspectBinder.render(
                context = ctx,
                binding = binding,
                targetId = targetId,
                rule = existingRule,
                hasActiveTimeLock = hasActiveTimeLock,
                isGuardianControlled = guardianControlled,
                policy = policy
            )
            inspectPendingEmergencyType = inspectState.pendingEmergencyType
        } else {
            wasLockedInInspect = false
            inspectPendingEmergencyType = null
            binding.tvSheetSubtitle.setText(LockTargetSemantics.resolveBehavior(targetId).configurePromptRes)
            binding.ivSheetHeaderIcon.setImageResource(R.drawable.ic_lock_open_rounded)
            binding.layoutInspectMode.isVisible = false
            binding.layoutConfigureMode.isVisible = true
            binding.barConfigureActions.isVisible = true
            renderConfigureMode()
        }
    }

    private fun renderConfigureMode() {
        val ctx = context ?: return
        if (_binding == null) return
        val existingRule = lockStore.getRuleFor(targetId)
        val policy = currentPolicy()
        val hasActiveTimeLock = isTimeLockCurrentlyActive(existingRule)
        val guardianControlled = isGuardianControlled(existingRule, policy)
        if (guardianControlled) {
            selectedLocks.add(SelfControlLockType.GUARDIAN_APPROVAL)
        }
        val draft = OptionLockConfigureViewBinder.DraftState(
            targetId = targetId,
            selectedLocks = selectedLocks.toSet(),
            selectedTimeLockHours = selectedTimeLockHours,
            selectedDelayHours = selectedDelayHours,
            customWillpowerConfig = customWillpowerConfig,
            hasExistingLock = existingRule.isLocked,
            hasActiveTimeLock = hasActiveTimeLock,
            isSupervised = policy?.isEffectivelySupervised == true,
            isGuardianApprovalLockedByPolicyOrExisting = guardianControlled,
            existingActiveLocks = if (hasActiveTimeLock) existingRule.activeLocks else emptySet(),
            minAllowedDelayHours = if (hasActiveTimeLock && SelfControlLockType.DELAYED_UNLOCK in existingRule.activeLocks) {
                existingRule.delayedUnlockConfig?.delayHours ?: 0
            } else {
                0
            }
        )
        configureBinder.render(ctx, binding, draft, configureCallbacks)
        isSyncingAdvisoryToggle = true
        if (!binding.cardSmartAdvisory.isVisible) {
            applyToAdvisoryToo = false
        }
        binding.cbSmartAdvisoryApply.isChecked = applyToAdvisoryToo
        isSyncingAdvisoryToggle = false
        updateCombinationUi()
        dismissGuard?.syncState()
    }

    private fun refreshHoldButtonLabel() {
        val ctx = context ?: return
        if (_binding == null) return
        val existingRule = lockStore.getRuleFor(targetId)
        val policy = currentPolicy()
        val hasActiveTimeLock = isTimeLockCurrentlyActive(existingRule)
        val guardianControlled = isGuardianControlled(existingRule, policy)
        val draft = OptionLockConfigureViewBinder.DraftState(
            targetId = targetId,
            selectedLocks = selectedLocks.toSet(),
            selectedTimeLockHours = selectedTimeLockHours,
            selectedDelayHours = selectedDelayHours,
            customWillpowerConfig = customWillpowerConfig,
            hasExistingLock = existingRule.isLocked,
            hasActiveTimeLock = hasActiveTimeLock,
            isSupervised = policy?.isEffectivelySupervised == true,
            isGuardianApprovalLockedByPolicyOrExisting = guardianControlled,
            existingActiveLocks = if (hasActiveTimeLock) existingRule.activeLocks else emptySet(),
            minAllowedDelayHours = if (hasActiveTimeLock && SelfControlLockType.DELAYED_UNLOCK in existingRule.activeLocks) {
                existingRule.delayedUnlockConfig?.delayHours ?: 0
            } else {
                0
            }
        )
        configureBinder.updateHoldButton(ctx, binding, draft)
    }

    private fun toggleLockType(type: SelfControlLockType, isCredentialReady: Boolean) {
        if (_binding == null || isSubmitting) return
        val existingRule = lockStore.getRuleFor(targetId)
        val hasActiveTimeLock = isTimeLockCurrentlyActive(existingRule)
        if (hasActiveTimeLock && type in existingRule.activeLocks) {
            return
        }
        if (type == SelfControlLockType.GUARDIAN_APPROVAL) {
            val policy = currentPolicy()
            if (policy?.isEffectivelySupervised != true) return
            if (isGuardianControlled(existingRule, policy)) return
        }
        HisnHaptics.toggle(binding.root)
        if (type in selectedLocks) {
            selectedLocks.remove(type)
            renderConfigureMode()
        } else if (!isCredentialReady) {
            openCredentialSetup(type)
        } else {
            selectedLocks.add(type)
            renderConfigureMode()
        }
    }

    private fun openCredentialSetup(type: SelfControlLockType) {
        when (type) {
            SelfControlLockType.RANDOM_SECRET_CODE -> {
                childFragmentManager.showSafely(SecretCodeSetupDialog.TAG) {
                    SecretCodeSetupDialog.newInstance(REQ_SECRET_SETUP)
                }
            }
            SelfControlLockType.NFC_TAG -> {
                childFragmentManager.showSafely(NfcTagScanBottomSheet.TAG) {
                    NfcTagScanBottomSheet.newInstance(NfcTagScanBottomSheet.MODE_REGISTER, REQ_NFC_REGISTER)
                }
            }
            SelfControlLockType.QR_CODE -> {
                childFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
            }
            else -> Unit
        }
    }

    private fun updateCombinationUi() {
        val showCombo = selectedLocks.size >= 2
        binding.cardSheetCombination.isVisible = showCombo
        if (!showCombo) return

        val hasTimeLock = SelfControlLockType.TIME_LOCK_VAULT in selectedLocks
        if (hasTimeLock) {
            combinationMode = LockCombinationMode.ALL_REQUIRED
        }
        binding.btnSheetModeOr.isEnabled = !hasTimeLock
        binding.btnSheetModeOr.alpha = if (hasTimeLock) 0.5f else 1f

        isSyncingToggle = true
        val targetBtn = if (combinationMode == LockCombinationMode.ANY_ONE) {
            R.id.btnSheetModeOr
        } else {
            R.id.btnSheetModeAnd
        }
        if (binding.toggleSheetCombination.checkedButtonId != targetBtn) {
            binding.toggleSheetCombination.check(targetBtn)
        }
        isSyncingToggle = false

        binding.tvSheetCombinationDesc.setText(
            if (combinationMode == LockCombinationMode.ANY_ONE) {
                R.string.lock_combination_or_desc
            } else {
                R.string.lock_combination_and_desc
            }
        )
        binding.tvSheetTimeLockHardOverride.isVisible = hasTimeLock
    }

    private fun handleSaveClicked(applyToAdvisoryToo: Boolean = false) {
        if (isSubmitting) return
        val ctx = context ?: return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.LOCK_SETTINGS)) {
            HisnFeedback.show(binding.root, R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING)
            return
        }
        if (isGuardianControlled(lockStore.getRuleFor(targetId), currentPolicy())) {
            HisnFeedback.show(binding.root, R.string.lock_guardian_controlled_hint, HisnFeedback.Severity.WARNING)
            return
        }
        if (selectedLocks.isEmpty()) {
            handleRemoveClicked()
            return
        }

        isSubmitting = true

        val missingCred = selectedLocks.firstOrNull { !configureBinder.isCredentialReady(it) }
        if (missingCred != null) {
            isSubmitting = false
            HisnFeedback.show(binding.root, R.string.lock_sheet_credential_missing_toast, HisnFeedback.Severity.WARNING)
            openCredentialSetup(missingCred)
            return
        }

        val appCtx = ctx.applicationContext ?: ctx
        val policy = currentPolicy()
        val rule = buildRuleFromDraft()
        setMutationsEnabled(false)

        viewLifecycleOwner.lifecycleScope.launch {
            var completedAndDismissed = false
            try {
                val (saved, isDo, appliedCompanions) = withContext(Dispatchers.IO + NonCancellable) {
                    val ok = lockStore.setRuleFor(targetId, rule)
                    if (!ok) {
                        val deviceOwner = DeviceOwnerSaveGate.isDeviceOwner(appCtx)
                        Triple(false, deviceOwner, 0)
                    } else {
                        var applied = 0
                        if (applyToAdvisoryToo) {
                            LockTargetIds.advisoryLoopholeTargetsFor(targetId)
                                .filter { !lockStore.isTargetEffectivelyLocked(it, policy) }
                                .forEach { companionId ->
                                    if (lockStore.setRuleFor(companionId, rule)) {
                                        applied++
                                    }
                                }
                        }
                        Triple(true, true, applied)
                    }
                }
                if (!isAdded) return@launch
                if (!saved) {
                    if (_binding == null) return@launch
                    val host = activity
                    if (host != null && !isDo) {
                        DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(host)
                    } else {
                        HisnFeedback.show(binding.root, R.string.lock_sheet_save_failed_toast, HisnFeedback.Severity.ERROR)
                    }
                    return@launch
                }

                completedAndDismissed = true
                emitChanged()
                if (applyToAdvisoryToo) {
                    if (appliedCompanions > 0) {
                        showHostFeedback(
                            getString(R.string.lock_sheet_advisory_applied, appliedCompanions),
                            HisnFeedback.Severity.SUCCESS
                        )
                    }
                } else {
                    showHostFeedback(R.string.lock_sheet_saved_toast, HisnFeedback.Severity.SUCCESS)
                }
                _binding?.let { HisnHaptics.confirm(it.root) }
                dismissGuard?.markCompletedAndDismiss()
            } finally {
                if (!completedAndDismissed) {
                    isSubmitting = false
                    if (isAdded && _binding != null) {
                        setMutationsEnabled(true)
                    }
                }
            }
        }
    }

    private fun handleRemoveClicked() {
        if (isSubmitting) return
        val ctx = context ?: return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.LOCK_SETTINGS)) {
            HisnFeedback.show(binding.root, R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING)
            return
        }
        if (isGuardianControlled(lockStore.getRuleFor(targetId), currentPolicy())) {
            HisnFeedback.show(binding.root, R.string.lock_guardian_controlled_hint, HisnFeedback.Severity.WARNING)
            return
        }
        isSubmitting = true
        val appCtx = ctx.applicationContext ?: ctx
        setMutationsEnabled(false)

        viewLifecycleOwner.lifecycleScope.launch {
            var completedAndDismissed = false
            try {
                val (removed, isDo, hasGuardianLock) = withContext(Dispatchers.IO + NonCancellable) {
                    val ok = lockStore.removeRuleFor(targetId)
                    if (ok) {
                        Triple(true, true, false)
                    } else {
                        val deviceOwner = DeviceOwnerSaveGate.isDeviceOwner(appCtx)
                        val guardianLocked = SelfControlLockType.GUARDIAN_APPROVAL in lockStore.getRuleFor(targetId).activeLocks
                        Triple(false, deviceOwner, guardianLocked)
                    }
                }
                if (!isAdded) return@launch
                if (removed) {
                    completedAndDismissed = true
                    emitChanged()
                    _binding?.let { HisnHaptics.confirm(it.root) }
                    showHostFeedback(R.string.lock_sheet_removed_toast, HisnFeedback.Severity.INFO)
                    dismissGuard?.markCompletedAndDismiss()
                } else {
                    if (_binding == null) return@launch
                    val host = activity
                    if (host != null && !isDo) {
                        DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(host)
                    } else {
                        val msgRes = if (hasGuardianLock) {
                            R.string.lock_sheet_guardian_locked_note
                        } else {
                            R.string.lock_sheet_timelock_locked_note
                        }
                        HisnFeedback.show(binding.root, msgRes, HisnFeedback.Severity.WARNING)
                    }
                }
            } finally {
                if (!completedAndDismissed) {
                    isSubmitting = false
                    if (isAdded && _binding != null) {
                        setMutationsEnabled(true)
                    }
                }
            }
        }
    }

    private fun setMutationsEnabled(enabled: Boolean) {
        val b = _binding ?: return
        if (!enabled) {
            b.btnSheetSave.cancelActiveHold()
        }
        b.btnSheetSave.setHoldEnabled(
            enabled = enabled && selectedLocks.isNotEmpty(),
            disabledLabel = if (selectedLocks.isEmpty()) getString(R.string.lock_hold_cta_select_condition) else null
        )
        b.btnSheetRemove.isEnabled = enabled
        b.cbSmartAdvisoryApply.isEnabled = enabled
        b.btnInspectStartDelay.isEnabled = enabled
        b.btnInspectCancelDelay.isEnabled = enabled
        b.btnInspectCancelEmergency.isEnabled = enabled
        b.btnInspectRevokeGuardianGrant.isEnabled = enabled
        b.btnInspectExtendTimeLock.isEnabled = enabled
        dismissGuard?.syncState()
    }

    private fun buildRuleFromDraft(): TargetLockRule {
        val ctx = requireContext()
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(ctx.applicationContext ?: ctx)
        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
        val nowElapsed = SystemClock.elapsedRealtime()
        val existingRule = lockStore.getRuleFor(targetId)

        val timeLockCfg = if (SelfControlLockType.TIME_LOCK_VAULT in selectedLocks) {
            val durationMs = TimeUnit.HOURS.toMillis(selectedTimeLockHours.toLong().coerceAtLeast(1L))
            val existingCfg = existingRule.timeLockConfig
            if (existingCfg != null && isTimeLockCurrentlyActive(existingRule)) {
                val status = timeLockEvaluator.evaluate(existingCfg, nowTrusted, isTrusted, nowElapsed)
                if (durationMs > status.remainingMs) {
                    TimeLockVaultConfig(
                        unlockAtTrustedMs = if (isTrusted) nowTrusted + durationMs else 0L,
                        startedAtElapsedMs = nowElapsed,
                        durationMs = durationMs,
                        isOfflineMonotonic = !isTrusted,
                        accumulatedElapsedMs = 0L
                    )
                } else {
                    existingCfg
                }
            } else {
                TimeLockVaultConfig(
                    unlockAtTrustedMs = if (isTrusted) nowTrusted + durationMs else 0L,
                    startedAtElapsedMs = nowElapsed,
                    durationMs = durationMs,
                    isOfflineMonotonic = !isTrusted,
                    accumulatedElapsedMs = 0L
                )
            }
        } else {
            null
        }

        val delayCfg = if (SelfControlLockType.DELAYED_UNLOCK in selectedLocks) {
            DelayedUnlockConfig(
                delayHours = selectedDelayHours.coerceIn(
                    DelayedUnlockBounds.MIN_HOURS,
                    DelayedUnlockBounds.MAX_HOURS
                )
            )
        } else {
            null
        }

        val wpCfg = if (SelfControlLockType.WILLPOWER_WINDOW in selectedLocks) {
            customWillpowerConfig
        } else {
            null
        }

        return TargetLockRule(
            activeLocks = selectedLocks.toSet(),
            combinationMode = if (selectedLocks.size >= 2) combinationMode else LockCombinationMode.ALL_REQUIRED,
            timeLockConfig = timeLockCfg,
            delayedUnlockConfig = delayCfg,
            customWillpowerConfig = wpCfg
        )
    }

    private fun isTimeLockCurrentlyActive(rule: TargetLockRule): Boolean {
        val cfg = rule.timeLockConfig ?: return false
        if (SelfControlLockType.TIME_LOCK_VAULT !in rule.activeLocks || !cfg.isConfigured) return false
        val ctx = context ?: return false
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(ctx.applicationContext ?: ctx)
        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
        return timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, SystemClock.elapsedRealtime()).isLocked
    }

    private fun currentActiveTimeLockRemainingMs(): Long {
        val cfg = lockStore.getRuleFor(targetId).timeLockConfig ?: return 0L
        val ctx = context ?: return 0L
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(ctx.applicationContext ?: ctx)
        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
        return timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, SystemClock.elapsedRealtime()).remainingMs
    }

    private fun emitChanged() {
        if (!isAdded) return
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(
                RESULT_KEY_TARGET_ID to targetId,
                RESULT_KEY_CHANGED to true
            )
        )
    }

    private fun showHostFeedback(messageRes: Int, severity: HisnFeedback.Severity) {
        val anchor = activity?.findViewById<View>(android.R.id.content) ?: _binding?.root ?: return
        HisnFeedback.show(anchor, messageRes, severity)
    }

    private fun showHostFeedback(message: CharSequence, severity: HisnFeedback.Severity) {
        val anchor = activity?.findViewById<View>(android.R.id.content) ?: _binding?.root ?: return
        HisnFeedback.show(anchor, message, severity)
    }

    private fun reqUnlockToManageKey(): String = "req_unlock_manage_$targetId"

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        _binding?.btnSheetSave?.cancelActiveHold()
        _binding?.btnSheetSave?.onConfirmed = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "OptionLockConfigBottomSheet"
        const val EXTRA_TARGET_ID = "extra_target_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_REQUEST_KEY = "extra_request_key"
        const val DEFAULT_REQUEST_KEY = "option_lock_config_changed"
        const val RESULT_KEY_TARGET_ID = "result_target_id"
        const val RESULT_KEY_CHANGED = "result_changed"

        private const val DELAY_ACTION_DEBOUNCE_MS = 500L

        private const val REQ_CUSTOM_WILLPOWER = "req_sheet_custom_willpower"
        private const val REQ_SECRET_SETUP = "req_sheet_secret_setup"
        private const val REQ_NFC_REGISTER = "req_sheet_nfc_register"
        private const val REQ_EXTEND_TIMELOCK = "req_sheet_extend_timelock"

        private const val STATE_EDIT_UNLOCKED = "state_edit_unlocked"
        private const val STATE_SELECTED_LOCKS = "state_selected_locks"
        private const val STATE_COMBINATION_MODE = "state_combination_mode"
        private const val STATE_TIMELOCK_HOURS = "state_timelock_hours"
        private const val STATE_DELAY_HOURS = "state_delay_hours"
        private const val STATE_HAS_CUSTOM_WP = "state_has_custom_wp"
        private const val STATE_WP_DAYS = "state_wp_days"
        private const val STATE_WP_START = "state_wp_start"
        private const val STATE_WP_END = "state_wp_end"
        private const val STATE_APPLY_ADVISORY_TOO = "state_apply_advisory_too"
        private const val STATE_PENDING_UNLOCK_FLOW = "state_pending_unlock_flow"

        fun newInstance(
            targetId: String,
            title: String? = null,
            requestKey: String = DEFAULT_REQUEST_KEY
        ): OptionLockConfigBottomSheet = OptionLockConfigBottomSheet().apply {
            arguments = bundleOf(
                EXTRA_TARGET_ID to targetId,
                EXTRA_TITLE to title,
                EXTRA_REQUEST_KEY to requestKey
            )
        }
    }
}
