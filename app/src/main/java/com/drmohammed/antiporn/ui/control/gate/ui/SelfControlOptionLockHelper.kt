package com.drmohammed.antiporn.ui.control.gate.ui

import android.os.Bundle
import android.view.View
import androidx.annotation.VisibleForTesting
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.google.android.material.appbar.MaterialToolbar

/**
 * Clean declarative helper (~3 lines per call site) to attach [HisnLockPillView] badges,
 * bind toolbar page locks, and gate weakening mutations with sequential multi-target unlock
 * and strict Auto-Relock.
 */
class SelfControlOptionLockHelper @VisibleForTesting internal constructor(
    private val activity: FragmentActivity?,
    private val fragmentManager: FragmentManager?,
    private val lifecycleOwner: LifecycleOwner?,
    private val lockStore: SelfControlLockStore,
    private val isSectionPermittedCheck: (SelfControlSection) -> Boolean,
    private val onSectionDenied: () -> Unit,
    private val requestTargetUnlock: (
        requestKey: String,
        targetId: String,
        section: SelfControlSection,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit,
    private val exportGuardPendingFlow: (requestKey: String) -> Any?,
    private val reattachGuardPendingUnlock: (
        requestKey: String,
        savedPendingFlow: Any?,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit,
    private val policyProvider: () -> DevicePolicyBundle? = { null },
    private val requestTargetUnlockWithStep: ((
        requestKey: String,
        targetId: String,
        section: SelfControlSection,
        stepBadgeText: String?,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit)? = null,
    private val requestTargetUnlockWithStepAndExit: ((
        requestKey: String,
        targetId: String,
        section: SelfControlSection,
        stepBadgeText: String?,
        allowExitDiscardOnBlocked: Boolean,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit)? = null,
    private val stepBadgeTextProvider: (stepNumber: Int, totalSteps: Int) -> String? = { step, total ->
        activity?.getString(R.string.lock_chain_step_indicator, step, total)
    },
    private val stepBadgeWithTargetProvider: (
        stepNumber: Int,
        totalSteps: Int,
        targetId: String,
        summary: String?
    ) -> String? = { step, total, targetId, summary ->
        val act = activity
        val label = if (act != null) {
            LockTargetLabelResolver.resolveTargetLabel(act, targetId, policyProvider())
        } else {
            null
        }
        val base = when {
            total > 1 && act != null && !label.isNullOrBlank() ->
                act.getString(R.string.lock_chain_step_with_target, step, total, label)
            total > 1 -> stepBadgeTextProvider(step, total)
            else -> label
        }
        when {
            !base.isNullOrBlank() && !summary.isNullOrBlank() -> "$base\n$summary"
            !base.isNullOrBlank() -> base
            !summary.isNullOrBlank() -> summary
            else -> null
        }
    }
) {
    constructor(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        lockStore: SelfControlLockStore,
        selfControlGuard: SelfControlGuard
    ) : this(
        activity = activity,
        fragmentManager = fragmentManager,
        lifecycleOwner = lifecycleOwner,
        lockStore = lockStore,
        isSectionPermittedCheck = { section ->
            SelfControlAccessGateRegistry.isSectionPermitted(activity, section)
        },
        onSectionDenied = {
            HisnFeedback.show(
                activity.findViewById<View>(android.R.id.content),
                R.string.self_control_section_locked_by_guardian,
                HisnFeedback.Severity.WARNING
            )
        },
        requestTargetUnlock = { requestKey, targetId, section, onResult ->
            selfControlGuard.requireUnlockForTarget(
                activity = activity,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = requestKey,
                targetId = targetId,
                section = section,
                onResult = onResult
            )
        },
        exportGuardPendingFlow = { requestKey ->
            selfControlGuard.exportPendingFlow(requestKey)
        },
        reattachGuardPendingUnlock = { requestKey, savedPendingFlow, onResult ->
            selfControlGuard.reattachPendingUnlock(
                activity = activity,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = requestKey,
                savedPendingBundle = savedPendingFlow as? Bundle,
                onResult = onResult
            )
        },
        policyProvider = {
            runCatching {
                PolicyRepository.getInstance(activity.applicationContext ?: activity).getCurrentPolicy()
            }.getOrNull()
        },
        requestTargetUnlockWithStep = { requestKey, targetId, section, stepBadgeText, onResult ->
            selfControlGuard.requireUnlockForTarget(
                activity = activity,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = requestKey,
                targetId = targetId,
                section = section,
                stepBadgeText = stepBadgeText,
                onResult = onResult
            )
        },
        requestTargetUnlockWithStepAndExit = { requestKey, targetId, section, stepBadgeText, allowExitDiscardOnBlocked, onResult ->
            selfControlGuard.requireUnlockForTarget(
                activity = activity,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = requestKey,
                targetId = targetId,
                section = section,
                stepBadgeText = stepBadgeText,
                allowExitDiscardOnBlocked = allowExitDiscardOnBlocked,
                onResult = onResult
            )
        }
    )

    internal interface PendingStateStore {
        fun putFlow(key: String, value: Any)
        fun getFlow(key: String): Any?
        fun putString(key: String, value: String)
        fun getString(key: String): String?
        fun putStringList(key: String, value: List<String>)
        fun getStringList(key: String): List<String>?
        fun putInt(key: String, value: Int) {}
        fun getInt(key: String, defaultValue: Int): Int = defaultValue
        fun keys(): Set<String>
    }

    private class BundlePendingStateStore(private val bundle: Bundle) : PendingStateStore {
        override fun putFlow(key: String, value: Any) {
            if (value is Bundle) bundle.putBundle(key, value)
        }
        override fun getFlow(key: String): Any? = bundle.getBundle(key)
        override fun putString(key: String, value: String) = bundle.putString(key, value)
        override fun getString(key: String): String? = bundle.getString(key)
        override fun putStringList(key: String, value: List<String>) =
            bundle.putStringArrayList(key, ArrayList(value))
        override fun getStringList(key: String): List<String>? = bundle.getStringArrayList(key)
        override fun putInt(key: String, value: Int) = bundle.putInt(key, value)
        override fun getInt(key: String, defaultValue: Int): Int = bundle.getInt(key, defaultValue)
        override fun keys(): Set<String> = bundle.keySet().orEmpty()
    }

    private val coordinator = OptionLockPendingStateCoordinator(
        fragmentManager = fragmentManager,
        lifecycleOwner = lifecycleOwner,
        lockStore = lockStore,
        exportGuardPendingFlow = exportGuardPendingFlow,
        reattachGuardPendingUnlock = reattachGuardPendingUnlock
    )

    private val interceptionRunner: OptionLockInterceptionRunner = OptionLockInterceptionRunner(
        activity = activity,
        fragmentManager = fragmentManager,
        lifecycleOwner = lifecycleOwner,
        lockStore = lockStore,
        coordinator = coordinator,
        isSectionPermittedCheck = isSectionPermittedCheck,
        onSectionDenied = onSectionDenied,
        policyProvider = policyProvider,
        requestTargetUnlock = requestTargetUnlock,
        requestTargetUnlockWithStep = requestTargetUnlockWithStep,
        requestTargetUnlockWithStepAndExit = requestTargetUnlockWithStepAndExit,
        stepBadgeWithTargetProvider = stepBadgeWithTargetProvider,
        onRefreshPills = { refreshAllAttachedPills() }
    )

    private val pillBinder: OptionLockPillAttachmentBinder = OptionLockPillAttachmentBinder(
        activity = activity,
        fragmentManager = fragmentManager,
        lifecycleOwner = lifecycleOwner,
        lockStore = lockStore,
        coordinator = coordinator,
        policyProvider = policyProvider,
        requestTargetUnlock = requestTargetUnlock,
        showGuardianApprovalOnceSaveReminder = {
            interceptionRunner.showGuardianApprovalOnceSaveReminder()
        }
    )

    fun observeLockStoreUpdates() = pillBinder.observeLockStoreUpdates()

    fun registerSingleUnlockHandler(requestKey: String, targetId: String, onAllowed: () -> Unit) {
        coordinator.durableSingleHandlers[requestKey] = targetId to onAllowed
    }

    fun registerSingleUnlockDeniedHandler(requestKey: String, onDenied: () -> Unit) {
        coordinator.durableSingleDeniedHandlers[requestKey] = onDenied
    }

    fun registerSaveChainHandler(
        requestKey: String,
        section: SelfControlSection,
        onAllAllowed: () -> Unit
    ) {
        coordinator.durableChainHandlers[requestKey] = section to onAllAllowed
    }

    fun registerSaveChainDeniedHandler(requestKey: String, onDenied: () -> Unit) {
        coordinator.durableChainDeniedHandlers[requestKey] = onDenied
    }

    fun registerSaveChainExitHandler(requestKey: String, onExitRequested: () -> Unit) {
        coordinator.durableChainExitHandlers[requestKey] = onExitRequested
    }

    fun registerSingleStrengthenHandler(requestKey: String, onAllowed: () -> Unit) {
        coordinator.durableSingleStrengthenHandlers[requestKey] = onAllowed
    }

    fun registerSingleStrengthenDeniedHandler(requestKey: String, onDenied: () -> Unit) {
        coordinator.durableSingleStrengthenDeniedHandlers[requestKey] = onDenied
    }

    fun attachTargetLockPill(
        pill: HisnLockPillView,
        targetId: String,
        title: String,
        section: SelfControlSection,
        isGuardianLocked: Boolean = false,
        showUnlockedLabel: Boolean = false,
        isCompactIconOnly: Boolean = false,
        hideWhenUnlocked: Boolean = false,
        onRuleChanged: (() -> Unit)? = null
    ) = pillBinder.attachTargetLockPill(
        pill = pill,
        targetId = targetId,
        title = title,
        section = section,
        isGuardianLocked = isGuardianLocked,
        showUnlockedLabel = showUnlockedLabel,
        isCompactIconOnly = isCompactIconOnly,
        hideWhenUnlocked = hideWhenUnlocked,
        onRuleChanged = onRuleChanged
    )

    fun bindToolbarPageLock(
        toolbar: MaterialToolbar,
        pageTargetId: String,
        pageTitle: String,
        section: SelfControlSection,
        isGuardianLocked: Boolean = false,
        onRuleChanged: (() -> Unit)? = null
    ): HisnLockPillView = pillBinder.bindToolbarPageLock(
        toolbar = toolbar,
        pageTargetId = pageTargetId,
        pageTitle = pageTitle,
        section = section,
        isGuardianLocked = isGuardianLocked,
        onRuleChanged = onRuleChanged
    )

    fun refreshAllAttachedPills() = pillBinder.refreshAllAttachedPills()

    fun interceptWeakeningAction(
        targetId: String,
        section: SelfControlSection,
        requestKey: String,
        onDenied: (() -> Unit)? = null,
        onAllowed: () -> Unit
    ) = interceptionRunner.interceptWeakeningAction(targetId, section, requestKey, onDenied, onAllowed)

    fun interceptStrengtheningAction(
        targetId: String,
        section: SelfControlSection,
        requestKey: String,
        onDenied: (() -> Unit)? = null,
        onAllowed: () -> Unit
    ) = interceptionRunner.interceptStrengtheningAction(targetId, section, requestKey, onDenied, onAllowed)

    fun interceptSaveWithWeakeningDiff(
        weakenedTargetIds: Set<String>,
        section: SelfControlSection,
        requestKey: String,
        targetChangeSummaries: Map<String, String> = emptyMap(),
        strengthenedTargetIds: Set<String> = emptySet(),
        onDenied: (() -> Unit)? = null,
        onExitRequested: (() -> Unit)? = null,
        onAllAllowed: () -> Unit
    ) = interceptionRunner.interceptSaveWithWeakeningDiff(
        weakenedTargetIds = weakenedTargetIds,
        section = section,
        requestKey = requestKey,
        targetChangeSummaries = targetChangeSummaries,
        strengthenedTargetIds = strengthenedTargetIds,
        onDenied = onDenied,
        onExitRequested = onExitRequested,
        onAllAllowed = onAllAllowed
    )

    fun exportPendingUnlocks(outState: Bundle) {
        exportPendingUnlocksTo(BundlePendingStateStore(outState))
    }

    @VisibleForTesting
    internal fun exportPendingUnlocksTo(outState: PendingStateStore) {
        coordinator.exportTo(outState)
    }

    fun reattachPendingUnlocks(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        reattachPendingUnlocksFrom(BundlePendingStateStore(savedInstanceState))
    }

    @VisibleForTesting
    internal fun reattachPendingUnlocksFrom(savedInstanceState: PendingStateStore) {
        coordinator.reattachFrom(
            savedInstanceState = savedInstanceState,
            onRefreshPills = { refreshAllAttachedPills() },
            onRunNextInChain = { chain, targets, idx ->
                interceptionRunner.runNextInChain(chain, targets, idx)
            }
        )
    }

    companion object {
        internal const val TAG_TOOLBAR_PILL = "hisn_toolbar_page_lock_pill"
    }
}
