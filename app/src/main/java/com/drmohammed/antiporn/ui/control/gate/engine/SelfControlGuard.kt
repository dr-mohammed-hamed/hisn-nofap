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
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.QrScannerBottomSheet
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
        val payload: String? = null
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

            fun fromBundle(bundle: Bundle?): PendingFlow? {
                if (bundle == null) return null
                val reqKey = bundle.getString(KEY_REQUEST_KEY) ?: return null
                val sectionName = bundle.getString(KEY_SECTION) ?: return null
                val section = runCatching { SelfControlSection.valueOf(sectionName) }
                    .getOrDefault(SelfControlSection.GENERAL)
                val lockKeys = bundle.getStringArrayList(KEY_LOCKS) ?: return null
                val locks = lockKeys.mapNotNull { SelfControlLockType.fromKey(it) }
                val deferredTypes = bundle.getStringArrayList(KEY_DEFERRED_EMERGENCY_TYPES)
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
                    payload = bundle.getString(KEY_PAYLOAD)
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
        if (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved) return
        pruneStaleFlowIfDetached(requestKey) { tag -> fragmentManager.hasActiveOrPendingDialog(tag) }
        if (pendingFlows.containsKey(requestKey)) return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(activity, section)) {
            Toast.makeText(activity, R.string.gate_access_denied_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }

        lockStore.clearExpiredTimeLockIfElapsed()

        when (val plan = evaluator.evaluate()) {
            CompositeLockEvaluator.EvaluationPlan.GrantImmediately -> {
                if (lockStore.hasAnyActiveLock()) {
                    lockStore.grantVerifiedAccessWindow(section)
                }
                pendingFlows.remove(requestKey)
                onResult(UnlockResult(granted = true, payload = payload))
            }
            is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions -> {
                pendingFlows.remove(requestKey)
                showBlockedDialog(fragmentManager, activity, requestKey, plan.failures)
            }
            is CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive -> {
                val flow = PendingFlow(
                    requestKey = requestKey,
                    section = section,
                    locks = plan.orderedLocks,
                    index = 0,
                    payload = payload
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
                    payload = payload
                )
                pendingFlows[requestKey] = flow
                showChooseOneDialog(activity, fragmentManager, lifecycleOwner, flow, plan.unsatisfiedConditions, onResult, showDialog = true)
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
        if (flow.index == INDEX_CHOOSING) {
            showChooseOneDialog(activity, fragmentManager, lifecycleOwner, flow, emptyList(), onResult, showDialog = false)
        } else {
            runInteractiveStep(activity, fragmentManager, lifecycleOwner, flow, onResult, showDialog = false)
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
            flow.deferredEmergencyTypes.forEach { lockStore.completeEmergencyRecovery(it) }
            if (lockStore.hasAnyActiveLock()) {
                lockStore.grantVerifiedAccessWindow(flow.section)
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
                val next = flow.copy(
                    index = flow.index + 1,
                    accumulatedQrToken = qrToken ?: flow.accumulatedQrToken,
                    accumulatedEmergency = flow.accumulatedEmergency || emergency,
                    accumulatedQrEmergency = flow.accumulatedQrEmergency || qrEmergency,
                    deferredEmergencyTypes = nextDeferred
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
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        MotivationalParagraphDialog.newInstance(paraKey)
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(paraKey)
                        pendingFlows.remove(flow.requestKey, flow)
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
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        SecretCodeUnlockDialog.newInstance(
                            requestKey = secretKey,
                            deferEmergencyCompletion = true
                        )
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(secretKey)
                        pendingFlows.remove(flow.requestKey, flow)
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
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        NfcTagScanBottomSheet.newInstance(
                            mode = NfcTagScanBottomSheet.MODE_VERIFY,
                            requestKey = nfcKey,
                            deferEmergencyCompletion = true
                        )
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(nfcKey)
                        pendingFlows.remove(flow.requestKey, flow)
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
                    }
                }
                if (showDialog) {
                    val dialogTag = dialogTagFor(flow)
                    val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                        QrScannerBottomSheet.newInstance(
                            requestKey = qrKey,
                            deferEmergencyCompletion = true
                        )
                    }
                    if (!shown) {
                        fragmentManager.clearFragmentResultListener(qrKey)
                        pendingFlows.remove(flow.requestKey, flow)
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
            return
        }
        val chooseKey = "${flow.requestKey}_choose"
        fragmentManager.clearFragmentResultListener(chooseKey)
        fragmentManager.setFragmentResultListener(chooseKey, lifecycleOwner) { _, bundle ->
            fragmentManager.clearFragmentResultListener(chooseKey)
            if (bundle.getBoolean(GateChooseLockDialogFragment.RESULT_KEY_CANCELLED, false)) {
                pendingFlows.remove(flow.requestKey, flow)
                return@setFragmentResultListener
            }
            if (bundle.getBoolean(GateChooseLockDialogFragment.RESULT_KEY_CONDITION_SATISFIED, false)) {
                pendingFlows.remove(flow.requestKey)
                when (val plan = evaluator.evaluate()) {
                    CompositeLockEvaluator.EvaluationPlan.GrantImmediately -> {
                        if (lockStore.hasAnyActiveLock()) {
                            lockStore.grantVerifiedAccessWindow(flow.section)
                        }
                        onResult(UnlockResult(granted = true, payload = flow.payload))
                    }
                    is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions -> {
                        showBlockedDialog(fragmentManager, activity, flow.requestKey, plan.failures)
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
            val watchCharger = SelfControlLockType.CHARGER in lockStore.getActiveLocks()
            val dialogTag = dialogTagFor(flow)
            val shown = dialogTag != null && fragmentManager.showSafely(dialogTag) {
                GateChooseLockDialogFragment.newInstance(chooseKey, labels, footer, watchCharger)
            }
            if (!shown) {
                fragmentManager.clearFragmentResultListener(chooseKey)
                pendingFlows.remove(flow.requestKey, flow)
            }
        }
    }

    private fun showBlockedDialog(
        fragmentManager: FragmentManager,
        activity: FragmentActivity,
        requestKey: String,
        failures: List<CompositeLockEvaluator.ConditionFailure>
    ) {
        if (activity.isFinishing || activity.isDestroyed || fragmentManager.isStateSaved) return
        pruneStaleFlowIfDetached(requestKey) { tag -> fragmentManager.hasActiveOrPendingDialog(tag) }
        if (pendingFlows.containsKey(requestKey)) return
        val body = failures.joinToString("\n\n") { formatFailure(activity, it) }
        fragmentManager.showSafely("${GateBlockedConditionsDialogFragment.TAG}_$requestKey") {
            GateBlockedConditionsDialogFragment.newInstance(body)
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
        SelfControlLockType.WILLPOWER_WINDOW -> context.getString(R.string.lock_name_willpower)
        SelfControlLockType.CHARGER -> context.getString(R.string.lock_name_charger)
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> context.getString(R.string.lock_name_paragraph)
        SelfControlLockType.RANDOM_SECRET_CODE -> context.getString(R.string.lock_name_secret_code)
        SelfControlLockType.NFC_TAG -> context.getString(R.string.lock_name_nfc)
        SelfControlLockType.QR_CODE -> context.getString(R.string.lock_name_qr)
    }

    companion object {
        private const val INDEX_CHOOSING = -1
    }
}
