package com.drmohammed.antiporn.ui.main

import androidx.lifecycle.ViewModel
import com.drmohammed.antiporn.R
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Shared ViewModel for MainActivity and top-level navigation orchestration.
 * Coordinates tab selection indices, back-stack interactions, and shared system events.
 */
class MainViewModel : ViewModel() {

    sealed interface MainNavigationEvent {
        object OpenHome : MainNavigationEvent
        object OpenAssistant : MainNavigationEvent
        object OpenSelfControl : MainNavigationEvent
        object OpenAccountability : MainNavigationEvent
        object OpenSettings : MainNavigationEvent
    }

    private val _selectedTabPosition = MutableStateFlow(0)
    val selectedTabPosition: StateFlow<Int> = _selectedTabPosition.asStateFlow()

    private val _bottomNavClearancePx = MutableStateFlow(0)
    val bottomNavClearancePx: StateFlow<Int> = _bottomNavClearancePx.asStateFlow()

    private val _isAssistantChatActive = MutableStateFlow(false)
    val isAssistantChatActive: StateFlow<Boolean> = _isAssistantChatActive.asStateFlow()

    private val _navigationEvents = Channel<MainNavigationEvent>(Channel.BUFFERED)
    val navigationEvents: Flow<MainNavigationEvent> = _navigationEvents.receiveAsFlow()

    fun setAssistantChatActive(active: Boolean) {
        if (_isAssistantChatActive.value != active) {
            _isAssistantChatActive.value = active
        }
    }

    fun updateBottomNavClearance(clearancePx: Int) {
        val safe = clearancePx.coerceAtLeast(0)
        if (_bottomNavClearancePx.value != safe) {
            _bottomNavClearancePx.value = safe
        }
    }

    fun selectTab(position: Int) {
        if (position in 0..4) {
            _selectedTabPosition.value = position
        }
    }

    fun selectMenuId(menuId: Int) {
        _selectedTabPosition.value = menuIdToPosition(menuId)
    }

    fun navigateToHome() {
        selectTab(0)
        _navigationEvents.trySend(MainNavigationEvent.OpenHome)
    }

    fun navigateToAssistant() {
        selectTab(TAB_ASSISTANT_POSITION)
        _navigationEvents.trySend(MainNavigationEvent.OpenAssistant)
    }

    fun navigateToSelfControl() {
        selectTab(2)
        _navigationEvents.trySend(MainNavigationEvent.OpenSelfControl)
    }

    fun navigateToAccountability() {
        selectTab(3)
        _navigationEvents.trySend(MainNavigationEvent.OpenAccountability)
    }

    fun navigateToSettings() {
        selectTab(4)
        _navigationEvents.trySend(MainNavigationEvent.OpenSettings)
    }

    companion object {
        const val TAB_ASSISTANT_POSITION = 1

        fun positionToMenuId(position: Int): Int = when (position) {
            0 -> R.id.nav_home
            TAB_ASSISTANT_POSITION -> R.id.nav_assistant
            2 -> R.id.nav_self_control
            3 -> R.id.nav_accountability
            4 -> R.id.nav_settings
            else -> R.id.nav_home
        }

        fun menuIdToPosition(menuId: Int): Int = when (menuId) {
            R.id.nav_home -> 0
            R.id.nav_assistant -> TAB_ASSISTANT_POSITION
            R.id.nav_self_control -> 2
            R.id.nav_accountability -> 3
            R.id.nav_settings -> 4
            else -> 0
        }
    }
}
