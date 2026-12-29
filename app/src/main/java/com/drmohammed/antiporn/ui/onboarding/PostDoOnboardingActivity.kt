package com.drmohammed.antiporn.ui.onboarding

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.ActivityPostDoOnboardingBinding
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.locks.NfcHardwareHelper
import com.drmohammed.antiporn.ui.control.gate.locks.NfcTagScanBottomSheet
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeSetupDialog
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeUnlockDialog
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.QrExportDialog
import com.drmohammed.antiporn.ui.control.qr.QrScannerBottomSheet
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaAppPickerBottomSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

/**
 * 60-second 3-step onboarding flow launched once after Device Owner activation succeeds:
 * 1) Reassurance of active protections + optional inline dev-options teardown.
 * 2) Core key creation (QR / NFC / Random Secret Code) + Hold-to-Confirm Core Protection Wall.
 * 3) Optional Waqfa app selection before entering [MainActivity].
 */
class PostDoOnboardingActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPostDoOnboardingBinding
    private val onboardingStore: PostDoOnboardingStore by inject()
    private val lockStore: SelfControlLockStore by inject()
    private val policyRepository: PolicyRepository by inject()

    private var currentStep: Int = STEP_REASSURANCE
    private var readyLockTypeKey: String? = null
    private var isApplyingCoreWall: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        currentStep = savedInstanceState?.getInt(STATE_STEP, STEP_REASSURANCE) ?: STEP_REASSURANCE
        readyLockTypeKey = savedInstanceState?.getString(STATE_READY_LOCK_TYPE)

        binding = ActivityPostDoOnboardingBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val root = binding.layoutRootPostDoOnboarding
        val baseStart = root.paddingStart
        val baseTop = root.paddingTop
        val baseEnd = root.paddingEnd
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val isRtl = v.layoutDirection == View.LAYOUT_DIRECTION_RTL
            v.setPaddingRelative(
                baseStart + if (isRtl) sys.right else sys.left,
                baseTop + sys.top,
                baseEnd + if (isRtl) sys.left else sys.right,
                baseBottom + sys.bottom
            )
            insets
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isApplyingCoreWall -> return
                    currentStep == STEP_PERSONAL_TOUCH -> renderStep(STEP_KEY_AND_WALL)
                    currentStep == STEP_KEY_AND_WALL -> renderStep(STEP_REASSURANCE)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        setupStep1()
        setupStep2()
        setupStep3()
        registerFragmentResults()
        renderStep(currentStep)
    }

    override fun onResume() {
        super.onResume()
        val devOptsOn = BankingCloakManager.isDeveloperOptionsEnabled(this)
        binding.cardOnboardingDevOpts.isVisible = devOptsOn
        if (devOptsOn) binding.btnOnboardingDisableDevOpts.isEnabled = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_STEP, currentStep)
        readyLockTypeKey?.let { outState.putString(STATE_READY_LOCK_TYPE, it) }
    }

    private fun setupStep1() {
        val devOptsOn = BankingCloakManager.isDeveloperOptionsEnabled(this)
        binding.cardOnboardingDevOpts.isVisible = devOptsOn
        binding.btnOnboardingDisableDevOpts.setOnClickListener {
            binding.btnOnboardingDisableDevOpts.isEnabled = false
            val appCtx = applicationContext ?: this
            lifecycleScope.launch(Dispatchers.IO) {
                val outcome = runCatching { DeveloperOptionsDisabler.tryDisableSilently(appCtx) }
                    .getOrDefault(DeveloperOptionsDisabler.DisableOutcome.FAILED)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    when (outcome) {
                        DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY,
                        DeveloperOptionsDisabler.DisableOutcome.ALREADY_DISABLED -> {
                            binding.cardOnboardingDevOpts.isVisible = false
                            if (currentStep == STEP_REASSURANCE) {
                                HisnFeedback.show(
                                    binding.layoutRootPostDoOnboarding,
                                    R.string.toast_dev_options_disabled_success,
                                    HisnFeedback.Severity.SUCCESS
                                )
                            }
                        }
                        else -> {
                            binding.btnOnboardingDisableDevOpts.isEnabled = true
                            if (currentStep == STEP_REASSURANCE) {
                                val opened = DeveloperOptionsDisabler.openDeveloperSettings(appCtx)
                                BlackBoxRecorder.recordBanking(
                                    appCtx,
                                    "DEV_OPTIONS_FALLBACK_SETTINGS",
                                    isSuccess = opened,
                                    details = "opened=$opened"
                                )
                            }
                        }
                    }
                }
            }
        }
        binding.btnStep1Next.setOnClickListener { renderStep(STEP_KEY_AND_WALL) }
        binding.btnStep1Skip.setOnClickListener { completeAndEnterApp() }
    }

    private fun setupStep2() {
        binding.cardOnboardNfc.isVisible = NfcHardwareHelper.isNfcSupported(this)
        val openQr = { openProtectedKeyFlow(SelfControlLockType.QR_CODE) }
        val openNfc = { openProtectedKeyFlow(SelfControlLockType.NFC_TAG) }
        val openSecret = { openProtectedKeyFlow(SelfControlLockType.RANDOM_SECRET_CODE) }

        binding.cardOnboardQr.setOnClickListener { openQr() }
        binding.btnOnboardQr.setOnClickListener { openQr() }
        binding.cardOnboardNfc.setOnClickListener { openNfc() }
        binding.btnOnboardNfc.setOnClickListener { openNfc() }
        binding.cardOnboardSecret.setOnClickListener { openSecret() }
        binding.btnOnboardSecret.setOnClickListener { openSecret() }

        binding.btnHoldLockCoreWall.setIdleLabel(getString(R.string.onboard_hold_lock_core_wall))
        binding.btnHoldLockCoreWall.onConfirmed = { applyCoreWallAndAdvance() }
        binding.btnStep2Skip.setOnClickListener {
            if (!isApplyingCoreWall) renderStep(STEP_PERSONAL_TOUCH)
        }
        refreshKeyReadyCard()
    }

    private fun openProtectedKeyFlow(keyType: SelfControlLockType) {
        if (isApplyingCoreWall) return
        lifecycleScope.launch {
            val isUsed = withContext(Dispatchers.IO) { lockStore.isLockTypeUsedAnywhere(keyType) }
            if (isFinishing || isDestroyed) return@launch
            if (!isUsed) {
                launchKeySetup(keyType)
                return@launch
            }
            val shown = when (keyType) {
                SelfControlLockType.QR_CODE -> supportFragmentManager.showSafely(QrScannerBottomSheet.TAG) {
                    QrScannerBottomSheet.newInstance(REQ_ONBOARD_VERIFY_QR, deferEmergencyCompletion = false)
                }
                SelfControlLockType.NFC_TAG -> supportFragmentManager.showSafely(NfcTagScanBottomSheet.TAG) {
                    NfcTagScanBottomSheet.newInstance(NfcTagScanBottomSheet.MODE_VERIFY, REQ_ONBOARD_VERIFY_NFC, deferEmergencyCompletion = false)
                }
                SelfControlLockType.RANDOM_SECRET_CODE -> supportFragmentManager.showSafely(SecretCodeUnlockDialog.TAG) {
                    SecretCodeUnlockDialog.newInstance(REQ_ONBOARD_VERIFY_SECRET, deferEmergencyCompletion = false)
                }
                else -> false
            }
            if (shown) {
                HisnFeedback.show(
                    binding.layoutRootPostDoOnboarding,
                    R.string.lock_vault_key_change_auth_required,
                    HisnFeedback.Severity.WARNING
                )
            }
        }
    }

    private fun launchKeySetup(keyType: SelfControlLockType) {
        when (keyType) {
            SelfControlLockType.QR_CODE ->
                supportFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
            SelfControlLockType.NFC_TAG ->
                supportFragmentManager.showSafely(NfcTagScanBottomSheet.TAG) {
                    NfcTagScanBottomSheet.newInstance(NfcTagScanBottomSheet.MODE_REGISTER, REQ_ONBOARD_NFC)
                }
            SelfControlLockType.RANDOM_SECRET_CODE ->
                supportFragmentManager.showSafely(SecretCodeSetupDialog.TAG) {
                    SecretCodeSetupDialog.newInstance(REQ_ONBOARD_SECRET)
                }
            else -> Unit
        }
    }

    private fun applyCoreWallAndAdvance() {
        if (isApplyingCoreWall) return
        val lockType = SelfControlLockType.fromKey(readyLockTypeKey) ?: run {
            renderStep(STEP_PERSONAL_TOUCH)
            return
        }
        if (!DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) return
        isApplyingCoreWall = true
        binding.btnHoldLockCoreWall.isEnabled = false
        binding.btnStep2Skip.isEnabled = false
        lifecycleScope.launch {
            try {
                val (result, isProtected) = withContext(Dispatchers.IO) {
                    val res = CoreProtectionWallSpec.applyKeyToCoreWall(lockStore, lockType)
                    res to CoreProtectionWallSpec.isCoreWallProtected(lockStore)
                }
                if (isFinishing || isDestroyed) return@launch
                if (result.failedCount > 0 || (result.appliedCount == 0 && !isProtected)) {
                    HisnFeedback.show(
                        binding.layoutRootPostDoOnboarding,
                        R.string.toast_self_policy_save_failed,
                        HisnFeedback.Severity.ERROR
                    )
                    return@launch
                }
                HisnFeedback.show(
                    binding.layoutRootPostDoOnboarding,
                    getString(R.string.vault_core_wall_applied_success, result.appliedCount),
                    HisnFeedback.Severity.SUCCESS
                )
                renderStep(STEP_PERSONAL_TOUCH)
            } finally {
                isApplyingCoreWall = false
                if (!isFinishing && !isDestroyed) {
                    binding.btnHoldLockCoreWall.isEnabled = true
                    binding.btnStep2Skip.isEnabled = true
                }
            }
        }
    }

    private fun setupStep3() {
        updateWaqfaSummary()
        binding.btnOnboardOpenWaqfaPicker.setOnClickListener {
            val currentTargets = policyRepository.getCurrentPolicy().waqfaConfig.targetPackages
            supportFragmentManager.showSafely(WaqfaAppPickerBottomSheet.TAG) {
                WaqfaAppPickerBottomSheet.newInstance(
                    isRemote = false,
                    wardId = "",
                    initialTargets = currentTargets
                )
            }
        }
        binding.btnStep3Finish.setOnClickListener { completeAndEnterApp() }
    }

    private fun registerFragmentResults() {
        supportFragmentManager.setFragmentResultListener(REQ_ONBOARD_VERIFY_QR, this) { _, bundle ->
            if (bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_VERIFIED, false) ||
                bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
            ) launchKeySetup(SelfControlLockType.QR_CODE)
        }
        supportFragmentManager.setFragmentResultListener(REQ_ONBOARD_VERIFY_NFC, this) { _, bundle ->
            if (bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_VERIFIED, false) ||
                bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
            ) launchKeySetup(SelfControlLockType.NFC_TAG)
        }
        supportFragmentManager.setFragmentResultListener(REQ_ONBOARD_VERIFY_SECRET, this) { _, bundle ->
            if (bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_VERIFIED, false) ||
                bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_EMERGENCY_BYPASS, false)
            ) launchKeySetup(SelfControlLockType.RANDOM_SECRET_CODE)
        }
        supportFragmentManager.setFragmentResultListener(
            QrExportDialog.REQUEST_KEY_SETUP_COMPLETED,
            this
        ) { _, bundle ->
            if (bundle.getBoolean(QrExportDialog.RESULT_KEY_ENABLED, false)) {
                markKeyConfigured(SelfControlLockType.QR_CODE)
            }
        }
        supportFragmentManager.setFragmentResultListener(REQ_ONBOARD_NFC, this) { _, bundle ->
            if (bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_REGISTERED, false)) {
                markKeyConfigured(SelfControlLockType.NFC_TAG)
            }
        }
        supportFragmentManager.setFragmentResultListener(REQ_ONBOARD_SECRET, this) { _, bundle ->
            if (bundle.getBoolean(SecretCodeSetupDialog.RESULT_KEY_CONFIGURED, false)) {
                markKeyConfigured(SelfControlLockType.RANDOM_SECRET_CODE)
            }
        }
        supportFragmentManager.setFragmentResultListener(
            WaqfaAppPickerBottomSheet.REQUEST_KEY,
            this
        ) { _, bundle ->
            val selected = bundle.getStringArrayList(WaqfaAppPickerBottomSheet.RESULT_TARGETS)
                ?.toSet() ?: return@setFragmentResultListener
            lifecycleScope.launch(Dispatchers.IO) {
                val saved = policyRepository.mergeAndSaveSelfPolicyPatch { base ->
                    base.copy(
                        waqfaConfig = base.waqfaConfig.copy(
                            isEnabled = selected.isNotEmpty() || base.waqfaConfig.isEnabled,
                            targetPackages = selected
                        )
                    )
                }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (saved != null) {
                        updateWaqfaSummary()
                        HisnFeedback.show(binding.layoutRootPostDoOnboarding, R.string.onboard_waqfa_saved, HisnFeedback.Severity.SUCCESS)
                    } else {
                        HisnFeedback.show(binding.layoutRootPostDoOnboarding, R.string.toast_self_policy_save_failed, HisnFeedback.Severity.ERROR)
                    }
                }
            }
        }
    }

    private fun markKeyConfigured(lockType: SelfControlLockType) {
        readyLockTypeKey = lockType.storageKey
        refreshKeyReadyCard()
    }

    private fun refreshKeyReadyCard() {
        val hasKey = SelfControlLockType.fromKey(readyLockTypeKey) != null
        binding.cardOnboardKeyReady.isVisible = hasKey
    }

    private fun updateWaqfaSummary() {
        val count = policyRepository.getCurrentPolicy().waqfaConfig.targetPackages.size
        binding.tvOnboardWaqfaSummary.text = if (count > 0) {
            getString(R.string.onboard_step3_waqfa_count, count)
        } else {
            getString(R.string.onboard_step3_waqfa_desc)
        }
    }

    private fun renderStep(step: Int) {
        currentStep = step.coerceIn(STEP_REASSURANCE, STEP_PERSONAL_TOUCH)
        binding.layoutOnboardingStep1.isVisible = currentStep == STEP_REASSURANCE
        binding.layoutOnboardingStep2.isVisible = currentStep == STEP_KEY_AND_WALL
        binding.layoutOnboardingStep3.isVisible = currentStep == STEP_PERSONAL_TOUCH
        binding.progressOnboarding.progress = currentStep
        binding.tvOnboardingStepLabel.text = getString(R.string.onboard_step_indicator, currentStep, TOTAL_STEPS)
    }

    private fun completeAndEnterApp() {
        if (isApplyingCoreWall) return
        onboardingStore.markCompleted()
        startActivity(Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        finish()
    }

    companion object {
        private const val STEP_REASSURANCE = 1
        private const val STEP_KEY_AND_WALL = 2
        private const val STEP_PERSONAL_TOUCH = 3
        private const val TOTAL_STEPS = 3

        private const val STATE_STEP = "state_onboard_step"
        private const val STATE_READY_LOCK_TYPE = "state_onboard_ready_lock_type"
        private const val REQ_ONBOARD_NFC = "req_onboard_nfc"
        private const val REQ_ONBOARD_SECRET = "req_onboard_secret"
        private const val REQ_ONBOARD_VERIFY_QR = "req_onboard_verify_qr"
        private const val REQ_ONBOARD_VERIFY_NFC = "req_onboard_verify_nfc"
        private const val REQ_ONBOARD_VERIFY_SECRET = "req_onboard_verify_secret"
    }
}
