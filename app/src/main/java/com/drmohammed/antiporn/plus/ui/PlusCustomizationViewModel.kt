package com.drmohammed.antiporn.plus.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.DeviceOwnerBrandingManager
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.domain.PlusHomeAndWaqfaResolver
import com.drmohammed.antiporn.plus.domain.PlusIconSwitcher
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

data class PlusCustomizationUiState(
    val isPlusActive: Boolean = false,
    val savedPrefs: PlusAppearancePrefs = PlusAppearancePrefs(),
    val previewThemeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD,
    val previewFontId: PlusFontId = PlusFontId.TAJAWAL,
    val selectedIconId: PlusIconId = PlusIconId.DEFAULT,
    val selectedHeroStyleId: PlusHeroStyleId = PlusHeroStyleId.CLASSIC,
    val selectedWaqfaStyleId: PlusWaqfaStyleId = PlusWaqfaStyleId.CLASSIC
) {
    val hasPendingPreviewChanges: Boolean
        get() = previewThemeId != savedPrefs.themeId || previewFontId != savedPrefs.fontId
}

sealed interface PlusCustomizationEvent {
    data class RecreateForAppearance(@StringRes val pendingFeedbackRes: Int? = null) : PlusCustomizationEvent
    data object OpenPaywall : PlusCustomizationEvent
    data class ShowFeedback(val messageRes: Int, val isError: Boolean = false) : PlusCustomizationEvent
}

/**
 * Drives the Hisn Plus Customization Studio with live theme/font preview for both Free and Plus users,
 * plus dynamic launcher icon switching and Device Owner branding persistence.
 */
class PlusCustomizationViewModel(
    application: Application,
    private val appearanceStore: PlusAppearanceStore,
    private val entitlementManager: PlusEntitlementManager,
    private val iconSwitcher: PlusIconSwitcher,
    private val plusAccountabilityBadgeSyncer: PlusAccountabilityBadgeSyncer? = null
) : AndroidViewModel(application) {

    private val previewTheme = MutableStateFlow(appearanceStore.currentPrefs().themeId)
    private val previewFont = MutableStateFlow(appearanceStore.currentPrefs().fontId)
    private val selectedIcon = MutableStateFlow(appearanceStore.currentPrefs().iconId)
    private val selectedHero = MutableStateFlow(appearanceStore.currentPrefs().heroStyleId)
    private val selectedWaqfa = MutableStateFlow(appearanceStore.currentPrefs().waqfaStyleId)

    private val _uiState = MutableStateFlow(
        PlusCustomizationUiState(
            isPlusActive = entitlementManager.isPlusActiveNow(),
            savedPrefs = appearanceStore.currentPrefs(),
            previewThemeId = previewTheme.value,
            previewFontId = previewFont.value,
            selectedIconId = selectedIcon.value,
            selectedHeroStyleId = selectedHero.value,
            selectedWaqfaStyleId = selectedWaqfa.value
        )
    )
    val uiState: StateFlow<PlusCustomizationUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<PlusCustomizationEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<PlusCustomizationEvent> = _events.asSharedFlow()
    private val isApplyingIcon = AtomicBoolean(false)
    private var appearanceMutationJob: Job? = null
    private var doBrandingJob: Job? = null

    init {
        viewModelScope.launch {
            val selectionFlow = combine(selectedIcon, selectedHero, selectedWaqfa) { icon, hero, waqfa ->
                Triple(icon, hero, waqfa)
            }
            combine(
                entitlementManager.snapshot,
                appearanceStore.prefsFlow,
                previewTheme,
                previewFont,
                selectionFlow
            ) { account, prefs, pTheme, pFont, selections ->
                PlusCustomizationUiState(
                    isPlusActive = account.isPlusActive,
                    savedPrefs = prefs,
                    previewThemeId = pTheme,
                    previewFontId = pFont,
                    selectedIconId = selections.first,
                    selectedHeroStyleId = selections.second,
                    selectedWaqfaStyleId = selections.third
                )
            }.collect { nextState ->
                _uiState.value = nextState
            }
        }
    }

    fun restorePreviewState(themeId: PlusThemeId, fontId: PlusFontId) {
        previewTheme.value = themeId
        previewFont.value = fontId
    }

    fun restoreSelections(
        iconId: PlusIconId,
        heroStyleId: PlusHeroStyleId,
        waqfaStyleId: PlusWaqfaStyleId
    ) {
        selectedIcon.value = iconId
        selectedHero.value = heroStyleId
        selectedWaqfa.value = waqfaStyleId
    }

    fun onThemeSelected(themeId: PlusThemeId) {
        previewTheme.value = themeId
        if (!entitlementManager.isPlusActiveNow()) return
        if (appearanceStore.currentPrefs().themeId == themeId) return
        appearanceMutationJob?.cancel()
        appearanceMutationJob = viewModelScope.launch {
            appearanceStore.update { it.copy(themeId = themeId) }
            _events.emit(PlusCustomizationEvent.RecreateForAppearance(R.string.plus_studio_theme_applied))
        }
    }

    fun onFontSelected(fontId: PlusFontId) {
        previewFont.value = fontId
        if (!entitlementManager.isPlusActiveNow()) return
        if (appearanceStore.currentPrefs().fontId == fontId) return
        appearanceMutationJob?.cancel()
        appearanceMutationJob = viewModelScope.launch {
            appearanceStore.update { it.copy(fontId = fontId) }
            _events.emit(PlusCustomizationEvent.RecreateForAppearance(R.string.plus_studio_font_applied))
        }
    }

    fun onIconSelected(iconId: PlusIconId) {
        selectedIcon.value = iconId
    }

    fun onApplyIconClicked() {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        if (!isApplyingIcon.compareAndSet(false, true)) return
        val target = selectedIcon.value
        viewModelScope.launch {
            try {
                val applied = withContext(Dispatchers.IO) { iconSwitcher.applyIcon(target) }
                if (applied) {
                    appearanceStore.update { it.copy(iconId = target) }
                    _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_icon_applied_ok))
                } else {
                    _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_icon_apply_failed, isError = true))
                }
            } finally {
                isApplyingIcon.set(false)
            }
        }
    }

    fun onSaveDoBranding(orgName: String, lockInfo: String, hideLockInfo: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        val cleanOrg = orgName.trim().take(DeviceOwnerBrandingManager.MAX_CUSTOM_ORG_NAME_CHARS).ifBlank { null }
        val cleanLock = lockInfo.trim().take(DeviceOwnerBrandingManager.MAX_CUSTOM_LOCK_INFO_CHARS).ifBlank { null }
        doBrandingJob?.cancel()
        doBrandingJob = viewModelScope.launch {
            appearanceStore.update {
                it.copy(
                    customDoOrgName = cleanOrg,
                    customDoLockScreenInfo = cleanLock,
                    hideDoLockScreenInfo = hideLockInfo
                )
            }
            withContext(Dispatchers.IO) {
                DeviceOwnerBrandingManager.applyBrandingBlocking(getApplication())
            }
            _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_do_saved_ok))
        }
    }

    fun onResetDoBranding() {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        doBrandingJob?.cancel()
        doBrandingJob = viewModelScope.launch {
            appearanceStore.update {
                it.copy(
                    customDoOrgName = null,
                    customDoLockScreenInfo = null,
                    hideDoLockScreenInfo = false
                )
            }
            withContext(Dispatchers.IO) {
                DeviceOwnerBrandingManager.applyBrandingBlocking(getApplication())
            }
            _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_do_reset_ok))
        }
    }

    fun onApplyPreviewClicked() {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        val themeId = previewTheme.value
        val fontId = previewFont.value
        appearanceMutationJob?.cancel()
        appearanceMutationJob = viewModelScope.launch {
            appearanceStore.update { it.copy(themeId = themeId, fontId = fontId) }
            _events.emit(PlusCustomizationEvent.RecreateForAppearance(R.string.plus_studio_changes_saved))
        }
    }

    fun onToggleHomeRibbon(enabled: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        viewModelScope.launch {
            appearanceStore.update { it.copy(showHomeRibbon = enabled) }
        }
    }

    fun onToggleAccountabilityStar(enabled: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        viewModelScope.launch {
            appearanceStore.update { it.copy(showAccountabilityStar = enabled) }
            plusAccountabilityBadgeSyncer?.syncMyBadgeIfCloudEnabled()
        }
    }

    fun onHeroStyleSelected(styleId: PlusHeroStyleId) {
        selectedHero.value = styleId
    }

    fun onSaveHomeHero(styleId: PlusHeroStyleId, pledgeText: String) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        val cleanPledge = pledgeText
            .trim()
            .take(PlusHomeAndWaqfaResolver.MAX_CUSTOM_PLEDGE_CHARS)
            .ifBlank { null }
        viewModelScope.launch {
            appearanceStore.update {
                it.copy(heroStyleId = styleId, heroCustomPledge = cleanPledge)
            }
            _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_hero_saved_ok))
        }
    }

    fun onResetHomeHero() {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        selectedHero.value = PlusHeroStyleId.CLASSIC
        viewModelScope.launch {
            appearanceStore.update {
                it.copy(heroStyleId = PlusHeroStyleId.CLASSIC, heroCustomPledge = null)
            }
            _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_hero_reset_ok))
        }
    }

    fun onWaqfaStyleSelected(styleId: PlusWaqfaStyleId) {
        selectedWaqfa.value = styleId
    }

    fun onSaveWaqfaStyle(styleId: PlusWaqfaStyleId) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        viewModelScope.launch {
            appearanceStore.update { it.copy(waqfaStyleId = styleId) }
            _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_waqfa_saved_ok))
        }
    }
}
