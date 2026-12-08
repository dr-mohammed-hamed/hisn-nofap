package com.drmohammed.antiporn.ui.control.other

import android.app.Activity
import android.content.Intent
import android.net.Uri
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
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.IslamicTimeZoneRegistry
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.shields.KspDnsBypassManager
import com.drmohammed.antiporn.shields.KspFeedbackStore
import com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper
import com.drmohammed.antiporn.ui.accountability.GuardianRemoteTeardownUiHelper
import com.drmohammed.antiporn.ui.accountability.RemoteTeardownDialogFragment
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.drop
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
    private var isGalaxyStoreVisible = false
    private var isBackgroundKeepAliveEnabled = false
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
    private lateinit var switchShowGalaxyStore: MaterialSwitch
    private lateinit var layoutKspStatusSection: View
    private lateinit var tvKspStatusBadge: TextView
    private lateinit var btnKspAction: MaterialButton
    private lateinit var btnKspDiagnose: MaterialButton
    private lateinit var tvKspFeedbackBanner: TextView
    private lateinit var btnKspRetryWithBypass: MaterialButton
    private lateinit var tvKspBatteryHint: TextView
    private lateinit var btnKspBatterySettings: MaterialButton
    private lateinit var btnKspOpenApp: MaterialButton
    private lateinit var tvKspRemoteNote: TextView
    private lateinit var switchBackgroundKeepAlive: MaterialSwitch
    private lateinit var switchBlockTethering: MaterialSwitch
    private lateinit var tvBackgroundKeepAliveOemHint: TextView
    private lateinit var btnSaveOtherSettingsChanges: MaterialButton

    private var isSaving = false
    private var kspExplanationDialog: AlertDialog? = null
    private var tetheringConfirmDialog: AlertDialog? = null
    private var isDangerZoneBusy = false
    private var isProgrammaticUpdate = false
    private var lastAutoDetectClickTime = 0L
    private var lastBatteryExemptionPromptTime = 0L
    private var hasPendingResultOk = false
    private var pendingResultPolicyJson: String? = null
    private var dangerZoneBinding: GuardianRemoteTeardownUiHelper.OtherSettingsDangerZoneBinding? = null
    private var kspUiLoadJob: Job? = null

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
        observeKspFeedbackUpdates()
    }

    private fun observeKspFeedbackUpdates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                KspFeedbackStore.feedbackVersion.drop(1).collect {
                    updateKspStatusViews()
                }
            }
        }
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
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_INITIAL_POLICY_JSON, initialPolicy.toJson())
        outState.putBoolean(STATE_HAS_PENDING_RESULT_OK, hasPendingResultOk)
        pendingResultPolicyJson?.let { outState.putString(STATE_PENDING_RESULT_POLICY_JSON, it) }
        outState.putBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        outState.putBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        outState.putBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        outState.putBoolean(STATE_GALAXY_STORE_VISIBLE, isGalaxyStoreVisible)
        outState.putBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        outState.putBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        outState.putString(STATE_TIMEZONE_ID, selectedTimeZoneId)
    }

    private fun restoreDraftState(state: Bundle) {
        isDateTimeLocked = state.getBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        isClearAppDataAllowed = state.getBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        isDualAppsAllowed = state.getBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        isGalaxyStoreVisible = state.getBoolean(STATE_GALAXY_STORE_VISIBLE, isGalaxyStoreVisible)
        isBackgroundKeepAliveEnabled = state.getBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        isTetheringBlocked = state.getBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        selectedTimeZoneId = state.getString(STATE_TIMEZONE_ID, selectedTimeZoneId).orEmpty().ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
        applyDraftToViews()
    }

    override fun onResume() {
        super.onResume()
        var kspViewsUpdated = false
        if (!isRemote) {
            if (ensureLocalAccessPermitted() && !isSaving && !hasUnsavedChanges()) {
                val latestLocal = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
                if (latestLocal != initialPolicy) {
                    initialPolicy = latestLocal
                    bindInitialPolicy()
                    updateSaveButtonState()
                    kspViewsUpdated = true
                }
            }
        } else {
            teardownUiHelper.syncRemoteCompletionStateOnResume(this, wardId, wardName) {
                handleRemoteTeardownCompleted()
            }
        }
        if (!kspViewsUpdated) {
            updateKspStatusViews()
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
        switchShowGalaxyStore = findViewById<MaterialSwitch>(R.id.switchShowGalaxyStore).apply { isSaveEnabled = false }
        layoutKspStatusSection = findViewById(R.id.layoutKspStatusSection)
        tvKspStatusBadge = findViewById(R.id.tvKspStatusBadge)
        btnKspAction = findViewById(R.id.btnKspAction)
        btnKspDiagnose = findViewById(R.id.btnKspDiagnose)
        tvKspFeedbackBanner = findViewById(R.id.tvKspFeedbackBanner)
        btnKspRetryWithBypass = findViewById(R.id.btnKspRetryWithBypass)
        tvKspBatteryHint = findViewById(R.id.tvKspBatteryHint)
        btnKspBatterySettings = findViewById(R.id.btnKspBatterySettings)
        btnKspOpenApp = findViewById(R.id.btnKspOpenApp)
        tvKspRemoteNote = findViewById(R.id.tvKspRemoteNote)
        cardShowGalaxyStore.visibility = if (shouldShowGalaxyStoreToggle()) View.VISIBLE else View.GONE
        switchBackgroundKeepAlive = findViewById<MaterialSwitch>(R.id.switchBackgroundKeepAlive).apply { isSaveEnabled = false }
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

    private fun shouldShowGalaxyStoreToggle(): Boolean {
        return if (isRemote) {
            initialPolicy.wardNeedsGalaxyStoreKsp || initialPolicy.isGalaxyStoreVisible
        } else {
            SamsungGalaxyStoreHelper.isDeviceAffectedByKnoxGalaxyStoreLock(this) || initialPolicy.isGalaxyStoreVisible
        }
    }

    private fun bindInitialPolicy() {
        isDateTimeLocked = initialPolicy.isDateTimeLocked
        isClearAppDataAllowed = initialPolicy.isClearAppDataAllowed
        isDualAppsAllowed = initialPolicy.isDualAppsAllowed
        isGalaxyStoreVisible = initialPolicy.isGalaxyStoreVisible
        isBackgroundKeepAliveEnabled = initialPolicy.isBackgroundKeepAliveEnabled
        isTetheringBlocked = initialPolicy.isTetheringBlocked
        selectedTimeZoneId = initialPolicy.timeZoneId.ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
        applyDraftToViews()
    }

    private fun applyDraftToViews() {
        isProgrammaticUpdate = true
        switchLockDateTime.isChecked = isDateTimeLocked
        switchAllowAppsDataClearing.isChecked = isClearAppDataAllowed
        switchAllowDualApps.isChecked = isDualAppsAllowed
        switchShowGalaxyStore.isChecked = isGalaxyStoreVisible
        switchBackgroundKeepAlive.isChecked = isBackgroundKeepAliveEnabled
        switchBlockTethering.isChecked = isTetheringBlocked
        updateBackgroundKeepAliveOemHint()
        updateTimezoneViews()
        updateKspStatusViews()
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

        switchShowGalaxyStore.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (isChecked && !isGalaxyStoreVisible) {
                showGalaxyStoreKspExplanationDialog()
            } else {
                isGalaxyStoreVisible = isChecked
                updateKspStatusViews()
                updateSaveButtonState()
            }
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

        btnKspAction.setOnClickListener {
            if (isRemote) {
                val shareMessage = getString(
                    R.string.share_ksp_link_message,
                    SamsungGalaxyStoreHelper.KSP_PLAY_STORE_URL
                )
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, shareMessage)
                }
                runCatching {
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.btn_share_ksp_link)))
                }.onFailure {
                    Toast.makeText(this, R.string.toast_unable_to_open_link, Toast.LENGTH_SHORT).show()
                }
            } else {
                val playIntent = Intent(Intent.ACTION_VIEW, Uri.parse(SamsungGalaxyStoreHelper.KSP_PLAY_STORE_URL))
                runCatching {
                    startActivity(playIntent)
                }.onFailure {
                    Toast.makeText(this, R.string.toast_unable_to_open_link, Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnKspDiagnose.setOnClickListener {
            btnKspDiagnose.isEnabled = false
            btnKspRetryWithBypass.isEnabled = false
            val app = applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                var pushed = false
                var kspInstalled = false
                try {
                    pushed = SamsungGalaxyStoreHelper.triggerDiagnosticPush(
                        context = app,
                        showGalaxyStore = true
                    )
                    kspInstalled = SamsungGalaxyStoreHelper.isKspInstalled(app)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Timber.tag(TAG).e(e, "Diagnostic KSP push failed")
                } finally {
                    withContext(Dispatchers.Main + NonCancellable) {
                        if (!isFinishing && !isDestroyed) {
                            btnKspDiagnose.isEnabled = true
                            btnKspRetryWithBypass.isEnabled = true
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    val msgRes = when {
                        pushed -> R.string.toast_ksp_debug_pushed
                        !kspInstalled -> R.string.ksp_status_not_installed
                        else -> R.string.toast_ksp_debug_push_failed
                    }
                    Toast.makeText(app, msgRes, Toast.LENGTH_LONG).show()
                    if (pushed) {
                        OtherSettingsKspUiHelper.openKspApp(this@OtherSettingsActivity)
                    }
                }
            }
        }

        btnKspOpenApp.setOnClickListener {
            OtherSettingsKspUiHelper.openKspApp(this)
        }

        btnKspBatterySettings.setOnClickListener {
            OtherSettingsKspUiHelper.openKspBatterySettings(this)
        }

        btnKspRetryWithBypass.setOnClickListener {
            btnKspRetryWithBypass.isEnabled = false
            btnKspDiagnose.isEnabled = false
            val app = applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                var activated = false
                var pushed = false
                try {
                    activated = KspDnsBypassManager.activate(app)
                    if (activated) {
                        pushed = SamsungGalaxyStoreHelper.triggerDiagnosticPush(
                            context = app,
                            showGalaxyStore = true
                        )
                        if (!pushed) {
                            KspDnsBypassManager.clear(app, reconcileVpn = true)
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Timber.tag(TAG).e(e, "Failed retrying KSP with temporary DNS bypass")
                    if (activated) {
                        KspDnsBypassManager.clear(app, reconcileVpn = true)
                    }
                } finally {
                    withContext(Dispatchers.Main + NonCancellable) {
                        if (!isFinishing && !isDestroyed) {
                            btnKspRetryWithBypass.isEnabled = true
                            btnKspDiagnose.isEnabled = true
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (activated && pushed) {
                        Toast.makeText(app, R.string.toast_ksp_bypass_activated, Toast.LENGTH_LONG).show()
                        OtherSettingsKspUiHelper.openKspApp(this@OtherSettingsActivity)
                    } else {
                        Toast.makeText(app, R.string.toast_ksp_debug_push_failed, Toast.LENGTH_LONG).show()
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
            Toast.makeText(this, getString(R.string.timezone_detected_toast, detected.displayText), Toast.LENGTH_SHORT).show()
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

    private fun showGalaxyStoreKspExplanationDialog() {
        if (isFinishing || isDestroyed || kspExplanationDialog?.isShowing == true) return
        val revertSwitch = {
            isProgrammaticUpdate = true
            switchShowGalaxyStore.isChecked = false
            isProgrammaticUpdate = false
            isGalaxyStoreVisible = false
            updateKspStatusViews()
            updateSaveButtonState()
        }
        kspExplanationDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_galaxy_store_ksp_title)
            .setMessage(R.string.dialog_galaxy_store_ksp_msg)
            .setPositiveButton(R.string.btn_understand_and_enable) { _, _ ->
                isProgrammaticUpdate = true
                switchShowGalaxyStore.isChecked = true
                isProgrammaticUpdate = false
                isGalaxyStoreVisible = true
                updateKspStatusViews()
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

    private fun updateKspStatusViews() {
        if (!isGalaxyStoreVisible) {
            layoutKspStatusSection.visibility = View.GONE
            return
        }
        layoutKspStatusSection.visibility = View.VISIBLE
        val isInstalled = if (isRemote) {
            initialPolicy.wardHasKnoxServicePlugin
        } else {
            SamsungGalaxyStoreHelper.isKspInstalled(this)
        }
        if (isInstalled) {
            val green = ContextCompat.getColor(this, R.color.status_green)
            tvKspStatusBadge.text = getString(R.string.ksp_status_installed)
            tvKspStatusBadge.setTextColor(green)
            val checkIcon = ContextCompat.getDrawable(this, R.drawable.ic_check_small)?.mutate()?.apply {
                setTint(green)
            }
            tvKspStatusBadge.setCompoundDrawablesRelativeWithIntrinsicBounds(checkIcon, null, null, null)
            tvKspStatusBadge.compoundDrawablePadding = (6 * resources.displayMetrics.density).toInt()
            btnKspAction.visibility = View.GONE
            tvKspRemoteNote.visibility = View.GONE
            if (!isRemote && initialPolicy.isGalaxyStoreVisible) {
                val app = applicationContext
                kspUiLoadJob?.cancel()
                kspUiLoadJob = lifecycleScope.launch(Dispatchers.IO) {
                    val state = OtherSettingsKspUiHelper.loadLocalKspUiState(
                        context = app,
                        policyShowGalaxyStore = initialPolicy.isGalaxyStoreVisible
                    )
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        OtherSettingsKspUiHelper.applyLocalDiagnosticsViews(
                            context = this@OtherSettingsActivity,
                            isRemote = isRemote,
                            isPolicySavedVisible = initialPolicy.isGalaxyStoreVisible,
                            isKspInstalled = true,
                            state = state,
                            btnKspDiagnose = btnKspDiagnose,
                            tvKspFeedbackBanner = tvKspFeedbackBanner,
                            btnKspRetryWithBypass = btnKspRetryWithBypass,
                            tvKspBatteryHint = tvKspBatteryHint,
                            btnKspBatterySettings = btnKspBatterySettings,
                            btnKspOpenApp = btnKspOpenApp
                        )
                    }
                }
            } else {
                kspUiLoadJob?.cancel()
                OtherSettingsKspUiHelper.hideAllDiagnosticsViews(
                    btnKspDiagnose = btnKspDiagnose,
                    tvKspFeedbackBanner = tvKspFeedbackBanner,
                    btnKspRetryWithBypass = btnKspRetryWithBypass,
                    tvKspBatteryHint = tvKspBatteryHint,
                    btnKspBatterySettings = btnKspBatterySettings,
                    btnKspOpenApp = btnKspOpenApp
                )
            }
        } else {
            tvKspStatusBadge.text = if (isRemote) {
                getString(R.string.ksp_status_ward_not_installed)
            } else {
                getString(R.string.ksp_status_not_installed)
            }
            tvKspStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
            tvKspStatusBadge.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, null)
            btnKspAction.visibility = View.VISIBLE
            OtherSettingsKspUiHelper.hideAllDiagnosticsViews(
                btnKspDiagnose = btnKspDiagnose,
                tvKspFeedbackBanner = tvKspFeedbackBanner,
                btnKspRetryWithBypass = btnKspRetryWithBypass,
                tvKspBatteryHint = tvKspBatteryHint,
                btnKspBatterySettings = btnKspBatterySettings,
                btnKspOpenApp = btnKspOpenApp
            )
            btnKspAction.text = if (isRemote) {
                getString(R.string.btn_share_ksp_link)
            } else {
                getString(R.string.btn_download_ksp)
            }
            tvKspRemoteNote.visibility = if (isRemote) View.VISIBLE else View.GONE
        }
    }

    private fun updateTimezoneViews() {
        val option = IslamicTimeZoneRegistry.findByIanaId(selectedTimeZoneId)
        val cityName = option.majorCities.split("/").firstOrNull()?.trim() ?: option.majorCities
        tvTimezoneBadge.text = getString(R.string.guardian_timezone_badge_format, option.getLiveOffsetLabel(), cityName)
        actvTimezonePicker.setText(option.displayText, false)
    }

    private fun hasUnsavedChanges(): Boolean {
        return isDateTimeLocked != initialPolicy.isDateTimeLocked ||
                isClearAppDataAllowed != initialPolicy.isClearAppDataAllowed ||
                isDualAppsAllowed != initialPolicy.isDualAppsAllowed ||
                isGalaxyStoreVisible != initialPolicy.isGalaxyStoreVisible ||
                isBackgroundKeepAliveEnabled != initialPolicy.isBackgroundKeepAliveEnabled ||
                isTetheringBlocked != initialPolicy.isTetheringBlocked ||
                selectedTimeZoneId != initialPolicy.timeZoneId
    }

    private fun updateSaveButtonState() {
        val switchesEnabled = !isSaving && !isDangerZoneBusy
        switchLockDateTime.isEnabled = switchesEnabled
        switchAllowAppsDataClearing.isEnabled = switchesEnabled
        switchAllowDualApps.isEnabled = switchesEnabled
        switchShowGalaxyStore.isEnabled = switchesEnabled
        switchBackgroundKeepAlive.isEnabled = switchesEnabled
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
        val draftGalaxyStoreVisible = isGalaxyStoreVisible
        val draftBackgroundKeepAlive = isBackgroundKeepAliveEnabled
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
                                    isGalaxyStoreVisible = draftGalaxyStoreVisible,
                                    isBackgroundKeepAliveEnabled = draftBackgroundKeepAlive,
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
                                isGalaxyStoreVisible = draftGalaxyStoreVisible,
                                isBackgroundKeepAliveEnabled = draftBackgroundKeepAlive,
                                isTetheringBlocked = draftTetheringBlocked,
                                timeZoneId = draftTimeZoneId
                            )
                        }?.also {
                            com.drmohammed.antiporn.core.util.BatteryExemptionHelper.clearPendingRemotePrompt(app)
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    isSaving = false
                    dangerZoneBinding?.refresh?.invoke()
                    if (finalSavedPolicy != null) {
                        if (!isRemote) {
                            val isOwner = withContext(Dispatchers.IO) {
                                com.drmohammed.antiporn.core.engine.ProtectionEngine.isDeviceOwner(this@OtherSettingsActivity)
                            }
                            val excludeFromRecents = com.drmohammed.antiporn.core.util.RecentsExclusionController
                                .shouldExcludeFromRecents(
                                    isDeviceOwner = isOwner,
                                    isTeardownInProgress = com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress,
                                    isBackgroundKeepAliveEnabled = finalSavedPolicy.isBackgroundKeepAliveEnabled
                                )
                            com.drmohammed.antiporn.core.util.RecentsExclusionController
                                .syncTaskExclusion(this@OtherSettingsActivity, excludeFromRecents)
                        }
                        val successRes = if (isRemote) R.string.toast_guardian_policy_saved else R.string.toast_self_policy_saved
                        Toast.makeText(applicationContext, successRes, Toast.LENGTH_SHORT).show()
                        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_UPDATED_POLICY_JSON, finalSavedPolicy.toJson()))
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
        kspExplanationDialog?.dismiss()
        kspExplanationDialog = null
        tetheringConfirmDialog?.dismiss()
        tetheringConfirmDialog = null
        teardownUiHelper.dismiss()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OtherSettings"
        private const val REQ_DISCARD_CHANGES = "req_other_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_other_discard_changes"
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
        private const val STATE_GALAXY_STORE_VISIBLE = "state_galaxy_store_visible"
        private const val STATE_BACKGROUND_KEEP_ALIVE = "state_background_keep_alive"
        private const val STATE_TETHERING_BLOCKED = "state_tethering_blocked"
        private const val STATE_TIMEZONE_ID = "state_timezone_id"
    }
}
