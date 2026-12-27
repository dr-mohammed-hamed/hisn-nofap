package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.os.SystemClock
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import timber.log.Timber
import java.util.TimeZone

class CompositeLockEvaluator(
    private val context: Context,
    private val lockStore: SelfControlLockStore,
    private val chargerProvider: ChargerStatusProvider
) {
    private var willpowerEvaluator: WillpowerWindowEvaluator = WillpowerWindowEvaluator()
    private var timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator()
    private var delayedUnlockEvaluator: DelayedUnlockEvaluator = DelayedUnlockEvaluator()
    private var guardianApprovalEvaluator: GuardianApprovalEvaluator = GuardianApprovalEvaluator()
    private var guardianApprovalGrantStore: GuardianApprovalGrantStore? = null
    private var policyProvider: () -> DevicePolicyBundle? = {
        runCatching {
            PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed loading policy for guardian lock evaluation")
        }.getOrNull()
    }
    private var trustedTimeProvider: () -> Long = {
        TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context)
    }
    private var isTrustedTimeProvider: () -> Boolean = { TrustedTimeProvider.isTrusted() }
    private var elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }
    private var timeZoneProvider: () -> TimeZone = {
        TimeZone.getTimeZone(TrustedTimeProvider.getTrustedTimeZoneId())
    }

    @androidx.annotation.VisibleForTesting
    internal constructor(
        lockStore: SelfControlLockStore,
        chargerProvider: ChargerStatusProvider,
        willpowerEvaluator: WillpowerWindowEvaluator = WillpowerWindowEvaluator(),
        timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator(),
        trustedTimeProvider: () -> Long,
        isTrustedTimeProvider: () -> Boolean,
        elapsedRealtimeProvider: () -> Long,
        timeZoneProvider: () -> TimeZone = { TimeZone.getDefault() },
        delayedUnlockEvaluator: DelayedUnlockEvaluator = DelayedUnlockEvaluator(),
        guardianApprovalEvaluator: GuardianApprovalEvaluator = GuardianApprovalEvaluator(),
        guardianApprovalGrantStore: GuardianApprovalGrantStore? = null,
        policyProvider: () -> DevicePolicyBundle? = { null }
    ) : this(
        context = android.content.ContextWrapper(null),
        lockStore = lockStore,
        chargerProvider = chargerProvider
    ) {
        this.willpowerEvaluator = willpowerEvaluator
        this.timeLockEvaluator = timeLockEvaluator
        this.delayedUnlockEvaluator = delayedUnlockEvaluator
        this.guardianApprovalEvaluator = guardianApprovalEvaluator
        this.guardianApprovalGrantStore = guardianApprovalGrantStore
        this.policyProvider = policyProvider
        this.trustedTimeProvider = trustedTimeProvider
        this.isTrustedTimeProvider = isTrustedTimeProvider
        this.elapsedRealtimeProvider = elapsedRealtimeProvider
        this.timeZoneProvider = timeZoneProvider
    }

    fun attachGuardianApprovalGrantStore(store: GuardianApprovalGrantStore) {
        this.guardianApprovalGrantStore = store
    }

    sealed interface ConditionFailure {
        data class TimeLockActive(val remainingMs: Long) : ConditionFailure
        data class OutsideWillpowerWindow(val nextOpenInMs: Long) : ConditionFailure
        data object ChargerNotConnected : ConditionFailure
        data object TrustedTimeRequired : ConditionFailure
        data class DelayedUnlockRequired(
            val targetId: String,
            val status: DelayedUnlockEvaluator.DelayedUnlockStatus
        ) : ConditionFailure
        data class GuardianHardLocked(val targetId: String) : ConditionFailure
        data class GuardianApprovalRequired(
            val targetId: String,
            val status: GuardianApprovalEvaluator.GuardianApprovalStatus
        ) : ConditionFailure
    }

    sealed interface EvaluationPlan {
        data object GrantImmediately : EvaluationPlan
        data class BlockedByConditions(val failures: List<ConditionFailure>) : EvaluationPlan
        data class RequireAllInteractive(val orderedLocks: List<SelfControlLockType>) : EvaluationPlan
        data class ChooseOneInteractive(
            val interactiveLocks: List<SelfControlLockType>,
            val unsatisfiedConditions: List<ConditionFailure>
        ) : EvaluationPlan
    }

    fun evaluate(
        nowTrustedMs: Long = trustedTimeProvider(),
        isTrusted: Boolean = isTrustedTimeProvider(),
        nowElapsedMs: Long = elapsedRealtimeProvider()
    ): EvaluationPlan {
        val activeLocks = lockStore.getActiveLocks()
        if (activeLocks.isEmpty()) {
            return EvaluationPlan.GrantImmediately
        }
        if (lockStore.isV3Authoritative()) {
            val v3Rules = lockStore.optionLockRegistry.getAllRules().values.filter { it.isLocked }
            if (v3Rules.isEmpty()) return EvaluationPlan.GrantImmediately
            val effectiveLocks = activeLocks
                .filterNot {
                    it == SelfControlLockType.TIME_LOCK_VAULT ||
                        it == SelfControlLockType.DELAYED_UNLOCK ||
                        it == SelfControlLockType.GUARDIAN_APPROVAL
                }
                .toMutableSet()
            val activeTimeLock = v3Rules
                .filter { SelfControlLockType.TIME_LOCK_VAULT in it.activeLocks && it.timeLockConfig?.isConfigured == true }
                .mapNotNull { it.timeLockConfig }
                .firstOrNull { timeLockEvaluator.evaluate(it, nowTrustedMs, isTrusted, nowElapsedMs).isLocked }
            if (activeTimeLock != null) {
                effectiveLocks.add(SelfControlLockType.TIME_LOCK_VAULT)
            }
            val hasDelayedLock = v3Rules.any { SelfControlLockType.DELAYED_UNLOCK in it.activeLocks }
            val delayedConfig = v3Rules
                .filter { SelfControlLockType.DELAYED_UNLOCK in it.activeLocks }
                .mapNotNull { it.delayedUnlockConfig }
                .firstOrNull()
            if (hasDelayedLock) {
                effectiveLocks.add(SelfControlLockType.DELAYED_UNLOCK)
            }
            if (effectiveLocks.isEmpty()) return EvaluationPlan.GrantImmediately
            val syntheticRule = TargetLockRule(
                activeLocks = effectiveLocks,
                combinationMode = if (v3Rules.any { it.combinationMode == LockCombinationMode.ALL_REQUIRED }) {
                    LockCombinationMode.ALL_REQUIRED
                } else {
                    LockCombinationMode.ANY_ONE
                },
                timeLockConfig = activeTimeLock,
                delayedUnlockConfig = delayedConfig
            )
            return evaluateRule(
                rule = syntheticRule,
                targetId = "",
                alreadySatisfiedLocks = emptySet(),
                nowTrustedMs = nowTrustedMs,
                isTrusted = isTrusted,
                nowElapsedMs = nowElapsedMs
            )
        }
        val legacyRule = TargetLockRule(
            activeLocks = activeLocks,
            combinationMode = lockStore.getCombinationMode(),
            timeLockConfig = if (SelfControlLockType.TIME_LOCK_VAULT in activeLocks) {
                lockStore.getTimeLockVaultConfig()
            } else {
                null
            }
        )
        return evaluateRule(
            rule = legacyRule,
            targetId = "",
            alreadySatisfiedLocks = emptySet(),
            nowTrustedMs = nowTrustedMs,
            isTrusted = isTrusted,
            nowElapsedMs = nowElapsedMs
        )
    }

    fun evaluateForTarget(
        targetId: String,
        alreadySatisfiedLocks: Set<SelfControlLockType> = emptySet(),
        nowTrustedMs: Long = trustedTimeProvider(),
        isTrusted: Boolean = isTrustedTimeProvider(),
        nowElapsedMs: Long = elapsedRealtimeProvider()
    ): EvaluationPlan {
        val rule = lockStore.getRuleFor(targetId)
        return evaluateRule(
            rule = rule,
            targetId = targetId,
            alreadySatisfiedLocks = alreadySatisfiedLocks,
            nowTrustedMs = nowTrustedMs,
            isTrusted = isTrusted,
            nowElapsedMs = nowElapsedMs
        )
    }

    fun evaluateRule(
        rule: TargetLockRule,
        alreadySatisfiedLocks: Set<SelfControlLockType> = emptySet(),
        nowTrustedMs: Long = trustedTimeProvider(),
        isTrusted: Boolean = isTrustedTimeProvider(),
        nowElapsedMs: Long = elapsedRealtimeProvider(),
        targetId: String = ""
    ): EvaluationPlan {
        val activeLocks = rule.activeLocks
        val policy = policyProvider()
        val isSupervised = policy?.isEffectivelySupervised == true
        val guardianMode = if (targetId.isNotBlank()) policy?.guardianLockModeFor(targetId) else null
        val hasLocalGuardian = SelfControlLockType.GUARDIAN_APPROVAL in activeLocks
        val grantStore = guardianApprovalGrantStore ?: lockStore.guardianApprovalGrantStore
        val guardianStatus = guardianApprovalEvaluator.evaluate(
            guardianMode = guardianMode,
            hasLocalGuardianApprovalLock = hasLocalGuardian,
            state = if (targetId.isNotBlank()) grantStore?.getState(targetId) else null,
            isSupervised = isSupervised,
            nowTrustedMs = nowTrustedMs,
            isTrusted = isTrusted,
            nowElapsedMs = nowElapsedMs
        )

        if (activeLocks.isEmpty() && guardianStatus is GuardianApprovalEvaluator.GuardianApprovalStatus.Disabled) {
            return EvaluationPlan.GrantImmediately
        }

        val failures = mutableListOf<ConditionFailure>()
        var anyNonInteractiveSatisfied = false
        var timeLockBlockedFailure: ConditionFailure.TimeLockActive? = null
        var guardianHardOverride = false

        when (guardianStatus) {
            GuardianApprovalEvaluator.GuardianApprovalStatus.HardLocked -> {
                guardianHardOverride = true
                failures.add(ConditionFailure.GuardianHardLocked(targetId = targetId))
            }
            is GuardianApprovalEvaluator.GuardianApprovalStatus.Idle,
            is GuardianApprovalEvaluator.GuardianApprovalStatus.Pending,
            is GuardianApprovalEvaluator.GuardianApprovalStatus.Rejected -> {
                guardianHardOverride = true
                failures.add(
                    ConditionFailure.GuardianApprovalRequired(
                        targetId = targetId,
                        status = guardianStatus
                    )
                )
            }
            is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready,
            GuardianApprovalEvaluator.GuardianApprovalStatus.Disabled -> Unit
        }

        if (SelfControlLockType.TIME_LOCK_VAULT in activeLocks) {
            val tlConfig = rule.timeLockConfig ?: if (!lockStore.isV3Authoritative()) {
                lockStore.getTimeLockVaultConfig()
            } else {
                null
            }
            if (tlConfig != null) {
                val status = timeLockEvaluator.evaluate(
                    config = tlConfig,
                    nowTrustedMs = nowTrustedMs,
                    isTrusted = isTrusted,
                    nowElapsedMs = nowElapsedMs
                )
                if (status.isLocked) {
                    val failure = ConditionFailure.TimeLockActive(status.remainingMs)
                    timeLockBlockedFailure = failure
                    failures.add(failure)
                }
            }
        }

        if (SelfControlLockType.DELAYED_UNLOCK in activeLocks) {
            val status = delayedUnlockEvaluator.evaluate(
                config = rule.delayedUnlockConfig,
                nowTrustedMs = nowTrustedMs,
                isTrusted = isTrusted,
                nowElapsedMs = nowElapsedMs
            )
            when (status) {
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                    anyNonInteractiveSatisfied = true
                }
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle,
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                    failures.add(ConditionFailure.DelayedUnlockRequired(targetId = targetId, status = status))
                }
                DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled -> {
                    failures.add(
                        ConditionFailure.DelayedUnlockRequired(
                            targetId = targetId,
                            status = DelayedUnlockEvaluator.DelayedUnlockStatus.Idle(DelayedUnlockBounds.DEFAULT_HOURS)
                        )
                    )
                }
            }
        }

        if (SelfControlLockType.WILLPOWER_WINDOW in activeLocks) {
            if (!isTrusted || nowTrustedMs <= 0L) {
                failures.add(ConditionFailure.TrustedTimeRequired)
            } else {
                val wpConfig = rule.customWillpowerConfig ?: lockStore.getWillpowerWindowConfig()
                val status = willpowerEvaluator.evaluate(
                    config = wpConfig,
                    nowMs = nowTrustedMs,
                    timeZone = timeZoneProvider()
                )
                if (status.isOpenNow) {
                    anyNonInteractiveSatisfied = true
                } else {
                    failures.add(ConditionFailure.OutsideWillpowerWindow(status.nextOpenInMs))
                }
            }
        }

        if (SelfControlLockType.CHARGER in activeLocks) {
            if (chargerProvider.isCharging()) {
                anyNonInteractiveSatisfied = true
            } else {
                failures.add(ConditionFailure.ChargerNotConnected)
            }
        }

        val allInteractive = INTERACTIVE_ORDER.filter { it in activeLocks }
        val remainingInteractive = allInteractive.filterNot { it in alreadySatisfiedLocks }
        val anyInteractiveAlreadySatisfied = allInteractive.any { it in alreadySatisfiedLocks }

        // Hard Override invariant: active Time-Lock Vault or Guardian Lock blocks access even in ANY_ONE (OR) mode!
        if (timeLockBlockedFailure != null || guardianHardOverride) {
            return EvaluationPlan.BlockedByConditions(failures)
        }

        return when (rule.combinationMode) {
            LockCombinationMode.ALL_REQUIRED -> {
                if (failures.isNotEmpty()) {
                    EvaluationPlan.BlockedByConditions(failures)
                } else if (remainingInteractive.isNotEmpty()) {
                    EvaluationPlan.RequireAllInteractive(remainingInteractive)
                } else {
                    EvaluationPlan.GrantImmediately
                }
            }
            LockCombinationMode.ANY_ONE -> {
                if (anyNonInteractiveSatisfied || anyInteractiveAlreadySatisfied) {
                    EvaluationPlan.GrantImmediately
                } else if (remainingInteractive.size == 1 && failures.isEmpty()) {
                    EvaluationPlan.RequireAllInteractive(remainingInteractive)
                } else if (remainingInteractive.isNotEmpty()) {
                    EvaluationPlan.ChooseOneInteractive(remainingInteractive, failures)
                } else if (failures.isNotEmpty()) {
                    EvaluationPlan.BlockedByConditions(failures)
                } else {
                    EvaluationPlan.GrantImmediately
                }
            }
        }
    }

    companion object {
        private const val TAG = "CompositeLockEvaluator"
        private val INTERACTIVE_ORDER = listOf(
            SelfControlLockType.MOTIVATIONAL_PARAGRAPH,
            SelfControlLockType.RANDOM_SECRET_CODE,
            SelfControlLockType.NFC_TAG,
            SelfControlLockType.QR_CODE
        )
    }
}
