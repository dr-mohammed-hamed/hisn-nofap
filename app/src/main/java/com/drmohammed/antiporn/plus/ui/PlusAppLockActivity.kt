package com.drmohammed.antiporn.plus.ui

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusAppLockBinding
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusAppLockCoordinator
import com.drmohammed.antiporn.plus.domain.PlusAppLockPolicy
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.ui.common.HisnFeedback
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Full-screen biometric / device-credential lock overlay for Hisn Plus.
 * Uses `FLAG_SECURE` to prevent sensitive previews in Recents and adapts copy
 * to stealth mode when a stealth launcher icon is active.
 */
class PlusAppLockActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlusAppLockBinding
    private val appLockCoordinator: PlusAppLockCoordinator by inject()
    private val appearanceStore: PlusAppearanceStore by inject()
    private val entitlementManager: PlusEntitlementManager by inject()

    private var biometricPrompt: BiometricPrompt? = null
    private var isPromptShowing: Boolean = false
    private var hasAttemptedAutoPrompt: Boolean = false
    private var autoPromptRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityPlusAppLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootAppLock) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        hasAttemptedAutoPrompt = savedInstanceState?.getBoolean(KEY_AUTO_PROMPT_ATTEMPTED, false) ?: false
        isPromptShowing = savedInstanceState?.getBoolean(KEY_PROMPT_SHOWING, false) ?: false

        // Eagerly construct BiometricPrompt in onCreate so retained BiometricFragment
        // reattaches callbacks cleanly across configuration changes.
        biometricPrompt = createBiometricPrompt()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    moveTaskToBack(true)
                }
            }
        )

        binding.btnRetryUnlock.setOnClickListener {
            launchBiometricPrompt()
        }

        bindBrandingCopy()
        if (!isLockStillRequired()) {
            finishWithoutUnlock()
            return
        }
        if (appLockCoordinator.isSessionCurrentlyUnlocked()) {
            finishWithoutTransition()
            return
        }
        appLockCoordinator.onLockScreenCreated(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_AUTO_PROMPT_ATTEMPTED, hasAttemptedAutoPrompt)
        outState.putBoolean(KEY_PROMPT_SHOWING, isPromptShowing)
    }

    override fun onStart() {
        super.onStart()
        if (!isLockStillRequired()) {
            finishWithoutUnlock()
            return
        }
        if (appLockCoordinator.isSessionCurrentlyUnlocked()) {
            finishWithoutTransition()
            return
        }
        appLockCoordinator.onLockScreenStarted(this)

        if (appLockCoordinator.shouldFailOpen(this)) {
            Timber.tag(TAG).w("Fail-open in PlusAppLockActivity: no biometric/device credential enrolled")
            unlockAndFinish()
            return
        }

        bindBrandingCopy()
        if (!hasAttemptedAutoPrompt && !isPromptShowing) {
            hasAttemptedAutoPrompt = true
            clearAutoPromptRunnable()
            val runnable = Runnable {
                autoPromptRunnable = null
                if (!isFinishing && !isDestroyed && !isPromptShowing &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) {
                    launchBiometricPrompt()
                } else if (!isPromptShowing) {
                    hasAttemptedAutoPrompt = false
                }
            }
            autoPromptRunnable = runnable
            binding.root.post(runnable)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isLockStillRequired()) {
            finishWithoutUnlock()
            return
        }
        if (appLockCoordinator.isSessionCurrentlyUnlocked()) {
            finishWithoutTransition()
        }
    }

    override fun onStop() {
        clearAutoPromptRunnable()
        super.onStop()
    }

    override fun onDestroy() {
        clearAutoPromptRunnable()
        biometricPrompt = null
        appLockCoordinator.onLockScreenDestroyed(this)
        super.onDestroy()
    }

    private fun clearAutoPromptRunnable() {
        val pending = autoPromptRunnable ?: return
        autoPromptRunnable = null
        if (::binding.isInitialized) {
            binding.root.removeCallbacks(pending)
        }
    }

    private fun isLockStillRequired(): Boolean {
        val isPlusActive = entitlementManager.isPlusActiveNow()
        val isLockEnabled = appearanceStore.currentPrefs().appBiometricLockEnabled
        return PlusAppLockPolicy.isLockFeatureActive(isPlusActive, isLockEnabled)
    }

    private fun isStealthActive(): Boolean {
        val isPlusActive = entitlementManager.isPlusActiveNow()
        return isPlusActive && PlusAppLockPolicy.isStealthIcon(appearanceStore.currentPrefs().iconId)
    }

    private fun bindBrandingCopy() {
        val titleRes = if (isStealthActive()) {
            R.string.plus_app_lock_screen_title_stealth
        } else {
            R.string.plus_app_lock_screen_title_branded
        }
        binding.tvAppLockTitle.setText(titleRes)
    }

    private fun launchBiometricPrompt() {
        if (isFinishing || isDestroyed || isPromptShowing) return

        if (appLockCoordinator.shouldFailOpen(this)) {
            Timber.tag(TAG).w("Fail-open before prompt: no biometric/device credential enrolled")
            unlockAndFinish()
            return
        }

        val promptTitle = getString(
            if (isStealthActive()) {
                R.string.plus_app_lock_prompt_title_stealth
            } else {
                R.string.plus_app_lock_prompt_title_branded
            }
        )

        val prompt = biometricPrompt ?: createBiometricPrompt().also { biometricPrompt = it }
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(promptTitle)
            .setSubtitle(getString(R.string.plus_app_lock_prompt_subtitle))
            .setAllowedAuthenticators(PlusAppLockPolicy.ALLOWED_AUTHENTICATORS)
            .build()

        isPromptShowing = true
        runCatching {
            prompt.authenticate(promptInfo)
        }.onFailure { throwable ->
            isPromptShowing = false
            Timber.tag(TAG).e(throwable, "Failed starting BiometricPrompt")
            HisnFeedback.show(
                binding.root,
                R.string.plus_app_lock_unavailable_hint,
                HisnFeedback.Severity.WARNING
            )
        }
    }

    private fun createBiometricPrompt(): BiometricPrompt {
        val executor = ContextCompat.getMainExecutor(this)
        return BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    isPromptShowing = false
                    if (isFinishing || isDestroyed) return
                    unlockAndFinish()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    isPromptShowing = false
                    if (isFinishing || isDestroyed) return
                    if (isPotentialFailOpenError(errorCode) && appLockCoordinator.shouldFailOpen(this@PlusAppLockActivity)) {
                        Timber.tag(TAG).w("Fail-open on BiometricPrompt error=%d (device insecure)", errorCode)
                        unlockAndFinish()
                        return
                    }
                    if (isUserDismissError(errorCode)) {
                        return
                    }
                    val message = errString.toString().takeIf { it.isNotBlank() }
                        ?: getString(R.string.plus_app_lock_auth_failed)
                    HisnFeedback.show(binding.root, message, HisnFeedback.Severity.WARNING)
                }

                override fun onAuthenticationFailed() {
                    if (isFinishing || isDestroyed) return
                    HisnFeedback.show(
                        binding.root,
                        R.string.plus_app_lock_auth_failed,
                        HisnFeedback.Severity.WARNING
                    )
                }
            }
        )
    }

    private fun isUserDismissError(errorCode: Int): Boolean =
        errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
            errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
            errorCode == BiometricPrompt.ERROR_CANCELED

    private fun isPotentialFailOpenError(errorCode: Int): Boolean =
        errorCode == BiometricPrompt.ERROR_NO_BIOMETRICS ||
            errorCode == BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL ||
            errorCode == BiometricPrompt.ERROR_HW_NOT_PRESENT

    private fun unlockAndFinish() {
        appLockCoordinator.markSessionUnlocked()
        finishWithoutTransition()
    }

    private fun finishWithoutUnlock() {
        finishWithoutTransition()
    }

    private fun finishWithoutTransition() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val TAG = "Hisn_AppLockActivity"
        private const val KEY_AUTO_PROMPT_ATTEMPTED = "key_auto_prompt_attempted"
        private const val KEY_PROMPT_SHOWING = "key_prompt_showing"
    }
}
