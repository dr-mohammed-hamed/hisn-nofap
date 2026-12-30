package com.drmohammed.antiporn.plus.ui

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.DeviceOwnerBrandingManager
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.domain.PlusHomeAndWaqfaResolver
import com.drmohammed.antiporn.plus.domain.PlusIconSwitcher
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import kotlinx.coroutines.CoroutineScope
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

/**
 * Drives the Hisn Plus Customization Studio with live preview-then-apply for themes, fonts, and
 * backdrop style, plus dynamic launcher icon switching and Device Owner branding persistence.
 */
class PlusCustomizationViewModel(
    application: Application,
    private val appearanceStore: PlusAppearanceStore,
    private val entitlementManager: PlusEntitlementManager,
    private val iconSwitcher: PlusIconSwitcher,
    private val plusAccountabilityBadgeSyncer: PlusAccountabilityBadgeSyncer? = null
) : AndroidViewModel(application) {

    private val activeScope: CoroutineScope
        get() = testScopeOverride ?: viewModelScope

    private val previewTheme = MutableStateFlow(appearanceStore.currentPrefs().themeId)
    private val previewFont = MutableStateFlow(appearanceStore.currentPrefs().fontId)
    private val previewBackdropStyle = MutableStateFlow(appearanceStore.currentPrefs().backdropStyleId)
    private val previewHeroPledge = MutableStateFlow(appearanceStore.currentPrefs().heroCustomPledge)
    private val selectedIcon = MutableStateFlow(appearanceStore.currentPrefs().iconId)
    private val selectedHero = MutableStateFlow(appearanceStore.currentPrefs().heroStyleId)
    private val selectedWaqfa = MutableStateFlow(appearanceStore.currentPrefs().waqfaStyleId)

    private val _uiState = MutableStateFlow(
        PlusCustomizationUiState(
            isPlusActive = entitlementManager.isPlusActiveNow(),
            trialEligible = entitlementManager.snapshot.value.trialEligible,
            savedPrefs = appearanceStore.currentPrefs(),
            previewThemeId = previewTheme.value,
            previewFontId = previewFont.value,
            previewBackdropStyleId = previewBackdropStyle.value,
            previewHeroCustomPledge = previewHeroPledge.value,
            selectedIconId = selectedIcon.value,
            selectedHeroStyleId = selectedHero.value,
            selectedWaqfaStyleId = selectedWaqfa.value
        )
    )
    val uiState: StateFlow<PlusCustomizationUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<PlusCustomizationEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<PlusCustomizationEvent> = _events.asSharedFlow()
    private val isApplyingIcon = AtomicBoolean(false)
    private val isStartingTrial = AtomicBoolean(false)
    private var appearanceMutationJob: Job? = null
    private var doBrandingJob: Job? = null
    private var homeRibbonJob: Job? = null
    private var accountabilityStarJob: Job? = null
    private var heroMutationJob: Job? = null
    private var waqfaMutationJob: Job? = null
    private var hasRestoredFromBundle = false

    init {
        activeScope.launch {
            val previewFlow = combine(previewTheme, previewFont, previewBackdropStyle, previewHeroPledge) { theme, font, backdrop, pledge ->
                listOf(theme, font, backdrop, pledge)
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
                    trialEligible = account.trialEligible,
                    savedPrefs = prefs,
                    previewThemeId = preview[0] as PlusThemeId,
                    previewFontId = preview[1] as PlusFontId,
                    previewBackdropStyleId = preview[2] as PlusBackdropStyleId,
                    previewHeroCustomPledge = preview[3] as String?,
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

    fun onThemePreviewed(themeId: PlusThemeId) {
        previewTheme.value = themeId
    }

    fun onFontSelected(fontId: PlusFontId) {
        previewFont.value = fontId
    }

    fun onBackdropStyleSelected(styleId: PlusBackdropStyleId) {
        previewBackdropStyle.value = styleId
    }

    fun onHeroPledgePreviewChanged(pledgeText: String) {
        previewHeroPledge.value = pledgeText
            .trim()
            .take(PlusHomeAndWaqfaResolver.MAX_CUSTOM_PLEDGE_CHARS)
            .ifBlank { null }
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
        activeScope.launch {
            val feedback: PlusCustomizationEvent
            try {
                val applied = withContext(Dispatchers.IO) { iconSwitcher.applyIcon(target) }
                feedback = if (applied) {
                    val saved = appearanceStore.update { it.copy(iconId = target) }
                    if (saved) {
                        PlusCustomizationEvent.ShowFeedback(R.string.plus_icon_applied_ok)
                    } else {
                        PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true)
                    }
                } else {
                    PlusCustomizationEvent.ShowFeedback(R.string.plus_icon_apply_failed, isError = true)
                }
            } finally {
                isApplyingIcon.set(false)
            }
            _events.emit(feedback)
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
        doBrandingJob = activeScope.launch {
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
        doBrandingJob = activeScope.launch {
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
        val themeId = previewTheme.value
        val fontId = previewFont.value
        val backdropStyleId = previewBackdropStyle.value
        if (!entitlementManager.isPlusActiveNow()) {
            if (entitlementManager.snapshot.value.trialEligible) {
                if (!isStartingTrial.compareAndSet(false, true)) return
                activeScope.launch {
                    try {
                        val result = entitlementManager.startFreeTrial()
                        if (result.isSuccess && entitlementManager.isPlusActiveNow()) {
                            val saved = appearanceStore.update {
                                it.copy(
                                    themeId = themeId,
                                    fontId = fontId,
                                    backdropStyleId = backdropStyleId
                                )
                            }
                            if (saved) {
                                _events.emit(PlusCustomizationEvent.RecreateForAppearance(R.string.plus_trial_started_ok))
                            } else {
                                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                            }
                        } else {
                            _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_sheet_submit_failed, isError = true))
                        }
                    } finally {
                        isStartingTrial.set(false)
                    }
                }
            } else {
                _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            }
            return
        }
        appearanceMutationJob?.cancel()
        appearanceMutationJob = activeScope.launch {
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
                if (previewTheme.value == themeId) previewTheme.value = current.themeId
                if (previewFont.value == fontId) previewFont.value = current.fontId
                if (previewBackdropStyle.value == backdropStyleId) {
                    previewBackdropStyle.value = current.backdropStyleId
                }
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun onToggleHomeRibbon(enabled: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        homeRibbonJob?.cancel()
        homeRibbonJob = activeScope.launch {
            val saved = appearanceStore.update { it.copy(showHomeRibbon = enabled) }
            if (!saved) {
                _events.emit(PlusCustomizationEvent.ResetTogglesFromSaved)
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun onToggleAccountabilityStar(enabled: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            _events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        accountabilityStarJob?.cancel()
        accountabilityStarJob = activeScope.launch {
            val saved = appearanceStore.update { it.copy(showAccountabilityStar = enabled) }
            if (!saved) {
                _events.emit(PlusCustomizationEvent.ResetTogglesFromSaved)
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
        previewHeroPledge.value = cleanPledge
        heroMutationJob?.cancel()
        heroMutationJob = activeScope.launch {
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
        val previousPledge = previewHeroPledge.value
        selectedHero.value = PlusHeroStyleId.CLASSIC
        previewHeroPledge.value = null
        heroMutationJob?.cancel()
        heroMutationJob = activeScope.launch {
            val saved = appearanceStore.update {
                it.copy(heroStyleId = PlusHeroStyleId.CLASSIC, heroCustomPledge = null)
            }
            if (saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_hero_reset_ok))
            } else {
                selectedHero.value = previous
                previewHeroPledge.value = previousPledge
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
        waqfaMutationJob?.cancel()
        waqfaMutationJob = activeScope.launch {
            val saved = appearanceStore.update { it.copy(waqfaStyleId = styleId) }
            if (saved) {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_waqfa_saved_ok))
            } else {
                _events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    companion object {
        @VisibleForTesting
        internal var testScopeOverride: CoroutineScope? = null
    }
}
