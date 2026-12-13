package com.drmohammed.antiporn.core.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsExclusionControllerTest {

    @Test
    fun shouldExcludeFromRecents_returnsTrueOnlyWhenDeviceOwnerKeepAliveEnabledAndNotTearingDown() {
        assertTrue(
            RecentsExclusionController.shouldExcludeFromRecents(
                isDeviceOwner = true,
                isTeardownInProgress = false,
                isBackgroundKeepAliveEnabled = true
            )
        )
        assertFalse(
            RecentsExclusionController.shouldExcludeFromRecents(
                isDeviceOwner = true,
                isTeardownInProgress = true,
                isBackgroundKeepAliveEnabled = true
            )
        )
        assertFalse(
            RecentsExclusionController.shouldExcludeFromRecents(
                isDeviceOwner = true,
                isTeardownInProgress = false,
                isBackgroundKeepAliveEnabled = false
            )
        )
        assertFalse(
            RecentsExclusionController.shouldExcludeFromRecents(
                isDeviceOwner = false,
                isTeardownInProgress = false,
                isBackgroundKeepAliveEnabled = true
            )
        )
    }

    @Test
    fun shouldExcludeFromRecents_returnsFalseWhenRecentsLockGuardIsEnabled() {
        assertFalse(
            RecentsExclusionController.shouldExcludeFromRecents(
                isDeviceOwner = true,
                isTeardownInProgress = false,
                isBackgroundKeepAliveEnabled = true,
                isRecentsLockGuardEnabled = true
            )
        )
    }
}
