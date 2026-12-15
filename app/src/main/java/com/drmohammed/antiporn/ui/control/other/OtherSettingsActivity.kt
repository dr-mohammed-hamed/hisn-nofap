package com.drmohammed.antiporn.ui.control.other

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.IslamicTimeZoneRegistry
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.shields.GalaxyStoreLaunchOutcome
import com.drmohammed.antiporn.shields.GalaxyStoreLauncher
import com.drmohammed.antiporn.shields.GalaxyStorePinOutcome
import com.drmohammed.antiporn.shields.GalaxyStoreShortcutHelper
import com.drmohammed.antiporn.ui.accountability.GuardianRemoteTeardownUiHelper
import com.drmohammed.antiporn.ui.accountability.RemoteTeardownDialogFragment
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Dedicated Sub-Screen for Other Settings (Date & Time Lock, Timezone,
 * and Guardian-only Immediate Device Owner Removal Danger Zone).
 */
class OtherSettingsActivity : AppCompatActivity() {

    private var isRemote = false
    private var wardId: String = ""
    private var wardName: String = ""
    private lateinit var initialPolicy: DevicePolicyBundle
    private val teardownUiHelper = GuardianRemoteTeardownUiHelper()

    private var isDateTimeLocked = false
    private var isClearAppDataAllowed = true
    private var isDualAppsAllowed = true
    private var isBackgroundKeepAliveEnabled = false
    private var isRecentsLockGuardEnabled = false
    private var isTetheringBlocked = false
    private var selectedTimeZoneId = CurfewConfig.DEFAULT_TIMEZONE_ID

    private lateinit var toolbar: MaterialToolbar
    private lateinit var switchLockDateTime: MaterialSwitch
    private lateinit var tvTimezoneBadge: TextView
    private lateinit var tilTimezonePicker: TextInputLayout
    private lateinit var actvTimezonePicker: AutoCompleteTextView
    private lateinit var btnAutoDetectTimezone: MaterialButton
    private lateinit var btnResetToMakkah: MaterialButton
    private lateinit var switchAllowAppsDataClearing: MaterialSwitch
    private lateinit var cardAllowDualApps: View
    private lateinit var switchAllowDualApps: MaterialSwitch
    private lateinit var cardShowGalaxyStore: View
    private lateinit var btnOpenGalaxyStore: MaterialButton
    private lateinit var btnPinGalaxyStoreShortcut: MaterialButton
    private lateinit var switchBackgroundKeepAlive: MaterialSwitch
    private lateinit var switchRecentsLockGuard: MaterialSwitch
    private lateinit var btnRecentsLockGuardHowItWorks: MaterialButton
    private lateinit var switchBlockTethering: MaterialSwitch
    private lateinit var tvBackgroundKeepAliveOemHint: TextView
    private lateinit var btnSaveOtherSettingsChanges: MaterialButton

    private var isSaving = false
    private var tetheringConfirmDialog: AlertDialog? = null
    private var isDangerZoneBusy = false
    private var isProgrammaticUpdate = false
    private var lastAutoDetectClickTime = 0L
    private var lastBatteryExemptionPromptTime = 0L
    private var lastGuideClickTime = 0L
    private var hasPendingResultOk = false
    private var pendingResultPolicyJson: String? = null
    private var dangerZoneBinding: GuardianRemoteTeardownUiHelper.OtherSettingsDangerZoneBinding? = null

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (hasUnsavedChanges()) {
                showDiscardConfirmationDialog()
            } else {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_other_settings)

        applyWindowInsets()

        isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        wardId = intent.getStringExtra(EXTRA_WARD_ID).orEmpty()
        wardName = intent.getStringExtra(EXTRA_WARD_NAME).orEmpty()
            .ifBlank { getString(R.string.status_ward_badge) }
        val policyJson = intent.getStringExtra(EXTRA_POLICY_JSON)

        if (!ensureLocalAccessPermitted()) return

        if (isRemote) {
            if (wardId.isBlank() || policyJson.isNullOrBlank()) {
                Timber.tag(TAG).e("Refusing remote launch: missing wardId or EXTRA_POLICY_JSON")
                Toast.makeText(applicationContext, R.string.toast_guardian_policy_save_failed, Toast.LENGTH_LONG).show()
                finish(); return
            }
            initialPolicy = DevicePolicyBundle.fromJsonOrNull(policyJson) ?: run {
                Timber.tag(TAG).e("Refusing remote launch: invalid EXTRA_POLICY_JSON")
                Toast.makeText(applicationContext, R.string.toast_guardian_policy_save_failed, Toast.LENGTH_LONG).show()
                finish(); return
            }
        } else {
            initialPolicy = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
        }

        val restoredInitialPolicyJson = savedInstanceState?.getString(STATE_INITIAL_POLICY_JSON)
        if (!restoredInitialPolicyJson.isNullOrBlank()) {
            initialPolicy = DevicePolicyBundle.fromJsonOrNull(restoredInitialPolicyJson) ?: initialPolicy
        }
        hasPendingResultOk = savedInstanceState?.getBoolean(STATE_HAS_PENDING_RESULT_OK, false) == true
        pendingResultPolicyJson = savedInstanceState?.getString(STATE_PENDING_RESULT_POLICY_JSON)
        if (hasPendingResultOk) {
            val resIntent = Intent().apply {
                pendingResultPolicyJson?.let { putExtra(EXTRA_UPDATED_POLICY_JSON, it) }
            }
            setResult(Activity.RESULT_OK, resIntent)
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        setupFragmentResultListeners()
        initViews()
        bindInitialPolicy()
        savedInstanceState?.let { restoreDraftState(it) }
        setupListeners()
        if (isRemote) {
            dangerZoneBinding = teardownUiHelper.bindOtherSettingsDangerZone(
                activity = this,
                wardId = wardId,
                wardName = wardName,
                policyProvider = { initialPolicy },
                onPolicyUpdated = { updated ->
                    initialPolicy = updated
                    hasPendingResultOk = true
                    pendingResultPolicyJson = updated.toJson()
                    applyDraftToViews()
                    updateSaveButtonState()
                },
                isExternalBusy = { isSaving },
                onBusyChanged = { busy ->
                    isDangerZoneBusy = busy
                    updateSaveButtonState()
                },
                onAlreadyCompleted = { handleRemoteTeardownCompleted() }
            )
        }
        updateSaveButtonState()
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(RemoteTeardownDialogFragment.REQUEST_KEY, this) { _, bundle ->
            when (bundle.getString(RemoteTeardownDialogFragment.RESULT_ACTION)) {
                RemoteTeardownDialogFragment.ACTION_CONFIRM_TEARDOWN -> dangerZoneBinding?.executeImmediateTeardown?.invoke()
                RemoteTeardownDialogFragment.ACTION_CANCEL_PENDING_TEARDOWN -> dangerZoneBinding?.executeCancelTeardown?.invoke()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_RECENTS_LOCK_GUARD_GUIDE, this) { _, bundle ->
            when (bundle.getString(FeatureGuideBottomSheet.RESULT_ACTION)) {
                FeatureGuideBottomSheet.ACTION_CONFIRM -> {
                    isProgrammaticUpdate = true
                    switchRecentsLockGuard.isChecked = true
                    isProgrammaticUpdate = false
                    isRecentsLockGuardEnabled = true
                    updateBackgroundKeepAliveOemHint()
                    updateSaveButtonState()
                }
                FeatureGuideBottomSheet.ACTION_CANCEL -> {
                    revertRecentsLockGuardSwitch()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_INITIAL_POLICY_JSON, initialPolicy.toJson())
        outState.putBoolean(STATE_HAS_PENDING_RESULT_OK, hasPendingResultOk)
        pendingResultPolicyJson?.let { outState.putString(STATE_PENDING_RESULT_POLICY_JSON, it) }
        outState.putBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        outState.putBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        outState.putBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        outState.putBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        outState.putBoolean(STATE_RECENTS_LOCK_GUARD, isRecentsLockGuardEnabled)
        outState.putBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        outState.putString(STATE_TIMEZONE_ID, selectedTimeZoneId)
    }

    private fun restoreDraftState(state: Bundle) {
        isDateTimeLocked = state.getBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        isClearAppDataAllowed = state.getBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        isDualAppsAllowed = state.getBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        isBackgroundKeepAliveEnabled = state.getBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        isRecentsLockGuardEnabled = state.getBoolean(STATE_RECENTS_LOCK_GUARD, isRecentsLockGuardEnabled)
        isTetheringBlocked = state.getBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        selectedTimeZoneId = state.getString(STATE_TIMEZONE_ID, selectedTimeZoneId).orEmpty().ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
        applyDraftToViews()
    }

    override fun onResume() {
        super.onResume()
        if (!isRemote) {
            if (ensureLocalAccessPermitted() && !isSaving && !hasUnsavedChanges()) {
                val latestLocal = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
                if (latestLocal != initialPolicy) {
                    initialPolicy = latestLocal
                    bindInitialPolicy()
                    updateSaveButtonState()
                }
            }
        } else {
            teardownUiHelper.syncRemoteCompletionStateOnResume(this, wardId, wardName) {
                handleRemoteTeardownCompleted()
            }
        }
    }

    private fun ensureLocalAccessPermitted(): Boolean {
        if (isRemote) return true
        if (!SelfControlAccessGateRegistry.getActiveGate().canAccess(this)) {
            Toast.makeText(this, R.string.gate_access_denied_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return false
        }
        if (!SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.OTHER_SETTINGS)) {
            Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return false
        }
        return true
    }

    private fun handleRemoteTeardownCompleted() {
        if (isFinishing || isDestroyed) return
        setResult(Activity.RESULT_OK)
        backPressedCallback.isEnabled = false
        Toast.makeText(applicationContext, R.string.toast_guardian_supervision_ended, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun applyWindowInsets() {
        findViewById<View>(R.id.layoutRootOtherSettings)?.let { root ->
            ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
                windowInsets
            }
        }
    }

    private fun initViews() {
        toolbar = findViewById(R.id.toolbarOtherSettings)
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        switchLockDateTime = findViewById<MaterialSwitch>(R.id.switchLockDateTime).apply { isSaveEnabled = false }
        tvTimezoneBadge = findViewById(R.id.tvTimezoneBadge)
        tilTimezonePicker = findViewById(R.id.tilTimezonePicker)
        actvTimezonePicker = findViewById(R.id.actvTimezonePicker)
        btnAutoDetectTimezone = findViewById(R.id.btnAutoDetectTimezone)
        btnResetToMakkah = findViewById(R.id.btnResetToMakkah)
        switchAllowAppsDataClearing = findViewById<MaterialSwitch>(R.id.switchAllowAppsDataClearing).apply { isSaveEnabled = false }
        switchBlockTethering = findViewById<MaterialSwitch>(R.id.switchBlockTethering).apply { isSaveEnabled = false }
        cardAllowDualApps = findViewById(R.id.cardAllowDualApps)
        switchAllowDualApps = findViewById<MaterialSwitch>(R.id.switchAllowDualApps).apply { isSaveEnabled = false }
        cardAllowDualApps.visibility = if (shouldShowDualAppsToggle()) View.VISIBLE else View.GONE
        cardShowGalaxyStore = findViewById(R.id.cardShowGalaxyStore)
        btnOpenGalaxyStore = findViewById(R.id.btnOpenGalaxyStore)
        btnPinGalaxyStoreShortcut = findViewById(R.id.btnPinGalaxyStoreShortcut)
        cardShowGalaxyStore.visibility = View.GONE
        if (!isRemote) {
            val app = applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                val showCard = try {
                    GalaxyStoreLauncher.shouldShowGalaxyStoreCard(app)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed checking Galaxy Store card visibility")
                    false
                }
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        cardShowGalaxyStore.visibility = if (showCard) View.VISIBLE else View.GONE
                    }
                }
            }
        }
        switchBackgroundKeepAlive = findViewById<MaterialSwitch>(R.id.switchBackgroundKeepAlive).apply { isSaveEnabled = false }
        switchRecentsLockGuard = findViewById<MaterialSwitch>(R.id.switchRecentsLockGuard).apply { isSaveEnabled = false }
        btnRecentsLockGuardHowItWorks = findViewById(R.id.btnRecentsLockGuardHowItWorks)
        tvBackgroundKeepAliveOemHint = findViewById(R.id.tvBackgroundKeepAliveOemHint)
        btnSaveOtherSettingsChanges = findViewById(R.id.btnSaveOtherSettingsChanges)

        val timezoneOptions = IslamicTimeZoneRegistry.getAllOptions()
        actvTimezonePicker.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, timezoneOptions))
    }

    private fun updateBackgroundKeepAliveOemHint() {
        val showHint = isBackgroundKeepAliveEnabled &&
            !isRemote &&
            com.drmohammed.antiporn.core.util.BatteryExemptionHelper.isAggressiveOemRom()
        tvBackgroundKeepAliveOemHint.visibility = if (showHint) View.VISIBLE else View.GONE
    }

    private fun shouldShowDualAppsToggle(): Boolean {
        if (isRemote) return true
        if (com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper.isXiaomi()) return true
        return com.drmohammed.antiporn.shields.XiaomiDualAppsHelper.isEnginePresent(this)
    }

    private fun bindInitialPolicy() {
        isDateTimeLocked = initialPolicy.isDateTimeLocked
        isClearAppDataAllowed = initialPolicy.isClearAppDataAllowed
        isDualAppsAllowed = initialPolicy.isDualAppsAllowed
        isBackgroundKeepAliveEnabled = initialPolicy.isBackgroundKeepAliveEnabled
        isRecentsLockGuardEnabled = initialPolicy.isRecentsLockGuardEnabled
        isTetheringBlocked = initialPolicy.isTetheringBlocked
        selectedTimeZoneId = initialPolicy.timeZoneId.ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
        applyDraftToViews()
    }

    private fun applyDraftToViews() {
        isProgrammaticUpdate = true
        switchLockDateTime.isChecked = isDateTimeLocked
        switchAllowAppsDataClearing.isChecked = isClearAppDataAllowed
        switchAllowDualApps.isChecked = isDualAppsAllowed
        switchBackgroundKeepAlive.isChecked = isBackgroundKeepAliveEnabled
        switchRecentsLockGuard.isChecked = isRecentsLockGuardEnabled
        switchBlockTethering.isChecked = isTetheringBlocked
        updateBackgroundKeepAliveOemHint()
        updateTimezoneViews()
        isProgrammaticUpdate = false
    }

    private fun setupListeners() {
        switchLockDateTime.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            isDateTimeLocked = isChecked
            updateSaveButtonState()
        }

        switchAllowAppsDataClearing.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            isClearAppDataAllowed = isChecked
            updateSaveButtonState()
        }

        switchBlockTethering.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (isChecked && !isTetheringBlocked) {
                showBlockTetheringConfirmDialog()
            } else {
                isTetheringBlocked = isChecked
                updateSaveButtonState()
            }
        }

        switchAllowDualApps.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            isDualAppsAllowed = isChecked
            updateSaveButtonState()
        }

        switchBackgroundKeepAlive.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            isBackgroundKeepAliveEnabled = isChecked
            if (isChecked && !isRemote) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastBatteryExemptionPromptTime > 800L) {
                    lastBatteryExemptionPromptTime = now
                    com.drmohammed.antiporn.core.util.BatteryExemptionHelper.requestExemptionIfNeeded(this)
                }
            }
            updateBackgroundKeepAliveOemHint()
            updateSaveButtonState()
        }

        switchRecentsLockGuard.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (isChecked && !isRecentsLockGuardEnabled) {
                showRecentsLockGuardConfirmDialog()
            } else {
                isRecentsLockGuardEnabled = isChecked
                updateBackgroundKeepAliveOemHint()
                updateSaveButtonState()
            }
        }

        btnRecentsLockGuardHowItWorks.setOnClickListener {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastGuideClickTime < 600L) return@setOnClickListener
            lastGuideClickTime = now
            showRecentsLockGuardGuide(FeatureGuideMode.PREVIEW)
        }

        btnOpenGalaxyStore.setOnClickListener {
            btnOpenGalaxyStore.isEnabled = false
            val app = applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val result = GalaxyStoreLauncher.launchNow(app)
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        when (result.outcome) {
                            GalaxyStoreLaunchOutcome.LAUNCHED -> Unit
                            GalaxyStoreLaunchOutcome.BLOCKED_BY_CURFEW ->
                                Toast.makeText(app, R.string.toast_galaxy_store_blocked_by_curfew, Toast.LENGTH_SHORT).show()
                            GalaxyStoreLaunchOutcome.NOT_INSTALLED ->
                                Toast.makeText(app, R.string.toast_galaxy_store_not_installed, Toast.LENGTH_SHORT).show()
                            GalaxyStoreLaunchOutcome.FAILED ->
                                Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Error launching Galaxy Store")
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            btnOpenGalaxyStore.isEnabled = true
                        }
                    }
                }
            }
        }

        btnPinGalaxyStoreShortcut.setOnClickListener {
            btnPinGalaxyStoreShortcut.isEnabled = false
            val app = applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val outcome = GalaxyStoreShortcutHelper.pinShortcut(app)
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        val msgRes = when (outcome) {
                            GalaxyStorePinOutcome.REQUESTED -> R.string.shortcut_pin_success
                            GalaxyStorePinOutcome.NOT_INSTALLED -> R.string.toast_galaxy_store_not_installed
                            GalaxyStorePinOutcome.NOT_SUPPORTED -> R.string.shortcut_not_supported
                            GalaxyStorePinOutcome.FAILED -> R.string.toast_galaxy_store_launch_failed
                        }
                        Toast.makeText(app, msgRes, Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Error pinning Galaxy Store shortcut")
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            btnPinGalaxyStoreShortcut.isEnabled = true
                        }
                    }
                }
            }
        }

        actvTimezonePicker.setOnItemClickListener { parent, _, position, _ ->
            val option = parent.getItemAtPosition(position) as? IslamicTimeZoneRegistry.TimeZoneOption
            if (option != null && option.id != selectedTimeZoneId) {
                selectedTimeZoneId = option.id
                updateTimezoneViews()
                updateSaveButtonState()
            }
        }

        btnAutoDetectTimezone.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAutoDetectClickTime < 800L) return@setOnClickListener
            lastAutoDetectClickTime = now
            val detected = IslamicTimeZoneRegistry.detectCurrentDeviceOption()
            Toast.makeText(
                this,
                getString(R.string.timezone_detected_toast, detected.displayText(isEnglishUiActive())),
                Toast.LENGTH_SHORT
            ).show()
            if (selectedTimeZoneId != detected.id) {
                selectedTimeZoneId = detected.id
                updateTimezoneViews()
                updateSaveButtonState()
            }
        }

        btnResetToMakkah.setOnClickListener {
            if (selectedTimeZoneId != CurfewConfig.DEFAULT_TIMEZONE_ID) {
                selectedTimeZoneId = CurfewConfig.DEFAULT_TIMEZONE_ID
                updateTimezoneViews()
                updateSaveButtonState()
            }
        }

        btnSaveOtherSettingsChanges.setOnClickListener { saveChanges() }
    }

    private fun showBlockTetheringConfirmDialog() {
        if (isFinishing || isDestroyed || tetheringConfirmDialog?.isShowing == true) return
        val revertSwitch = {
            isProgrammaticUpdate = true
            switchBlockTethering.isChecked = false
            isProgrammaticUpdate = false
            isTetheringBlocked = false
            updateSaveButtonState()
        }
        tetheringConfirmDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_block_tethering_confirm_title)
            .setMessage(R.string.dialog_block_tethering_confirm_msg)
            .setPositiveButton(R.string.btn_confirm_block_tethering) { _, _ ->
                isProgrammaticUpdate = true
                switchBlockTethering.isChecked = true
                isProgrammaticUpdate = false
                isTetheringBlocked = true
                updateSaveButtonState()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                revertSwitch()
            }
            .setOnCancelListener {
                revertSwitch()
            }
            .show()
    }

    private fun revertRecentsLockGuardSwitch() {
        isProgrammaticUpdate = true
        switchRecentsLockGuard.isChecked = false
        isProgrammaticUpdate = false
        isRecentsLockGuardEnabled = false
        updateBackgroundKeepAliveOemHint()
        updateSaveButtonState()
    }

    private fun showRecentsLockGuardConfirmDialog() {
        showRecentsLockGuardGuide(FeatureGuideMode.CONFIRM)
    }

    private fun showRecentsLockGuardGuide(mode: FeatureGuideMode) {
        if (isFinishing || isDestroyed) return
        val extraNote = if (!isRemote &&
            !com.drmohammed.antiporn.core.util.BatteryExemptionHelper.isAggressiveOemRom() &&
            com.drmohammed.antiporn.core.engine.ProtectionEngine.isDeviceOwner(this)
        ) {
            getString(R.string.dialog_recents_lock_guard_non_aggressive_oem_note).trim()
        } else {
            null
        }
        if (supportFragmentManager.findFragmentByTag(TAG_RECENTS_LOCK_GUARD_GUIDE) != null) return
        supportFragmentManager.showSafely(TAG_RECENTS_LOCK_GUARD_GUIDE) {
            FeatureGuideBottomSheet.newInstance(
                guideId = FeatureGuideId.RECENTS_LOCK_GUARD,
                mode = mode,
                requestKey = if (mode == FeatureGuideMode.CONFIRM) REQ_RECENTS_LOCK_GUARD_GUIDE else "",
                extraNote = extraNote,
                showSecondary = false
            )
        }
    }

    private fun isEnglishUiActive(): Boolean {
        return when (com.drmohammed.antiporn.core.locale.AppLocaleManager.getSelectedLanguage(this)) {
            com.drmohammed.antiporn.core.locale.AppLanguage.ENGLISH -> true
            com.drmohammed.antiporn.core.locale.AppLanguage.ARABIC -> false
            com.drmohammed.antiporn.core.locale.AppLanguage.SYSTEM ->
                java.util.Locale.getDefault().language.equals("en", ignoreCase = true)
        }
    }

    private fun updateTimezoneViews() {
        val useEnglish = isEnglishUiActive()
        val option = IslamicTimeZoneRegistry.findByIanaId(selectedTimeZoneId)
        val cityName = option.primaryCity(useEnglish)
        tvTimezoneBadge.text = getString(R.string.guardian_timezone_badge_format, option.getLiveOffsetLabel(), cityName)
        actvTimezonePicker.setText(option.displayText(useEnglish), false)
    }

    private fun hasUnsavedChanges(): Boolean {
        return isDateTimeLocked != initialPolicy.isDateTimeLocked ||
                isClearAppDataAllowed != initialPolicy.isClearAppDataAllowed ||
                isDualAppsAllowed != initialPolicy.isDualAppsAllowed ||
                isBackgroundKeepAliveEnabled != initialPolicy.isBackgroundKeepAliveEnabled ||
                isRecentsLockGuardEnabled != initialPolicy.isRecentsLockGuardEnabled ||
                isTetheringBlocked != initialPolicy.isTetheringBlocked ||
                selectedTimeZoneId != initialPolicy.timeZoneId
    }

    private fun updateSaveButtonState() {
        val switchesEnabled = !isSaving && !isDangerZoneBusy
        switchLockDateTime.isEnabled = switchesEnabled
        switchAllowAppsDataClearing.isEnabled = switchesEnabled
        switchAllowDualApps.isEnabled = switchesEnabled
        switchBackgroundKeepAlive.isEnabled = switchesEnabled
        switchRecentsLockGuard.isEnabled = switchesEnabled
        switchBlockTethering.isEnabled = switchesEnabled
        val dirty = hasUnsavedChanges()
        val canSave = dirty && switchesEnabled
        btnSaveOtherSettingsChanges.isEnabled = canSave
        btnSaveOtherSettingsChanges.alpha = if (canSave) 1.0f else 0.5f
        backPressedCallback.isEnabled = dirty
    }

    private fun saveChanges() {
        if (isSaving || isDangerZoneBusy || !hasUnsavedChanges()) return
        isSaving = true
        updateSaveButtonState()
        dangerZoneBinding?.refresh?.invoke()

        val draftDateTimeLocked = isDateTimeLocked
        val draftClearAppDataAllowed = isClearAppDataAllowed
        val draftDualAppsAllowed = isDualAppsAllowed
        val draftBackgroundKeepAlive = isBackgroundKeepAliveEnabled
        val draftRecentsLockGuard = isRecentsLockGuardEnabled
        val draftTetheringBlocked = isTetheringBlocked
        val draftTimeZoneId = selectedTimeZoneId
        val app = applicationContext
        val policyRepo = PolicyRepository.getInstance(app)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val finalSavedPolicy = withContext(NonCancellable) {
                    if (isRemote) {
                        if (wardId.isBlank()) {
                            Timber.tag(TAG).e("Refusing remote push: wardId is blank")
                            null
                        } else {
                            val accountRepo = AccountabilityRepository.getInstance(app)
                            policyRepo.mergeAndPushRemotePolicyPatch(
                                wardUid = wardId,
                                fallbackPolicy = initialPolicy,
                                guardianUidFallback = accountRepo.getCachedUid(),
                                guardianNameFallback = accountRepo.getMyDisplayName()
                            ) { latest ->
                                latest.copy(
                                    isDateTimeLocked = draftDateTimeLocked,
                                    isClearAppDataAllowed = draftClearAppDataAllowed,
                                    isDualAppsAllowed = draftDualAppsAllowed,
                                    isGalaxyStoreVisible = latest.isGalaxyStoreVisible,
                                    isBackgroundKeepAliveEnabled = draftBackgroundKeepAlive,
                                    isRecentsLockGuardEnabled = draftRecentsLockGuard,
                                    isTetheringBlocked = draftTetheringBlocked,
                                    timeZoneId = draftTimeZoneId,
                                    version = latest.version + 1,
                                    updatedAt = TrustedTimeProvider.currentTimeMillis(app)
                                )
                            }
                        }
                    } else {
                        policyRepo.mergeAndSaveSelfPolicyPatch { latest ->
                            latest.copy(
                                isDateTimeLocked = draftDateTimeLocked,
                                isClearAppDataAllowed = draftClearAppDataAllowed,
                                isDualAppsAllowed = draftDualAppsAllowed,
                                isGalaxyStoreVisible = latest.isGalaxyStoreVisible,
                                isBackgroundKeepAliveEnabled = draftBackgroundKeepAlive,
                                isRecentsLockGuardEnabled = draftRecentsLockGuard,
                                isTetheringBlocked = draftTetheringBlocked,
                                timeZoneId = draftTimeZoneId
                            )
                        }?.also {
                            com.drmohammed.antiporn.core.util.BatteryExemptionHelper.clearPendingRemotePrompt(app)
                        }
                    }
                }

                val isOwner = if (finalSavedPolicy != null && !isRemote) {
                    com.drmohammed.antiporn.core.engine.ProtectionEngine.isDeviceOwner(app)
                } else {
                    false
                }
                val needsA11yOnboarding = if (finalSavedPolicy != null && !isRemote && finalSavedPolicy.isRecentsLockGuardEnabled) {
                    !AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(app)
                } else {
                    false
                }

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    isSaving = false
                    dangerZoneBinding?.refresh?.invoke()
                    if (finalSavedPolicy != null) {
                        if (!isRemote) {
                            val excludeFromRecents = com.drmohammed.antiporn.core.util.RecentsExclusionController
                                .shouldExcludeFromRecents(
                                    isDeviceOwner = isOwner,
                                    isTeardownInProgress = com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress,
                                    isBackgroundKeepAliveEnabled = finalSavedPolicy.isBackgroundKeepAliveEnabled,
                                    isRecentsLockGuardEnabled = finalSavedPolicy.isRecentsLockGuardEnabled
                                )
                            com.drmohammed.antiporn.core.util.RecentsExclusionController
                                .syncTaskExclusion(this@OtherSettingsActivity, excludeFromRecents)
                        }
                        val successRes = if (isRemote) R.string.toast_guardian_policy_saved else R.string.toast_self_policy_saved
                        Toast.makeText(applicationContext, successRes, Toast.LENGTH_SHORT).show()
                        val updatedJson = finalSavedPolicy.toJson()
                        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_UPDATED_POLICY_JSON, updatedJson))
                        if (needsA11yOnboarding && !supportFragmentManager.isStateSaved) {
                            initialPolicy = finalSavedPolicy
                            hasPendingResultOk = true
                            pendingResultPolicyJson = updatedJson
                            bindInitialPolicy()
                            updateSaveButtonState()
                            AccessibilityOnboardingBottomSheet.showIfNotShowing(
                                supportFragmentManager,
                                AccessibilityOnboardingBottomSheet.REASON_RECENTS_LOCK_GUARD
                            )
                            return@withContext
                        }
                        backPressedCallback.isEnabled = false
                        finish()
                    } else {
                        showSaveFailed()
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving other settings")
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    isSaving = false
                    dangerZoneBinding?.refresh?.invoke()
                    showSaveFailed()
                }
            }
        }
    }

    private fun showSaveFailed() {
        updateSaveButtonState()
        val failRes = if (isRemote) R.string.toast_guardian_policy_save_failed else R.string.toast_self_policy_save_failed
        Toast.makeText(applicationContext, failRes, Toast.LENGTH_LONG).show()
    }

    private fun showDiscardConfirmationDialog() {
        supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DISCARD_CHANGES,
                titleRes = R.string.dialog_unsaved_changes_title,
                messageRes = R.string.dialog_unsaved_changes_msg,
                positiveRes = R.string.btn_discard_changes,
                negativeRes = R.string.btn_keep_editing
            )
        }
    }

    override fun onDestroy() {
        tetheringConfirmDialog?.dismiss()
        tetheringConfirmDialog = null
        teardownUiHelper.dismiss()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OtherSettings"
        private const val REQ_DISCARD_CHANGES = "req_other_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_other_discard_changes"
        private const val REQ_RECENTS_LOCK_GUARD_GUIDE = "req_recents_lock_guard_guide"
        private const val TAG_RECENTS_LOCK_GUARD_GUIDE = "tag_recents_lock_guard_guide"
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_WARD_NAME = "extra_ward_name"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        const val EXTRA_UPDATED_POLICY_JSON = "extra_updated_policy_json"

        private const val STATE_INITIAL_POLICY_JSON = "state_initial_policy_json"
        private const val STATE_HAS_PENDING_RESULT_OK = "state_has_pending_result_ok"
        private const val STATE_PENDING_RESULT_POLICY_JSON = "state_pending_result_policy_json"
        private const val STATE_DATE_TIME_LOCKED = "state_date_time_locked"
        private const val STATE_CLEAR_APP_DATA_ALLOWED = "state_clear_app_data_allowed"
        private const val STATE_DUAL_APPS_ALLOWED = "state_dual_apps_allowed"
        private const val STATE_BACKGROUND_KEEP_ALIVE = "state_background_keep_alive"
        private const val STATE_RECENTS_LOCK_GUARD = "state_recents_lock_guard"
        private const val STATE_TETHERING_BLOCKED = "state_tethering_blocked"
        private const val STATE_TIMEZONE_ID = "state_timezone_id"
    }
}
