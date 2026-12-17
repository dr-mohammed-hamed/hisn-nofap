package com.drmohammed.antiporn.ui.settings

import android.app.Application
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import com.drmohammed.antiporn.notification.preferences.NotificationPreferencesStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

class NotificationSettingsViewModel(
    application: Application,
    private val preferencesStore: NotificationPreferencesStore,
    private val partnerDao: PartnerDao
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(
        NotificationSettingsUiState(
            areSystemNotificationsEnabled = NotificationManagerCompat.from(application).areNotificationsEnabled(),
            groupStates = preferencesStore.snapshot()
        )
    )
    val uiState: StateFlow<NotificationSettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            partnerDao.getPartnersByRoleFlow(PartnerEntity.ROLE_WARD)
                .catch { error ->
                    Timber.tag("NotificationSettingsVM").e(error, "Failed observing ward partners")
                }
                .collect { wards ->
                    _uiState.update { it.copy(hasWards = wards.isNotEmpty()) }
                }
        }
    }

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
