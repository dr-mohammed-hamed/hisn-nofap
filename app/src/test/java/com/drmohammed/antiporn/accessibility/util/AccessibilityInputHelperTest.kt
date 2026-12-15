package com.drmohammed.antiporn.accessibility.util

import android.view.accessibility.AccessibilityWindowInfo
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AccessibilityInputHelperTest {

    @Before
    fun setUp() {
        AccessibilityInputHelper.resetForTesting()
    }

    @After
    fun tearDown() {
        AccessibilityInputHelper.resetForTesting()
    }

    @Test
    fun hasInputMethodWindow_detectsImeWindowSafely() {
        assertFalse(AccessibilityInputHelper.hasInputMethodWindow(emptySequence()))
        assertFalse(
            AccessibilityInputHelper.hasInputMethodWindow(
                sequenceOf(null, AccessibilityWindowInfo.TYPE_APPLICATION, AccessibilityWindowInfo.TYPE_SYSTEM)
            )
        )
        assertTrue(
            AccessibilityInputHelper.hasInputMethodWindow(
                sequenceOf(AccessibilityWindowInfo.TYPE_APPLICATION, AccessibilityWindowInfo.TYPE_INPUT_METHOD)
            )
        )
    }

    @Test
    fun shouldSuppressSelfTriggeredEvent_respectsMonotonicWindow() {
        AccessibilityInputHelper.markSelfMutation("com.example.browser", windowId = 7, nowMs = 1_000L)
        assertTrue(
            AccessibilityInputHelper.shouldSuppressSelfTriggeredEvent(
                "com.example.browser",
                windowId = 7,
                nowMs = 1_399L
            )
        )
        assertTrue(
            AccessibilityInputHelper.shouldSuppressSelfTriggeredEvent(
                "com.example.browser",
                windowId = -1,
                nowMs = 1_399L
            )
        )
        assertFalse(
            AccessibilityInputHelper.shouldSuppressSelfTriggeredEvent(
                "com.example.browser",
                windowId = 7,
                nowMs = 1_400L
            )
        )
    }

    @Test
    fun markSelfMutation_prunesExpiredEntriesWhenCapacityReached() {
        for (i in 0 until AccessibilityInputHelper.MAX_SELF_MUTATION_ENTRIES) {
            AccessibilityInputHelper.markSelfMutation("com.example.pkg$i", windowId = i, nowMs = 1_000L)
        }
        // Advancing past suppression window triggers pruning of expired entries on next insert
        AccessibilityInputHelper.markSelfMutation("com.example.fresh", windowId = 999, nowMs = 2_000L)
        assertFalse(
            AccessibilityInputHelper.shouldSuppressSelfTriggeredEvent("com.example.pkg0", windowId = 0, nowMs = 2_000L)
        )
        assertTrue(
            AccessibilityInputHelper.shouldSuppressSelfTriggeredEvent("com.example.fresh", windowId = 999, nowMs = 2_100L)
        )
    }
}
