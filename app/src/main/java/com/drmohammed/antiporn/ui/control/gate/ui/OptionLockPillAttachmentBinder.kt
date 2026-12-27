package com.drmohammed.antiporn.ui.control.gate.ui

import android.os.SystemClock
import android.view.Gravity
import android.view.View
import androidx.appcompat.widget.Toolbar
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockBadgeState
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * Manages [HisnLockPillView] attachment, toolbar page lock pills, live store observation,
 * and click routing to Guardian info, direct unlock, or [OptionLockConfigBottomSheet].
 */
internal class OptionLockPillAttachmentBinder(
    private val activity: FragmentActivity?,
    private val fragmentManager: FragmentManager?,
    private val lifecycleOwner: LifecycleOwner?,
    private val lockStore: SelfControlLockStore,
    private val coordinator: OptionLockPendingStateCoordinator,
    private val policyProvider: () -> DevicePolicyBundle?,
    private val requestTargetUnlock: (
        requestKey: String,
        targetId: String,
        section: SelfControlSection,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit,
    private val showGuardianApprovalOnceSaveReminder: () -> Unit
) {
    private data class AttachedPill(
        val pillRef: WeakReference<HisnLockPillView>,
        val targetId: String,
        val isGuardianLocked: Boolean,
        val showUnlockedLabel: Boolean,
        val isCompactIconOnly: Boolean,
        val hideWhenUnlocked: Boolean
    )

    private val attachedPills = mutableListOf<AttachedPill>()
    private val guardianApprovalEvaluator = GuardianApprovalEvaluator()
    private var lockStoreObserverJob: Job? = null
    private var guardianGrantObserverJob: Job? = null

    fun observeLockStoreUpdates() {
        val owner = lifecycleOwner ?: return
        val act = activity ?: return
        if (lockStoreObserverJob?.isActive != true) {
            lockStoreObserverJob = owner.lifecycleScope.launch {
                owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    lockStore.stateVersion.drop(1).collect {
                        if (!act.isFinishing && !act.isDestroyed) {
                            refreshAllAttachedPills()
                        }
                    }
                }
            }
        }
        val grantStore = lockStore.guardianApprovalGrantStore
        if (grantStore != null && guardianGrantObserverJob?.isActive != true) {
            guardianGrantObserverJob = owner.lifecycleScope.launch {
                owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    grantStore.stateVersion.drop(1).collect {
                        if (!act.isFinishing && !act.isDestroyed) {
                            refreshAllAttachedPills()
                        }
                    }
                }
            }
        }
    }

    fun attachTargetLockPill(
        pill: HisnLockPillView,
        targetId: String,
        title: String,
        section: SelfControlSection,
        isGuardianLocked: Boolean,
        showUnlockedLabel: Boolean,
        isCompactIconOnly: Boolean,
        hideWhenUnlocked: Boolean,
        onRuleChanged: (() -> Unit)?
    ) {
        attachedPills.removeAll { it.pillRef.get() == null || it.pillRef.get() === pill }
        attachedPills.add(
            AttachedPill(
                pillRef = WeakReference(pill),
                targetId = targetId,
                isGuardianLocked = isGuardianLocked,
                showUnlockedLabel = showUnlockedLabel,
                isCompactIconOnly = isCompactIconOnly,
                hideWhenUnlocked = hideWhenUnlocked
            )
        )
        observeLockStoreUpdates()
        pill.bindForTarget(
            targetId = targetId,
            lockStore = lockStore,
            isGuardianLocked = isGuardianLocked,
            showUnlockedLabel = showUnlockedLabel,
            isCompactIconOnly = isCompactIconOnly,
            policy = policyProvider(),
            hideWhenUnlocked = hideWhenUnlocked
        )
        val act = activity ?: return
        val fm = fragmentManager ?: return
        val owner = lifecycleOwner ?: return
        val resultKey = "req_pill_cfg_$targetId"
        fm.setFragmentResultListener(resultKey, owner) { _, bundle ->
            if (bundle.getBoolean(OptionLockConfigBottomSheet.RESULT_KEY_CHANGED, false)) {
                refreshAllAttachedPills()
                onRuleChanged?.invoke()
            }
        }
        val directUnlockKey = "req_guardian_direct_$targetId"
        coordinator.durableSingleHandlers[directUnlockKey] = targetId to {
            showGuardianApprovalOnceSaveReminder()
            refreshAllAttachedPills()
        }
        if (isGuardianLocked) {
            pill.isClickable = true
            pill.isFocusable = true
            pill.setOnClickListener { showHardLockedInfo(fm, targetId, title) }
            return
        }
        pill.setOnClickListener {
            onPillClicked(act, fm, owner, pill, targetId, title, section, resultKey)
        }
    }

    private fun onPillClicked(
        act: FragmentActivity,
        fm: FragmentManager,
        owner: LifecycleOwner,
        pill: HisnLockPillView,
        targetId: String,
        title: String,
        section: SelfControlSection,
        resultKey: String
    ) {
        if (pill.currentBadgeState == LockBadgeState.GUARDIAN_LOCKED) {
            showHardLockedInfo(fm, targetId, title)
            return
        }
        val policy = policyProvider()
        val isSupervised = policy?.isEffectivelySupervised == true
        val guardianMode = if (isSupervised) policy.guardianLockModeFor(targetId) else null
        val hasLocalGuardian = isSupervised &&
            SelfControlLockType.GUARDIAN_APPROVAL in lockStore.getRuleFor(targetId).activeLocks
        if (guardianMode != null || hasLocalGuardian) {
            val nowTrusted = TrustedTimeProvider.currentTimeMillis(act.applicationContext ?: act)
            val evaluated = guardianApprovalEvaluator.evaluate(
                guardianMode = guardianMode,
                hasLocalGuardianApprovalLock = hasLocalGuardian,
                state = lockStore.guardianApprovalGrantStore?.getState(targetId),
                isSupervised = isSupervised,
                nowTrustedMs = nowTrusted,
                isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L,
                nowElapsedMs = SystemClock.elapsedRealtime()
            )
            val statusMode = when (evaluated) {
                GuardianApprovalEvaluator.GuardianApprovalStatus.HardLocked ->
                    GuardianLockedInfoDialogFragment.MODE_HARD_LOCKED
                is GuardianApprovalEvaluator.GuardianApprovalStatus.Pending ->
                    GuardianLockedInfoDialogFragment.MODE_APPROVAL_PENDING
                is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready ->
                    GuardianLockedInfoDialogFragment.MODE_APPROVAL_READY
                else -> GuardianLockedInfoDialogFragment.MODE_APPROVAL_IDLE
            }
            if (statusMode == GuardianLockedInfoDialogFragment.MODE_APPROVAL_IDLE) {
                launchDirectGuardianUnlock(targetId, section)
                return
            }
            fm.showSafely("${GuardianLockedInfoDialogFragment.TAG}_$targetId") {
                GuardianLockedInfoDialogFragment.newInstance(
                    targetId = targetId,
                    title = title,
                    isHardLocked = statusMode == GuardianLockedInfoDialogFragment.MODE_HARD_LOCKED,
                    statusMode = statusMode
                )
            }
            return
        }
        if (!DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(act, lifecycleOwner = owner)) return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(act, SelfControlSection.LOCK_SETTINGS) ||
            !SelfControlAccessGateRegistry.isSectionPermitted(act, section)
        ) {
            HisnFeedback.show(
                act.findViewById<View>(android.R.id.content),
                R.string.self_control_section_locked_by_guardian,
                HisnFeedback.Severity.WARNING
            )
            return
        }
        fm.showSafely("${OptionLockConfigBottomSheet.TAG}_$targetId") {
            OptionLockConfigBottomSheet.newInstance(
                targetId = targetId,
                title = title,
                requestKey = resultKey
            )
        }
    }

    private fun launchDirectGuardianUnlock(targetId: String, section: SelfControlSection) {
        val reqKey = "req_guardian_direct_$targetId"
        val onGranted = {
            showGuardianApprovalOnceSaveReminder()
            refreshAllAttachedPills()
        }
        coordinator.durableSingleHandlers[reqKey] = targetId to onGranted
        coordinator.pendingSingleCallbacks[reqKey] = targetId to onGranted
        requestTargetUnlock(reqKey, targetId, section) { result ->
            coordinator.pendingSingleCallbacks.remove(reqKey)
            lockStore.consumeVerifiedTargetAccess(targetId)
            if (result.granted) onGranted()
            refreshAllAttachedPills()
        }
    }

    private fun showHardLockedInfo(fm: FragmentManager, targetId: String, title: String) {
        fm.showSafely("${GuardianLockedInfoDialogFragment.TAG}_$targetId") {
            GuardianLockedInfoDialogFragment.newInstance(
                targetId = targetId,
                title = title,
                isHardLocked = true,
                statusMode = GuardianLockedInfoDialogFragment.MODE_HARD_LOCKED
            )
        }
    }

    fun bindToolbarPageLock(
        toolbar: MaterialToolbar,
        pageTargetId: String,
        pageTitle: String,
        section: SelfControlSection,
        isGuardianLocked: Boolean,
        onRuleChanged: (() -> Unit)?
    ): HisnLockPillView {
        val act = requireNotNull(activity) { "bindToolbarPageLock requires a FragmentActivity" }
        val existing = toolbar.findViewWithTag<HisnLockPillView>(SelfControlOptionLockHelper.TAG_TOOLBAR_PILL)
        val pill = existing ?: HisnLockPillView(act).apply {
            tag = SelfControlOptionLockHelper.TAG_TOOLBAR_PILL
            val lp = Toolbar.LayoutParams(
                Toolbar.LayoutParams.WRAP_CONTENT,
                Toolbar.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                marginEnd = act.resources.getDimensionPixelSize(R.dimen.hisn_space_xs)
            }
            toolbar.addView(this, lp)
        }
        attachTargetLockPill(
            pill = pill,
            targetId = pageTargetId,
            title = pageTitle,
            section = section,
            isGuardianLocked = isGuardianLocked,
            showUnlockedLabel = true,
            isCompactIconOnly = false,
            hideWhenUnlocked = false,
            onRuleChanged = onRuleChanged
        )
        return pill
    }

    fun refreshAllAttachedPills() {
        val currentPolicy = policyProvider()
        val iterator = attachedPills.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val pill = entry.pillRef.get()
            if (pill == null) {
                iterator.remove()
                continue
            }
            pill.bindForTarget(
                targetId = entry.targetId,
                lockStore = lockStore,
                isGuardianLocked = entry.isGuardianLocked,
                showUnlockedLabel = entry.showUnlockedLabel,
                isCompactIconOnly = entry.isCompactIconOnly,
                policy = currentPolicy,
                hideWhenUnlocked = entry.hideWhenUnlocked
            )
        }
    }
}
