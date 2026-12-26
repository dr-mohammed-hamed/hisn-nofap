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
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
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
    val previewBackdropStyleId: PlusBackdropStyleId = PlusBackdropStyleId.SOFT_BLUR,
    val selectedIconId: PlusIconId = PlusIconId.DEFAULT,
    val selectedHeroStyleId: PlusHeroStyleId = PlusHeroStyleId.CLASSIC,
    val selectedWaqfaStyleId: PlusWaqfaStyleId = PlusWaqfaStyleId.CLASSIC
) {
    val hasPendingPreviewChanges: Boolean
        get() = previewThemeId != savedPrefs.themeId ||
            previewFontId != savedPrefs.fontId ||
            previewBackdropStyleId != savedPrefs.backdropStyleId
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
    private val previewBackdropStyle = MutableStateFlow(appearanceStore.currentPrefs().backdropStyleId)
    private val selectedIcon = MutableStateFlow(appearanceStore.currentPrefs().iconId)
    private val selectedHero = MutableStateFlow(appearanceStore.currentPrefs().heroStyleId)
    private val selectedWaqfa = MutableStateFlow(appearanceStore.currentPrefs().waqfaStyleId)

    private val _uiState = MutableStateFlow(
        PlusCustomizationUiState(
            isPlusActive = entitlementManager.isPlusActiveNow(),
            savedPrefs = appearanceStore.currentPrefs(),
            previewThemeId = previewTheme.value,
            previewFontId = previewFont.value,
            previewBackdropStyleId = previewBackdropStyle.value,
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
    private var backdropMutationJob: Job? = null
    private var pendingBackdropTarget: PlusBackdropStyleId? = null
    private var doBrandingJob: Job? = null
    private var hasRestoredFromBundle = false

    init {
        viewModelScope.launch {
            val previewFlow = combine(previewTheme, previewFont, previewBackdropStyle) { theme, font, backdrop ->
                Triple(theme, font, backdrop)
            }
            val selectionFlow = combine(selectedIcon, selectedHero, selectedWaqfa) { icon, hero, waqfa ->
                Triple(icon, hero, waqfa)
            }
            combine(
                entitlementManager.snapshot,
                appearanceStore.prefsFlow,
                previewFlow,
                selectionFlow
            ) { account, prefs, preview, selections ->
                PlusCustomizationUiState(
                    isPlusActive = account.isPlusActive,
                    savedPrefs = prefs,
                    previewThemeId = preview.first,
                    previewFontId = preview.second,
                    previewBackdropStyleId = preview.third,
                    selectedIconId = selections.first,
                    selectedHeroStyleId = selections.second,
                    selectedWaqfaStyleId = selections.third
                )
            }.collect { nextState ->
                _uiState.value = nextState
            }
        }
    }

    fun markInitialLaunchWithoutBundle() {
        hasRestoredFromBundle = true
    }

    fun restoreFromBundleIfNeeded(
        themeId: PlusThemeId,
        fontId: PlusFontId,
        backdropStyleId: PlusBackdropStyleId,
        iconId: PlusIconId,
        heroStyleId: PlusHeroStyleId,
        waqfaStyleId: PlusWaqfaStyleId
    ) {
        if (hasRestoredFromBundle) return
        hasRestoredFromBundle = true
        previewTheme.value = themeId
        previewFont.value = fontId
        previewBackdropStyle.value = backdropStyleId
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
            val saved = appearanceStore.update { it.copy(themeId = themeId) }
            if (saved) {
                _events.emit(PlusCustomizationEvent.RecreateForAppearance(R.string.plus_studio_theme_applied))
            } else {
                previewTheme.value = appearanceStore.currentPrefs().themeId
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun onFontSelected(fontId: PlusFontId) {
        previewFont.value = fontId
        if (!entitlementManager.isPlusActiveNow()) return
        if (appearanceStore.currentPrefs().fontId == fontId) return
        appearanceMutationJob?.cancel()
        appearanceMutationJob = viewModelScope.launch {
            val saved = appearanceStore.update { it.copy(fontId = fontId) }
            if (saved) {
                _events.emit(PlusCustomizationEvent.RecreateForAppearance(R.string.plus_studio_font_applied))
            } else {
                previewFont.value = appearanceStore.currentPrefs().fontId
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun onBackdropStyleSelected(styleId: PlusBackdropStyleId) {
        previewBackdropStyle.value = styleId
        if (!entitlementManager.isPlusActiveNow()) return
        if (pendingBackdropTarget == styleId ||
            (pendingBackdropTarget == null && appearanceStore.currentPrefs().backdropStyleId == styleId)
        ) {
            return
        }
        backdropMutationJob?.cancel()
        pendingBackdropTarget = styleId
        backdropMutationJob = viewModelScope.launch {
            try {
                val saved = appearanceStore.update { it.copy(backdropStyleId = styleId) }
                if (saved) {
                    _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_backdrop_applied))
                } else {
                    previewBackdropStyle.value = appearanceStore.currentPrefs().backdropStyleId
                    _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                }
            } finally {
                if (pendingBackdropTarget == styleId) {
                    pendingBackdropTarget = null
                }
            }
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
                    val saved = appearanceStore.update { it.copy(iconId = target) }
                    if (saved) {
                        _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_icon_applied_ok))
                    } else {
                        _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                    }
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
            val saved = appearanceStore.update {
                it.copy(
                    customDoOrgName = cleanOrg,
                    customDoLockScreenInfo = cleanLock,
                    hideDoLockScreenInfo = hideLockInfo
                )
            }
            if (!saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                return@launch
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
            val saved = appearanceStore.update {
                it.copy(
                    customDoOrgName = null,
                    customDoLockScreenInfo = null,
                    hideDoLockScreenInfo = false
                )
            }
            if (!saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                return@launch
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
        val backdropStyleId = previewBackdropStyle.value
        backdropMutationJob?.cancel()
        pendingBackdropTarget = null
        appearanceMutationJob?.cancel()
        appearanceMutationJob = viewModelScope.launch {
            val saved = appearanceStore.update {
                it.copy(
                    themeId = themeId,
                    fontId = fontId,
                    backdropStyleId = backdropStyleId
                )
            }
            if (saved) {
                _events.emit(PlusCustomizationEvent.RecreateForAppearance(R.string.plus_studio_changes_saved))
            } else {
                val current = appearanceStore.currentPrefs()
                previewTheme.value = current.themeId
                previewFont.value = current.fontId
                previewBackdropStyle.value = current.backdropStyleId
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun onToggleHomeRibbon(enabled: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        viewModelScope.launch {
            val saved = appearanceStore.update { it.copy(showHomeRibbon = enabled) }
            if (!saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun onToggleAccountabilityStar(enabled: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        viewModelScope.launch {
            val saved = appearanceStore.update { it.copy(showAccountabilityStar = enabled) }
            if (!saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                return@launch
            }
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
            val saved = appearanceStore.update {
                it.copy(heroStyleId = styleId, heroCustomPledge = cleanPledge)
            }
            if (saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_hero_saved_ok))
            } else {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun onResetHomeHero() {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        val previous = selectedHero.value
        selectedHero.value = PlusHeroStyleId.CLASSIC
        viewModelScope.launch {
            val saved = appearanceStore.update {
                it.copy(heroStyleId = PlusHeroStyleId.CLASSIC, heroCustomPledge = null)
            }
            if (saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_hero_reset_ok))
            } else {
                selectedHero.value = previous
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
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
            val saved = appearanceStore.update { it.copy(waqfaStyleId = styleId) }
            if (saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_waqfa_saved_ok))
            } else {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }
}
