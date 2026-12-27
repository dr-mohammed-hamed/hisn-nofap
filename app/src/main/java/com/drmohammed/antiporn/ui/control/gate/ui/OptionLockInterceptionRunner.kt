package com.drmohammed.antiporn.ui.control.gate.ui

import android.view.View
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType

/**
 * Gates weakening and strengthening mutations with single-target prompts,
 * multi-target preview dialogs, sequential unlock chains, and strict Auto-Relock.
 */
internal class OptionLockInterceptionRunner(
    private val activity: FragmentActivity?,
    private val fragmentManager: FragmentManager?,
    private val lifecycleOwner: LifecycleOwner?,
    private val lockStore: SelfControlLockStore,
    private val coordinator: OptionLockPendingStateCoordinator,
    private val isSectionPermittedCheck: (SelfControlSection) -> Boolean,
    private val onSectionDenied: () -> Unit,
    private val policyProvider: () -> DevicePolicyBundle?,
    private val requestTargetUnlock: (
        requestKey: String,
        targetId: String,
        section: SelfControlSection,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit,
    private val requestTargetUnlockWithStep: ((
        requestKey: String,
        targetId: String,
        section: SelfControlSection,
        stepBadgeText: String?,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit)?,
    private val requestTargetUnlockWithStepAndExit: ((
        requestKey: String,
        targetId: String,
        section: SelfControlSection,
        stepBadgeText: String?,
        allowExitDiscardOnBlocked: Boolean,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit)?,
    private val stepBadgeWithTargetProvider: (
        stepNumber: Int,
        totalSteps: Int,
        targetId: String,
        summary: String?
    ) -> String?,
    private val onRefreshPills: () -> Unit
) {
    fun interceptWeakeningAction(
        targetId: String,
        section: SelfControlSection,
        requestKey: String,
        onDenied: (() -> Unit)?,
        onAllowed: () -> Unit
    ) {
        if (!isSectionPermittedCheck(section)) {
            onSectionDenied()
            onDenied?.invoke()
            return
        }
        lockStore.clearExpiredTimeLockIfElapsed()
        if (!lockStore.isTargetEffectivelyLocked(targetId, policyProvider())) {
            onAllowed()
            return
        }
        val wasGuardianApprovalLocked = isGuardianApprovalTarget(targetId)
        coordinator.pendingSingleCallbacks[requestKey] = targetId to onAllowed
        if (onDenied != null) {
            coordinator.pendingSingleDeniedCallbacks[requestKey] = onDenied
        } else {
            coordinator.pendingSingleDeniedCallbacks.remove(requestKey)
        }
        requestTargetUnlock(requestKey, targetId, section) { result ->
            val saved = coordinator.pendingSingleCallbacks.remove(requestKey)
            val savedDenied = coordinator.pendingSingleDeniedCallbacks.remove(requestKey)
            if (result.granted) {
                lockStore.consumeVerifiedTargetAccess(targetId)
                (saved?.second ?: onAllowed).invoke()
                if (wasGuardianApprovalLocked) {
                    showGuardianApprovalOnceSaveReminder()
                }
                onRefreshPills()
            } else {
                lockStore.consumeVerifiedTargetAccess(targetId)
                (savedDenied ?: onDenied)?.invoke()
            }
        }
    }

    fun isGuardianApprovalTarget(targetId: String): Boolean {
        val policy = policyProvider()
        val guardianMode = if (policy?.isEffectivelySupervised == true) policy.guardianLockModeFor(targetId) else null
        val hasLocalGuardian = SelfControlLockType.GUARDIAN_APPROVAL in lockStore.getRuleFor(targetId).activeLocks
        return guardianMode == GuardianTargetLockMode.APPROVAL_REQUIRED ||
            (guardianMode == null && hasLocalGuardian)
    }

    fun showGuardianApprovalOnceSaveReminder() {
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        val contentRoot = act.findViewById<View>(android.R.id.content) ?: return
        HisnFeedback.show(
            contentRoot,
            R.string.guardian_approval_once_save_reminder,
            HisnFeedback.Severity.INFO
        )
    }

    fun interceptStrengtheningAction(
        targetId: String,
        section: SelfControlSection,
        requestKey: String,
        onDenied: (() -> Unit)?,
        onAllowed: () -> Unit
    ) {
        if (!isSectionPermittedCheck(section)) {
            onSectionDenied()
            onDenied?.invoke()
            return
        }
        lockStore.clearExpiredTimeLockIfElapsed()
        val currentPolicy = policyProvider()
        if (!lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)) {
            onAllowed()
            return
        }
        showStrengthenConfirm(
            inFlightKey = "single_$requestKey",
            confirmKey = "${OptionLockPendingStateCoordinator.REQ_CONFIRM_STRENGTHEN_SINGLE_PREFIX}$requestKey",
            labels = LockTargetLabelResolver.resolveTargetLabel(activity ?: return onDenied?.invoke() ?: Unit, targetId, currentPolicy),
            onDenied = onDenied,
            onAllowed = onAllowed
        )
    }

    fun interceptSaveWithWeakeningDiff(
        weakenedTargetIds: Set<String>,
        section: SelfControlSection,
        requestKey: String,
        targetChangeSummaries: Map<String, String>,
        strengthenedTargetIds: Set<String>,
        onDenied: (() -> Unit)?,
        onExitRequested: (() -> Unit)?,
        onAllAllowed: () -> Unit
    ) {
        if (coordinator.pendingChains.containsKey(requestKey)) return
        if (!isSectionPermittedCheck(section)) {
            onSectionDenied()
            onDenied?.invoke()
            return
        }
        lockStore.clearExpiredTimeLockIfElapsed()
        val currentPolicy = policyProvider()
        val lockedTargets = weakenedTargetIds
            .filter { lockStore.isTargetEffectivelyLocked(it, currentPolicy) }
            .distinct()
        val lockedStrengthened = strengthenedTargetIds
            .filter { lockStore.isTargetEffectivelyLocked(it, currentPolicy) }
            .distinct()
        if (lockedTargets.isEmpty()) {
            if (lockedStrengthened.isNotEmpty() && activity != null) {
                val separator = activity.getString(R.string.lock_list_separator)
                val labels = lockedStrengthened.joinToString(separator) {
                    LockTargetLabelResolver.resolveTargetLabel(activity, it, currentPolicy)
                }
                showStrengthenConfirm(
                    inFlightKey = "chain_$requestKey",
                    confirmKey = "${OptionLockPendingStateCoordinator.REQ_CONFIRM_STRENGTHEN_PREFIX}$requestKey",
                    labels = labels,
                    onDenied = onDenied,
                    onAllowed = onAllAllowed
                )
                return
            }
            onAllAllowed()
            return
        }
        val filteredSummaries = targetChangeSummaries.filterKeys { it in lockedTargets }
        val chain = OptionLockPendingStateCoordinator.PendingChain(
            requestKey = requestKey,
            remainingTargetIds = lockedTargets,
            section = section,
            onAllAllowed = onAllAllowed,
            onDenied = onDenied,
            targetChangeSummaries = filteredSummaries,
            onExitRequested = onExitRequested
        )
        coordinator.pendingChains[requestKey] = chain
        val act = activity
        val fm = fragmentManager
        val owner = lifecycleOwner
        if (lockedTargets.size >= 2 && act != null && fm != null && owner != null) {
            showMultiTargetPreview(act, fm, owner, chain, lockedTargets, section, filteredSummaries, currentPolicy)
            return
        }
        runNextInChain(chain, lockedTargets, index = 0)
    }

    private fun showStrengthenConfirm(
        inFlightKey: String,
        confirmKey: String,
        labels: String,
        onDenied: (() -> Unit)?,
        onAllowed: () -> Unit
    ) {
        val act = activity
        val fm = fragmentManager
        val owner = lifecycleOwner
        if (act == null || fm == null || owner == null) {
            onDenied?.invoke()
            return
        }
        if (!coordinator.inFlightStrengthenKeys.add(inFlightKey)) return
        fm.setFragmentResultListener(confirmKey, owner) { _, bundle ->
            fm.clearFragmentResultListener(confirmKey)
            coordinator.inFlightStrengthenKeys.remove(inFlightKey)
            val btn = bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)
            if (btn == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                onAllowed()
            } else {
                onDenied?.invoke()
            }
        }
        val shown = fm.showSafely(confirmKey) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = confirmKey,
                titleText = act.getString(R.string.lock_strengthen_confirm_title),
                messageText = act.getString(R.string.lock_strengthen_confirm_msg, labels),
                positiveText = act.getString(R.string.lock_strengthen_confirm_positive),
                negativeRes = android.R.string.cancel
            )
        }
        if (!shown) {
            fm.clearFragmentResultListener(confirmKey)
            coordinator.inFlightStrengthenKeys.remove(inFlightKey)
            onDenied?.invoke()
        }
    }

    private fun showMultiTargetPreview(
        act: FragmentActivity,
        fm: FragmentManager,
        owner: LifecycleOwner,
        chain: OptionLockPendingStateCoordinator.PendingChain,
        lockedTargets: List<String>,
        section: SelfControlSection,
        filteredSummaries: Map<String, String>,
        currentPolicy: DevicePolicyBundle?
    ) {
        val previewKey = "${OptionLockPendingStateCoordinator.REQ_CHAIN_PREVIEW_PREFIX}${chain.requestKey}"
        val bullets = lockedTargets.joinToString("\n") {
            "• ${LockTargetLabelResolver.resolveTargetLabel(act, it, currentPolicy)}"
        }
        coordinator.pendingPreviewMeta[chain.requestKey] = lockedTargets to section
        coordinator.pendingPreviewSummaries[chain.requestKey] = filteredSummaries
        fm.setFragmentResultListener(previewKey, owner) { _, bundle ->
            fm.clearFragmentResultListener(previewKey)
            coordinator.pendingPreviewMeta.remove(chain.requestKey)
            coordinator.pendingPreviewSummaries.remove(chain.requestKey)
            val btn = bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)
            if (btn == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                runNextInChain(chain, lockedTargets, index = 0)
            } else {
                coordinator.pendingChains.remove(chain.requestKey)
                chain.onDenied?.invoke()
            }
        }
        val shown = fm.showSafely(previewKey) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = previewKey,
                titleText = act.resources.getQuantityString(
                    R.plurals.lock_chain_preview_title,
                    lockedTargets.size,
                    lockedTargets.size
                ),
                messageText = act.getString(R.string.lock_chain_preview_msg, bullets),
                positiveText = act.getString(R.string.lock_chain_preview_positive),
                negativeRes = android.R.string.cancel
            )
        }
        if (!shown) {
            fm.clearFragmentResultListener(previewKey)
            coordinator.pendingPreviewMeta.remove(chain.requestKey)
            coordinator.pendingPreviewSummaries.remove(chain.requestKey)
            coordinator.pendingChains.remove(chain.requestKey)
            chain.onDenied?.invoke()
        }
    }

    fun runNextInChain(
        chain: OptionLockPendingStateCoordinator.PendingChain,
        allTargets: List<String>,
        index: Int
    ) {
        if (index !in allTargets.indices) {
            coordinator.pendingChains.remove(chain.requestKey)
            allTargets.forEach { lockStore.consumeVerifiedTargetAccess(it) }
            chain.onAllAllowed()
            onRefreshPills()
            return
        }
        chain.currentStepIndex = index
        val currentTarget = allTargets[index]
        val stepKey = "${chain.requestKey}_step_$index"
        val summary = chain.targetChangeSummaries[currentTarget]?.takeIf { it.isNotBlank() }
        val stepText = if (allTargets.size > 1 || summary != null) {
            stepBadgeWithTargetProvider(index + 1, allTargets.size, currentTarget, summary)
        } else {
            null
        }
        val onStepResult: (SelfControlGuard.UnlockResult) -> Unit = { result ->
            if (result.granted) {
                runNextInChain(chain, allTargets, index + 1)
            } else {
                coordinator.pendingChains.remove(chain.requestKey)
                allTargets.forEach { lockStore.consumeVerifiedTargetAccess(it) }
                if (result.exitScreenRequested && chain.onExitRequested != null) {
                    chain.onExitRequested.invoke()
                } else {
                    chain.onDenied?.invoke()
                }
            }
        }
        val allowExitDiscardOnBlocked = chain.onExitRequested != null
        val withStepAndExit = requestTargetUnlockWithStepAndExit
        val withStep = requestTargetUnlockWithStep
        if (withStepAndExit != null) {
            withStepAndExit(stepKey, currentTarget, chain.section, stepText, allowExitDiscardOnBlocked, onStepResult)
        } else if (withStep != null) {
            withStep(stepKey, currentTarget, chain.section, stepText, onStepResult)
        } else {
            requestTargetUnlock(stepKey, currentTarget, chain.section, onStepResult)
        }
    }
}
