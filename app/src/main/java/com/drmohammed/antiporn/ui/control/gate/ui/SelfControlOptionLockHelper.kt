package com.drmohammed.antiporn.ui.control.gate.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.Toast
import androidx.annotation.VisibleForTesting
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
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockBadgeState
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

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
    private val stepBadgeTextProvider: (stepNumber: Int, totalSteps: Int) -> String? = { step, total ->
        activity?.getString(R.string.lock_chain_step_indicator, step, total)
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
            Toast.makeText(activity, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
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
    private data class AttachedPill(
        val pillRef: WeakReference<HisnLockPillView>,
        val targetId: String,
        val isGuardianLocked: Boolean,
        val showUnlockedLabel: Boolean,
        val isCompactIconOnly: Boolean,
        val hideWhenUnlocked: Boolean
    )

    private data class PendingChain(
        val requestKey: String,
        val remainingTargetIds: List<String>,
        val section: SelfControlSection,
        val onAllAllowed: () -> Unit,
        val onDenied: (() -> Unit)? = null,
        var currentStepIndex: Int = 0
    )

    private val attachedPills = mutableListOf<AttachedPill>()
    private val pendingSingleCallbacks = mutableMapOf<String, Pair<String, () -> Unit>>()
    private val pendingChains = mutableMapOf<String, PendingChain>()
    private val durableSingleHandlers = mutableMapOf<String, Pair<String, () -> Unit>>()
    private val durableChainHandlers = mutableMapOf<String, Pair<SelfControlSection, () -> Unit>>()
    private val durableChainDeniedHandlers = mutableMapOf<String, () -> Unit>()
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

    fun registerSingleUnlockHandler(requestKey: String, targetId: String, onAllowed: () -> Unit) {
        durableSingleHandlers[requestKey] = targetId to onAllowed
    }

    fun registerSaveChainHandler(
        requestKey: String,
        section: SelfControlSection,
        onAllAllowed: () -> Unit
    ) {
        durableChainHandlers[requestKey] = section to onAllAllowed
    }

    fun registerSaveChainDeniedHandler(requestKey: String, onDenied: () -> Unit) {
        durableChainDeniedHandlers[requestKey] = onDenied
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
        if (isGuardianLocked) {
            pill.isClickable = true
            pill.isFocusable = true
            pill.setOnClickListener {
                showHardLockedInfo(fm, targetId, title)
            }
            return
        }
        pill.setOnClickListener {
            if (pill.currentBadgeState == LockBadgeState.GUARDIAN_LOCKED) {
                showHardLockedInfo(fm, targetId, title)
                return@setOnClickListener
            }
            val policy = policyProvider()
            val isSupervised = policy?.isSupervised == true
            val guardianMode = if (isSupervised) policy.guardianLockModeFor(targetId) else null
            val hasLocalGuardian = isSupervised &&
                SelfControlLockType.GUARDIAN_APPROVAL in lockStore.getRuleFor(targetId).activeLocks
            if (guardianMode != null || hasLocalGuardian) {
                val nowTrusted = TrustedTimeProvider.currentTimeMillis(act.applicationContext ?: act)
                val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
                val nowElapsed = SystemClock.elapsedRealtime()
                val evaluated = guardianApprovalEvaluator.evaluate(
                    guardianMode = guardianMode,
                    hasLocalGuardianApprovalLock = hasLocalGuardian,
                    state = lockStore.guardianApprovalGrantStore?.getState(targetId),
                    isSupervised = isSupervised,
                    nowTrustedMs = nowTrusted,
                    isTrusted = isTrusted,
                    nowElapsedMs = nowElapsed
                )
                val statusMode = when (evaluated) {
                    GuardianApprovalEvaluator.GuardianApprovalStatus.HardLocked ->
                        GuardianLockedInfoDialogFragment.MODE_HARD_LOCKED
                    is GuardianApprovalEvaluator.GuardianApprovalStatus.Pending ->
                        GuardianLockedInfoDialogFragment.MODE_APPROVAL_PENDING
                    is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready ->
                        GuardianLockedInfoDialogFragment.MODE_APPROVAL_READY
                    else ->
                        GuardianLockedInfoDialogFragment.MODE_APPROVAL_IDLE
                }
                fm.showSafely("${GuardianLockedInfoDialogFragment.TAG}_$targetId") {
                    GuardianLockedInfoDialogFragment.newInstance(
                        targetId = targetId,
                        title = title,
                        isHardLocked = statusMode == GuardianLockedInfoDialogFragment.MODE_HARD_LOCKED,
                        statusMode = statusMode
                    )
                }
                return@setOnClickListener
            }
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(act, lifecycleOwner = owner)) {
                return@setOnClickListener
            }
            if (!SelfControlAccessGateRegistry.isSectionPermitted(act, SelfControlSection.LOCK_SETTINGS)) {
                Toast.makeText(act, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!SelfControlAccessGateRegistry.isSectionPermitted(act, section)) {
                Toast.makeText(act, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            fm.showSafely("${OptionLockConfigBottomSheet.TAG}_$targetId") {
                OptionLockConfigBottomSheet.newInstance(
                    targetId = targetId,
                    title = title,
                    requestKey = resultKey
                )
            }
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
        isGuardianLocked: Boolean = false,
        onRuleChanged: (() -> Unit)? = null
    ): HisnLockPillView {
        val act = requireNotNull(activity) { "bindToolbarPageLock requires a FragmentActivity" }
        val existing = toolbar.findViewWithTag<HisnLockPillView>(TAG_TOOLBAR_PILL)
        val pill = existing ?: HisnLockPillView(act).apply {
            tag = TAG_TOOLBAR_PILL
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

    fun interceptWeakeningAction(
        targetId: String,
        section: SelfControlSection,
        requestKey: String,
        onAllowed: () -> Unit
    ) {
        if (!isSectionPermittedCheck(section)) {
            onSectionDenied()
            return
        }
        lockStore.clearExpiredTimeLockIfElapsed()
        if (!lockStore.isTargetEffectivelyLocked(targetId, policyProvider())) {
            onAllowed()
            return
        }
        pendingSingleCallbacks[requestKey] = targetId to onAllowed
        requestTargetUnlock(requestKey, targetId, section) { result ->
            val saved = pendingSingleCallbacks.remove(requestKey)
            if (result.granted) {
                lockStore.consumeVerifiedTargetAccess(targetId)
                (saved?.second ?: onAllowed).invoke()
                refreshAllAttachedPills()
            } else {
                lockStore.consumeVerifiedTargetAccess(targetId)
            }
        }
    }

    fun interceptSaveWithWeakeningDiff(
        weakenedTargetIds: Set<String>,
        section: SelfControlSection,
        requestKey: String,
        onDenied: (() -> Unit)? = null,
        onAllAllowed: () -> Unit
    ) {
        if (pendingChains.containsKey(requestKey)) {
            return
        }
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
        if (lockedTargets.isEmpty()) {
            onAllAllowed()
            return
        }
        val chain = PendingChain(
            requestKey = requestKey,
            remainingTargetIds = lockedTargets,
            section = section,
            onAllAllowed = onAllAllowed,
            onDenied = onDenied
        )
        pendingChains[requestKey] = chain
        runNextInChain(chain, lockedTargets, index = 0)
    }

    private fun runNextInChain(chain: PendingChain, allTargets: List<String>, index: Int) {
        if (index !in allTargets.indices) {
            pendingChains.remove(chain.requestKey)
            allTargets.forEach { lockStore.consumeVerifiedTargetAccess(it) }
            chain.onAllAllowed()
            refreshAllAttachedPills()
            return
        }
        chain.currentStepIndex = index
        val currentTarget = allTargets[index]
        val stepKey = "${chain.requestKey}_step_$index"
        val stepText = if (allTargets.size > 1) {
            stepBadgeTextProvider(index + 1, allTargets.size)
        } else {
            null
        }
        val onStepResult: (SelfControlGuard.UnlockResult) -> Unit = { result ->
            if (result.granted) {
                runNextInChain(chain, allTargets, index + 1)
            } else {
                pendingChains.remove(chain.requestKey)
                allTargets.forEach { lockStore.consumeVerifiedTargetAccess(it) }
                chain.onDenied?.invoke()
            }
        }
        val withStep = requestTargetUnlockWithStep
        if (withStep != null) {
            withStep(stepKey, currentTarget, chain.section, stepText, onStepResult)
        } else {
            requestTargetUnlock(stepKey, currentTarget, chain.section, onStepResult)
        }
    }

    fun exportPendingUnlocks(outState: Bundle) {
        exportPendingUnlocksTo(BundlePendingStateStore(outState))
    }

    @VisibleForTesting
    internal fun exportPendingUnlocksTo(outState: PendingStateStore) {
        pendingSingleCallbacks.forEach { (key, targetAndCallback) ->
            exportGuardPendingFlow(key)?.let {
                outState.putFlow("$KEY_SINGLE_PREFIX$key", it)
                outState.putString("$KEY_SINGLE_TARGET_PREFIX$key", targetAndCallback.first)
            }
        }
        pendingChains.values.forEach { chain ->
            var exportedAnyStep = false
            chain.remainingTargetIds.indices.forEach { idx ->
                val stepKey = "${chain.requestKey}_step_$idx"
                exportGuardPendingFlow(stepKey)?.let {
                    outState.putFlow("$KEY_CHAIN_PREFIX$stepKey", it)
                    exportedAnyStep = true
                }
            }
            if (exportedAnyStep) {
                outState.putStringList(
                    "$KEY_CHAIN_TARGETS_PREFIX${chain.requestKey}",
                    chain.remainingTargetIds
                )
                outState.putString("$KEY_CHAIN_SECTION_PREFIX${chain.requestKey}", chain.section.name)
                outState.putInt("$KEY_CHAIN_STEP_INDEX_PREFIX${chain.requestKey}", chain.currentStepIndex)
            }
        }
    }

    fun reattachPendingUnlocks(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        reattachPendingUnlocksFrom(BundlePendingStateStore(savedInstanceState))
    }

    @VisibleForTesting
    internal fun reattachPendingUnlocksFrom(savedInstanceState: PendingStateStore) {
        val keys = savedInstanceState.keys()
        keys.forEach { bundleKey ->
            when {
                bundleKey.startsWith(KEY_SINGLE_PREFIX) -> {
                    val reqKey = bundleKey.removePrefix(KEY_SINGLE_PREFIX)
                    val resolved = durableSingleHandlers[reqKey] ?: pendingSingleCallbacks[reqKey] ?: return@forEach
                    val targetId = savedInstanceState.getString("$KEY_SINGLE_TARGET_PREFIX$reqKey")
                        ?.takeIf { it.isNotBlank() }
                        ?: resolved.first
                    val onAllowed = resolved.second
                    pendingSingleCallbacks[reqKey] = targetId to onAllowed
                    reattachGuardPendingUnlock(reqKey, savedInstanceState.getFlow(bundleKey)) { result ->
                        pendingSingleCallbacks.remove(reqKey)
                        if (result.granted) {
                            lockStore.consumeVerifiedTargetAccess(targetId)
                            onAllowed.invoke()
                            refreshAllAttachedPills()
                        } else {
                            lockStore.consumeVerifiedTargetAccess(targetId)
                        }
                    }
                }
                bundleKey.startsWith(KEY_CHAIN_PREFIX) -> {
                    val stepKey = bundleKey.removePrefix(KEY_CHAIN_PREFIX)
                    val reqKey = stepKey.substringBeforeLast("_step_")
                    val idx = stepKey.substringAfterLast("_step_").toIntOrNull()
                        ?: savedInstanceState.getInt("$KEY_CHAIN_STEP_INDEX_PREFIX$reqKey", 0)
                    val chain = pendingChains[reqKey] ?: run {
                        val durable = durableChainHandlers[reqKey] ?: return@forEach
                        val targets = savedInstanceState.getStringList("$KEY_CHAIN_TARGETS_PREFIX$reqKey")
                            ?.toList()
                            ?.takeIf { it.isNotEmpty() }
                            ?: return@forEach
                        val safeIdx = idx.coerceIn(0, targets.lastIndex)
                        val sectionName = savedInstanceState.getString("$KEY_CHAIN_SECTION_PREFIX$reqKey")
                        val section = sectionName?.let { runCatching { SelfControlSection.valueOf(it) }.getOrNull() }
                            ?: durable.first
                        PendingChain(
                            requestKey = reqKey,
                            remainingTargetIds = targets,
                            section = section,
                            onAllAllowed = durable.second,
                            onDenied = durableChainDeniedHandlers[reqKey],
                            currentStepIndex = safeIdx
                        ).also { pendingChains[reqKey] = it }
                    }
                    val safeIdx = idx.coerceIn(0, chain.remainingTargetIds.lastIndex)
                    chain.currentStepIndex = maxOf(chain.currentStepIndex, safeIdx)
                    reattachGuardPendingUnlock(stepKey, savedInstanceState.getFlow(bundleKey)) { result ->
                        if (result.granted) {
                            runNextInChain(chain, chain.remainingTargetIds, safeIdx + 1)
                        } else {
                            pendingChains.remove(chain.requestKey)
                            chain.remainingTargetIds.forEach { lockStore.consumeVerifiedTargetAccess(it) }
                            chain.onDenied?.invoke()
                        }
                    }
                }
            }
        }
    }

    companion object {
        internal const val TAG_TOOLBAR_PILL = "hisn_toolbar_page_lock_pill"
        private const val KEY_SINGLE_PREFIX = "hisn_opt_lock_single_"
        private const val KEY_SINGLE_TARGET_PREFIX = "hisn_opt_lock_single_target_"
        private const val KEY_CHAIN_PREFIX = "hisn_opt_lock_chain_"
        private const val KEY_CHAIN_TARGETS_PREFIX = "hisn_opt_lock_chain_targets_"
        private const val KEY_CHAIN_SECTION_PREFIX = "hisn_opt_lock_chain_section_"
        private const val KEY_CHAIN_STEP_INDEX_PREFIX = "hisn_opt_lock_chain_step_index_"
    }
}
