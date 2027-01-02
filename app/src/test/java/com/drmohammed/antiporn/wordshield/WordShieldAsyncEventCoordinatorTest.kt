package com.drmohammed.antiporn.wordshield

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.wordshield.engine.WordShieldAsyncEventCoordinator
import com.drmohammed.antiporn.wordshield.engine.WordShieldAsyncEventSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordShieldAsyncEventCoordinatorTest {

    private val dummyService = object : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
        override fun onInterrupt() {}
    }

    @Test
    fun enqueueClick_doesNotDeduplicateGenuineBlankClickAgainstStrippedBenignClick() {
        val scheduled = mutableListOf<Runnable>()
        val evaluated = mutableListOf<WordShieldAsyncEventSnapshot>()
        val coordinator = WordShieldAsyncEventCoordinator(
            isClickInCooldown = { false },
            fallbackDelayedScheduler = { null },
            onEvaluateClick = { _, snapshot, _ ->
                evaluated.add(snapshot)
                ModuleDispatchResult.OBSERVED
            },
            onEvaluateTextChange = { _, _, _ -> ModuleDispatchResult.OBSERVED }
        )
        coordinator.setBackgroundTaskScheduler { _, runnable ->
            scheduled.add(runnable)
            true
        }

        val strippedBenignClick = WordShieldAsyncEventSnapshot(
            packageName = "com.android.chrome",
            className = "android.widget.TextView",
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
            windowId = 10,
            isPassword = false,
            removedCount = 0,
            addedCount = 0,
            eventText = "",
            contentDescription = null,
            epoch = 3L,
            sourceSensitivityChecked = false,
            isSourceSensitiveOrEditable = false,
            hasNonBlankClickText = true
        )
        val genuineBlankClick = strippedBenignClick.copy(hasNonBlankClickText = false)

        assertTrue(coordinator.enqueue(dummyService, strippedBenignClick))
        assertTrue(coordinator.enqueue(dummyService, genuineBlankClick))
        assertEquals(1, scheduled.size)

        scheduled.first().run()

        assertEquals(2, evaluated.size)
        assertTrue(evaluated[0].hasNonBlankClickText)
        assertFalse(evaluated[1].hasNonBlankClickText)
    }

    @Test
    fun enqueueClick_evictsStrippedBenignClickBeforeGenuineBlankClickWhenQueueFull() {
        val scheduled = mutableListOf<Runnable>()
        val evaluated = mutableListOf<WordShieldAsyncEventSnapshot>()
        val coordinator = WordShieldAsyncEventCoordinator(
            isClickInCooldown = { false },
            fallbackDelayedScheduler = { null },
            onEvaluateClick = { _, snapshot, _ ->
                evaluated.add(snapshot)
                ModuleDispatchResult.OBSERVED
            },
            onEvaluateTextChange = { _, _, _ -> ModuleDispatchResult.OBSERVED }
        )
        coordinator.setBackgroundTaskScheduler { _, runnable ->
            scheduled.add(runnable)
            true
        }

        fun click(windowId: Int, hasNonBlank: Boolean) = WordShieldAsyncEventSnapshot(
            packageName = "com.android.chrome",
            className = "android.widget.TextView",
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
            windowId = windowId,
            isPassword = false,
            removedCount = 0,
            addedCount = 0,
            eventText = "",
            contentDescription = null,
            epoch = 7L,
            hasNonBlankClickText = hasNonBlank
        )

        assertTrue(coordinator.enqueue(dummyService, click(1, hasNonBlank = false)))
        assertTrue(coordinator.enqueue(dummyService, click(2, hasNonBlank = true)))
        assertTrue(coordinator.enqueue(dummyService, click(3, hasNonBlank = false)))
        assertTrue(coordinator.enqueue(dummyService, click(4, hasNonBlank = false)))
        // 5th click triggers eviction — windowId=2 (stripped benign) must be evicted before genuine blanks.
        assertTrue(coordinator.enqueue(dummyService, click(5, hasNonBlank = false)))

        scheduled.first().run()

        assertEquals(listOf(1, 3, 4, 5), evaluated.map { it.windowId })
    }
}
