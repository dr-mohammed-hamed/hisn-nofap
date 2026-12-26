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
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityGuardianSelfControlSettingsBinding
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Modern, Minimalist Activity for Supervisors to configure Granular Self-Control
 * permissions for their ward, and manage remote QR lock resets.
 */
class GuardianSelfControlSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGuardianSelfControlSettingsBinding
    private lateinit var locksViewBinder: GuardianSelfControlLocksViewBinder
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
        val parsed = RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON)

        if (wardId.isBlank() || parsed == null) {
            Timber.tag(TAG).e("Refusing launch: missing/invalid EXTRA_WARD_ID or policy handoff")
            Toast.makeText(applicationContext, getString(R.string.toast_guardian_policy_save_failed), Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val newlyInitialized = viewModel.initialize(wardId, parsed)
        if (newlyInitialized && savedInstanceState != null) {
            viewModel.restoreFromSavedState(savedInstanceState)
        }

        setupToolbar()
        locksViewBinder = GuardianSelfControlLocksViewBinder(this, binding) { lockKey, lockLabel ->
            if (viewModel.uiState.value.isPushing) return@GuardianSelfControlLocksViewBinder
            locksViewBinder.showResetConfirmationDialog(REQ_RESET_WARD_QR, TAG_RESET_WARD_QR, lockKey, lockLabel)
        }
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_RESET_WARD_QR, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                val target = bundle.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD)
                    ?.getString(GuardianSelfControlLocksViewBinder.EXTRA_RESET_TARGET)
                    ?: DevicePolicyBundle.REMOTE_LOCK_RESET_ALL
                setControlsEnabled(false)
                viewModel.executeRemoteLockReset(target)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.startPolicyListener()
    }

    override fun onStop() {
        viewModel.stopPolicyListener()
        super.onStop()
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
                        if (!state.isPushing && state.currentPolicy != lastBoundPolicy) {
                            lastBoundPolicy = state.currentPolicy
                            bindPolicyToViews(state.currentPolicy)
                        }
                        setControlsEnabled(!state.isPushing, state.currentPolicy)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is GuardianSelfControlEvent.ShowToastRes -> {
                                val isOfflineFail = event.resId == R.string.toast_guardian_policy_save_failed && (
                                    !NetworkConnectivityMonitor.isOnlineNow(this@GuardianSelfControlSettingsActivity) ||
                                        PolicyRepository.getInstance(this@GuardianSelfControlSettingsActivity).lastRemotePushFailureWasOffline
                                    )
                                if (isOfflineFail) {
                                    HisnFeedback.show(
                                        binding.root,
                                        R.string.toast_remote_save_offline_draft_kept,
                                        HisnFeedback.Severity.WARNING
                                    )
                                } else {
                                    val severity = if (event.resId == R.string.toast_guardian_policy_save_failed) {
                                        HisnFeedback.Severity.ERROR
                                    } else {
                                        HisnFeedback.Severity.INFO
                                    }
                                    HisnFeedback.show(
                                        binding.root,
                                        event.resId,
                                        severity
                                    )
                                }
                            }
                            is GuardianSelfControlEvent.RevertSwitchesToPolicy -> {
                                val state = viewModel.uiState.value
                                if (!state.isPushing) {
                                    lastBoundPolicy = state.currentPolicy
                                }
                                bindPolicyToViews(state.currentPolicy)
                                setControlsEnabled(!state.isPushing, state.currentPolicy)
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
        binding.switchPermLockSettings.isChecked = policy.selfControlLockSettingsAllowed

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
        binding.switchPermLockSettings.isEnabled = isMasterAllowed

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
        binding.cardPermLockSettings.isEnabled = isMasterAllowed
    }

    private fun setControlsEnabled(
        enabled: Boolean,
        policy: DevicePolicyBundle = viewModel.uiState.value.currentPolicy
    ) {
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
            binding.switchPermLockSettings.isEnabled = false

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
            binding.cardPermLockSettings.isEnabled = false
        }
        locksViewBinder.bind(policy, enabled)
    }

    private fun bindPermCard(card: android.view.View, toggle: android.view.View) {
        card.setOnClickListener {
            if (!viewModel.uiState.value.isPushing && toggle.isEnabled) toggle.performClick()
        }
    }

    private fun setupListeners() {
        binding.cardMasterSelfControl.setOnClickListener {
            if (!viewModel.uiState.value.isPushing) binding.switchMasterSelfControl.performClick()
        }
        bindPermCard(binding.cardPermCurfew, binding.switchPermCurfew)
        bindPermCard(binding.cardPermWeb, binding.switchPermWeb)
        bindPermCard(binding.cardPermApps, binding.switchPermApps)
        bindPermCard(binding.cardPermWaqfa, binding.switchPermWaqfa)
        bindPermCard(binding.cardPermPageShield, binding.switchPermPageShield)
        bindPermCard(binding.cardPermWordShield, binding.switchPermWordShield)
        bindPermCard(binding.cardPermHiddenBrowser, binding.switchPermHiddenBrowser)
        bindPermCard(binding.cardPermNewApps, binding.switchPermNewApps)
        bindPermCard(binding.cardPermFortresses, binding.switchPermFortresses)
        bindPermCard(binding.cardPermFortressUnlock, binding.switchPermFortressUnlock)
        bindPermCard(binding.cardPermOtherSettings, binding.switchPermOtherSettings)
        bindPermCard(binding.cardPermLockSettings, binding.switchPermLockSettings)

        binding.switchMasterSelfControl.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            updateGranularContainerState(isChecked)
            pushUpdatedPolicy { it.copy(isSelfControlAllowed = isChecked) }
        }

        binding.switchPermCurfew.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlCurfewAllowed = isChecked) }
        }

        binding.switchPermWeb.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlWebAllowed = isChecked) }
        }

        binding.switchPermApps.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlAppsAllowed = isChecked) }
        }

        binding.switchPermWaqfa.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlWaqfaAllowed = isChecked) }
        }

        binding.switchPermPageShield.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlPageShieldAllowed = isChecked) }
        }

        binding.switchPermWordShield.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlWordShieldAllowed = isChecked) }
        }

        binding.switchPermHiddenBrowser.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlHiddenBrowserAllowed = isChecked) }
        }

        binding.switchPermNewApps.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlNewAppsAllowed = isChecked) }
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

        binding.switchPermLockSettings.setOnCheckedChangeListener { _, isChecked ->
            if (isBinding) return@setOnCheckedChangeListener
            pushUpdatedPolicy { it.copy(selfControlLockSettingsAllowed = isChecked) }
        }

        binding.btnResetWardQrLock.setOnClickListener {
            if (viewModel.uiState.value.isPushing) return@setOnClickListener
            locksViewBinder.showResetConfirmationDialog(
                REQ_RESET_WARD_QR,
                TAG_RESET_WARD_QR,
                DevicePolicyBundle.REMOTE_LOCK_RESET_ALL
            )
        }
    }

    /** main's entry point, backed by dev's mutex/NonCancellable ViewModel implementation. */
    private fun pushUpdatedPolicy(updater: (DevicePolicyBundle) -> DevicePolicyBundle) {
        setControlsEnabled(false)
        viewModel.pushPolicyChange(updater)
    }

    private fun navigateBackWithResult() {
        val currentPolicy = viewModel.uiState.value.currentPolicy
        val resultIntent = Intent().apply {
            RemotePolicyHandoffCache.writeToIntent(this, currentPolicy, EXTRA_POLICY_JSON)
        }
        setResult(Activity.RESULT_OK, resultIntent)
        finish()
    }
}
