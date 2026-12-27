package com.drmohammed.antiporn.ui.control.gate.ui

import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore

/**
 * Owns pending unlock/strengthen/chain state, durable handler registries,
 * and save/restore serialization across configuration changes and process death.
 */
internal class OptionLockPendingStateCoordinator(
    private val fragmentManager: FragmentManager?,
    private val lifecycleOwner: LifecycleOwner?,
    private val lockStore: SelfControlLockStore,
    private val exportGuardPendingFlow: (requestKey: String) -> Any?,
    private val reattachGuardPendingUnlock: (
        requestKey: String,
        savedPendingFlow: Any?,
        onResult: (SelfControlGuard.UnlockResult) -> Unit
    ) -> Unit
) {
    internal data class PendingChain(
        val requestKey: String,
        val remainingTargetIds: List<String>,
        val section: SelfControlSection,
        val onAllAllowed: () -> Unit,
        val onDenied: (() -> Unit)? = null,
        var currentStepIndex: Int = 0,
        val targetChangeSummaries: Map<String, String> = emptyMap(),
        val onExitRequested: (() -> Unit)? = null
    )

    val pendingSingleCallbacks = mutableMapOf<String, Pair<String, () -> Unit>>()
    val pendingSingleDeniedCallbacks = mutableMapOf<String, () -> Unit>()
    val pendingChains = mutableMapOf<String, PendingChain>()
    val durableSingleHandlers = mutableMapOf<String, Pair<String, () -> Unit>>()
    val durableSingleDeniedHandlers = mutableMapOf<String, () -> Unit>()
    val durableChainHandlers = mutableMapOf<String, Pair<SelfControlSection, () -> Unit>>()
    val durableChainDeniedHandlers = mutableMapOf<String, () -> Unit>()
    val durableChainExitHandlers = mutableMapOf<String, () -> Unit>()
    val durableSingleStrengthenHandlers = mutableMapOf<String, () -> Unit>()
    val durableSingleStrengthenDeniedHandlers = mutableMapOf<String, () -> Unit>()
    val inFlightStrengthenKeys = mutableSetOf<String>()
    val pendingPreviewMeta = mutableMapOf<String, Pair<List<String>, SelfControlSection>>()
    val pendingPreviewSummaries = mutableMapOf<String, Map<String, String>>()

    fun exportTo(outState: SelfControlOptionLockHelper.PendingStateStore) {
        pendingSingleCallbacks.forEach { (key, targetAndCallback) ->
            exportGuardPendingFlow(key)?.let {
                outState.putFlow("$KEY_SINGLE_PREFIX$key", it)
                outState.putString("$KEY_SINGLE_TARGET_PREFIX$key", targetAndCallback.first)
            }
        }
        pendingPreviewMeta.forEach { (reqKey, meta) ->
            val previewKey = "$REQ_CHAIN_PREVIEW_PREFIX$reqKey"
            if (fragmentManager?.findFragmentByTag(previewKey) != null) {
                outState.putStringList("$KEY_PREVIEW_TARGETS_PREFIX$reqKey", meta.first)
                outState.putString("$KEY_PREVIEW_SECTION_PREFIX$reqKey", meta.second.name)
                pendingPreviewSummaries[reqKey]?.forEach { (targetId, summary) ->
                    outState.putString("$KEY_CHAIN_SUMMARY_PREFIX${reqKey}__$targetId", summary)
                }
            }
        }
        durableChainHandlers.keys.forEach { reqKey ->
            val confirmKey = "$REQ_CONFIRM_STRENGTHEN_PREFIX$reqKey"
            if (fragmentManager?.findFragmentByTag(confirmKey) != null) {
                outState.putString("$KEY_CONFIRM_STRENGTHEN_PREFIX$reqKey", reqKey)
            }
        }
        durableSingleStrengthenHandlers.keys.forEach { reqKey ->
            val confirmKey = "$REQ_CONFIRM_STRENGTHEN_SINGLE_PREFIX$reqKey"
            if (fragmentManager?.findFragmentByTag(confirmKey) != null) {
                outState.putString("$KEY_CONFIRM_STRENGTHEN_SINGLE_PREFIX$reqKey", reqKey)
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
                chain.targetChangeSummaries.forEach { (targetId, summary) ->
                    outState.putString("$KEY_CHAIN_SUMMARY_PREFIX${chain.requestKey}__$targetId", summary)
                }
            }
        }
    }

    fun reattachFrom(
        savedInstanceState: SelfControlOptionLockHelper.PendingStateStore,
        onRefreshPills: () -> Unit,
        onRunNextInChain: (PendingChain, List<String>, Int) -> Unit
    ) {
        savedInstanceState.keys().forEach { bundleKey ->
            when {
                bundleKey.startsWith(KEY_SINGLE_PREFIX) ->
                    reattachSingle(bundleKey, savedInstanceState, onRefreshPills)
                bundleKey.startsWith(KEY_CHAIN_PREFIX) ->
                    reattachChainStep(bundleKey, savedInstanceState, onRunNextInChain)
                bundleKey.startsWith(KEY_PREVIEW_TARGETS_PREFIX) ->
                    reattachPreview(bundleKey, savedInstanceState, onRunNextInChain)
                bundleKey.startsWith(KEY_CONFIRM_STRENGTHEN_PREFIX) ->
                    reattachStrengthenConfirm(bundleKey, isChain = true)
                bundleKey.startsWith(KEY_CONFIRM_STRENGTHEN_SINGLE_PREFIX) ->
                    reattachStrengthenConfirm(bundleKey, isChain = false)
            }
        }
    }

    private fun reattachSingle(
        bundleKey: String,
        state: SelfControlOptionLockHelper.PendingStateStore,
        onRefreshPills: () -> Unit
    ) {
        val reqKey = bundleKey.removePrefix(KEY_SINGLE_PREFIX)
        val resolved = durableSingleHandlers[reqKey] ?: pendingSingleCallbacks[reqKey] ?: return
        val targetId = state.getString("$KEY_SINGLE_TARGET_PREFIX$reqKey")
            ?.takeIf { it.isNotBlank() }
            ?: resolved.first
        val onAllowed = resolved.second
        pendingSingleCallbacks[reqKey] = targetId to onAllowed
        reattachGuardPendingUnlock(reqKey, state.getFlow(bundleKey)) { result ->
            pendingSingleCallbacks.remove(reqKey)
            val deniedHandler = pendingSingleDeniedCallbacks.remove(reqKey) ?: durableSingleDeniedHandlers[reqKey]
            if (result.granted) {
                lockStore.consumeVerifiedTargetAccess(targetId)
                onAllowed.invoke()
                onRefreshPills()
            } else {
                lockStore.consumeVerifiedTargetAccess(targetId)
                deniedHandler?.invoke()
            }
        }
    }

    private fun reattachChainStep(
        bundleKey: String,
        state: SelfControlOptionLockHelper.PendingStateStore,
        onRunNextInChain: (PendingChain, List<String>, Int) -> Unit
    ) {
        val stepKey = bundleKey.removePrefix(KEY_CHAIN_PREFIX)
        val reqKey = stepKey.substringBeforeLast("_step_")
        val idx = stepKey.substringAfterLast("_step_").toIntOrNull()
            ?: state.getInt("$KEY_CHAIN_STEP_INDEX_PREFIX$reqKey", 0)
        val chain = pendingChains[reqKey] ?: run {
            val durable = durableChainHandlers[reqKey] ?: return
            val targets = state.getStringList("$KEY_CHAIN_TARGETS_PREFIX$reqKey")
                ?.toList()
                ?.takeIf { it.isNotEmpty() }
                ?: return
            val safeIdx = idx.coerceIn(0, targets.lastIndex)
            val section = state.getString("$KEY_CHAIN_SECTION_PREFIX$reqKey")
                ?.let { runCatching { SelfControlSection.valueOf(it) }.getOrNull() }
                ?: durable.first
            PendingChain(
                requestKey = reqKey,
                remainingTargetIds = targets,
                section = section,
                onAllAllowed = durable.second,
                onDenied = durableChainDeniedHandlers[reqKey],
                currentStepIndex = safeIdx,
                targetChangeSummaries = readSummaries(state, reqKey, targets),
                onExitRequested = durableChainExitHandlers[reqKey]
            ).also { pendingChains[reqKey] = it }
        }
        val safeIdx = idx.coerceIn(0, chain.remainingTargetIds.lastIndex)
        chain.currentStepIndex = maxOf(chain.currentStepIndex, safeIdx)
        reattachGuardPendingUnlock(stepKey, state.getFlow(bundleKey)) { result ->
            if (result.granted) {
                onRunNextInChain(chain, chain.remainingTargetIds, safeIdx + 1)
            } else {
                pendingChains.remove(chain.requestKey)
                chain.remainingTargetIds.forEach { lockStore.consumeVerifiedTargetAccess(it) }
                if (result.exitScreenRequested && chain.onExitRequested != null) {
                    chain.onExitRequested.invoke()
                } else {
                    chain.onDenied?.invoke()
                }
            }
        }
    }

    private fun reattachPreview(
        bundleKey: String,
        state: SelfControlOptionLockHelper.PendingStateStore,
        onRunNextInChain: (PendingChain, List<String>, Int) -> Unit
    ) {
        val reqKey = bundleKey.removePrefix(KEY_PREVIEW_TARGETS_PREFIX)
        val durable = durableChainHandlers[reqKey] ?: return
        val targets = state.getStringList(bundleKey)?.toList()?.takeIf { it.isNotEmpty() } ?: return
        val fm = fragmentManager ?: return
        val owner = lifecycleOwner ?: return
        val section = state.getString("$KEY_PREVIEW_SECTION_PREFIX$reqKey")
            ?.let { runCatching { SelfControlSection.valueOf(it) }.getOrNull() }
            ?: durable.first
        val restoredSummaries = readSummaries(state, reqKey, targets)
        val chain = PendingChain(
            requestKey = reqKey,
            remainingTargetIds = targets,
            section = section,
            onAllAllowed = durable.second,
            onDenied = durableChainDeniedHandlers[reqKey],
            targetChangeSummaries = restoredSummaries,
            onExitRequested = durableChainExitHandlers[reqKey]
        ).also { pendingChains[reqKey] = it }
        pendingPreviewMeta[reqKey] = targets to section
        pendingPreviewSummaries[reqKey] = restoredSummaries
        val previewKey = "$REQ_CHAIN_PREVIEW_PREFIX$reqKey"
        fm.setFragmentResultListener(previewKey, owner) { _, bundle ->
            fm.clearFragmentResultListener(previewKey)
            pendingPreviewMeta.remove(reqKey)
            pendingPreviewSummaries.remove(reqKey)
            val btn = bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)
            if (btn == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                onRunNextInChain(chain, targets, 0)
            } else {
                pendingChains.remove(chain.requestKey)
                chain.onDenied?.invoke()
            }
        }
    }

    private fun reattachStrengthenConfirm(bundleKey: String, isChain: Boolean) {
        val prefix = if (isChain) KEY_CONFIRM_STRENGTHEN_PREFIX else KEY_CONFIRM_STRENGTHEN_SINGLE_PREFIX
        val confirmPrefix = if (isChain) REQ_CONFIRM_STRENGTHEN_PREFIX else REQ_CONFIRM_STRENGTHEN_SINGLE_PREFIX
        val reqKey = bundleKey.removePrefix(prefix)
        val onAllowed = if (isChain) {
            durableChainHandlers[reqKey]?.second ?: return
        } else {
            durableSingleStrengthenHandlers[reqKey] ?: return
        }
        val fm = fragmentManager ?: return
        val owner = lifecycleOwner ?: return
        val confirmKey = "$confirmPrefix$reqKey"
        if (fm.findFragmentByTag(confirmKey) == null) return
        val inFlightKey = if (isChain) "chain_$reqKey" else "single_$reqKey"
        inFlightStrengthenKeys.add(inFlightKey)
        fm.setFragmentResultListener(confirmKey, owner) { _, bundle ->
            fm.clearFragmentResultListener(confirmKey)
            inFlightStrengthenKeys.remove(inFlightKey)
            val btn = bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)
            if (btn == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                onAllowed.invoke()
            } else if (isChain) {
                durableChainDeniedHandlers[reqKey]?.invoke()
            } else {
                durableSingleStrengthenDeniedHandlers[reqKey]?.invoke()
            }
        }
    }

    private fun readSummaries(
        state: SelfControlOptionLockHelper.PendingStateStore,
        reqKey: String,
        targets: List<String>
    ): Map<String, String> = buildMap {
        targets.forEach { targetId ->
            state.getString("$KEY_CHAIN_SUMMARY_PREFIX${reqKey}__$targetId")
                ?.takeIf { it.isNotBlank() }
                ?.let { put(targetId, it) }
        }
    }

    companion object {
        const val REQ_CONFIRM_STRENGTHEN_PREFIX = "req_confirm_strengthen_"
        const val REQ_CONFIRM_STRENGTHEN_SINGLE_PREFIX = "req_confirm_strengthen_single_"
        const val REQ_CHAIN_PREVIEW_PREFIX = "req_chain_preview_"
        private const val KEY_SINGLE_PREFIX = "hisn_opt_lock_single_"
        private const val KEY_SINGLE_TARGET_PREFIX = "hisn_opt_lock_single_target_"
        private const val KEY_CHAIN_PREFIX = "hisn_opt_lock_chain_"
        private const val KEY_CHAIN_TARGETS_PREFIX = "hisn_opt_lock_chain_targets_"
        private const val KEY_CHAIN_SECTION_PREFIX = "hisn_opt_lock_chain_section_"
        private const val KEY_CHAIN_STEP_INDEX_PREFIX = "hisn_opt_lock_chain_step_index_"
        private const val KEY_CHAIN_SUMMARY_PREFIX = "hisn_opt_lock_chain_summary_"
        private const val KEY_PREVIEW_TARGETS_PREFIX = "hisn_opt_lock_preview_targets_"
        private const val KEY_PREVIEW_SECTION_PREFIX = "hisn_opt_lock_preview_section_"
        private const val KEY_CONFIRM_STRENGTHEN_PREFIX = "hisn_opt_lock_confirm_strengthen_"
        private const val KEY_CONFIRM_STRENGTHEN_SINGLE_PREFIX = "hisn_opt_lock_confirm_strengthen_single_"
    }
}
