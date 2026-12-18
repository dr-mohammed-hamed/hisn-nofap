package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.os.SystemClock
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import java.util.TimeZone

class CompositeLockEvaluator(
    private val context: Context,
    private val lockStore: SelfControlLockStore,
    private val chargerProvider: ChargerStatusProvider
) {
    private var willpowerEvaluator: WillpowerWindowEvaluator = WillpowerWindowEvaluator()
    private var timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator()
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
        timeZoneProvider: () -> TimeZone = { TimeZone.getDefault() }
    ) : this(
        context = android.content.ContextWrapper(null),
        lockStore = lockStore,
        chargerProvider = chargerProvider
    ) {
        this.willpowerEvaluator = willpowerEvaluator
        this.timeLockEvaluator = timeLockEvaluator
        this.trustedTimeProvider = trustedTimeProvider
        this.isTrustedTimeProvider = isTrustedTimeProvider
        this.elapsedRealtimeProvider = elapsedRealtimeProvider
        this.timeZoneProvider = timeZoneProvider
    }

    sealed interface ConditionFailure {
        data class TimeLockActive(val remainingMs: Long) : ConditionFailure
        data class OutsideWillpowerWindow(val nextOpenInMs: Long) : ConditionFailure
        data object ChargerNotConnected : ConditionFailure
        data object TrustedTimeRequired : ConditionFailure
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

        val failures = mutableListOf<ConditionFailure>()
        var anyNonInteractiveSatisfied = false

        if (SelfControlLockType.TIME_LOCK_VAULT in activeLocks) {
            val status = timeLockEvaluator.evaluate(
                config = lockStore.getTimeLockVaultConfig(),
                nowTrustedMs = nowTrustedMs,
                isTrusted = isTrusted,
                nowElapsedMs = nowElapsedMs
            )
            if (status.isLocked) {
                failures.add(ConditionFailure.TimeLockActive(status.remainingMs))
            } else {
                anyNonInteractiveSatisfied = true
            }
        }

        if (SelfControlLockType.WILLPOWER_WINDOW in activeLocks) {
            if (!isTrusted || nowTrustedMs <= 0L) {
                failures.add(ConditionFailure.TrustedTimeRequired)
            } else {
                val status = willpowerEvaluator.evaluate(
                    config = lockStore.getWillpowerWindowConfig(),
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

        val orderedInteractive = INTERACTIVE_ORDER.filter { it in activeLocks }
        return when (lockStore.getCombinationMode()) {
            LockCombinationMode.ALL_REQUIRED -> {
                if (failures.isNotEmpty()) {
                    EvaluationPlan.BlockedByConditions(failures)
                } else if (orderedInteractive.isNotEmpty()) {
                    EvaluationPlan.RequireAllInteractive(orderedInteractive)
                } else {
                    EvaluationPlan.GrantImmediately
                }
            }
            LockCombinationMode.ANY_ONE -> {
                if (anyNonInteractiveSatisfied) {
                    EvaluationPlan.GrantImmediately
                } else if (orderedInteractive.size == 1 && failures.isEmpty()) {
                    EvaluationPlan.RequireAllInteractive(orderedInteractive)
                } else if (orderedInteractive.isNotEmpty()) {
                    EvaluationPlan.ChooseOneInteractive(orderedInteractive, failures)
                } else {
                    EvaluationPlan.BlockedByConditions(failures)
                }
            }
        }
    }

    companion object {
        private val INTERACTIVE_ORDER = listOf(
            SelfControlLockType.MOTIVATIONAL_PARAGRAPH,
            SelfControlLockType.RANDOM_SECRET_CODE,
            SelfControlLockType.NFC_TAG,
            SelfControlLockType.QR_CODE
        )
    }
}
