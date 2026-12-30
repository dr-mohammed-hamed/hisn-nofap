package com.drmohammed.antiporn.plus.ui

import android.app.Application
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.DeviceOwnerBrandingManager
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.model.PlusAppLockTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates Device Owner branding and biometric app lock preference mutations for
 * [PlusCustomizationViewModel] with independent job tracking so concurrent edits never cancel
 * one another.
 */
internal class PlusCustomizationSettingsMutator(
    private val application: Application,
    private val appearanceStore: PlusAppearanceStore,
    private val entitlementManager: PlusEntitlementManager,
    private val events: MutableSharedFlow<PlusCustomizationEvent>,
    private val scopeProvider: () -> CoroutineScope
) {
    private var doBrandingJob: Job? = null
    private var appLockToggleJob: Job? = null
    private var appLockTimeoutJob: Job? = null

    fun saveDoBranding(orgName: String, lockInfo: String, hideLockInfo: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        val cleanOrg = orgName.trim().take(DeviceOwnerBrandingManager.MAX_CUSTOM_ORG_NAME_CHARS).ifBlank { null }
        val cleanLock = lockInfo.trim().take(DeviceOwnerBrandingManager.MAX_CUSTOM_LOCK_INFO_CHARS).ifBlank { null }
        doBrandingJob?.cancel()
        doBrandingJob = scopeProvider().launch {
            val saved = appearanceStore.update {
                it.copy(
                    customDoOrgName = cleanOrg,
                    customDoLockScreenInfo = cleanLock,
                    hideDoLockScreenInfo = hideLockInfo
                )
            }
            if (!saved) {
                events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                return@launch
            }
            withContext(Dispatchers.IO) {
                DeviceOwnerBrandingManager.applyBrandingBlocking(application)
            }
            events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_do_saved_ok))
        }
    }

    fun resetDoBranding() {
        if (!entitlementManager.isPlusActiveNow()) {
            events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        doBrandingJob?.cancel()
        doBrandingJob = scopeProvider().launch {
            val saved = appearanceStore.update {
                it.copy(
                    customDoOrgName = null,
                    customDoLockScreenInfo = null,
                    hideDoLockScreenInfo = false
                )
            }
            if (!saved) {
                events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
                return@launch
            }
            withContext(Dispatchers.IO) {
                DeviceOwnerBrandingManager.applyBrandingBlocking(application)
            }
            events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_do_reset_ok))
        }
    }

    fun toggleAppBiometricLock(enabled: Boolean) {
        if (!entitlementManager.isPlusActiveNow()) {
            events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        appLockToggleJob?.cancel()
        appLockToggleJob = scopeProvider().launch {
            val saved = appearanceStore.update { it.copy(appBiometricLockEnabled = enabled) }
            if (saved) {
                events.emit(
                    PlusCustomizationEvent.ShowFeedback(
                        if (enabled) R.string.plus_app_lock_enable_success else R.string.plus_app_lock_disable_success
                    )
                )
            } else {
                events.emit(PlusCustomizationEvent.ResetTogglesFromSaved)
                events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }

    fun selectAppLockTimeout(timeout: PlusAppLockTimeout) {
        if (!entitlementManager.isPlusActiveNow()) {
            events.tryEmit(PlusCustomizationEvent.OpenPaywall)
            return
        }
        appLockTimeoutJob?.cancel()
        appLockTimeoutJob = scopeProvider().launch {
            val saved = appearanceStore.update { it.copy(appBiometricLockTimeout = timeout) }
            if (!saved) {
                events.emit(PlusCustomizationEvent.ResetTogglesFromSaved)
                events.emit(PlusCustomizationEvent.ShowFeedback(R.string.plus_studio_save_failed, isError = true))
            }
        }
    }
}
