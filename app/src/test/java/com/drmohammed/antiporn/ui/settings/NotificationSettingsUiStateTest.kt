package com.drmohammed.antiporn.ui.settings

import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationSettingsUiStateTest {

    @Test
    fun defaultState_enablesAllSixControllableGroups() {
        val state = NotificationSettingsUiState()
        assertTrue(state.areSystemNotificationsEnabled)
        NotificationPreferenceGroup.entries.forEach { group ->
            assertTrue("Expected $group to be enabled by default", state.isEnabled(group))
        }
    }

    @Test
    fun copyWithDisabledGroup_disablesOnlyTargetGroupLeavingOthersEnabled() {
        val initial = NotificationSettingsUiState()
        val updated = initial.copy(
            groupStates = initial.groupStates + (NotificationPreferenceGroup.QUIET_SHIELDS to false)
        )

        assertFalse(updated.isEnabled(NotificationPreferenceGroup.QUIET_SHIELDS))
        NotificationPreferenceGroup.entries
            .filter { it != NotificationPreferenceGroup.QUIET_SHIELDS }
            .forEach { other ->
                assertTrue("Expected $other to remain enabled", updated.isEnabled(other))
            }
    }
}
