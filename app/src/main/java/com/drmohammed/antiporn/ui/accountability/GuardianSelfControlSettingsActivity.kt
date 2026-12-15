package com.drmohammed.antiporn.ui.accountability

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.databinding.ActivityGuardianSelfControlSettingsBinding
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Modern, Minimalist Activity for Supervisors to configure Granular Self-Control
 * permissions for their ward, and manage remote QR lock resets.
 */
class GuardianSelfControlSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGuardianSelfControlSettingsBinding
    private val viewModel: GuardianSelfControlSettingsViewModel by viewModel()

    private var isBinding = false
    private var lastBoundPolicy: DevicePolicyBundle? = null

    companion object {
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        private const val TAG = "GuardianSelfControl"
        private const val REQ_RESET_WARD_QR = "req_guardian_reset_ward_qr"
        private const val TAG_RESET_WARD_QR = "tag_guardian_reset_ward_qr"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityGuardianSelfControlSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()

        val wardId = intent.getStringExtra(EXTRA_WARD_ID).orEmpty()
        val policyJson = intent.getStringExtra(EXTRA_POLICY_JSON)

        if (wardId.isBlank() || policyJson.isNullOrBlank()) {
            Timber.tag(TAG).e("Refusing launch: missing EXTRA_WARD_ID or EXTRA_POLICY_JSON")
            Toast.makeText(applicationContext, R.string.toast_guardian_policy_save_failed, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val parsed = DevicePolicyBundle.fromJsonOrNull(policyJson)
        if (parsed == null) {
            Timber.tag(TAG).e("Refusing launch: invalid EXTRA_POLICY_JSON")
            Toast.makeText(applicationContext, R.string.toast_guardian_policy_save_failed, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val newlyInitialized = viewModel.initialize(wardId, parsed)
        if (newlyInitialized && savedInstanceState != null) {
            viewModel.restoreFromSavedState(savedInstanceState)
        }

        setupToolbar()
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_RESET_WARD_QR, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.executeRemoteQrReset()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        viewModel.writeToSavedState(outState)
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootSelfControlSettings) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbarSelfControlSettings.setNavigationOnClickListener {
            if (!viewModel.uiState.value.isPushing) {
                navigateBackWithResult()
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!viewModel.uiState.value.isPushing) {
                    navigateBackWithResult()
                }
            }
        })
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        if (state.currentPolicy != lastBoundPolicy) {
                            lastBoundPolicy = state.currentPolicy
                            bindPolicyToViews(state.currentPolicy)
                        }
                        setControlsEnabled(!state.isPushing)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is GuardianSelfControlEvent.ShowToastRes -> {
                                Toast.makeText(
                                    this@GuardianSelfControlSettingsActivity,
                                    event.resId,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            is GuardianSelfControlEvent.RevertSwitchesToPolicy -> {
                                bindPolicyToViews(viewModel.uiState.value.currentPolicy)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun bindPolicyToViews(policy: DevicePolicyBundle) {
        isBinding = true
        binding.switchMasterSelfControl.isChecked = policy.isSelfControlAllowed
        binding.switchPermCurfew.isChecked = policy.selfControlCurfewAllowed
        binding.switchPermWeb.isChecked = policy.selfControlWebAllowed
        binding.switchPermApps.isChecked = policy.selfControlAppsAllowed
        binding.switchPermWaqfa.isChecked = policy.selfControlWaqfaAllowed
        binding.switchPermPageShield.isChecked = policy.selfControlPageShieldAllowed
        binding.switchPermWordShield.isChecked = policy.selfControlWordShieldAllowed
        binding.switchPermHiddenBrowser.isChecked = policy.selfControlHiddenBrowserAllowed
        binding.switchPermNewApps.isChecked = policy.selfControlNewAppsAllowed
        binding.switchPermFortresses.isChecked = policy.selfControlFortressesAllowed
        binding.switchPermFortressUnlock.isChecked = policy.selfControlFortressUnlockAllowed
        binding.switchPermOtherSettings.isChecked = policy.selfControlOtherSettingsAllowed

        updateGranularContainerState(policy.isSelfControlAllowed)
        isBinding = false
    }

    private fun updateGranularContainerState(isMasterAllowed: Boolean) {
        binding.layoutGranularContainer.alpha = if (isMasterAllowed) 1.0f else 0.45f
        binding.switchPermCurfew.isEnabled = isMasterAllowed
        binding.switchPermWeb.isEnabled = isMasterAllowed
        binding.switchPermApps.isEnabled = isMasterAllowed
        binding.switchPermWaqfa.isEnabled = isMasterAllowed
        binding.switchPermPageShield.isEnabled = isMasterAllowed
        binding.switchPermWordShield.isEnabled = isMasterAllowed
        binding.switchPermHiddenBrowser.isEnabled = isMasterAllowed
        binding.switchPermNewApps.isEnabled = isMasterAllowed
        binding.switchPermFortresses.isEnabled = isMasterAllowed
        binding.switchPermFortressUnlock.isEnabled = isMasterAllowed
        binding.switchPermOtherSettings.isEnabled = isMasterAllowed

        binding.cardPermCurfew.isEnabled = isMasterAllowed
        binding.cardPermWeb.isEnabled = isMasterAllowed
        binding.cardPermApps.isEnabled = isMasterAllowed
        binding.cardPermWaqfa.isEnabled = isMasterAllowed
        binding.cardPermPageShield.isEnabled = isMasterAllowed
        binding.cardPermWordShield.isEnabled = isMasterAllowed
        binding.cardPermHiddenBrowser.isEnabled = isMasterAllowed
        binding.cardPermNewApps.isEnabled = isMasterAllowed
        binding.cardPermFortresses.isEnabled = isMasterAllowed
        binding.cardPermFortressUnlock.isEnabled = isMasterAllowed
        binding.cardPermOtherSettings.isEnabled = isMasterAllowed
    }

    private fun setControlsEnabled(enabled: Boolean) {
        binding.switchMasterSelfControl.isEnabled = enabled
        binding.cardMasterSelfControl.isEnabled = enabled
        if (enabled && binding.switchMasterSelfControl.isChecked) {
            updateGranularContainerState(true)
        } else if (!enabled) {
            binding.switchPermCurfew.isEnabled = false
            binding.switchPermWeb.isEnabled = false
            binding.switchPermApps.isEnabled = false
            binding.switchPermWaqfa.isEnabled = false
            binding.switchPermPageShield.isEnabled = false
            binding.switchPermWordShield.isEnabled = false
            binding.switchPermHiddenBrowser.isEnabled = false
            binding.switchPermNewApps.isEnabled = false
            binding.switchPermFortresses.isEnabled = false
            binding.switchPermFortressUnlock.isEnabled = false
            binding.switchPermOtherSettings.isEnabled = false

            binding.cardPermCurfew.isEnabled = false
            binding.cardPermWeb.isEnabled = false
            binding.cardPermApps.isEnabled = false
            binding.cardPermWaqfa.isEnabled = false
            binding.cardPermPageShield.isEnabled = false
            binding.cardPermWordShield.isEnabled = false
            binding.cardPermHiddenBrowser.isEnabled = false
            binding.cardPermNewApps.isEnabled = false
            binding.cardPermFortresses.isEnabled = false
            binding.cardPermFortressUnlock.isEnabled = false
            binding.cardPermOtherSettings.isEnabled = false
        }
        binding.btnResetWardQrLock.isEnabled = enabled
    }

    private fun setupListeners() {
        binding.cardMasterSelfControl.setOnClickListener {
            if (!viewModel.uiState.value.isPushing) binding.switchMasterSelfControl.performClick()
        }

        binding.cardPermCurfew.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermCurfew.isEnabled) {
                binding.switchPermCurfew.performClick()
            }
        }

        binding.cardPermWeb.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermWeb.isEnabled) {
                binding.switchPermWeb.performClick()
            }
        }

        binding.cardPermApps.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermApps.isEnabled) {
                binding.switchPermApps.performClick()
            }
        }

        binding.cardPermWaqfa.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermWaqfa.isEnabled) {
                binding.switchPermWaqfa.performClick()
            }
        }

        binding.cardPermPageShield.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermPageShield.isEnabled) {
                binding.switchPermPageShield.performClick()
            }
        }

        binding.cardPermWordShield.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermWordShield.isEnabled) {
                binding.switchPermWordShield.performClick()
            }
        }

        binding.cardPermHiddenBrowser.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermHiddenBrowser.isEnabled) {
                binding.switchPermHiddenBrowser.performClick()
            }
        }

        binding.cardPermNewApps.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermNewApps.isEnabled) {
                binding.switchPermNewApps.performClick()
            }
        }

        binding.cardPermFortresses.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermFortresses.isEnabled) binding.switchPermFortresses.performClick()
        }

        binding.cardPermFortressUnlock.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermFortressUnlock.isEnabled) binding.switchPermFortressUnlock.performClick()
        }

        binding.cardPermOtherSettings.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && binding.switchPermOtherSettings.isEnabled) binding.switchPermOtherSettings.performClick()
        }

        binding.switchMasterSelfControl.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            updateGranularContainerState(isChecked)
            viewModel.pushPolicyChange { it.copy(isSelfControlAllowed = isChecked) }
        }

        binding.switchPermCurfew.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlCurfewAllowed = isChecked) }
        }

        binding.switchPermWeb.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlWebAllowed = isChecked) }
        }

        binding.switchPermApps.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlAppsAllowed = isChecked) }
        }

        binding.switchPermWaqfa.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlWaqfaAllowed = isChecked) }
        }

        binding.switchPermPageShield.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlPageShieldAllowed = isChecked) }
        }

        binding.switchPermWordShield.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlWordShieldAllowed = isChecked) }
        }

        binding.switchPermHiddenBrowser.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlHiddenBrowserAllowed = isChecked) }
        }

        binding.switchPermNewApps.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            viewModel.pushPolicyChange { it.copy(selfControlNewAppsAllowed = isChecked) }
        }

        binding.switchPermFortresses.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlFortressesAllowed = isChecked) }
        }

        binding.switchPermFortressUnlock.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlFortressUnlockAllowed = isChecked) }
        }

        binding.switchPermOtherSettings.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlOtherSettingsAllowed = isChecked) }
        }

        binding.btnResetWardQrLock.setOnClickListener {
            showResetWardQrConfirmationDialog()
        }
    }

    /** main's entry point, backed by dev's mutex/NonCancellable ViewModel implementation. */
    private fun pushUpdatedPolicy(updater: (DevicePolicyBundle) -> DevicePolicyBundle) {
        viewModel.pushPolicyChange(updater)
    }

    private fun showResetWardQrConfirmationDialog() {
        if (isFinishing || isDestroyed) return
        // dev's rotation-safe path: the Fragment Result listener calls viewModel.executeRemoteQrReset.
        supportFragmentManager.showSafely(TAG_RESET_WARD_QR) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_RESET_WARD_QR,
                titleRes = R.string.dialog_reset_ward_qr_title,
                messageRes = R.string.dialog_reset_ward_qr_msg,
                positiveRes = R.string.btn_reset_ward_qr_lock,
                negativeRes = R.string.dialog_btn_cancel
            )
        }
    }

    private fun navigateBackWithResult() {
        val json = viewModel.uiState.value.currentPolicy.toJson()
        val resultIntent = Intent().apply {
            putExtra(EXTRA_POLICY_JSON, json)
            // main's Fortress-related key, carried alongside dev's ViewModel-backed policy.
            putExtra(FortressesListActivity.EXTRA_UPDATED_POLICY_JSON, json)
        }
        setResult(Activity.RESULT_OK, resultIntent)
        finish()
    }
}
