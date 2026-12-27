package com.drmohammed.antiporn.ui.control.gate.engine

import androidx.work.ExistingWorkPolicy
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyRecoverySchedulingHelpersTest {

    @Test
    fun workNamesAreDeterministicAndDistinctPerLockType() {
        val eligible = SelfControlLockType.entries.filter { it.supportsEmergencyDelay }
        val names = eligible.map { EmergencyRecoveryNotificationScheduler.workNameFor(it) }
        assertEquals(eligible.size, names.toSet().size)
        names.forEach { name ->
            assertTrue(name.startsWith("emergency_recovery_ready_"))
        }
    }

    @Test
    fun notificationIdsStayWithinDocumentedRangeAndAreUnique() {
        val eligible = SelfControlLockType.entries.filter { it.supportsEmergencyDelay }
        val ids = eligible.map { EmergencyRecoveryReadyWorker.computeNotificationId(it) }
        assertEquals(eligible.size, ids.toSet().size)
        ids.forEach { id ->
            assertTrue(
                "Expected $id in 11500..11549",
                id in NotificationRegistry.EVENT_EMERGENCY_RECOVERY_READY_BASE_ID..
                    (NotificationRegistry.EVENT_EMERGENCY_RECOVERY_READY_BASE_ID + 49)
            )
        }
    }

    @Test
    fun reconcileActionHandlesPendingElapsedAndUnrequestedStates() {
        assertEquals(
            EmergencyRecoveryNotificationScheduler.ReconcileAction.Cancel,
            EmergencyRecoveryNotificationScheduler.resolveReconcileAction(
                isRequested = false,
                isElapsed = false,
                remainingMs = 0L
            )
        )
        assertEquals(
            EmergencyRecoveryNotificationScheduler.ReconcileAction.Schedule(
                delayMs = 90_000L,
                policy = ExistingWorkPolicy.REPLACE
            ),
            EmergencyRecoveryNotificationScheduler.resolveReconcileAction(
                isRequested = true,
                isElapsed = false,
                remainingMs = 90_000L
            )
        )
        assertEquals(
            EmergencyRecoveryNotificationScheduler.ReconcileAction.Schedule(
                delayMs = 1_000L,
                policy = ExistingWorkPolicy.KEEP
            ),
            EmergencyRecoveryNotificationScheduler.resolveReconcileAction(
                isRequested = true,
                isElapsed = true,
                remainingMs = 0L,
                alreadyNotified = false
            )
        )
        assertEquals(
            EmergencyRecoveryNotificationScheduler.ReconcileAction.NoOp,
            EmergencyRecoveryNotificationScheduler.resolveReconcileAction(
                isRequested = true,
                isElapsed = true,
                remainingMs = 0L,
                alreadyNotified = true
            )
        )
    }
}
