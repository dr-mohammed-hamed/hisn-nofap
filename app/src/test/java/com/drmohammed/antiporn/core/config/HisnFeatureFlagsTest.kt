package com.drmohammed.antiporn.core.config

import org.junit.Assert.assertFalse
import org.junit.Test

class HisnFeatureFlagsTest {
    @Test
    fun appGroupsUiFlag_isDisabledByDefaultForCurrentRelease() {
        assertFalse(HisnFeatureFlags.ENABLE_APP_GROUPS_UI)
    }
}
