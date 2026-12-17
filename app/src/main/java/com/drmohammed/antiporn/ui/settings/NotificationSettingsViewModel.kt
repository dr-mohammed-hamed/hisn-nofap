package com.drmohammed.antiporn.ui.settings

import android.app.Application
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import com.drmohammed.antiporn.notification.preferences.NotificationPreferencesStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class NotificationSettingsViewModel(
    application: Application,
    private val preferencesStore: NotificationPreferencesStore
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(
        NotificationSettingsUiState(
            areSystemNotificationsEnabled = NotificationManagerCompat.from(application).areNotificationsEnabled(),
            groupStates = preferencesStore.snapshot()
        )
    )
    val uiState: StateFlow<NotificationSettingsUiState> = _uiState.asStateFlow()

    fun refresh() {
        val enabled = NotificationManagerCompat.from(getApplication()).areNotificationsEnabled()
        _uiState.update {
            it.copy(
                areSystemNotificationsEnabled = enabled,
                groupStates = preferencesStore.snapshot()
            )
        }
    }

    fun setGroupEnabled(group: NotificationPreferenceGroup, enabled: Boolean) {
        preferencesStore.setEnabled(group, enabled)
        _uiState.update { current ->
            current.copy(groupStates = current.groupStates + (group to enabled))
        }
    }
}
