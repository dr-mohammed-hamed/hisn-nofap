package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.hasActiveOrPendingDialog
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.locks.MotivationalParagraphDialog
import com.drmohammed.antiporn.ui.control.gate.locks.NfcTagScanBottomSheet
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeUnlockDialog
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockScope
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.QrScannerBottomSheet
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class SelfControlGuard(
    private val lockStore: SelfControlLockStore,
    private val evaluator: CompositeLockEvaluator
) {
    data class UnlockResult(
        val granted: Boolean,
        val scannedQrToken: String? = null,
        val isEmergencyBypass: Boolean = false,
        val isQrEmergencyBypass: Boolean = false,
        val payload: String? = null
    )

    internal data class PendingFlow(
        val requestKey: String,
        val section: SelfControlSection,
        val locks: List<SelfControlLockType>,
        val index: Int,
        val accumulatedQrToken: String? = null,
        val accumulatedEmergency: Boolean = false,
        val accumulatedQrEmergency: Boolean = false,
        val deferredEmergencyTypes: Set<SelfControlLockType> = emptySet(),
        val payload: String? = null,
        val targetId: String? = null,
        val satisfiedLocks: Set<SelfControlLockType> = emptySet(),
        val stepBadgeText: String? = null
    ) {
        fun toBundle(): Bundle = Bundle().apply {
            putString(KEY_REQUEST_KEY, requestKey)
            putString(KEY_SECTION, section.name)
            putStringArrayList(KEY_LOCKS, ArrayList(locks.map { it.storageKey }))
            putInt(KEY_INDEX, index)
            putString(KEY_QR_TOKEN, accumulatedQrToken)
            putBoolean(KEY_EMERGENCY, accumulatedEmergency)
            putBoolean(KEY_QR_EMERGENCY, accumulatedQrEmergency)
            putStringArrayList(
                KEY_DEFERRED_EMERGENCY_TYPES,
                ArrayList(deferredEmergencyTypes.map { it.storageKey })
            )
            putString(KEY_PAYLOAD, payload)
            putString(KEY_TARGET_ID, targetId)
            putStringArrayList(
                KEY_SATISFIED_LOCKS,
                ArrayList(satisfiedLocks.map { it.storageKey })
            )
            putString(KEY_STEP_BADGE_TEXT, stepBadgeText)
        }

        companion object {
            private const val KEY_REQUEST_KEY = "req_key"
            private const val KEY_SECTION = "section"
            private const val KEY_LOCKS = "locks"
            private const val KEY_INDEX = "index"
            private const val KEY_QR_TOKEN = "qr_token"
            private const val KEY_EMERGENCY = "emergency"
            private const val KEY_QR_EMERGENCY = "qr_emergency"
            private const val KEY_DEFERRED_EMERGENCY_TYPES = "deferred_emergency_types"
            private const val KEY_PAYLOAD = "payload"
            private const val KEY_TARGET_ID = "target_id"
            private const val KEY_SATISFIED_LOCKS = "satisfied_locks"
            private const val KEY_STEP_BADGE_TEXT = "step_badge_text"

            fun fromBundle(bundle: Bundle?): PendingFlow? {
                if (bundle == null) return null
                val reqKey = bundle.getString(KEY_REQUEST_KEY) ?: return null
                val sectionName = bundle.getString(KEY_SECTION) ?: return null
                val section = runCatching { SelfControlSection.valueOf(sectionName) }
                    .onFailure { Timber.tag(TAG).w(it, "Unknown PendingFlow section: %s", sectionName) }
                    .getOrDefault(SelfControlSection.GENERAL)
                val lockKeys = bundle.getStringArrayList(KEY_LOCKS) ?: return null
                val locks = lockKeys.mapNotNull { SelfControlLockType.fromKey(it) }
                val deferredTypes = bundle.getStringArrayList(KEY_DEFERRED_EMERGENCY_TYPES)
                    ?.mapNotNull { SelfControlLockType.fromKey(it) }
                    ?.toSet()
                    .orEmpty()
                val satisfiedTypes = bundle.getStringArrayList(KEY_SATISFIED_LOCKS)
                    ?.mapNotNull { SelfControlLockType.fromKey(it) }
                    ?.toSet()
                    .orEmpty()
                return PendingFlow(
                    requestKey = reqKey,
                    section = section,
                    locks = locks,
                    index = bundle.getInt(KEY_INDEX, 0),
                    accumulatedQrToken = bundle.getString(KEY_QR_TOKEN),
                    accumulatedEmergency = bundle.getBoolean(KEY_EMERGENCY, false),
                    accumulatedQrEmergency = bundle.getBoolean(KEY_QR_EMERGENCY, false),
                    deferredEmergencyTypes = deferredTypes,
                    payload = bundle.getString(KEY_PAYLOAD),
                    targetId = bundle.getString(KEY_TARGET_ID),
                    satisfiedLocks = satisfiedTypes,
                    stepBadgeText = bundle.getString(KEY_STEP_BADGE_TEXT)
                )
            }
        }
    }

    private val pendingFlows = ConcurrentHashMap<String, PendingFlow>()

    fun isLocked(): Boolean {
        lockStore.clearExpiredTimeLockIfElapsed()
        return lockStore.hasAnyActiveLock()
    }

    fun revokeVerifiedAccess() {
        lockStore.revokeVerifiedAccessWindow()
    }

    fun exportPendingFlow(requestKey: String): Bundle? = pendingFlows[requestKey]?.toBundle()

    internal fun dialogTagFor(flow: PendingFlow): String? {
        if (flow.index == INDEX_CHOOSING) {
            return "${GateChooseLockDialogFragment.TAG}_${flow.requestKey}"
        }
        if (flow.index == INDEX_DELAYED) {
            return "${DelayedUnlockDialogFragment.TAG}_${flow.requestKey}"
        }
        if (flow.index == INDEX_GUARDIAN_APPROVAL) {
            return "${GuardianApprovalUnlockDialogFragment.TAG}_${flow.requestKey}"
        }
        val currentLock = flow.locks.getOrNull(flow.index) ?: return null
        return when (currentLock) {
            SelfControlLockType.MOTIVATIONAL_PARAGRAPH ->
                "${MotivationalParagraphDialog.TAG}_${flow.requestKey}_${flow.index}"
            SelfControlLockType.RANDOM_SECRET_CODE ->
                "${SecretCodeUnlockDialog.TAG}_${flow.requestKey}_${flow.index}"
            SelfControlLockType.NFC_TAG ->
                "${NfcTagScanBottomSheet.TAG}_${flow.requestKey}_${flow.index}"
            SelfControlLockType.QR_CODE ->
                "${QrScannerBottomSheet.TAG}_${flow.requestKey}_${flow.index}"
            else -> null
        }
    }

    internal fun pruneStaleFlowIfDetached(
        requestKey: String,
        isDialogActive: (String) -> Boolean
    ): Boolean {
        val existing = pendingFlows[requestKey] ?: return false
        val expectedTag = dialogTagFor(existing)
        if (expectedTag != null && isDialogActive(expectedTag)) {
            return false
        }
        pendingFlows.remove(requestKey, existing)
        return true
    }

    fun requireUnlock(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        requestKey: String,
        section: SelfControlSection = SelfControlSection.GENERAL,
        payload: String? = null,
        onResult: (UnlockResult) -> Unit
    ) {
        val pageTarget = LockTargetIds.pageTargetForSection(section)
        val hasGuardianPageLock = if (pageTarget != null) {
            val policy = runCatching {
                com.drmohammed.antiporn.data.repository.PolicyRepository
                    .getInstance(activity.applicationContext ?: activity).getCurrentPolicy()
            }.onFailure {
                Timber.tag(TAG).e(it, "Failed loading policy for page guardian lock check")
            }.getOrNull()
            policy?.isSupervised == true && lockStore.getEffectiveGuardianMode(pageTarget, policy) != null
        } else {
            false
        }
        if (pageTarget != null && (lockStore.isV3Authoritative() || hasGuardianPageLock)) {
            requireUnlockForTarget(
                activity = activity,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = requestKey,
                targetId = pageTarget,
                section = section,
                payload = payload,
                onResult = onResult
            )
            return
        }
        runUnlockEvaluation(
            activity = activity,
            fragmentManager = fragmentManager,
            lifecycleOwner = lifecycleOwner,
            requestKey = requestKey,
            section = section,
            targetId = pageTarget,
            payload = payload,
            planProvider = { evaluator.evaluate() },
            onResult = onResult
        )
    }

    fun requireUnlockForTarget(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        requestKey: String,
        targetId: String,
        section: SelfControlSection = SelfControlSection.GENERAL,
        payload: String? = null,
        stepBadgeText: String? = null,
        onResult: (UnlockResult) -> Unit
    ) {
        runUnlockEvaluation(
            activity = activity,
            fragmentManager = fragmentManager,
            lifecycleOwner = lifecycleOwner,
            requestKey = requestKey,
            section = section,
            targetId = targetId,
            payload = payload,
            stepBadgeText = stepBadgeText,
            planProvider = {
                val satisfiedInSession = lockStore.getPageSatisfiedLocks(section)
                evaluator.evaluateForTarget(
                    targetId = targetId,
                    alreadySatisfiedLocks = satisfiedInSession
                )
            },
            onResult = onResult
        )
    }

    private fun runUnlockEvaluation(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        requestKey: String,
        section: SelfControlSection,
        targetId: String?,
        payload: String?,
        stepBadgeText: String? = null,
        planProvider: () -> CompositeLockEvaluator.EvaluationPlan,
        onResult: (UnlockResult) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved) return
        pruneStaleFlowIfDetached(requestKey) { tag -> fragmentManager.hasActiveOrPendingDialog(tag) }
        if (pendingFlows.containsKey(requestKey)) return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(activity, section)) {
            Toast.makeText(activity, R.string.gate_access_denied_by_guardian, Toast.LENGTH_SHORT).show()
            onResult(UnlockResult(granted = false, payload = payload))
            return
        }

        lockStore.clearExpiredTimeLockIfElapsed()
        val policy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository
                .getInstance(activity.applicationContext ?: activity).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed loading policy during unlock evaluation")
        }.getOrNull()
        val wasTargetLocked = if (targetId != null && lockStore.isV3Authoritative()) {
            lockStore.isTargetEffectivelyLocked(targetId, policy)
        } else {
            lockStore.hasAnyActiveLock() ||
                (targetId != null && lockStore.getEffectiveGuardianMode(targetId, policy) != null)
        }

        when (val plan = planProvider()) {
            CompositeLockEvaluator.EvaluationPlan.GrantImmediately -> {
                val isControlTarget = targetId != null && LockTargetIds.scopeOf(targetId) == LockScope.CONTROL
                if (targetId != null) {
                    val rule = lockStore.getRuleFor(targetId)
                    if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks &&
                        rule.combinationMode == LockCombinationMode.ALL_REQUIRED
                    ) {
                        if (!lockStore.consumeDelayedUnlockIfReady(targetId)) {
                            pendingFlows.remove(requestKey)
                            onResult(UnlockResult(granted = false, payload = payload))
                            return
                        }
                    } else if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks) {
                        lockStore.consumeDelayedUnlockIfReady(targetId)
                    }
                    if (wasTargetLocked) {
                        lockStore.grantVerifiedTargetAccess(targetId, lockStore.getPageSatisfiedLocks(section))
                    }
                }
                if (wasTargetLocked && !isControlTarget) {
                    lockStore.grantVerifiedAccessWindow(section)
                }
                pendingFlows.remove(requestKey)
                onResult(UnlockResult(granted = true, payload = payload))
            }
            is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions -> {
                pendingFlows.remove(requestKey)
                handleBlockedConditions(
                    activity = activity,
                    fragmentManager = fragmentManager,
                    lifecycleOwner = lifecycleOwner,
                    requestKey = requestKey,
                    section = section,
                    targetId = targetId,
                    payload = payload,
                    stepBadgeText = stepBadgeText,
                    failures = plan.failures,
                    onResult = onResult
                )
            }
            is CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive -> {
                val flow = PendingFlow(
                    requestKey = requestKey,
                    section = section,
                    locks = plan.orderedLocks,
                    index = 0,
                    payload = payload,
                    targetId = targetId,
                    stepBadgeText = stepBadgeText
                )
                pendingFlows[requestKey] = flow
                runInteractiveStep(activity, fragmentManager, lifecycleOwner, flow, onResult, showDialog = true)
            }
            is CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive -> {
                val flow = PendingFlow(
                    requestKey = requestKey,
                    section = section,
                    locks = plan.interactiveLocks,
                    index = INDEX_CHOOSING,
                    payload = payload,
                    targetId = targetId,
                    stepBadgeText = stepBadgeText
                )
                pendingFlows[requestKey] = flow
                showChooseOneDialog(activity, fragmentManager, lifecycleOwner, flow, plan.unsatisfiedConditions, onResult, showDialog = true)
            }
        }
    }

    private fun handleBlockedConditions(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        requestKey: String,
        section: SelfControlSection,
        targetId: String?,
        payload: String?,
        stepBadgeText: String? = null,
        failures: List<CompositeLockEvaluator.ConditionFailure>,
        onResult: (UnlockResult) -> Unit
    ) {
        val hardLocked = failures.filterIsInstance<CompositeLockEvaluator.ConditionFailure.GuardianHardLocked>().firstOrNull()
        val guardianFailure = failures.filterIsInstance<CompositeLockEvaluator.ConditionFailure.GuardianApprovalRequired>().firstOrNull()
        val delayedFailure = failures.filterIsInstance<CompositeLockEvaluator.ConditionFailure.DelayedUnlockRequired>().firstOrNull()
        val hasTimeLockFailure = failures.any { it is CompositeLockEvaluator.ConditionFailure.TimeLockActive }
        val resolvedGuardianTarget = (hardLocked?.targetId ?: guardianFailure?.targetId)
            ?.ifBlank { targetId.orEmpty() }.orEmpty()
        if ((hardLocked != null || (guardianFailure != null && !hasTimeLockFailure)) && resolvedGuardianTarget.isNotBlank()) {
            val flow = PendingFlow(
                requestKey = requestKey,
                section = section,
                locks = emptyList(),
                index = INDEX_GUARDIAN_APPROVAL,
                payload = payload,
                targetId = resolvedGuardianTarget,
                stepBadgeText = stepBadgeText
            )
            pendingFlows[requestKey] = flow
            showTargetGateDialog(activity, fragmentManager, lifecycleOwner, flow, onResult, showDialog = true)
            return
        }
        val resolvedDelayedTarget = delayedFailure?.targetId?.ifBlank { targetId.orEmpty() } ?: ""

        if (delayedFailure != null && failures.size == 1 && resolvedDelayedTarget.isNotBlank()) {
            val flow = PendingFlow(
                requestKey = requestKey,
                section = section,
                locks = emptyList(),
                index = INDEX_DELAYED,
                payload = payload,
                targetId = resolvedDelayedTarget,
                stepBadgeText = stepBadgeText
            )
            pendingFlows[requestKey] = flow
            showTargetGateDialog(activity, fragmentManager, lifecycleOwner, flow, onResult, showDialog = true)
            return
        }

        val offerDelayedActionTarget = if (delayedFailure != null && !hasTimeLockFailure && resolvedDelayedTarget.isNotBlank()) {
            resolvedDelayedTarget
        } else {
            null
        }
        showBlockedDialog(
            fragmentManager = fragmentManager,
            activity = activity,
            lifecycleOwner = lifecycleOwner,
            requestKey = requestKey,
            section = section,
            payload = payload,
            stepBadgeText = stepBadgeText,
            failures = failures,
            delayedActionTargetId = offerDelayedActionTarget,
            onResult = onResult
        )
    }

    private fun showTargetGateDialog(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        flow: PendingFlow,
        onResult: (UnlockResult) -> Unit,
        showDialog: Boolean
    ) {
        val resolvedTarget = flow.targetId.orEmpty()
        val isGuardian = flow.index == INDEX_GUARDIAN_APPROVAL
        if (resolvedTarget.isBlank() || (showDialog && (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved))) {
            pendingFlows.remove(flow.requestKey, flow)
            onResult(UnlockResult(granted = false, payload = flow.payload))
            return
        }
        val resultKey = if (isGuardian) "${flow.requestKey}_guardian" else "${flow.requestKey}_delayed"
        val readyKey = if (isGuardian) GuardianApprovalUnlockDialogFragment.RESULT_KEY_READY else DelayedUnlockDialogFragment.RESULT_KEY_READY
        fragmentManager.clearFragmentResultListener(resultKey)
        fragmentManager.setFragmentResultListener(resultKey, lifecycleOwner) { _, bundle ->
            fragmentManager.clearFragmentResultListener(resultKey)
            pendingFlows.remove(flow.requestKey, flow)
            if (bundle.getBoolean(readyKey, false)) {
                if (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved) {
                    Timber.tag(TAG).w(
                        "Host state is saved or finishing after target gate ready for %s",
                        resolvedTarget
                    )
                    onResult(UnlockResult(granted = false, payload = flow.payload))
                    return@setFragmentResultListener
                }
                requireUnlockForTarget(
                    activity = activity,
                    fragmentManager = fragmentManager,
                    lifecycleOwner = lifecycleOwner,
                    requestKey = flow.requestKey,
                    targetId = resolvedTarget,
                    section = flow.section,
                    payload = flow.payload,
                    stepBadgeText = flow.stepBadgeText,
                    onResult = onResult
                )
            } else {
                onResult(UnlockResult(granted = false, payload = flow.payload))
            }
        }
        if (showDialog) {
            val fallbackTag = if (isGuardian) GuardianApprovalUnlockDialogFragment.TAG else DelayedUnlockDialogFragment.TAG
            val tag = dialogTagFor(flow) ?: "${fallbackTag}_${flow.requestKey}"
            val shown = fragmentManager.showSafely(tag) {
                if (isGuardian) {
                    GuardianApprovalUnlockDialogFragment.newInstance(
                        requestKey = resultKey,
                        targetId = resolvedTarget,
                        stepBadgeText = flow.stepBadgeText
                    )
                } else {
                    DelayedUnlockDialogFragment.newInstance(
                        requestKey = resultKey,
                        targetId = resolvedTarget,
                        stepBadgeText = flow.stepBadgeText
                    )
                }
            }
            if (!shown) {
                fragmentManager.clearFragmentResultListener(resultKey)
                pendingFlows.remove(flow.requestKey, flow)
                onResult(UnlockResult(granted = false, payload = flow.payload))
            }
        }
    }

    /**
     * Re-registers fragment result listeners after configuration change or process recreation
     * so an in-flight challenge chain finishes and delivers [onResult] to the recreated host.
     */
    fun reattachPendingUnlock(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        requestKey: String,
        savedPendingBundle: Bundle? = null,
        onResult: (UnlockResult) -> Unit
    ) {
        val flow = PendingFlow.fromBundle(savedPendingBundle) ?: pendingFlows[requestKey] ?: return
        val expectedTag = dialogTagFor(flow)
        if (expectedTag == null || !fragmentManager.hasActiveOrPendingDialog(expectedTag)) {
            pendingFlows.remove(requestKey, flow)
            return
        }
        pendingFlows[requestKey] = flow
        when (flow.index) {
            INDEX_CHOOSING -> showChooseOneDialog(activity, fragmentManager, lifecycleOwner, flow, emptyList(), onResult, showDialog = false)
            INDEX_DELAYED, INDEX_GUARDIAN_APPROVAL -> showTargetGateDialog(activity, fragmentManager, lifecycleOwner, flow, onResult, showDialog = false)
            else -> runInteractiveStep(activity, fragmentManager, lifecycleOwner, flow, onResult, showDialog = false)
        }
    }

    private fun runInteractiveStep(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        flow: PendingFlow,
        onResult: (UnlockResult) -> Unit,
        showDialog: Boolean
    ) {
        if (flow.index >= flow.locks.size) {
            pendingFlows.remove(flow.requestKey)
            lockStore.clearExpiredTimeLockIfElapsed()

            if (flow.targetId != null) {
                val effectiveSatisfied = flow.satisfiedLocks + flow.deferredEmergencyTypes
                val reeval = evaluator.evaluateForTarget(
                    targetId = flow.targetId,
                    alreadySatisfiedLocks = effectiveSatisfied
                )
                if (reeval !is CompositeLockEvaluator.EvaluationPlan.GrantImmediately) {
                    onResult(UnlockResult(granted = false, payload = flow.payload))
                    return
                }
                val rule = lockStore.getRuleFor(flow.targetId)
                if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks) {
                    val mustConsumeDelayed = rule.combinationMode == LockCombinationMode.ALL_REQUIRED ||
                        effectiveSatisfied.none { it in rule.activeLocks && it != SelfControlLockType.DELAYED_UNLOCK }
                    if (mustConsumeDelayed && !lockStore.consumeDelayedUnlockIfReady(flow.targetId)) {
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                        return
                    }
                }
            }

            for (emergencyType in flow.deferredEmergencyTypes) {
                if (!lockStore.completeEmergencyRecovery(emergencyType)) {
                    onResult(UnlockResult(granted = false, payload = flow.payload))
                    return
                }
            }

            flow.targetId?.let { tid ->
                lockStore.grantVerifiedTargetAccess(tid, flow.satisfiedLocks)
            }
            val isPageOrLegacyFlow = flow.targetId == null || LockTargetIds.scopeOf(flow.targetId) == LockScope.PAGE
            if (isPageOrLegacyFlow && lockStore.hasAnyActiveLock()) {
                lockStore.grantVerifiedAccessWindow(
                    section = flow.section,
                    satisfiedLockTypes = flow.satisfiedLocks
                )
            }
            onResult(
                UnlockResult(
                    granted = true,
                    scannedQrToken = flow.accumulatedQrToken,
                    isEmergencyBypass = flow.accumulatedEmergency,
                    isQrEmergencyBypass = flow.accumulatedQrEmergency,
                    payload = flow.payload
                )
            )
            return
        }

        if (showDialog && (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved)) {
            pendingFlows.remove(flow.requestKey, flow)
            onResult(UnlockResult(granted = false, payload = flow.payload))
            return
        }

        val currentLock = flow.locks[flow.index]
        val advance: (qrToken: String?, emergency: Boolean, qrEmergency: Boolean) -> Unit =
            { qrToken, emergency, qrEmergency ->
                val nextDeferred = if (emergency) {
                    flow.deferredEmergencyTypes + currentLock
                } else {
                    flow.deferredEmergencyTypes
                }
                val nextSatisfied = if (emergency) {
                    flow.satisfiedLocks
                } else {
                    flow.satisfiedLocks + currentLock
                }
                val next = flow.copy(
                    index = flow.index + 1,
                    accumulatedQrToken = qrToken ?: flow.accumulatedQrToken,
                    accumulatedEmergency = flow.accumulatedEmergency || emergency,
                    accumulatedQrEmergency = flow.accumulatedQrEmergency || qrEmergency,
                    deferredEmergencyTypes = nextDeferred,
                    satisfiedLocks = nextSatisfied
                )
                pendingFlows[flow.requestKey] = next
                runInteractiveStep(activity, fragmentManager, lifecycleOwner, next, onResult, showDialog = true)
            }

        when (currentLock) {
            SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> {
                val paraKey = "${flow.requestKey}_paragraph"
                fragmentManager.clearFragmentResultListener(paraKey)
                fragmentManager.setFragmentResultListener(paraKey, lifecycleOwner) { _, bundle ->
                    fragmentManager.clearFragmentResultListener(paraKey)
                    if (bundle.getBoolean(MotivationalParagraphDialog.RESULT_KEY_VERIFIED, false)) {
                        advance(null, false, false)
                    } else {
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        MotivationalParagraphDialog.newInstance(
                            requestKey = paraKey,
                            stepBadgeText = flow.stepBadgeText
                        )
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(paraKey)
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
            }
            SelfControlLockType.RANDOM_SECRET_CODE -> {
                val secretKey = "${flow.requestKey}_secret"
                fragmentManager.clearFragmentResultListener(secretKey)
                fragmentManager.setFragmentResultListener(secretKey, lifecycleOwner) { _, bundle ->
                    fragmentManager.clearFragmentResultListener(secretKey)
                    val verified = bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_VERIFIED, false)
                    val emergency = bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_EMERGENCY_BYPASS, false)
                    if (verified) {
                        advance(null, emergency, false)
                    } else {
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        SecretCodeUnlockDialog.newInstance(
                            requestKey = secretKey,
                            deferEmergencyCompletion = true,
                            stepBadgeText = flow.stepBadgeText
                        )
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(secretKey)
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
            }
            SelfControlLockType.NFC_TAG -> {
                val nfcKey = "${flow.requestKey}_nfc"
                fragmentManager.clearFragmentResultListener(nfcKey)
                fragmentManager.setFragmentResultListener(nfcKey, lifecycleOwner) { _, bundle ->
                    fragmentManager.clearFragmentResultListener(nfcKey)
                    val verified = bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_VERIFIED, false)
                    val emergency = bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
                    if (verified) {
                        advance(null, emergency, false)
                    } else {
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        NfcTagScanBottomSheet.newInstance(
                            mode = NfcTagScanBottomSheet.MODE_VERIFY,
                            requestKey = nfcKey,
                            deferEmergencyCompletion = true,
                            stepBadgeText = flow.stepBadgeText
                        )
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(nfcKey)
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
            }
            SelfControlLockType.QR_CODE -> {
                val qrKey = "${flow.requestKey}_qr"
                fragmentManager.clearFragmentResultListener(qrKey)
                fragmentManager.setFragmentResultListener(qrKey, lifecycleOwner) { _, bundle ->
                    fragmentManager.clearFragmentResultListener(qrKey)
                    val verified = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_VERIFIED, false)
                    val emergency = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
                    val token = bundle.getString(QrScannerBottomSheet.RESULT_KEY_SCANNED_TOKEN)
                    if (verified || emergency) {
                        advance(token, emergency, emergency)
                    } else {
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        QrScannerBottomSheet.newInstance(
                            requestKey = qrKey,
                            deferEmergencyCompletion = true,
                            stepBadgeText = flow.stepBadgeText
                        )
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(qrKey)
                        pendingFlows.remove(flow.requestKey, flow)
                        onResult(UnlockResult(granted = false, payload = flow.payload))
                    }
                }
            }
            else -> advance(null, false, false)
        }
    }

    private fun showChooseOneDialog(
        activity: FragmentActivity,
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        flow: PendingFlow,
        unsatisfiedConditions: List<CompositeLockEvaluator.ConditionFailure>,
        onResult: (UnlockResult) -> Unit,
        showDialog: Boolean
    ) {
        if (showDialog && (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved)) {
            pendingFlows.remove(flow.requestKey, flow)
            onResult(UnlockResult(granted = false, payload = flow.payload))
            return
        }
        val chooseKey = "${flow.requestKey}_choose"
        fragmentManager.clearFragmentResultListener(chooseKey)
        fragmentManager.setFragmentResultListener(chooseKey, lifecycleOwner) { _, bundle ->
            fragmentManager.clearFragmentResultListener(chooseKey)
            if (bundle.getBoolean(GateChooseLockDialogFragment.RESULT_KEY_CANCELLED, false)) {
                pendingFlows.remove(flow.requestKey, flow)
                onResult(UnlockResult(granted = false, payload = flow.payload))
                return@setFragmentResultListener
            }
            if (bundle.getBoolean(GateChooseLockDialogFragment.RESULT_KEY_OPEN_DELAYED, false)) {
                val targetForDelayed = flow.targetId.orEmpty()
                if (targetForDelayed.isNotBlank()) {
                    val delayedFlow = flow.copy(locks = emptyList(), index = INDEX_DELAYED)
                    pendingFlows[flow.requestKey] = delayedFlow
                    showTargetGateDialog(activity, fragmentManager, lifecycleOwner, delayedFlow, onResult, showDialog = true)
                } else {
                    pendingFlows.remove(flow.requestKey, flow)
                    onResult(UnlockResult(granted = false, payload = flow.payload))
                }
                return@setFragmentResultListener
            }
            if (bundle.getBoolean(GateChooseLockDialogFragment.RESULT_KEY_CONDITION_SATISFIED, false)) {
                pendingFlows.remove(flow.requestKey)
                lockStore.clearExpiredTimeLockIfElapsed()
                val plan = if (flow.targetId != null) {
                    evaluator.evaluateForTarget(
                        targetId = flow.targetId,
                        alreadySatisfiedLocks = lockStore.getPageSatisfiedLocks(flow.section)
                    )
                } else {
                    evaluator.evaluate()
                }
                when (plan) {
                    CompositeLockEvaluator.EvaluationPlan.GrantImmediately -> {
                        val isControlTarget = flow.targetId != null && LockTargetIds.scopeOf(flow.targetId) == LockScope.CONTROL
                        flow.targetId?.let { tid ->
                            lockStore.consumeDelayedUnlockIfReady(tid)
                            lockStore.grantVerifiedTargetAccess(tid, flow.satisfiedLocks)
                        }
                        if (!isControlTarget && lockStore.hasAnyActiveLock()) {
                            lockStore.grantVerifiedAccessWindow(flow.section, satisfiedLockTypes = flow.satisfiedLocks)
                        }
                        onResult(UnlockResult(granted = true, payload = flow.payload))
                    }
                    is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions -> {
                        handleBlockedConditions(
                            activity = activity,
                            fragmentManager = fragmentManager,
                            lifecycleOwner = lifecycleOwner,
                            requestKey = flow.requestKey,
                            section = flow.section,
                            targetId = flow.targetId,
                            payload = flow.payload,
                            stepBadgeText = flow.stepBadgeText,
                            failures = plan.failures,
                            onResult = onResult
                        )
                    }
                    is CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive -> {
                        val next = flow.copy(locks = plan.orderedLocks, index = 0)
                        pendingFlows[flow.requestKey] = next
                        runInteractiveStep(activity, fragmentManager, lifecycleOwner, next, onResult, showDialog = true)
                    }
                    is CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive -> {
                        val next = flow.copy(locks = plan.interactiveLocks, index = INDEX_CHOOSING)
                        pendingFlows[flow.requestKey] = next
                        showChooseOneDialog(activity, fragmentManager, lifecycleOwner, next, plan.unsatisfiedConditions, onResult, showDialog = true)
                    }
                }
                return@setFragmentResultListener
            }
            val which = bundle.getInt(GateChooseLockDialogFragment.RESULT_KEY_SELECTED_INDEX, -1)
            val chosen = flow.locks.getOrNull(which)
            if (chosen == null) {
                pendingFlows.remove(flow.requestKey, flow)
                onResult(UnlockResult(granted = false, payload = flow.payload))
                return@setFragmentResultListener
            }
            val next = flow.copy(locks = listOf(chosen), index = 0)
            pendingFlows[flow.requestKey] = next
            runInteractiveStep(activity, fragmentManager, lifecycleOwner, next, onResult, showDialog = true)
        }
        if (showDialog) {
            val labels = flow.locks.map { lockDisplayName(activity, it) }.toTypedArray()
            val footer = unsatisfiedConditions
                .takeIf { it.isNotEmpty() }
                ?.joinToString("\n") { formatFailure(activity, it) }
            val activeRuleLocks = flow.targetId?.let { lockStore.getRuleFor(it).activeLocks } ?: lockStore.getActiveLocks()
            val watchCharger = SelfControlLockType.CHARGER in activeRuleLocks
            val delayedTarget = unsatisfiedConditions
                .filterIsInstance<CompositeLockEvaluator.ConditionFailure.DelayedUnlockRequired>()
                .firstOrNull()
                ?.targetId
                ?.ifBlank { flow.targetId.orEmpty() }
                ?.takeIf { it.isNotBlank() }
            val dialogTag = dialogTagFor(flow)
            val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                GateChooseLockDialogFragment.newInstance(
                    requestKey = chooseKey,
                    labels = labels,
                    footer = footer,
                    watchCharger = watchCharger,
                    delayedTargetId = delayedTarget,
                    stepBadgeText = flow.stepBadgeText
                )
            }
            if (!shown) {
                fragmentManager.clearFragmentResultListener(chooseKey)
                pendingFlows.remove(flow.requestKey, flow)
                onResult(UnlockResult(granted = false, payload = flow.payload))
            }
        }
    }

    private fun showBlockedDialog(
        fragmentManager: FragmentManager,
        activity: FragmentActivity,
        lifecycleOwner: LifecycleOwner,
        requestKey: String,
        section: SelfControlSection,
        payload: String?,
        stepBadgeText: String? = null,
        failures: List<CompositeLockEvaluator.ConditionFailure>,
        delayedActionTargetId: String?,
        onResult: (UnlockResult) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved) {
            onResult(UnlockResult(granted = false, payload = payload))
            return
        }
        pruneStaleFlowIfDetached(requestKey) { tag -> fragmentManager.hasActiveOrPendingDialog(tag) }
        if (pendingFlows.containsKey(requestKey)) {
            onResult(UnlockResult(granted = false, payload = payload))
            return
        }
        val body = failures.joinToString("\n\n") { formatFailure(activity, it) }
        val showSyncTime = failures.any { it is CompositeLockEvaluator.ConditionFailure.TrustedTimeRequired }
        val blockedKey = "${requestKey}_blocked"
        fragmentManager.clearFragmentResultListener(blockedKey)
        fragmentManager.setFragmentResultListener(blockedKey, lifecycleOwner) { _, bundle ->
            fragmentManager.clearFragmentResultListener(blockedKey)
            val openDelayed = bundle.getBoolean(GateBlockedConditionsDialogFragment.RESULT_KEY_OPEN_DELAYED, false)
            if (openDelayed && !delayedActionTargetId.isNullOrBlank()) {
                val flow = PendingFlow(
                    requestKey = requestKey,
                    section = section,
                    locks = emptyList(),
                    index = INDEX_DELAYED,
                    payload = payload,
                    targetId = delayedActionTargetId,
                    stepBadgeText = stepBadgeText
                )
                pendingFlows[requestKey] = flow
                showTargetGateDialog(activity, fragmentManager, lifecycleOwner, flow, onResult, showDialog = true)
            } else {
                onResult(UnlockResult(granted = false, payload = payload))
            }
        }
        val blockedTag = "${GateBlockedConditionsDialogFragment.TAG}_$requestKey"
        val shown = fragmentManager.showSafely(blockedTag) {
            GateBlockedConditionsDialogFragment.newInstance(
                message = body,
                showSyncTimeButton = showSyncTime,
                delayedTargetId = delayedActionTargetId,
                requestKey = blockedKey,
                stepBadgeText = stepBadgeText
            )
        }
        if (!shown) {
            fragmentManager.clearFragmentResultListener(blockedKey)
            onResult(UnlockResult(granted = false, payload = payload))
        }
    }

    private fun formatFailure(
        context: Context,
        failure: CompositeLockEvaluator.ConditionFailure
    ): String = when (failure) {
        is CompositeLockEvaluator.ConditionFailure.TimeLockActive -> {
            context.getString(R.string.gate_condition_timelock_active, formatDuration(context, failure.remainingMs))
        }
        is CompositeLockEvaluator.ConditionFailure.OutsideWillpowerWindow -> {
            context.getString(R.string.gate_condition_willpower_closed, formatDuration(context, failure.nextOpenInMs))
        }
        CompositeLockEvaluator.ConditionFailure.ChargerNotConnected -> {
            context.getString(R.string.gate_condition_charger_required)
        }
        CompositeLockEvaluator.ConditionFailure.TrustedTimeRequired -> {
            context.getString(R.string.gate_condition_trusted_time_required)
        }
        is CompositeLockEvaluator.ConditionFailure.DelayedUnlockRequired -> {
            when (val status = failure.status) {
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle -> {
                    context.getString(
                        R.string.gate_condition_delayed_idle,
                        formatDuration(context, TimeUnit.HOURS.toMillis(status.delayHours.toLong()))
                    )
                }
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                    context.getString(
                        R.string.gate_condition_delayed_pending,
                        formatDuration(context, status.remainingMs)
                    )
                }
                else -> context.getString(R.string.gate_delayed_unlock_title)
            }
        }
        is CompositeLockEvaluator.ConditionFailure.GuardianHardLocked -> {
            context.getString(R.string.lock_pill_guardian_hard_locked)
        }
        is CompositeLockEvaluator.ConditionFailure.GuardianApprovalRequired -> {
            when (failure.status) {
                is GuardianApprovalEvaluator.GuardianApprovalStatus.Pending -> {
                    context.getString(R.string.lock_pill_guardian_pending)
                }
                else -> context.getString(R.string.lock_sheet_desc_guardian_approval)
            }
        }
    }

    private fun formatDuration(context: Context, ms: Long): String {
        val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(ms.coerceAtLeast(0L))
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val mins = totalMinutes % 60
        return when {
            days > 0 -> context.getString(R.string.gate_duration_days_hours, days, hours)
            hours > 0 -> context.getString(R.string.gate_duration_hours_mins, hours, mins)
            else -> context.getString(R.string.gate_duration_mins, mins.coerceAtLeast(1))
        }
    }

    private fun lockDisplayName(context: Context, type: SelfControlLockType): String = when (type) {
        SelfControlLockType.TIME_LOCK_VAULT -> context.getString(R.string.lock_name_timelock)
        SelfControlLockType.DELAYED_UNLOCK -> context.getString(R.string.lock_name_delayed_unlock)
        SelfControlLockType.WILLPOWER_WINDOW -> context.getString(R.string.lock_name_willpower)
        SelfControlLockType.CHARGER -> context.getString(R.string.lock_name_charger)
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> context.getString(R.string.lock_name_paragraph)
        SelfControlLockType.RANDOM_SECRET_CODE -> context.getString(R.string.lock_name_secret_code)
        SelfControlLockType.NFC_TAG -> context.getString(R.string.lock_name_nfc)
        SelfControlLockType.QR_CODE -> context.getString(R.string.lock_name_qr)
        SelfControlLockType.GUARDIAN_APPROVAL -> context.getString(R.string.lock_name_guardian_approval)
    }

    companion object {
        private const val TAG = "SelfControlGuard"
        private const val INDEX_CHOOSING = -1
        private const val INDEX_DELAYED = -2
        private const val INDEX_GUARDIAN_APPROVAL = -3
    }
}
