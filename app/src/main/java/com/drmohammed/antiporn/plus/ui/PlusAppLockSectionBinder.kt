package com.drmohammed.antiporn.plus.ui

import android.os.Bundle
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusCustomizationBinding
import com.drmohammed.antiporn.plus.domain.PlusAppLockCoordinator
import com.drmohammed.antiporn.plus.domain.PlusAppLockPolicy
import com.drmohammed.antiporn.plus.model.PlusAppLockTimeout
import com.drmohammed.antiporn.ui.common.HisnFeedback
import timber.log.Timber

/**
 * Modular binder managing the biometric app lock section inside [PlusCustomizationActivity],
 * requiring live biometric / device-credential verification before toggling the lock or
 * weakening the auto-lock timeout.
 */
class PlusAppLockSectionBinder(
    private val activity: FragmentActivity,
    private val binding: ActivityPlusCustomizationBinding,
    private val appLockCoordinator: PlusAppLockCoordinator,
    private val onOpenPaywall: () -> Unit,
    private val onToggleConfirmed: (enabled: Boolean) -> Unit,
    private val onTimeoutSelected: (timeout: PlusAppLockTimeout) -> Unit
) {

    private var suppressCallbacks = false
    private var lastIsPlusActive = false
    private var lastEffectiveEnabled = false
    private var lastTimeout = PlusAppLockTimeout.SECONDS_30
    private var isPromptShowing = false
    private var pendingToggleEnabled: Boolean? = null
    private var pendingTimeout: PlusAppLockTimeout? = null
    private lateinit var biometricPrompt: BiometricPrompt

    fun restoreAndInitPrompt(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) {
            if (savedInstanceState.getBoolean(KEY_HAS_PENDING_TOGGLE, false)) {
                pendingToggleEnabled = savedInstanceState.getBoolean(KEY_PENDING_TOGGLE_ENABLED, false)
            }
            val timeoutWire = savedInstanceState.getString(KEY_PENDING_TIMEOUT)
            pendingTimeout = timeoutWire?.let { PlusAppLockTimeout.fromWire(it) }
            isPromptShowing = savedInstanceState.getBoolean(KEY_PROMPT_SHOWING, false)
        }
        // Clear in-app verification guard if the host Activity is destroyed (not rotated)
        // while a system credential prompt is active.
        activity.lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    if (!activity.isChangingConfigurations && isPromptShowing) {
                        appLockCoordinator.onInAppVerificationFinished(authenticated = false)
                    }
                }
            }
        )

        // Eagerly construct BiometricPrompt in onCreate so retained BiometricFragment
        // reattaches callbacks cleanly across configuration changes.
        biometricPrompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    isPromptShowing = false
                    val toggleTarget = pendingToggleEnabled
                    val timeoutTarget = pendingTimeout
                    clearPendingAction()
                    if (activity.isFinishing || activity.isDestroyed) return
                    // Always mark session unlocked so ConfirmDeviceCredentialActivity's stop
                    // event cannot trigger a double prompt while disabling with IMMEDIATE timeout.
                    appLockCoordinator.onInAppVerificationFinished(authenticated = true)
                    if (toggleTarget != null) {
                        onToggleConfirmed(toggleTarget)
                    } else if (timeoutTarget != null) {
                        onTimeoutSelected(timeoutTarget)
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    isPromptShowing = false
                    clearPendingAction()
                    appLockCoordinator.onInAppVerificationFinished(authenticated = false)
                    if (activity.isFinishing || activity.isDestroyed) return
                    if (isUserDismissError(errorCode)) return
                    val message = errString.toString().takeIf { it.isNotBlank() }
                        ?: activity.getString(R.string.plus_app_lock_auth_failed)
                    HisnFeedback.show(binding.root, message, HisnFeedback.Severity.WARNING)
                }

                override fun onAuthenticationFailed() {
                    if (activity.isFinishing || activity.isDestroyed) return
                    HisnFeedback.show(
                        binding.root,
                        R.string.plus_app_lock_auth_failed,
                        HisnFeedback.Severity.WARNING
                    )
                }
            }
        )
    }

    fun saveState(outState: Bundle) {
        val toggle = pendingToggleEnabled
        outState.putBoolean(KEY_HAS_PENDING_TOGGLE, toggle != null)
        if (toggle != null) {
            outState.putBoolean(KEY_PENDING_TOGGLE_ENABLED, toggle)
        }
        pendingTimeout?.let { outState.putString(KEY_PENDING_TIMEOUT, it.wireName) }
        outState.putBoolean(KEY_PROMPT_SHOWING, isPromptShowing)
    }

    fun bindListeners() {
        binding.rowAppBiometricLock.setOnClickListener {
            binding.switchAppBiometricLock.performClick()
        }

        binding.switchAppBiometricLock.setOnCheckedChangeListener { _, isChecked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            val targetEnabled = isChecked
            syncSwitch(lastEffectiveEnabled)
            if (targetEnabled == lastEffectiveEnabled) return@setOnCheckedChangeListener
            if (!lastIsPlusActive) {
                onOpenPaywall()
                return@setOnCheckedChangeListener
            }
            handleToggleAttempt(targetEnabled)
        }

        binding.chipGroupAppLockTimeout.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressCallbacks) return@setOnCheckedStateChangeListener
            val timeout = when (checkedIds.firstOrNull()) {
                R.id.chipAppLockImmediate -> PlusAppLockTimeout.IMMEDIATE
                R.id.chipAppLock30s -> PlusAppLockTimeout.SECONDS_30
                R.id.chipAppLock1m -> PlusAppLockTimeout.MINUTE_1
                else -> return@setOnCheckedStateChangeListener
            }
            // Revert immediately so UI stays synchronized with disk if cancelled or save fails.
            syncTimeoutChip(lastTimeout)
            if (!lastIsPlusActive) {
                onOpenPaywall()
                return@setOnCheckedStateChangeListener
            }
            if (timeout == lastTimeout) return@setOnCheckedStateChangeListener
            val isWeakening = lastEffectiveEnabled && timeout.timeoutMs > lastTimeout.timeoutMs
            if (isWeakening) {
                handleTimeoutWeakeningAttempt(timeout)
            } else {
                onTimeoutSelected(timeout)
            }
        }
    }

    fun render(state: PlusCustomizationUiState) {
        lastIsPlusActive = state.isPlusActive
        val isEffectiveEnabled = state.isPlusActive && state.savedPrefs.appBiometricLockEnabled
        lastEffectiveEnabled = isEffectiveEnabled
        lastTimeout = state.savedPrefs.appBiometricLockTimeout
        syncSwitch(isEffectiveEnabled)
        binding.containerAppLockTimeout.isVisible = isEffectiveEnabled
        syncTimeoutChip(lastTimeout)
    }

    fun resetFromSaved(state: PlusCustomizationUiState) {
        render(state)
    }

    private fun handleToggleAttempt(targetEnabled: Boolean) {
        if (activity.isFinishing || activity.isDestroyed || isPromptShowing) return
        if (appLockCoordinator.shouldFailOpen(activity)) {
            if (targetEnabled) {
                HisnFeedback.show(
                    binding.root,
                    R.string.plus_app_lock_unavailable_hint,
                    HisnFeedback.Severity.WARNING
                )
            } else {
                onToggleConfirmed(false)
            }
            return
        }
        val titleRes = if (targetEnabled) {
            R.string.plus_app_lock_enable_prompt_title
        } else {
            R.string.plus_app_lock_disable_prompt_title
        }
        pendingToggleEnabled = targetEnabled
        pendingTimeout = null
        launchVerificationPrompt(titleRes)
    }

    private fun handleTimeoutWeakeningAttempt(targetTimeout: PlusAppLockTimeout) {
        if (activity.isFinishing || activity.isDestroyed || isPromptShowing) return
        if (appLockCoordinator.shouldFailOpen(activity)) {
            HisnFeedback.show(
                binding.root,
                R.string.plus_app_lock_unavailable_hint,
                HisnFeedback.Severity.WARNING
            )
            return
        }
        pendingToggleEnabled = null
        pendingTimeout = targetTimeout
        launchVerificationPrompt(R.string.plus_app_lock_prompt_title_stealth)
    }

    private fun launchVerificationPrompt(titleRes: Int) {
        if (!::biometricPrompt.isInitialized) {
            clearPendingAction()
            return
        }
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(activity.getString(titleRes))
            .setSubtitle(activity.getString(R.string.plus_app_lock_prompt_subtitle))
            .setAllowedAuthenticators(PlusAppLockPolicy.ALLOWED_AUTHENTICATORS)
            .build()

        isPromptShowing = true
        appLockCoordinator.onInAppVerificationStarted()
        runCatching {
            biometricPrompt.authenticate(promptInfo)
        }.onFailure { throwable ->
            isPromptShowing = false
            clearPendingAction()
            appLockCoordinator.onInAppVerificationFinished(authenticated = false)
            Timber.tag(TAG).e(throwable, "Failed launching biometric verification prompt")
            HisnFeedback.show(
                binding.root,
                R.string.plus_app_lock_unavailable_hint,
                HisnFeedback.Severity.WARNING
            )
        }
    }

    private fun clearPendingAction() {
        pendingToggleEnabled = null
        pendingTimeout = null
    }

    private fun syncSwitch(checked: Boolean) {
        if (binding.switchAppBiometricLock.isChecked == checked) return
        suppressCallbacks = true
        try {
            binding.switchAppBiometricLock.isChecked = checked
        } finally {
            suppressCallbacks = false
        }
    }

    private fun syncTimeoutChip(timeout: PlusAppLockTimeout) {
        val targetChipId = when (timeout) {
            PlusAppLockTimeout.IMMEDIATE -> R.id.chipAppLockImmediate
            PlusAppLockTimeout.SECONDS_30 -> R.id.chipAppLock30s
            PlusAppLockTimeout.MINUTE_1 -> R.id.chipAppLock1m
        }
        if (binding.chipGroupAppLockTimeout.checkedChipId == targetChipId) return
        suppressCallbacks = true
        try {
            binding.chipGroupAppLockTimeout.check(targetChipId)
        } finally {
            suppressCallbacks = false
        }
    }

    private fun isUserDismissError(errorCode: Int): Boolean =
        errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
            errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
            errorCode == BiometricPrompt.ERROR_CANCELED

    companion object {
        private const val TAG = "Hisn_AppLockBinder"
        private const val KEY_HAS_PENDING_TOGGLE = "key_app_lock_has_pending_toggle"
        private const val KEY_PENDING_TOGGLE_ENABLED = "key_app_lock_pending_toggle_enabled"
        private const val KEY_PENDING_TIMEOUT = "key_app_lock_pending_timeout"
        private const val KEY_PROMPT_SHOWING = "key_app_lock_prompt_showing"
    }
}
