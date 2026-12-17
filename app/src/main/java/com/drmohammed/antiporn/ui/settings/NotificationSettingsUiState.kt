package com.drmohammed.antiporn.ui.settings

import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup

data class NotificationSettingsUiState(
    val areSystemNotificationsEnabled: Boolean = true,
    val hasWards: Boolean = false,
    val groupStates: Map<NotificationPreferenceGroup, Boolean> = NotificationPreferenceGroup.entries.associateWith { true }
) {
    fun isEnabled(group: NotificationPreferenceGroup): Boolean =
        groupStates[group] ?: group.defaultEnabled
}
