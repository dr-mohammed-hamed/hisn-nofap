package com.drmohammed.antiporn.ui.onboarding

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostDoOnboardingStoreTest {

    @Test
    fun defaultsToFalse_andMarksCompleted() {
        val store = PostDoOnboardingStore().apply {
            prefsOverride = GateTestSharedPreferences()
        }
        assertFalse(store.isCompleted())

        store.markCompleted()
        assertTrue(store.isCompleted())
    }
}
