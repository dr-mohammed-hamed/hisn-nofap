package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.UnlockRequestConflictException
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.databinding.ViewHisnLockStatusBannerBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockEvaluator.DelayedUnlockStatus
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator.GuardianApprovalStatus
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Multi-target in-screen lock status banner binder. Evaluates lock state off the Main Thread
 * and renders the highest-priority actionable status with safe immutable click actions.
 */
class LockStatusBannerBinder(
    private val context: Context,
    private val binding: ViewHisnLockStatusBannerBinding,
    private val lockStore: SelfControlLockStore,
    private val lifecycleOwner: LifecycleOwner,
    private val timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator(),
    private val unlockRequestRepository: UnlockRequestRepository? = null,
    private val guardianApprovalEvaluator: GuardianApprovalEvaluator = GuardianApprovalEvaluator(),
    private val policyProvider: (() -> DevicePolicyBundle?)? = null
) {
    private sealed interface BannerAction {
        data class CancelEmergency(val lockType: SelfControlLockType) : BannerAction
        data class CancelDelayedUnlock(val targetId: String) : BannerAction
        data class ConsumeGuardianGrant(val targetId: String) : BannerAction
        data class CancelGuardianRequest(val targetId: String) : BannerAction
    }

    private data class BannerSnapshot(
        val isSuccess: Boolean,
        @DrawableRes val iconRes: Int,
        val message: String,
        val actionLabelRes: Int? = null,
        val action: BannerAction? = null
    )

    private var targetIdsProvider: (() -> List<String>)? = null
    private var observeJob: Job? = null
    private var tickJob: Job? = null
    private var renderJob: Job? = null
    private var isCancelling = false
    private var activeAction: BannerAction? = null

    fun bind(targetId: String) = bind(listOf(targetId))

    fun bind(targetIds: List<String>) = bindProvider { targetIds }

    fun bindProvider(targetIdsProvider: () -> List<String>) {
        this.targetIdsProvider = targetIdsProvider
        binding.btnLockBannerAction.setOnClickListener {
            if (isCancelling) return@setOnClickListener
            val actionToRun = activeAction ?: return@setOnClickListener
            isCancelling = true
            binding.btnLockBannerAction.isEnabled = false
            lifecycleOwner.lifecycleScope.launch {
                val errorRes = try {
                    withContext(Dispatchers.IO + NonCancellable) { executeAction(actionToRun) }
                } finally {
                    isCancelling = false
                    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                        binding.btnLockBannerAction.isEnabled = true
                        refreshAsync()
                    }
                }
                if (errorRes != null && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    HisnFeedback.show(binding.cardLockStatusBanner, errorRes, HisnFeedback.Severity.ERROR)
                }
            }
        }
        refreshAsync()
        var lastLockVersion = lockStore.stateVersion.value
        var lastGrantVersion = lockStore.guardianApprovalGrantStore?.stateVersion?.value ?: 0L
        observeJob?.cancel()
        observeJob = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                refreshAsync()
                launch {
                    lockStore.stateVersion.collect { version ->
                        if (version != lastLockVersion) {
                            lastLockVersion = version
                            refreshAsync()
                        }
                    }
                }
                val grantFlow = lockStore.guardianApprovalGrantStore?.stateVersion
                if (grantFlow != null) {
                    launch {
                        grantFlow.collect { version ->
                            if (version != lastGrantVersion) {
                                lastGrantVersion = version
                                refreshAsync()
                            }
                        }
                    }
                }
            }
        }
        tickJob?.cancel()
        tickJob = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    delay(REFRESH_TICK_MS)
                    if (binding.cardLockStatusBanner.isVisible) refreshAsync()
                }
            }
        }
    }

    fun refresh() = refreshAsync()

    private fun refreshAsync() {
        val provider = targetIdsProvider ?: return
        renderJob?.cancel()
        renderJob = lifecycleOwner.lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val ids = provider().distinct().filter { it.isNotBlank() }
                if (ids.isEmpty()) null else evaluateSnapshot(ids)
            }
            applySnapshot(snapshot)
        }
    }

    private fun evaluateSnapshot(targetIds: List<String>): BannerSnapshot? {
        val appCtx = context.applicationContext ?: context
        val policy = policyProvider?.invoke() ?: runCatching {
            PolicyRepository.getInstance(appCtx).getCurrentPolicy()
        }.getOrNull()
        val isSupervised = policy?.isEffectivelySupervised == true
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(appCtx)
        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
        val nowElapsed = SystemClock.elapsedRealtime()
        val multi = targetIds.size > 1
        val rules = targetIds.map { it to lockStore.getRuleFor(it) }

        return findEmergencyBanner(rules)
            ?: findGuardianBanner(rules, policy, isSupervised, multi, true, nowTrusted, isTrusted, nowElapsed)
            ?: findGuardianBanner(rules, policy, isSupervised, multi, false, nowTrusted, isTrusted, nowElapsed)
            ?: findReadyDelayedBanner(rules, policy, multi)
            ?: findPendingDelayedBanner(rules, policy, multi)
            ?: findTimeLockBanner(rules, policy, multi, nowTrusted, isTrusted, nowElapsed)
    }

    private fun findEmergencyBanner(rules: List<Pair<String, TargetLockRule>>): BannerSnapshot? {
        val activeTypes = rules.asSequence()
            .filter { it.second.isLocked }
            .flatMap { (_, rule) -> EMERGENCY_TYPES.asSequence().filter { it in rule.activeLocks } }
            .distinct()
            .filter { lockStore.isEmergencyRecoveryRequested(it) }
            .toList()
        val type = activeTypes.firstOrNull { lockStore.isEmergencyRecoveryElapsed(it) }
            ?: activeTypes.firstOrNull()
            ?: return null
        val name = LockTargetLabelResolver.resolveLockTypeName(context, type)
        val elapsed = lockStore.isEmergencyRecoveryElapsed(type)
        val msg = if (elapsed) {
            context.getString(R.string.lock_banner_emergency_ready, name)
        } else {
            val rem = lockStore.getEmergencyRecoveryRemainingMs(type)
            context.getString(
                R.string.lock_banner_emergency_pending,
                name,
                LockTargetLabelResolver.formatUnlockEta(context, rem),
                LockTargetLabelResolver.formatReadableDuration(context, rem)
            )
        }
        return BannerSnapshot(
            isSuccess = elapsed,
            iconRes = if (elapsed) R.drawable.ic_lock_open_rounded else R.drawable.ic_lock_hourglass,
            message = msg,
            actionLabelRes = R.string.lock_banner_cancel_emergency,
            action = BannerAction.CancelEmergency(type)
        )
    }

    private fun findReadyDelayedBanner(
        rules: List<Pair<String, TargetLockRule>>,
        policy: DevicePolicyBundle?,
        multi: Boolean
    ): BannerSnapshot? {
        val id = rules.firstOrNull { (tid, r) ->
            r.isLocked && SelfControlLockType.DELAYED_UNLOCK in r.activeLocks &&
                lockStore.getDelayedUnlockStatus(tid) is DelayedUnlockStatus.Ready
        }?.first ?: return null
        val msg = if (multi) {
            context.getString(R.string.lock_banner_delay_ready_target, label(id, policy))
        } else {
            context.getString(R.string.lock_banner_delay_ready)
        }
        return BannerSnapshot(
            isSuccess = true,
            iconRes = R.drawable.ic_lock_open_rounded,
            message = msg,
            actionLabelRes = R.string.gate_delayed_unlock_cancel_action,
            action = BannerAction.CancelDelayedUnlock(id)
        )
    }

    private fun findPendingDelayedBanner(
        rules: List<Pair<String, TargetLockRule>>,
        policy: DevicePolicyBundle?,
        multi: Boolean
    ): BannerSnapshot? {
        for ((id, rule) in rules) {
            if (!rule.isLocked || SelfControlLockType.DELAYED_UNLOCK !in rule.activeLocks) continue
            val s = lockStore.getDelayedUnlockStatus(id) as? DelayedUnlockStatus.Pending ?: continue
            val eta = LockTargetLabelResolver.formatUnlockEta(context, s.remainingMs)
            val rem = LockTargetLabelResolver.formatReadableDuration(context, s.remainingMs)
            val msg = if (multi) {
                context.getString(R.string.lock_banner_delay_pending_target, label(id, policy), eta, rem)
            } else {
                context.getString(R.string.lock_banner_delay_pending, eta, rem)
            }
            return BannerSnapshot(
                isSuccess = false,
                iconRes = R.drawable.ic_lock_delay,
                message = msg,
                actionLabelRes = R.string.gate_delayed_unlock_cancel_action,
                action = BannerAction.CancelDelayedUnlock(id)
            )
        }
        return null
    }

    private fun findGuardianBanner(
        rules: List<Pair<String, TargetLockRule>>,
        policy: DevicePolicyBundle?,
        isSupervised: Boolean,
        multi: Boolean,
        wantReady: Boolean,
        nowTrusted: Long,
        isTrusted: Boolean,
        nowElapsed: Long
    ): BannerSnapshot? {
        if (!isSupervised) return null
        val grantStore = lockStore.guardianApprovalGrantStore ?: return null
        for ((id, rule) in rules) {
            val status = guardianApprovalEvaluator.evaluate(
                guardianMode = policy?.guardianLockModeFor(id),
                hasLocalGuardianApprovalLock = SelfControlLockType.GUARDIAN_APPROVAL in rule.activeLocks,
                state = grantStore.getState(id),
                isSupervised = true,
                nowTrustedMs = nowTrusted,
                isTrusted = isTrusted,
                nowElapsedMs = nowElapsed
            )
            if (wantReady && status is GuardianApprovalStatus.Ready) {
                val msg = if (multi) {
                    context.getString(R.string.lock_banner_guardian_ready_target, label(id, policy))
                } else {
                    context.getString(R.string.lock_banner_guardian_ready)
                }
                return BannerSnapshot(
                    isSuccess = true,
                    iconRes = R.drawable.ic_lock_open_rounded,
                    message = msg,
                    actionLabelRes = R.string.lock_banner_guardian_cancel_approval,
                    action = BannerAction.ConsumeGuardianGrant(id)
                )
            }
            if (!wantReady && status is GuardianApprovalStatus.Pending) {
                val msg = if (multi) {
                    context.getString(R.string.lock_banner_guardian_pending_target, label(id, policy))
                } else {
                    context.getString(R.string.lock_banner_guardian_pending)
                }
                return BannerSnapshot(
                    isSuccess = false,
                    iconRes = R.drawable.ic_shield_device_owner,
                    message = msg,
                    actionLabelRes = R.string.gate_delayed_unlock_cancel_action,
                    action = BannerAction.CancelGuardianRequest(id)
                )
            }
        }
        return null
    }

    private fun findTimeLockBanner(
        rules: List<Pair<String, TargetLockRule>>,
        policy: DevicePolicyBundle?,
        multi: Boolean,
        nowTrusted: Long,
        isTrusted: Boolean,
        nowElapsed: Long
    ): BannerSnapshot? {
        for ((id, rule) in rules) {
            val cfg = rule.timeLockConfig?.takeIf { rule.isLocked && SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks && it.isConfigured }
                ?: continue
            val status = timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
            if (!status.isLocked) continue
            val eta = LockTargetLabelResolver.formatUnlockEta(context, status.remainingMs)
            val rem = LockTargetLabelResolver.formatReadableDuration(context, status.remainingMs)
            val msg = if (multi) {
                context.getString(R.string.lock_banner_timelock_active_target, label(id, policy), eta, rem)
            } else {
                context.getString(R.string.lock_banner_timelock_active, eta, rem)
            }
            return BannerSnapshot(isSuccess = false, iconRes = R.drawable.ic_lock_hourglass, message = msg)
        }
        return null
    }

    private fun label(targetId: String, policy: DevicePolicyBundle?): String =
        LockTargetLabelResolver.resolveTargetLabel(context, targetId, policy)

    private suspend fun executeAction(action: BannerAction): Int? {
        val repo = unlockRequestRepository
            ?: GlobalContext.getOrNull()?.getOrNull<UnlockRequestRepository>()
        return when (action) {
            is BannerAction.CancelEmergency -> {
                lockStore.cancelEmergencyRecovery(action.lockType)
                null
            }
            is BannerAction.CancelDelayedUnlock -> {
                lockStore.cancelDelayedUnlock(action.targetId)
                null
            }
            is BannerAction.ConsumeGuardianGrant -> {
                val remote = repo?.markGrantConsumed(action.targetId)
                val grantStore = lockStore.guardianApprovalGrantStore
                val locallyConsumed = if (remote == null || remote.isFailure) {
                    remote?.exceptionOrNull()?.let {
                        Timber.w(it, "Remote markGrantConsumed failed for %s; falling back locally", action.targetId)
                    }
                    grantStore?.consumeGrant(action.targetId) != null ||
                        grantStore?.getState(action.targetId)?.requestStatus == UnlockRequestStatus.CONSUMED
                } else {
                    true
                }
                if (!locallyConsumed) R.string.toast_guardian_unlock_failed else null
            }
            is BannerAction.CancelGuardianRequest -> {
                val remote = repo?.cancelUnlockRequest(action.targetId)
                if (remote == null || remote.isFailure) {
                    val failure = remote?.exceptionOrNull()
                    if (failure != null) {
                        Timber.w(failure, "Remote cancelUnlockRequest failed for %s", action.targetId)
                    }
                    if (failure !is UnlockRequestConflictException) {
                        lockStore.guardianApprovalGrantStore?.cancelIfPending(action.targetId)
                    }
                    if (remote != null && remote.isFailure) {
                        R.string.toast_guardian_unlock_failed
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        }
    }

    private fun applySnapshot(snapshot: BannerSnapshot?) {
        if (snapshot == null) {
            activeAction = null
            binding.cardLockStatusBanner.isVisible = false
            return
        }
        activeAction = snapshot.action
        val bgAttr = if (snapshot.isSuccess) R.attr.colorSuccessContainer else R.attr.colorCautionContainer
        val strokeAttr = if (snapshot.isSuccess) R.attr.colorSuccess else R.attr.colorCaution
        val fgAttr = if (snapshot.isSuccess) R.attr.colorOnSuccessContainer else R.attr.colorOnCautionContainer
        val stroke = MaterialColors.getColor(binding.cardLockStatusBanner, strokeAttr)
        binding.cardLockStatusBanner.setCardBackgroundColor(MaterialColors.getColor(binding.cardLockStatusBanner, bgAttr))
        binding.cardLockStatusBanner.strokeColor = stroke
        binding.tvLockBannerMessage.setTextColor(MaterialColors.getColor(binding.cardLockStatusBanner, fgAttr))
        ImageViewCompat.setImageTintList(binding.ivLockBannerIcon, ColorStateList.valueOf(stroke))
        binding.ivLockBannerIcon.setImageResource(snapshot.iconRes)
        binding.tvLockBannerMessage.text = snapshot.message
        val labelRes = snapshot.actionLabelRes
        binding.btnLockBannerAction.isVisible = labelRes != null && snapshot.action != null
        if (labelRes != null && snapshot.action != null) binding.btnLockBannerAction.setText(labelRes)
        binding.cardLockStatusBanner.isVisible = true
    }

    companion object {
        private const val REFRESH_TICK_MS = 60_000L
        private val EMERGENCY_TYPES = listOf(
            SelfControlLockType.QR_CODE,
            SelfControlLockType.NFC_TAG,
            SelfControlLockType.RANDOM_SECRET_CODE
        )
    }
}
