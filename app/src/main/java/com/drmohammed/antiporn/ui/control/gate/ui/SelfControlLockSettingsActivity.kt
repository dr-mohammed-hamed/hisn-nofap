package com.drmohammed.antiporn.ui.control.gate.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.ActivitySelfControlLockSettingsBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.locks.NfcHardwareHelper
import com.drmohammed.antiporn.ui.control.gate.locks.NfcTagScanBottomSheet
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeSetupDialog
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.QrExportDialog
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import com.google.android.material.chip.Chip
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

class SelfControlLockSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySelfControlLockSettingsBinding
    private val viewModel: SelfControlLockSettingsViewModel by viewModel()
    private var isRendering = false
    private var isAuthenticatedSession = false
    private val chipIdsByHours = mutableMapOf<Int, Int>()
    private val lockStore: com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore by inject()
    private val qrManager: SelfControlQrManager by lazy {
        SelfControlQrManager.getInstance(applicationContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry.isSectionPermitted(this, com.drmohammed.antiporn.ui.control.gate.SelfControlSection.LOCK_SETTINGS)) {
            Toast.makeText(applicationContext, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish(); return
        }
        TrustedTimeProvider.initialize(applicationContext)
        isAuthenticatedSession = savedInstanceState?.getBoolean(KEY_AUTHENTICATED, false) ?: false
        if (!isAuthenticatedSession) {
            lockStore.clearExpiredTimeLockIfElapsed()
            if (lockStore.hasAnyActiveLock() &&
                !lockStore.consumeVerifiedAccessWindow(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.LOCK_SETTINGS)
            ) {
                Toast.makeText(this, R.string.gate_access_denied, Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            isAuthenticatedSession = true
        }
        binding = ActivitySelfControlLockSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val root = binding.layoutRootLockSettings
        val baseL = root.paddingLeft
        val baseT = root.paddingTop
        val baseR = root.paddingRight
        val baseB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(baseL + sys.left, baseT + sys.top, baseR + sys.right, baseB + sys.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.cardNfcLock.isVisible = NfcHardwareHelper.isNfcSupported(this)

        setupEmergencyPresetChips()
        setupListeners()
        registerFragmentResults()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_AUTHENTICATED, isAuthenticatedSession)
    }

    override fun onResume() {
        super.onResume()
        if (!com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry.isSectionPermitted(this, com.drmohammed.antiporn.ui.control.gate.SelfControlSection.LOCK_SETTINGS)) {
            Toast.makeText(applicationContext, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        viewModel.refresh()
    }

    override fun onStop() {
        super.onStop()
        val hasActiveSetupDialog = supportFragmentManager.findFragmentByTag(NfcTagScanBottomSheet.TAG) != null ||
            supportFragmentManager.findFragmentByTag(QrExportDialog.TAG) != null ||
            supportFragmentManager.findFragmentByTag(SecretCodeSetupDialog.TAG) != null ||
            supportFragmentManager.findFragmentByTag(TimeLockVaultConfigDialog.TAG) != null ||
            supportFragmentManager.findFragmentByTag(WillpowerWindowConfigDialog.TAG) != null
        if (!isChangingConfigurations && !hasActiveSetupDialog && viewModel.uiState.value.activeLocks.isNotEmpty()) {
            finish()
        }
    }

    private fun setupEmergencyPresetChips() {
        binding.chipGroupEmergencyPresets.removeAllViews()
        chipIdsByHours.clear()
        EmergencyDelayBounds.PRESET_HOURS.forEach { hours ->
            val chipId = View.generateViewId()
            chipIdsByHours[hours] = chipId
            val chip = Chip(this).apply {
                id = chipId
                tag = hours
                text = formatHoursLabel(hours)
                isCheckable = true
                setOnClickListener {
                    binding.tilCustomEmergencyHours.error = null
                    viewModel.setEmergencyDelayHours(hours)
                }
            }
            binding.chipGroupEmergencyPresets.addView(chip)
        }
    }

    private fun setupListeners() {
        binding.toggleCombinationMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isRendering || !isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnModeOr) {
                LockCombinationMode.ANY_ONE
            } else {
                LockCombinationMode.ALL_REQUIRED
            }
            viewModel.setCombinationMode(mode)
        }

        binding.switchWillpower.setOnCheckedChangeListener { _, checked ->
            if (isRendering) return@setOnCheckedChangeListener
            if (checked) {
                openWillpowerDialog()
            } else {
                viewModel.setSimpleLockEnabled(SelfControlLockType.WILLPOWER_WINDOW, false)
            }
        }
        binding.btnConfigureWillpower.setOnClickListener {
            openWillpowerDialog()
        }

        binding.switchTimeLock.setOnCheckedChangeListener { _, checked ->
            if (isRendering) return@setOnCheckedChangeListener
            if (checked) {
                openTimeLockDialog(isExtending = false)
            } else {
                viewModel.setSimpleLockEnabled(SelfControlLockType.TIME_LOCK_VAULT, false)
            }
        }
        binding.btnConfigureTimeLock.setOnClickListener {
            openTimeLockDialog(isExtending = viewModel.uiState.value.timeLockActive)
        }

        binding.switchParagraph.setOnCheckedChangeListener { _, checked ->
            if (!isRendering) viewModel.setSimpleLockEnabled(SelfControlLockType.MOTIVATIONAL_PARAGRAPH, checked)
        }

        binding.switchSecretCode.setOnCheckedChangeListener { _, checked ->
            if (isRendering) return@setOnCheckedChangeListener
            if (checked && !viewModel.uiState.value.hasSecretCode) {
                openSecretCodeSetup()
            } else {
                viewModel.setSimpleLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, checked)
            }
        }
        binding.btnConfigureSecretCode.setOnClickListener { openSecretCodeSetup() }

        binding.switchQrLock.setOnCheckedChangeListener { _, checked ->
            if (isRendering) return@setOnCheckedChangeListener
            if (checked) {
                if (!supportFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }) {
                    render(viewModel.uiState.value)
                }
            } else {
                viewModel.setSimpleLockEnabled(SelfControlLockType.QR_CODE, false)
            }
        }
        binding.btnConfigureQr.setOnClickListener {
            if (qrManager.hasToken()) {
                supportFragmentManager.showSafely(TAG_CONFIRM_QR_REGENERATE) {
                    ConfirmActionDialogFragment.newInstance(
                        requestKey = REQ_CONFIRM_QR_REGENERATE,
                        titleRes = R.string.lock_qr_regenerate_confirm_title,
                        messageRes = R.string.lock_qr_regenerate_confirm_message,
                        positiveRes = R.string.lock_qr_regenerate_confirm_action,
                        negativeRes = android.R.string.cancel,
                        positiveDanger = true
                    )
                }
            } else {
                supportFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
            }
        }

        binding.switchNfcLock.setOnCheckedChangeListener { _, checked ->
            if (isRendering) return@setOnCheckedChangeListener
            if (checked && !viewModel.uiState.value.hasNfcTag) {
                openNfcRegister()
            } else {
                viewModel.setSimpleLockEnabled(SelfControlLockType.NFC_TAG, checked)
            }
        }
        binding.btnConfigureNfc.setOnClickListener { openNfcRegister() }

        binding.switchCharger.setOnCheckedChangeListener { _, checked ->
            if (!isRendering) viewModel.setSimpleLockEnabled(SelfControlLockType.CHARGER, checked)
        }

        binding.etCustomEmergencyHours.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                binding.btnApplyCustomHours.performClick()
                true
            } else {
                false
            }
        }
        binding.btnApplyCustomHours.setOnClickListener {
            val raw = binding.etCustomEmergencyHours.text?.toString()?.trim()?.toIntOrNull()
            if (raw == null || raw !in EmergencyDelayBounds.MIN_HOURS..EmergencyDelayBounds.MAX_HOURS) {
                binding.tilCustomEmergencyHours.error = getString(
                    R.string.lock_emergency_custom_error,
                    EmergencyDelayBounds.MIN_HOURS,
                    EmergencyDelayBounds.MAX_HOURS
                )
            } else {
                binding.tilCustomEmergencyHours.error = null
                viewModel.setEmergencyDelayHours(raw)
                Toast.makeText(this, getString(R.string.lock_emergency_saved, raw), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun registerFragmentResults() {
        supportFragmentManager.setFragmentResultListener(
            QrExportDialog.REQUEST_KEY_SETUP_COMPLETED,
            this
        ) { _, bundle ->
            val enabled = bundle.getBoolean(QrExportDialog.RESULT_KEY_ENABLED, false)
            viewModel.setSimpleLockEnabled(SelfControlLockType.QR_CODE, enabled)
            if (!enabled) {
                render(viewModel.uiState.value)
            }
        }

        supportFragmentManager.setFragmentResultListener(
            REQ_CONFIRM_QR_REGENERATE,
            this
        ) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.setSimpleLockEnabled(SelfControlLockType.QR_CODE, false)
                qrManager.generateAndSaveNewToken()
                viewModel.refresh()
                supportFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
            }
        }

        supportFragmentManager.setFragmentResultListener(
            REQ_NFC_REGISTER,
            this
        ) { _, bundle ->
            viewModel.refresh()
            if (bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_CANCELLED, false)) {
                render(viewModel.uiState.value)
            }
        }

        supportFragmentManager.setFragmentResultListener(
            REQ_SECRET_SETUP,
            this
        ) { _, bundle ->
            viewModel.refresh()
            if (bundle.getBoolean(SecretCodeSetupDialog.RESULT_KEY_CANCELLED, false)) {
                render(viewModel.uiState.value)
            }
        }

        supportFragmentManager.setFragmentResultListener(
            REQ_TIMELOCK,
            this
        ) { _, bundle ->
            if (bundle.getBoolean(TimeLockVaultConfigDialog.RESULT_KEY_CANCELLED, false)) {
                viewModel.refresh()
                render(viewModel.uiState.value)
                return@setFragmentResultListener
            }
            val durationMs = bundle.getLong(TimeLockVaultConfigDialog.RESULT_KEY_DURATION_MS, 0L)
            if (durationMs > 0L && !viewModel.activateOrExtendTimeLock(durationMs)) {
                Toast.makeText(this, R.string.lock_timelock_extend_rejected, Toast.LENGTH_SHORT).show()
            }
        }

        supportFragmentManager.setFragmentResultListener(
            REQ_WILLPOWER,
            this
        ) { _, bundle ->
            if (bundle.getBoolean(WillpowerWindowConfigDialog.RESULT_KEY_CANCELLED, false)) {
                render(viewModel.uiState.value)
                return@setFragmentResultListener
            }
            val days = bundle.getIntArray(WillpowerWindowConfigDialog.RESULT_KEY_DAYS)?.toSet()
                ?: WillpowerWindowConfig.ALL_DAYS
            val startMin = bundle.getInt(WillpowerWindowConfigDialog.RESULT_KEY_START_MIN, 8 * 60)
            val endMin = bundle.getInt(WillpowerWindowConfigDialog.RESULT_KEY_END_MIN, 9 * 60)
            viewModel.saveWillpowerWindow(
                WillpowerWindowConfig(
                    allowedDays = days,
                    startMinuteOfDay = startMin,
                    endMinuteOfDay = endMin
                )
            )
        }
    }

    private fun openSecretCodeSetup() {
        if (!supportFragmentManager.showSafely(SecretCodeSetupDialog.TAG) {
                SecretCodeSetupDialog.newInstance(REQ_SECRET_SETUP)
            }
        ) {
            render(viewModel.uiState.value)
        }
    }

    private fun openNfcRegister() {
        if (!supportFragmentManager.showSafely(NfcTagScanBottomSheet.TAG) {
                NfcTagScanBottomSheet.newInstance(NfcTagScanBottomSheet.MODE_REGISTER, REQ_NFC_REGISTER)
            }
        ) {
            render(viewModel.uiState.value)
        }
    }

    private fun openWillpowerDialog() {
        if (!supportFragmentManager.showSafely(WillpowerWindowConfigDialog.TAG) {
                WillpowerWindowConfigDialog.newInstance(
                    requestKey = REQ_WILLPOWER,
                    initialConfig = viewModel.uiState.value.willpowerConfig
                )
            }
        ) {
            render(viewModel.uiState.value)
        }
    }

    private fun openTimeLockDialog(isExtending: Boolean) {
        if (!supportFragmentManager.showSafely(TimeLockVaultConfigDialog.TAG) {
                TimeLockVaultConfigDialog.newInstance(
                    requestKey = REQ_TIMELOCK,
                    isExtending = isExtending,
                    currentRemainingMs = viewModel.uiState.value.timeLockRemainingMs
                )
            }
        ) {
            render(viewModel.uiState.value)
        }
    }

    private fun render(state: LockSettingsUiState) {
        isRendering = true
        try {
            SelfControlLockSettingsRenderer.render(binding, resources, state, chipIdsByHours)
        } finally {
            isRendering = false
        }
    }

    private fun formatHoursLabel(hours: Int): String =
        SelfControlLockSettingsRenderer.formatHoursLabel(resources, hours)

    companion object {
        private const val KEY_AUTHENTICATED = "state_authenticated_session"
        private const val REQ_NFC_REGISTER = "req_nfc_register"
        private const val REQ_SECRET_SETUP = "req_secret_setup"
        private const val REQ_TIMELOCK = "req_timelock"
        private const val REQ_WILLPOWER = "req_willpower"
        private const val REQ_CONFIRM_QR_REGENERATE = "req_confirm_qr_regenerate"
        private const val TAG_CONFIRM_QR_REGENERATE = "ConfirmQrRegenerateDialog"
    }
}
