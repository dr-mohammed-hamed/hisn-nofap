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
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec.CoreWallConflictPolicy
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.WillpowerWindowEvaluator
import com.drmohammed.antiporn.ui.control.gate.locks.NfcHardwareHelper
import com.drmohammed.antiporn.ui.control.gate.locks.NfcTagScanBottomSheet
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeSetupDialog
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeUnlockDialog
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.QrExportDialog
import com.drmohammed.antiporn.ui.control.qr.QrScannerBottomSheet
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import com.google.android.material.chip.Chip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Key Vault & Active Locks screen ("خزنة المفاتيح والأقفال النشطة").
 * Manages reusable keys (QR, NFC, Secret Code, default Willpower Window) with individual
 * Vault Key Protection rules, plus an overview of every active per-page/per-option lock.
 */
class SelfControlLockSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySelfControlLockSettingsBinding
    private val viewModel: SelfControlLockSettingsViewModel by viewModel()
    private val chipIdsByHours = mutableMapOf<Int, Int>()
    private val lockStore: SelfControlLockStore by inject()
    private val qrManager: SelfControlQrManager by lazy {
        SelfControlQrManager.getInstance(applicationContext)
    }

    private var pendingKeyAction: String? = null
    private var selectedTabIndex: Int = TAB_UNSET
    private var isUpdatingTabSelection = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.LOCK_SETTINGS)) {
            Toast.makeText(applicationContext, getString(R.string.self_control_section_locked_by_guardian), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        TrustedTimeProvider.initialize(applicationContext)
        viewModel.setIsSupervisedProvider {
            com.drmohammed.antiporn.data.repository.PolicyRepository
                .getInstance(applicationContext)
                .getCurrentPolicy()
                .isEffectivelySupervised
        }
        pendingKeyAction = savedInstanceState?.getString(KEY_PENDING_KEY_ACTION)
        selectedTabIndex = savedInstanceState?.getInt(KEY_SELECTED_TAB_INDEX, TAB_UNSET) ?: TAB_UNSET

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
        binding.btnAddNewLock.setOnClickListener {
            HisnHaptics.confirm(it)
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            supportFragmentManager.showSafely(LockTargetPickerBottomSheet.TAG) {
                LockTargetPickerBottomSheet.newInstance()
            }
        }
        supportFragmentManager.setFragmentResultListener(
            LockTargetPickerBottomSheet.DEFAULT_REQUEST_KEY,
            this
        ) { _, bundle ->
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setFragmentResultListener
            }
            val targetId = bundle.getString(LockTargetPickerBottomSheet.RESULT_KEY_SELECTED_TARGET_ID)
                ?.takeIf { it.isNotBlank() } ?: return@setFragmentResultListener
            val title = bundle.getString(LockTargetPickerBottomSheet.RESULT_KEY_SELECTED_TITLE)
                ?.takeIf { it.isNotBlank() } ?: LockTargetLabelResolver.resolveTargetLabel(this, targetId)
            supportFragmentManager.showSafely("${OptionLockConfigBottomSheet.TAG}_$targetId") {
                OptionLockConfigBottomSheet.newInstance(
                    targetId = targetId,
                    title = title,
                    requestKey = REQ_LOCK_TARGET_CHANGED
                )
            }
        }

        setupEmergencyPresetChips()
        setupVaultTabs()
        setupListeners()
        registerFragmentResults()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { render(it) }
                }
                launch {
                    viewModel.isApplyingCoreWall.collect { applying ->
                        binding.btnLockCoreWallNow.isEnabled = !applying
                    }
                }
                launch {
                    while (true) {
                        kotlinx.coroutines.delay(LIVE_REFRESH_TICK_MS)
                        viewModel.refresh()
                    }
                }
            }
        }
        handleFocusIntent(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleFocusIntent(intent)
    }

    private fun handleFocusIntent(incoming: android.content.Intent?) {
        val src = incoming ?: return
        val focusTargetId = src.getStringExtra(EXTRA_FOCUS_TARGET_ID)?.takeIf { it.isNotBlank() }
        val focusEmergencyRaw = src.getStringExtra(EXTRA_FOCUS_EMERGENCY_TYPE)?.takeIf { it.isNotBlank() }
        if (focusTargetId == null && focusEmergencyRaw == null) return

        // Clear extras immediately so configuration changes do not re-trigger sheets
        src.removeExtra(EXTRA_FOCUS_TARGET_ID)
        src.removeExtra(EXTRA_FOCUS_EMERGENCY_TYPE)

        selectedTabIndex = TAB_ACTIVE
        applyTabVisibility(TAB_ACTIVE)

        if (focusEmergencyRaw != null) {
            val lockType = SelfControlLockType.fromKey(focusEmergencyRaw)
            if (lockType != null &&
                SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.LOCK_SETTINGS) &&
                lockType.supportsEmergencyDelay &&
                lockStore.isEmergencyRecoveryRequested(lockType)
            ) {
                openEmergencyRecoverySheet(lockType)
                return
            }
        }
        if (focusTargetId != null) {
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return
            }
            val policy = runCatching {
                com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(applicationContext)
                    .getCurrentPolicy()
            }.getOrNull()
            val title = LockTargetLabelResolver.resolveTargetLabel(this, focusTargetId, policy)
            supportFragmentManager.showSafely("${OptionLockConfigBottomSheet.TAG}_$focusTargetId") {
                OptionLockConfigBottomSheet.newInstance(
                    targetId = focusTargetId,
                    title = title,
                    requestKey = REQ_LOCK_TARGET_CHANGED
                )
            }
        }
    }

    private fun openEmergencyRecoverySheet(lockType: SelfControlLockType) {
        when (lockType) {
            SelfControlLockType.QR_CODE -> {
                supportFragmentManager.showSafely(QrScannerBottomSheet.TAG) {
                    QrScannerBottomSheet.newInstance(
                        requestKey = REQ_EMERGENCY_RECOVERY_QR,
                        deferEmergencyCompletion = false
                    )
                }
            }
            SelfControlLockType.NFC_TAG -> {
                supportFragmentManager.showSafely(NfcTagScanBottomSheet.TAG) {
                    NfcTagScanBottomSheet.newInstance(
                        mode = NfcTagScanBottomSheet.MODE_VERIFY,
                        requestKey = REQ_EMERGENCY_RECOVERY_NFC,
                        deferEmergencyCompletion = false
                    )
                }
            }
            SelfControlLockType.RANDOM_SECRET_CODE -> {
                supportFragmentManager.showSafely(SecretCodeUnlockDialog.TAG) {
                    SecretCodeUnlockDialog.newInstance(
                        requestKey = REQ_EMERGENCY_RECOVERY_SECRET,
                        deferEmergencyCompletion = false
                    )
                }
            }
            else -> Unit
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingKeyAction?.let { outState.putString(KEY_PENDING_KEY_ACTION, it) }
        outState.putInt(KEY_SELECTED_TAB_INDEX, selectedTabIndex)
    }

    override fun onResume() {
        super.onResume()
        if (!SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.LOCK_SETTINGS)) {
            Toast.makeText(applicationContext, getString(R.string.self_control_section_locked_by_guardian), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        viewModel.refresh()
    }

    private fun setupVaultTabs() {
        binding.toggleGroupVaultTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingTabSelection) return@addOnButtonCheckedListener
            val nextIndex = when (checkedId) {
                R.id.btnVaultTabActive -> TAB_ACTIVE
                R.id.btnVaultTabKeys -> TAB_KEYS
                else -> return@addOnButtonCheckedListener
            }
            if (selectedTabIndex != nextIndex) {
                HisnHaptics.toggle(binding.toggleGroupVaultTabs)
                selectedTabIndex = nextIndex
                applyTabVisibility(selectedTabIndex)
            }
        }
    }

    private fun applyTabVisibility(tabIndex: Int) {
        val resolved = tabIndex.coerceIn(TAB_ACTIVE, TAB_KEYS)
        binding.layoutVaultTabActive.isVisible = resolved == TAB_ACTIVE
        binding.layoutVaultTabKeys.isVisible = resolved == TAB_KEYS

        val targetButtonId = if (resolved == TAB_ACTIVE) R.id.btnVaultTabActive else R.id.btnVaultTabKeys
        if (binding.toggleGroupVaultTabs.checkedButtonId != targetButtonId) {
            isUpdatingTabSelection = true
            try {
                binding.toggleGroupVaultTabs.check(targetButtonId)
            } finally {
                isUpdatingTabSelection = false
            }
        }
    }

    private fun setupEmergencyPresetChips() {
        binding.chipGroupEmergencyPresets.removeAllViews()
        chipIdsByHours.clear()
        EmergencyDelayBounds.PRESET_HOURS.forEach { hours ->
            val chipId = View.generateViewId()
            chipIdsByHours[hours] = chipId
            val chip = Chip(
                this,
                null,
                com.google.android.material.R.attr.chipStyle
            ).apply {
                id = chipId
                tag = hours
                text = formatHoursLabel(hours)
                isCheckable = true
                setOnClickListener {
                    if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this@SelfControlLockSettingsActivity)) {
                        val currentHours = viewModel.uiState.value.emergencyDelayHours
                        chipIdsByHours[currentHours]?.let { binding.chipGroupEmergencyPresets.check(it) }
                            ?: binding.chipGroupEmergencyPresets.clearCheck()
                        return@setOnClickListener
                    }
                    HisnHaptics.toggle(this)
                    binding.tilCustomEmergencyHours.error = null
                    applyEmergencyDelayHours(hours)
                }
            }
            binding.chipGroupEmergencyPresets.addView(chip)
        }
    }

    private fun setupListeners() {
        binding.btnViewQr.setOnClickListener {
            runWithKeyProtection(SelfControlLockType.QR_CODE, ACTION_VIEW_QR) {
                supportFragmentManager.showSafely(QrExportDialog.TAG) {
                    QrExportDialog.newInstance(viewOnly = true)
                }
            }
        }
        binding.btnConfigureQr.setOnClickListener {
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            if (qrManager.getQrSetupState() == SelfControlQrManager.QrSetupState.READY) {
                runWithKeyProtection(SelfControlLockType.QR_CODE, ACTION_REGEN_QR) {
                    showRegenerateQrConfirm()
                }
            } else {
                supportFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
            }
        }

        binding.btnConfigureNfc.setOnClickListener {
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            if (viewModel.uiState.value.hasNfcTag) {
                runWithKeyProtection(SelfControlLockType.NFC_TAG, ACTION_EDIT_NFC) { openNfcRegister() }
            } else {
                openNfcRegister()
            }
        }

        binding.btnConfigureSecretCode.setOnClickListener {
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            if (viewModel.uiState.value.hasSecretCode) {
                runWithKeyProtection(SelfControlLockType.RANDOM_SECRET_CODE, ACTION_EDIT_SECRET) { openSecretCodeSetup() }
            } else {
                openSecretCodeSetup()
            }
        }

        binding.btnConfigureWillpower.setOnClickListener {
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            runWithKeyProtection(SelfControlLockType.WILLPOWER_WINDOW, ACTION_EDIT_WILLPOWER) { openWillpowerDialog() }
        }

        binding.btnLockCoreWallNow.setOnClickListener {
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            if (viewModel.isApplyingCoreWall.value) return@setOnClickListener
            val key = viewModel.uiState.value.preferredCoreWallKey ?: return@setOnClickListener
            showCoreWallPromptIfUnprotected(key, isFromSetup = false)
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
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            val raw = binding.etCustomEmergencyHours.text?.toString()?.trim()?.toIntOrNull()
            if (raw == null || raw !in EmergencyDelayBounds.MIN_HOURS..EmergencyDelayBounds.MAX_HOURS) {
                binding.tilCustomEmergencyHours.error = getString(
                    R.string.lock_emergency_custom_error,
                    EmergencyDelayBounds.MIN_HOURS,
                    EmergencyDelayBounds.MAX_HOURS
                )
            } else {
                binding.tilCustomEmergencyHours.error = null
                if (applyEmergencyDelayHours(raw)) {
                    HisnFeedback.show(
                        binding.layoutRootLockSettings,
                        getString(R.string.lock_emergency_saved, raw),
                        HisnFeedback.Severity.SUCCESS
                    )
                }
            }
        }
    }

    private fun applyEmergencyDelayHours(hours: Int): Boolean {
        val ok = viewModel.setEmergencyDelayHours(hours)
        if (!ok) {
            HisnFeedback.show(
                binding.layoutRootLockSettings,
                R.string.lock_vault_delay_lower_auth_required,
                HisnFeedback.Severity.WARNING
            )
        } else {
            HisnHaptics.confirm(binding.root)
        }
        return ok
    }

    /**
     * Vault Key Protection Rule: if [keyType] protects any active lock rule, require
     * verifying that specific key before editing/regenerating it.
     */
    private fun runWithKeyProtection(
        keyType: SelfControlLockType,
        actionTag: String,
        action: () -> Unit
    ) {
        if (!viewModel.isKeyUsedAnywhere(keyType)) {
            action()
            return
        }
        when (keyType) {
            SelfControlLockType.WILLPOWER_WINDOW -> {
                val nowTrusted = TrustedTimeProvider.currentTimeMillis(applicationContext)
                val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
                if (!isTrusted) {
                    com.drmohammed.antiporn.ui.common.HisnFeedback.show(
                        binding.root,
                        R.string.gate_condition_trusted_time_required,
                        com.drmohammed.antiporn.ui.common.HisnFeedback.Severity.WARNING
                    )
                    return
                }
                val status = WillpowerWindowEvaluator().evaluate(
                    config = lockStore.getWillpowerWindowConfig(),
                    nowMs = nowTrusted
                )
                if (status.isOpenNow) {
                    action()
                } else {
                    val eta = LockTargetLabelResolver.formatUnlockEta(this, status.nextOpenInMs)
                    val remaining = LockTargetLabelResolver.formatReadableDuration(this, status.nextOpenInMs)
                    com.drmohammed.antiporn.ui.common.HisnFeedback.show(
                        binding.root,
                        getString(R.string.gate_condition_willpower_closed_eta, eta, remaining),
                        com.drmohammed.antiporn.ui.common.HisnFeedback.Severity.WARNING
                    )
                }
            }
            SelfControlLockType.QR_CODE -> {
                val shown = supportFragmentManager.showSafely(QrScannerBottomSheet.TAG) {
                    QrScannerBottomSheet.newInstance(
                        requestKey = REQ_VERIFY_KEY_QR,
                        deferEmergencyCompletion = false
                    )
                }
                if (shown) {
                    pendingKeyAction = actionTag
                    com.drmohammed.antiporn.ui.common.HisnFeedback.show(
                        binding.root,
                        R.string.lock_vault_key_change_auth_required,
                        com.drmohammed.antiporn.ui.common.HisnFeedback.Severity.WARNING
                    )
                }
            }
            SelfControlLockType.NFC_TAG -> {
                val shown = supportFragmentManager.showSafely(NfcTagScanBottomSheet.TAG) {
                    NfcTagScanBottomSheet.newInstance(
                        mode = NfcTagScanBottomSheet.MODE_VERIFY,
                        requestKey = REQ_VERIFY_KEY_NFC,
                        deferEmergencyCompletion = false
                    )
                }
                if (shown) {
                    pendingKeyAction = actionTag
                    com.drmohammed.antiporn.ui.common.HisnFeedback.show(
                        binding.root,
                        R.string.lock_vault_key_change_auth_required,
                        com.drmohammed.antiporn.ui.common.HisnFeedback.Severity.WARNING
                    )
                }
            }
            SelfControlLockType.RANDOM_SECRET_CODE -> {
                val shown = supportFragmentManager.showSafely(SecretCodeUnlockDialog.TAG) {
                    SecretCodeUnlockDialog.newInstance(
                        requestKey = REQ_VERIFY_KEY_SECRET,
                        deferEmergencyCompletion = false
                    )
                }
                if (shown) {
                    pendingKeyAction = actionTag
                    com.drmohammed.antiporn.ui.common.HisnFeedback.show(
                        binding.root,
                        R.string.lock_vault_key_change_auth_required,
                        com.drmohammed.antiporn.ui.common.HisnFeedback.Severity.WARNING
                    )
                }
            }
            else -> action()
        }
    }

    private fun showRegenerateQrConfirm() {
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
    }

    private fun registerFragmentResults() {
        supportFragmentManager.setFragmentResultListener(REQ_LOCK_TARGET_CHANGED, this) { _, bundle ->
            if (bundle.getBoolean(OptionLockConfigBottomSheet.RESULT_KEY_CHANGED, false)) {
                viewModel.refresh()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_EMERGENCY_RECOVERY_QR, this) { _, bundle ->
            val verified = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_VERIFIED, false)
            val emergency = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
            if (verified || emergency) {
                viewModel.refresh()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_EMERGENCY_RECOVERY_NFC, this) { _, bundle ->
            val verified = bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_VERIFIED, false)
            val emergency = bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
            if (verified || emergency) {
                viewModel.refresh()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_EMERGENCY_RECOVERY_SECRET, this) { _, bundle ->
            val verified = bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_VERIFIED, false)
            val emergency = bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_EMERGENCY_BYPASS, false)
            if (verified || emergency) {
                viewModel.refresh()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_VERIFY_KEY_QR, this) { _, bundle ->
            val verified = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_VERIFIED, false)
            val emergency = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
            val nextAction = pendingKeyAction
            pendingKeyAction = null
            if (emergency) {
                viewModel.refresh()
            }
            if (verified || emergency) {
                if (nextAction == ACTION_REGEN_QR) {
                    showRegenerateQrConfirm()
                } else {
                    supportFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
                }
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_VERIFY_KEY_NFC, this) { _, bundle ->
            val verified = bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_VERIFIED, false)
            val emergency = bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
            pendingKeyAction = null
            if (emergency) {
                viewModel.refresh()
            }
            if (verified || emergency) {
                openNfcRegister()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_VERIFY_KEY_SECRET, this) { _, bundle ->
            val verified = bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_VERIFIED, false)
            val emergency = bundle.getBoolean(SecretCodeUnlockDialog.RESULT_KEY_EMERGENCY_BYPASS, false)
            pendingKeyAction = null
            if (emergency) {
                viewModel.refresh()
            }
            if (verified || emergency) {
                openSecretCodeSetup()
            }
        }

        supportFragmentManager.setFragmentResultListener(
            QrExportDialog.REQUEST_KEY_SETUP_COMPLETED,
            this
        ) { _, bundle ->
            viewModel.refresh()
            if (bundle.getBoolean(QrExportDialog.RESULT_KEY_ENABLED, false)) {
                showCoreWallPromptIfUnprotected(SelfControlLockType.QR_CODE, isFromSetup = true)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_CORE_WALL_PROMPT, this) { _, bundle ->
            if (!bundle.getBoolean(CoreWallPromptBottomSheet.RESULT_CONFIRMED, false)) return@setFragmentResultListener
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setFragmentResultListener
            }
            if (viewModel.isApplyingCoreWall.value) return@setFragmentResultListener
            val lockType = SelfControlLockType.fromKey(bundle.getString(CoreWallPromptBottomSheet.RESULT_LOCK_TYPE_KEY))
                ?: return@setFragmentResultListener
            val conflictPolicy = CoreWallConflictPolicy.fromKey(
                bundle.getString(CoreWallPromptBottomSheet.RESULT_CONFLICT_POLICY)
            )
            lifecycleScope.launch {
                val res = viewModel.applyKeyToCoreWallAsync(lockType, conflictPolicy) ?: return@launch
                if (isFinishing || isDestroyed) return@launch
                when {
                    res.appliedCount == 0 && res.failedCount > 0 -> HisnFeedback.show(
                        binding.layoutRootLockSettings,
                        R.string.toast_self_policy_save_failed,
                        HisnFeedback.Severity.ERROR
                    )
                    res.appliedCount > 0 && res.failedCount > 0 -> HisnFeedback.show(
                        binding.layoutRootLockSettings,
                        getString(R.string.vault_core_wall_applied_partial, res.appliedCount, res.failedCount),
                        HisnFeedback.Severity.WARNING
                    )
                    res.appliedCount == 0 && res.skippedAlreadyProtectedCount > 0 -> HisnFeedback.show(
                        binding.layoutRootLockSettings,
                        R.string.vault_core_wall_applied_noop,
                        HisnFeedback.Severity.INFO
                    )
                    else -> HisnFeedback.show(
                        binding.layoutRootLockSettings,
                        getString(R.string.vault_core_wall_applied_success, res.appliedCount),
                        HisnFeedback.Severity.SUCCESS
                    )
                }
            }
        }

        supportFragmentManager.setFragmentResultListener(
            REQ_CONFIRM_QR_REGENERATE,
            this
        ) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                    return@setFragmentResultListener
                }
                // Regenerate token without stripping active v3 target locks!
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        qrManager.generateAndSavePendingToken()
                    }
                    if (!isFinishing && !isDestroyed) {
                        viewModel.refresh()
                        supportFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
                    }
                }
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_NFC_REGISTER, this) { _, bundle ->
            viewModel.refresh()
            if (bundle.getBoolean(NfcTagScanBottomSheet.RESULT_KEY_REGISTERED, false)) {
                showCoreWallPromptIfUnprotected(SelfControlLockType.NFC_TAG, isFromSetup = true)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_SECRET_SETUP, this) { _, bundle ->
            viewModel.refresh()
            if (bundle.getBoolean(SecretCodeSetupDialog.RESULT_KEY_CONFIGURED, false)) {
                showCoreWallPromptIfUnprotected(SelfControlLockType.RANDOM_SECRET_CODE, isFromSetup = true)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_WILLPOWER, this) { _, bundle ->
            if (bundle.getBoolean(WillpowerWindowConfigDialog.RESULT_KEY_CANCELLED, false)) {
                return@setFragmentResultListener
            }
            val days = bundle.getIntArray(WillpowerWindowConfigDialog.RESULT_KEY_DAYS)?.toSet()
                ?: WillpowerWindowConfig.ALL_DAYS
            val startMin = bundle.getInt(WillpowerWindowConfigDialog.RESULT_KEY_START_MIN, 12 * 60)
            val endMin = bundle.getInt(WillpowerWindowConfigDialog.RESULT_KEY_END_MIN, 13 * 60)
            val saved = viewModel.saveWillpowerWindow(
                config = WillpowerWindowConfig(
                    allowedDays = days,
                    startMinuteOfDay = startMin,
                    endMinuteOfDay = endMin
                ),
                enableGlobalLegacy = false
            )
            if (!saved) {
                HisnFeedback.show(
                    binding.layoutRootLockSettings,
                    R.string.toast_self_policy_save_failed,
                    HisnFeedback.Severity.ERROR
                )
                return@setFragmentResultListener
            }
            if (viewModel.isKeyUsedAnywhere(SelfControlLockType.WILLPOWER_WINDOW)) {
                HisnFeedback.show(
                    binding.layoutRootLockSettings,
                    R.string.lock_willpower_saved_updated,
                    HisnFeedback.Severity.SUCCESS
                )
            } else {
                HisnFeedback.show(
                    anchorContainer = binding.layoutRootLockSettings,
                    messageRes = R.string.lock_willpower_saved_unused,
                    severity = HisnFeedback.Severity.SUCCESS,
                    actionTextRes = R.string.lock_willpower_apply_now_action,
                    onAction = {
                        if (isFinishing || isDestroyed) return@show
                        if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                            return@show
                        }
                        if (supportFragmentManager.isStateSaved) return@show
                        selectedTabIndex = TAB_ACTIVE
                        applyTabVisibility(TAB_ACTIVE)
                        supportFragmentManager.showSafely(LockTargetPickerBottomSheet.TAG) {
                            LockTargetPickerBottomSheet.newInstance()
                        }
                    }
                )
            }
        }
    }

    private fun openSecretCodeSetup() {
        supportFragmentManager.showSafely(SecretCodeSetupDialog.TAG) {
            SecretCodeSetupDialog.newInstance(REQ_SECRET_SETUP)
        }
    }

    private fun openNfcRegister() {
        supportFragmentManager.showSafely(NfcTagScanBottomSheet.TAG) {
            NfcTagScanBottomSheet.newInstance(NfcTagScanBottomSheet.MODE_REGISTER, REQ_NFC_REGISTER)
        }
    }

    private fun openWillpowerDialog() {
        supportFragmentManager.showSafely(WillpowerWindowConfigDialog.TAG) {
            WillpowerWindowConfigDialog.newInstance(
                requestKey = REQ_WILLPOWER,
                initialConfig = viewModel.uiState.value.willpowerConfig
            )
        }
    }

    private fun showCoreWallPromptIfUnprotected(
        lockType: SelfControlLockType,
        isFromSetup: Boolean
    ) {
        val nfcSupported = NfcHardwareHelper.isNfcSupported(this)
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                if (CoreProtectionWallSpec.isCoreWallProtected(lockStore)) {
                    return@withContext null
                }
                val availableKeys = buildList {
                    if (lockStore.getQrSetupState() == SelfControlQrManager.QrSetupState.READY) {
                        add(SelfControlLockType.QR_CODE)
                    }
                    if (nfcSupported && lockStore.hasNfcTagConfigured()) {
                        add(SelfControlLockType.NFC_TAG)
                    }
                    if (lockStore.hasSecretCodeConfigured()) {
                        add(SelfControlLockType.RANDOM_SECRET_CODE)
                    }
                }.let { list -> if (lockType in list) list else listOf(lockType) + list }
                val baseInspection = CoreProtectionWallSpec.inspectCoreWall(lockStore, null)
                val escalationCounts = IntArray(availableKeys.size) { idx ->
                    CoreProtectionWallSpec.inspectCoreWall(lockStore, availableKeys[idx]).anyOneEscalationCount
                }
                Triple(availableKeys, baseInspection, escalationCounts)
            } ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            val (availableKeys, baseInspection, escalationCounts) = payload
            supportFragmentManager.showSafely(CoreWallPromptBottomSheet.TAG) {
                CoreWallPromptBottomSheet.newInstance(
                    lockType = lockType,
                    requestKey = REQ_CORE_WALL_PROMPT,
                    availableKeys = availableKeys,
                    isFromSetup = isFromSetup,
                    totalTargets = baseInspection.totalTargets,
                    alreadyLockedCount = baseInspection.alreadyLockedCount,
                    unlockedCount = baseInspection.unlockedCount,
                    anyOneEscalationCounts = escalationCounts
                )
            }
        }
    }

    private fun render(state: LockSettingsUiState) {
        if (selectedTabIndex == TAB_UNSET) {
            selectedTabIndex = state.defaultTabIndex
        }
        applyTabVisibility(selectedTabIndex)
        SelfControlLockSettingsRenderer.render(
            context = this,
            binding = binding,
            resources = resources,
            state = state,
            lockStore = lockStore,
            chipIdsByHours = chipIdsByHours,
            onActiveTargetClicked = { targetId, title ->
                if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                    return@render
                }
                supportFragmentManager.showSafely("${OptionLockConfigBottomSheet.TAG}_$targetId") {
                    OptionLockConfigBottomSheet.newInstance(
                        targetId = targetId,
                        title = title,
                        requestKey = REQ_LOCK_TARGET_CHANGED
                    )
                }
            },
            onEmergencyRecoveryClicked = ::openEmergencyRecoverySheet
        )
    }

    private fun formatHoursLabel(hours: Int): String =
        SelfControlLockSettingsRenderer.formatHoursLabel(resources, hours)

    companion object {
        const val EXTRA_FOCUS_TARGET_ID = "extra_focus_target_id"
        const val EXTRA_FOCUS_EMERGENCY_TYPE = "extra_focus_emergency_type"
        private const val LIVE_REFRESH_TICK_MS = 60_000L

        private const val KEY_PENDING_KEY_ACTION = "state_pending_key_action"
        private const val KEY_SELECTED_TAB_INDEX = "state_selected_vault_tab_index"

        private const val TAB_UNSET = -1
        private const val TAB_ACTIVE = 0
        private const val TAB_KEYS = 1

        private const val ACTION_VIEW_QR = "action_view_qr"
        private const val ACTION_REGEN_QR = "action_regen_qr"
        private const val ACTION_EDIT_NFC = "action_edit_nfc"
        private const val ACTION_EDIT_SECRET = "action_edit_secret"
        private const val ACTION_EDIT_WILLPOWER = "action_edit_willpower"

        private const val REQ_LOCK_TARGET_CHANGED = "req_vault_lock_target_changed"
        private const val REQ_NFC_REGISTER = "req_nfc_register"
        private const val REQ_SECRET_SETUP = "req_secret_setup"
        private const val REQ_WILLPOWER = "req_willpower"
        private const val REQ_CONFIRM_QR_REGENERATE = "req_confirm_qr_regenerate"
        private const val REQ_VERIFY_KEY_QR = "req_vault_verify_qr"
        private const val REQ_VERIFY_KEY_NFC = "req_vault_verify_nfc"
        private const val REQ_VERIFY_KEY_SECRET = "req_vault_verify_secret"
        private const val REQ_EMERGENCY_RECOVERY_QR = "req_vault_emergency_qr"
        private const val REQ_EMERGENCY_RECOVERY_NFC = "req_vault_emergency_nfc"
        private const val REQ_EMERGENCY_RECOVERY_SECRET = "req_vault_emergency_secret"
        private const val REQ_CORE_WALL_PROMPT = "req_vault_core_wall_prompt"
        private const val TAG_CONFIRM_QR_REGENERATE = "ConfirmQrRegenerateDialog"
    }
}
