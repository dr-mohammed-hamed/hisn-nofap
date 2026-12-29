package com.drmohammed.antiporn.pageshield.ui

import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.pageshield.registry.ProtectedAppDefinition

data class PageShieldSettingsUiState(
    val config: PageShieldConfig = PageShieldConfig(),
    val isRemote: Boolean = false,
    val wardId: String? = null,
    val isLoading: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null,
    val expandedPackages: Set<String> = emptySet(),
    val invalidFreezeDurationInputs: Map<String, String> = emptyMap(),
    val hasUnsavedChanges: Boolean = false,
    val isAccessibilityActive: Boolean = false,
    val isServiceBoundNow: Boolean = false,
    val isEnabledInSystemSettings: Boolean = false,
    val isStandbyHealthy: Boolean = false,
    val canWriteSecureSettings: Boolean = false,
    val wardHasAccessibilityService: Boolean? = null,
    val wardCanWriteSecureSettings: Boolean? = null,
    val lastReconcileResult: AccessibilityReconcileResult? = null,
    val guardianLockedTargets: Map<String, String> = emptyMap(),
    val orderedApps: List<ProtectedAppDefinition> = PageShieldRegistry.registeredApps,
    val installedPackages: Set<String> = emptySet()
) {
    val hasValidationErrors: Boolean
        get() = PageShieldFreezeValidation.hasActiveValidationErrors(config, invalidFreezeDurationInputs)
}

sealed class PageShieldSettingsEvent {
    data class SaveSucceeded(
        val updatedPolicy: DevicePolicyBundle?,
        val reconcileResult: AccessibilityReconcileResult?,
        val isRemote: Boolean,
        val savedWhileDisabled: Boolean = false
    ) : PageShieldSettingsEvent()

    data object SaveFailed : PageShieldSettingsEvent()
    data class ValidationFailed(val messageRes: Int) : PageShieldSettingsEvent()
    data object RemoteLoadFailed : PageShieldSettingsEvent()
}

internal object PageShieldFreezeValidation {
    fun parseValidMinutes(rawText: String): Int? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null
        val mins = trimmed.toIntOrNull() ?: return null
        return mins.takeIf { it in AppPageShieldPolicy.MIN_FREEZE_MINUTES..AppPageShieldPolicy.MAX_FREEZE_MINUTES }
    }

    fun hasActiveValidationErrors(
        config: PageShieldConfig,
        invalidFreezeDurationInputs: Map<String, String>
    ): Boolean = invalidFreezeDurationInputs.keys.any { pkg ->
        config.appPolicies[pkg]?.reaction == PageShieldReaction.EXIT_AND_FREEZE
    }

    fun canSave(
        config: PageShieldConfig,
        invalidFreezeDurationInputs: Map<String, String>
    ): Boolean = !hasActiveValidationErrors(config, invalidFreezeDurationInputs)

    fun recordInvalidRawInput(
        current: Map<String, String>,
        packageName: String,
        rawText: String
    ): Map<String, String> = current + (packageName to rawText)

    fun clearForPackage(
        current: Map<String, String>,
        packageName: String
    ): Map<String, String> = current - packageName
}
