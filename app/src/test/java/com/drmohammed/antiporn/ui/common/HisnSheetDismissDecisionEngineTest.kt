package com.drmohammed.antiporn.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HisnSheetDismissDecisionEngineTest {

    @Test
    fun freeDismiss_allowsAllTriggersWhenCleanAndNotBusy() {
        assertTrue(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.FREE_DISMISS,
                isDirty = false,
                isBusy = false,
                disableSwipeToDismiss = false
            )
        )
        HisnSheetDismissTrigger.entries.forEach { trigger ->
            assertEquals(
                "Expected ALLOW_DISMISS for $trigger",
                HisnSheetDismissAction.ALLOW_DISMISS,
                HisnSheetDismissDecisionEngine.evaluate(
                    policy = HisnSheetDismissPolicy.FREE_DISMISS,
                    trigger = trigger,
                    isDirty = false,
                    isBusy = false,
                    allowImmediateDismiss = false
                )
            )
        }
    }

    @Test
    fun freeDismiss_blocksDragAndAllTriggersWhenBusy() {
        assertFalse(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.FREE_DISMISS,
                isDirty = false,
                isBusy = true,
                disableSwipeToDismiss = false
            )
        )
        HisnSheetDismissTrigger.entries.forEach { trigger ->
            assertEquals(
                "Expected IGNORE for $trigger while busy",
                HisnSheetDismissAction.IGNORE,
                HisnSheetDismissDecisionEngine.evaluate(
                    policy = HisnSheetDismissPolicy.FREE_DISMISS,
                    trigger = trigger,
                    isDirty = false,
                    isBusy = true,
                    allowImmediateDismiss = false
                )
            )
        }
    }

    @Test
    fun freeDismiss_disablesDragWhenDisableSwipeTrue() {
        assertFalse(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.FREE_DISMISS,
                isDirty = false,
                isBusy = false,
                disableSwipeToDismiss = true
            )
        )
    }

    @Test
    fun guardedDraft_allowsDragAndDismissWhenClean() {
        assertTrue(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
                isDirty = false,
                isBusy = false,
                disableSwipeToDismiss = false
            )
        )
        HisnSheetDismissTrigger.entries.forEach { trigger ->
            assertEquals(
                "Expected ALLOW_DISMISS for $trigger when clean",
                HisnSheetDismissAction.ALLOW_DISMISS,
                HisnSheetDismissDecisionEngine.evaluate(
                    policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
                    trigger = trigger,
                    isDirty = false,
                    isBusy = false,
                    allowImmediateDismiss = false
                )
            )
        }
    }

    @Test
    fun guardedDraft_disablesDragAndPromptsDiscardOnAllTriggersWhenDirty() {
        assertFalse(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
                isDirty = true,
                isBusy = false,
                disableSwipeToDismiss = false
            )
        )
        HisnSheetDismissTrigger.entries.forEach { trigger ->
            assertEquals(
                "Expected SHOW_DISCARD_CONFIRM for $trigger when dirty",
                HisnSheetDismissAction.SHOW_DISCARD_CONFIRM,
                HisnSheetDismissDecisionEngine.evaluate(
                    policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
                    trigger = trigger,
                    isDirty = true,
                    isBusy = false,
                    allowImmediateDismiss = false
                )
            )
        }
    }

    @Test
    fun guardedDraft_ignoresAllTriggersWhenBusyEvenIfDirty() {
        assertFalse(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
                isDirty = true,
                isBusy = true,
                disableSwipeToDismiss = false
            )
        )
        HisnSheetDismissTrigger.entries.forEach { trigger ->
            assertEquals(
                "Expected IGNORE for $trigger when busy even if dirty",
                HisnSheetDismissAction.IGNORE,
                HisnSheetDismissDecisionEngine.evaluate(
                    policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
                    trigger = trigger,
                    isDirty = true,
                    isBusy = true,
                    allowImmediateDismiss = false
                )
            )
        }
    }

    @Test
    fun activeFlow_alwaysDisablesDragAndIgnoresOutsideTapAndSwipe() {
        assertFalse(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                isDirty = false,
                isBusy = false,
                disableSwipeToDismiss = false
            )
        )
        assertFalse(
            HisnSheetDismissDecisionEngine.shouldAllowDrag(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                isDirty = true,
                isBusy = false,
                disableSwipeToDismiss = false
            )
        )
        assertEquals(
            HisnSheetDismissAction.IGNORE,
            HisnSheetDismissDecisionEngine.evaluate(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                trigger = HisnSheetDismissTrigger.OUTSIDE_TAP,
                isDirty = false,
                isBusy = false,
                allowImmediateDismiss = false
            )
        )
        assertEquals(
            HisnSheetDismissAction.IGNORE,
            HisnSheetDismissDecisionEngine.evaluate(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                trigger = HisnSheetDismissTrigger.SWIPE_HIDDEN,
                isDirty = true,
                isBusy = false,
                allowImmediateDismiss = false
            )
        )
    }

    @Test
    fun activeFlow_allowsCleanBackPressAndPromptsWhenDirty() {
        assertEquals(
            HisnSheetDismissAction.ALLOW_DISMISS,
            HisnSheetDismissDecisionEngine.evaluate(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                trigger = HisnSheetDismissTrigger.BACK_PRESS,
                isDirty = false,
                isBusy = false,
                allowImmediateDismiss = false
            )
        )
        assertEquals(
            HisnSheetDismissAction.ALLOW_DISMISS,
            HisnSheetDismissDecisionEngine.evaluate(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                trigger = HisnSheetDismissTrigger.SYSTEM_CANCEL,
                isDirty = false,
                isBusy = false,
                allowImmediateDismiss = false
            )
        )
        assertEquals(
            HisnSheetDismissAction.SHOW_DISCARD_CONFIRM,
            HisnSheetDismissDecisionEngine.evaluate(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                trigger = HisnSheetDismissTrigger.BACK_PRESS,
                isDirty = true,
                isBusy = false,
                allowImmediateDismiss = false
            )
        )
        assertEquals(
            HisnSheetDismissAction.SHOW_DISCARD_CONFIRM,
            HisnSheetDismissDecisionEngine.evaluate(
                policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
                trigger = HisnSheetDismissTrigger.SYSTEM_CANCEL,
                isDirty = true,
                isBusy = false,
                allowImmediateDismiss = false
            )
        )
    }

    @Test
    fun allowImmediateDismiss_overridesAllPoliciesAndBusyState() {
        HisnSheetDismissPolicy.entries.forEach { policy ->
            HisnSheetDismissTrigger.entries.forEach { trigger ->
                assertEquals(
                    "Expected ALLOW_DISMISS for $policy/$trigger when allowImmediateDismiss=true",
                    HisnSheetDismissAction.ALLOW_DISMISS,
                    HisnSheetDismissDecisionEngine.evaluate(
                        policy = policy,
                        trigger = trigger,
                        isDirty = true,
                        isBusy = true,
                        allowImmediateDismiss = true
                    )
                )
            }
        }
    }
}
