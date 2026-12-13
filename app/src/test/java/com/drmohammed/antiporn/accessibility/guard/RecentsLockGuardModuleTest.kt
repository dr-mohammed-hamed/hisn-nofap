package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecentsLockGuardModuleTest {

    private lateinit var module: RecentsLockGuardModule

    @Before
    fun setUp() {
        module = RecentsLockGuardModule.getInstance()
        module.resetForTesting()
    }

    @After
    fun tearDown() {
        module.resetForTesting()
    }

    @Test
    fun isRequired_matchesPolicyFlag() {
        val disabled = DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false)
        val enabled = DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true)

        assertFalse(module.isRequired(disabled, sdkInt = 34))
        assertTrue(module.isRequired(enabled, sdkInt = 34))
    }

    @Test
    fun requiredEventTypes_returnsZeroWhenDisabledOrInNormalApp() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        assertEquals(0, module.requiredEventTypes("com.miui.securitycenter"))
        assertEquals(0, module.requiredEventTypes(null))

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        assertEquals(0, module.requiredEventTypes("com.android.chrome"))
        assertEquals(0, module.requiredEventTypes("com.whatsapp"))
        assertEquals(0, module.requiredEventTypes("com.egyptianbanks.instapay"))
    }

    @Test
    fun requiredEventTypes_requestsContentAndClickEventsInSecurityCenterWhenEnabled() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val expected = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED

        assertEquals(expected, module.requiredEventTypes("com.miui.securitycenter"))
        assertEquals(expected, module.requiredEventTypes("com.samsung.android.lool"))

        module.setCachedLauncherForTesting("com.miui.home")
        assertEquals(expected, module.requiredEventTypes("com.miui.home"))
    }

    @Test
    fun requiredFlags_requestsReportViewIdsOnlyWhenMonitoredPackageIsActive() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        assertEquals(0, module.requiredFlags("com.miui.securitycenter"))

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        assertEquals(
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS,
            module.requiredFlags("com.miui.securitycenter")
        )
        assertEquals(0, module.requiredFlags("com.android.chrome"))
        assertEquals(0, module.requiredFlags("com.egyptianbanks.instapay"))
        assertEquals(0, module.requiredFlags(null))
    }
}
