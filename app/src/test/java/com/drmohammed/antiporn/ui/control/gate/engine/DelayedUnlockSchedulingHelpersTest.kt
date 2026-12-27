package com.drmohammed.antiporn.ui.control.gate.engine

import androidx.work.ExistingWorkPolicy
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DelayedUnlockSchedulingHelpersTest {

    @Test
    fun workNamesAreDeterministicAndDistinctForSimilarTargets() {
        val a = DelayedUnlockNotificationScheduler.workNameFor("opt:fortress:alpha")
        val b = DelayedUnlockNotificationScheduler.workNameFor("opt:fortress:beta")
        assertEquals(a, DelayedUnlockNotificationScheduler.workNameFor("opt:fortress:alpha"))
        assertNotEquals(a, b)
        assertTrue(a.matches(Regex("^delayed_unlock_ready_[0-9a-f]{16}$")))
    }

    @Test
    fun notificationIdsStayWithinDocumentedRange() {
        val samples = listOf(
            "page:web_filter",
            "page:curfew",
            "opt:fortress:emergency",
            "opt:app:com.example.very.long.package.name:freeze_247",
            "BB",
            "Aa" // classic hashCode() collision pair
        )
        samples.forEach { targetId ->
            val id = DelayedUnlockReadyWorker.computeNotificationId(targetId)
            assertTrue(
                "Expected $id in 11000..11499 for $targetId",
                id in NotificationRegistry.EVENT_DELAYED_UNLOCK_READY_BASE_ID..
                    (NotificationRegistry.EVENT_DELAYED_UNLOCK_READY_BASE_ID + 499)
            )
        }
        assertNotEquals(
            DelayedUnlockNotificationScheduler.workNameFor("Aa"),
            DelayedUnlockNotificationScheduler.workNameFor("BB")
        )
    }

    @Test
    fun reconcileActionPreservesReadyAndCancelsOnlyIdleOrDisabled() {
        assertEquals(
            DelayedUnlockNotificationScheduler.ReconcileAction.Schedule(
                delayMs = 45_000L,
                policy = ExistingWorkPolicy.REPLACE
            ),
            DelayedUnlockNotificationScheduler.resolveReconcileAction(
                DelayedUnlockEvaluator.DelayedUnlockStatus.Pending(remainingMs = 45_000L, delayHours = 12)
            )
        )
        assertEquals(
            DelayedUnlockNotificationScheduler.ReconcileAction.Schedule(
                delayMs = 1_000L,
                policy = ExistingWorkPolicy.KEEP
            ),
            DelayedUnlockNotificationScheduler.resolveReconcileAction(
                DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(),
                alreadyNotified = false
            )
        )
        assertEquals(
            DelayedUnlockNotificationScheduler.ReconcileAction.NoOp,
            DelayedUnlockNotificationScheduler.resolveReconcileAction(
                DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(),
                alreadyNotified = true
            )
        )
        assertEquals(
            DelayedUnlockNotificationScheduler.ReconcileAction.Cancel,
            DelayedUnlockNotificationScheduler.resolveReconcileAction(
                DelayedUnlockEvaluator.DelayedUnlockStatus.Idle(delayHours = 12)
            )
        )
        assertEquals(
            DelayedUnlockNotificationScheduler.ReconcileAction.Cancel,
            DelayedUnlockNotificationScheduler.resolveReconcileAction(
                DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
            )
        )
    }

    @Test
    fun offlineDelayedUnlockRequests_withSameDelayHours_produceDistinctTokens() {
        var elapsedMs = 10_000L
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { elapsedMs },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { 0L }
        )
        val store = SelfControlLockStore(
            prefs = GateTestSharedPreferences(),
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 0L },
            isTrustedTimeProvider = { false },
            elapsedRealtimeProvider = { elapsedMs }
        )
        val target = LockTargetIds.WEB_DNS
        store.setRuleFor(
            target,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                delayedUnlockConfig = DelayedUnlockConfig(delayHours = 24)
            )
        )

        assertTrue(store.requestDelayedUnlock(target))
        val token1 = store.getDelayedUnlockRequestToken(target)
        store.cancelDelayedUnlock(target)

        elapsedMs = 50_000L
        assertTrue(store.requestDelayedUnlock(target))
        val token2 = store.getDelayedUnlockRequestToken(target)

        assertNotEquals(token1, token2)
    }
}
