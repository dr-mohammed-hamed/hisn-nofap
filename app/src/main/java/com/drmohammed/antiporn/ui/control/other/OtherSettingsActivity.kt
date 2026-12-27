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
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.core.model.IslamicTimeZoneRegistry
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.ui.accountability.GuardianRemoteTeardownUiHelper
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.accountability.RemoteTeardownDialogFragment
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * UI-only polarity adapter for inverted legacy policy flags in [OtherSettingsActivity].
 * Never mutates or renames persisted Room/Prefs/Firestore fields.
 */
internal object OtherSettingsUiPolarity {
    fun toPreventSwitchChecked(storedAllowFlag: Boolean): Boolean = !storedAllowFlag
    fun toStoredAllowFlag(preventSwitchChecked: Boolean): Boolean = !preventSwitchChecked
}

/**
 * Dedicated Sub-Screen for Other Settings (Date & Time Lock, Timezone,
 * and Guardian-only Immediate Device Owner Removal Danger Zone).
 */
class OtherSettingsActivity : AppCompatActivity() {

    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var lockDelegate: OtherSettingsOptionLockDelegate

    private var isRemote = false
    private var wardId: String = ""
    private var wardName: String = ""
    private lateinit var initialPolicy: DevicePolicyBundle
    private var draftGuardianLockedTargets: Map<String, String> = emptyMap()
    private val teardownUiHelper = GuardianRemoteTeardownUiHelper()

    private var isDateTimeLocked = false
    private var isClearAppDataAllowed = true
    private var isDualAppsAllowed = true
    private var isBackgroundKeepAliveEnabled = false
    private var isRecentsLockGuardEnabled = false
    private var isTetheringBlocked = false
    private var selectedTimeZoneId = CurfewConfig.DEFAULT_TIMEZONE_ID

    private lateinit var rootLayout: View
    private lateinit var toolbar: MaterialToolbar
    private lateinit var switchLockDateTime: MaterialSwitch
    private lateinit var tvTimezoneBadge: TextView
    private lateinit var tilTimezonePicker: TextInputLayout
    private lateinit var actvTimezonePicker: AutoCompleteTextView
    private lateinit var btnAutoDetectTimezone: MaterialButton
    private lateinit var btnResetToMakkah: MaterialButton
    private lateinit var switchAllowAppsDataClearing: MaterialSwitch
    private lateinit var tvDeviceSpecificSettingsHeader: TextView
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
    private lateinit var cardBottomBarOtherSettings: View
    private lateinit var btnSaveOtherSettingsChanges: MaterialButton

    private var isSaving = false
    private var hasQueuedLocalSave = false
    private var tetheringConfirmDialog: AlertDialog? = null
    private var isProgrammaticUpdate = false
    private var lastAutoDetectClickTime = 0L
    private var lastBatteryExemptionPromptTime = 0L
    private var lastGuideClickTime = 0L
    private var hasPendingResultOk = false
    private var pendingResultPolicyJson: String? = null
    private var pendingUnlockTimeZoneId: String? = null

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (isSaving) return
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

        lockDelegate = OtherSettingsOptionLockDelegate(
            activity = this,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard,
            isRemote = isRemote,
            guardianModeProvider = { targetId ->
                com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode.fromWireValue(
                    draftGuardianLockedTargets[targetId]
                )
            },
            onGuardianModeSelected = { targetId, mode ->
                draftGuardianLockedTargets = draftGuardianLockedTargets.withGuardianLockMode(targetId, mode)
                updateSaveButtonState()
            }
        )
        if (!lockDelegate.ensureLocalAccessPermitted()) return
        if (!isRemote) {
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = com.drmohammed.antiporn.databinding.ViewHisnLockStatusBannerBinding.bind(
                    findViewById(R.id.bannerLockStatus)
                ),
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(
                listOf(
                    LockTargetIds.PAGE_OTHER_SETTINGS,
                    LockTargetIds.OTHER_DATETIME,
                    LockTargetIds.OTHER_TIMEZONE,
                    LockTargetIds.OTHER_CLEAR_DATA,
                    LockTargetIds.OTHER_DUAL_APPS,
                    LockTargetIds.OTHER_TETHERING,
                    LockTargetIds.OTHER_KEEP_ALIVE,
                    LockTargetIds.OTHER_RECENTS_GUARD
                )
            )
        }

        if (isRemote) {
            val parsed = if (wardId.isNotBlank()) RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON) else null
            if (parsed == null) {
                Timber.tag(TAG).e("Refusing remote launch: missing/invalid wardId or policy handoff")
                Toast.makeText(applicationContext, getString(R.string.toast_guardian_policy_save_failed), Toast.LENGTH_LONG).show()
                finish(); return
            }
            initialPolicy = parsed
        } else {
            initialPolicy = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
        }

        val restoredInitialPolicyJson = if (isRemote) {
            savedInstanceState?.getString(STATE_INITIAL_POLICY_JSON)
        } else {
            null
        }
        if (!restoredInitialPolicyJson.isNullOrBlank()) {
            initialPolicy = DevicePolicyBundle.fromJsonOrNull(restoredInitialPolicyJson) ?: initialPolicy
        }
        hasPendingResultOk = savedInstanceState?.getBoolean(STATE_HAS_PENDING_RESULT_OK, false) == true
        pendingResultPolicyJson = savedInstanceState?.getString(STATE_PENDING_RESULT_POLICY_JSON)
        if (hasPendingResultOk) {
            val resIntent = Intent().apply {
                pendingResultPolicyJson
                    ?.takeIf { it.isNotBlank() }
                    ?.let { DevicePolicyBundle.fromJsonOrNull(it) }
                    ?.let { RemotePolicyHandoffCache.writeToIntent(this, it, EXTRA_UPDATED_POLICY_JSON) }
            }
            setResult(Activity.RESULT_OK, resIntent)
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        setupFragmentResultListeners()
        initViews()
        lockDelegate.bindOptionLocks(toolbar)
        bindInitialPolicy()
        savedInstanceState?.let { restoreDraftState(it) }
        if (isRemote && savedInstanceState != null) {
            savedInstanceState.getString(STATE_DRAFT_GUARDIAN_LOCKS_JSON)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatching { GuardianTargetLocksCodec.fromJson(org.json.JSONObject(raw)) }
                        .getOrNull()
                        ?.let { draftGuardianLockedTargets = it }
                }
        }
        setupListeners()
        lockDelegate.startObservingAndReattach(
            savedInstanceState = savedInstanceState,
            onSingleTargetAllowed = ::applyUnlockedSingleTarget,
            onSaveChainAllowed = ::executeSaveChanges,
            onSaveChainExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            },
            onSingleStrengthenAllowed = ::applyStrengthenedSingleTarget,
            onSingleStrengthenDenied = ::revertStrengthenedSingleTarget
        )
        updateSaveButtonState()
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_RECENTS_LOCK_GUARD_GUIDE, this) { _, bundle ->
            when (bundle.getString(FeatureGuideBottomSheet.RESULT_ACTION)) {
                FeatureGuideBottomSheet.ACTION_CONFIRM -> {
                    lockDelegate.interceptSingleStrengthening(
                        targetId = LockTargetIds.OTHER_RECENTS_GUARD,
                        reqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_RECENTS_GUARD,
                        onRevertUi = { revertRecentsLockGuardSwitch() }
                    ) {
                        setSwitchSilently(switchRecentsLockGuard, true)
                        isRecentsLockGuardEnabled = true
                        updateBackgroundKeepAliveOemHint()
                        commitLocalOrDraftChange()
                    }
                }
                FeatureGuideBottomSheet.ACTION_CANCEL -> {
                    revertRecentsLockGuardSwitch()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::lockDelegate.isInitialized) {
            lockDelegate.exportPendingUnlocks(outState)
        }
        val initialJson = initialPolicy.toJson()
        if (initialJson.length <= RemotePolicyHandoffCache.SAFE_INLINE_JSON_MAX_CHARS) {
            outState.putString(STATE_INITIAL_POLICY_JSON, initialJson)
        }
        outState.putBoolean(STATE_HAS_PENDING_RESULT_OK, hasPendingResultOk)
        pendingResultPolicyJson?.takeIf {
            it.length <= RemotePolicyHandoffCache.SAFE_INLINE_JSON_MAX_CHARS
        }?.let { outState.putString(STATE_PENDING_RESULT_POLICY_JSON, it) }
        outState.putBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        outState.putBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        outState.putBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        outState.putBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        outState.putBoolean(STATE_RECENTS_LOCK_GUARD, isRecentsLockGuardEnabled)
        outState.putBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        outState.putString(STATE_TIMEZONE_ID, selectedTimeZoneId)
        pendingUnlockTimeZoneId?.let { outState.putString(STATE_PENDING_UNLOCK_TIMEZONE_ID, it) }
        if (isRemote) {
            outState.putString(
                STATE_DRAFT_GUARDIAN_LOCKS_JSON,
                GuardianTargetLocksCodec.toJsonObject(draftGuardianLockedTargets).toString()
            )
        }
    }

    private fun restoreDraftState(state: Bundle) {
        isDateTimeLocked = state.getBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        isClearAppDataAllowed = state.getBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        isDualAppsAllowed = state.getBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        isBackgroundKeepAliveEnabled = state.getBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        isRecentsLockGuardEnabled = state.getBoolean(STATE_RECENTS_LOCK_GUARD, isRecentsLockGuardEnabled)
        isTetheringBlocked = state.getBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        selectedTimeZoneId = state.getString(STATE_TIMEZONE_ID, selectedTimeZoneId).orEmpty().ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
        pendingUnlockTimeZoneId = state.getString(STATE_PENDING_UNLOCK_TIMEZONE_ID)
        applyDraftToViews()
    }

    override fun onResume() {
        super.onResume()
        if (!isRemote) {
            if (lockDelegate.ensureLocalAccessPermitted()) {
                lockDelegate.refreshAllAttachedPills()
                if (!isSaving && pendingUnlockTimeZoneId == null) {
                    val latestLocal = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
                    if (latestLocal != initialPolicy) {
                        initialPolicy = latestLocal
                        bindInitialPolicy()
                        updateSaveButtonState()
                    }
                }
            }
        } else {
            teardownUiHelper.syncRemoteCompletionStateOnResume(this, wardId, wardName) {
                handleRemoteTeardownCompleted()
            }
        }
    }

    private fun handleRemoteTeardownCompleted() {
        if (isFinishing || isDestroyed) return
        setResult(Activity.RESULT_OK)
        backPressedCallback.isEnabled = false
        Toast.makeText(applicationContext, getString(R.string.toast_guardian_supervision_ended), Toast.LENGTH_LONG).show()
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
        rootLayout = findViewById(R.id.layoutRootOtherSettings)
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
        tvDeviceSpecificSettingsHeader = findViewById(R.id.tvDeviceSpecificSettingsHeader)
        cardAllowDualApps = findViewById(R.id.cardAllowDualApps)
        switchAllowDualApps = findViewById<MaterialSwitch>(R.id.switchAllowDualApps).apply { isSaveEnabled = false }
        val showDualApps = shouldShowDualAppsToggle()
        cardAllowDualApps.visibility = if (showDualApps) View.VISIBLE else View.GONE
        tvDeviceSpecificSettingsHeader.visibility = if (showDualApps && isRemote && initialPolicy.wardSupportsDualApps == null) {
            View.VISIBLE
        } else {
            View.GONE
        }
        cardShowGalaxyStore = findViewById(R.id.cardShowGalaxyStore)
        btnOpenGalaxyStore = findViewById(R.id.btnOpenGalaxyStore)
        btnPinGalaxyStoreShortcut = findViewById(R.id.btnPinGalaxyStoreShortcut)
        OtherSettingsGalaxyStoreHelper.bindCard(
            activity = this,
            isRemote = isRemote,
            cardShowGalaxyStore = cardShowGalaxyStore,
            btnOpenGalaxyStore = btnOpenGalaxyStore,
            btnPinGalaxyStoreShortcut = btnPinGalaxyStoreShortcut
        )
        switchBackgroundKeepAlive = findViewById<MaterialSwitch>(R.id.switchBackgroundKeepAlive).apply { isSaveEnabled = false }
        switchRecentsLockGuard = findViewById<MaterialSwitch>(R.id.switchRecentsLockGuard).apply { isSaveEnabled = false }
        btnRecentsLockGuardHowItWorks = findViewById(R.id.btnRecentsLockGuardHowItWorks)
        tvBackgroundKeepAliveOemHint = findViewById(R.id.tvBackgroundKeepAliveOemHint)
        cardBottomBarOtherSettings = findViewById(R.id.cardBottomBarOtherSettings)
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
        if (isRemote) {
            // Hide when ward explicitly reports no Dual Apps support; show when true or unknown (older ward app).
            return initialPolicy.wardSupportsDualApps != false
        }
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
        draftGuardianLockedTargets = initialPolicy.guardianLockedTargets
        applyDraftToViews()
    }

    private fun applyDraftToViews() {
        isProgrammaticUpdate = true
        try {
            switchLockDateTime.isChecked = isDateTimeLocked
            // UI-only polarity inversion: ON ("Prevent") maps to stored allow=false.
            switchAllowAppsDataClearing.isChecked = OtherSettingsUiPolarity.toPreventSwitchChecked(isClearAppDataAllowed)
            switchAllowDualApps.isChecked = OtherSettingsUiPolarity.toPreventSwitchChecked(isDualAppsAllowed)
            switchBackgroundKeepAlive.isChecked = isBackgroundKeepAliveEnabled
            switchRecentsLockGuard.isChecked = isRecentsLockGuardEnabled
            switchBlockTethering.isChecked = isTetheringBlocked
            updateBackgroundKeepAliveOemHint()
            updateTimezoneViews()
        } finally {
            isProgrammaticUpdate = false
        }
    }

    private fun buildCandidatePolicy(
        dateTimeLocked: Boolean = isDateTimeLocked,
        clearAppDataAllowed: Boolean = isClearAppDataAllowed,
        dualAppsAllowed: Boolean = isDualAppsAllowed,
        backgroundKeepAliveEnabled: Boolean = isBackgroundKeepAliveEnabled,
        recentsLockGuardEnabled: Boolean = isRecentsLockGuardEnabled,
        tetheringBlocked: Boolean = isTetheringBlocked,
        timeZoneId: String = selectedTimeZoneId
    ): DevicePolicyBundle = initialPolicy.copy(
        isDateTimeLocked = dateTimeLocked,
        isClearAppDataAllowed = clearAppDataAllowed,
        isDualAppsAllowed = dualAppsAllowed,
        isBackgroundKeepAliveEnabled = backgroundKeepAliveEnabled,
        isRecentsLockGuardEnabled = recentsLockGuardEnabled,
        isTetheringBlocked = tetheringBlocked,
        timeZoneId = timeZoneId
    )

    private fun commitLocalOrDraftChange() {
        if (isRemote) {
            updateSaveButtonState()
            return
        }
        if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
            lockDelegate.clearAllDraftAuthorizations()
            bindInitialPolicy()
            updateSaveButtonState()
            return
        }
        if (isSaving || !hasUnsavedChanges()) {
            if (isSaving && hasUnsavedChanges()) {
                hasQueuedLocalSave = true
            }
            updateSaveButtonState()
            return
        }
        executeSaveChanges()
    }

    private fun setSwitchSilently(sw: MaterialSwitch, checked: Boolean) {
        isProgrammaticUpdate = true
        try {
            sw.isChecked = checked
        } finally {
            isProgrammaticUpdate = false
        }
    }

    private fun applyUnlockedSingleTarget(targetId: String) {
        when (targetId) {
            LockTargetIds.OTHER_DATETIME -> {
                setSwitchSilently(switchLockDateTime, false)
                isDateTimeLocked = false
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_TIMEZONE -> {
                val pendingTz = pendingUnlockTimeZoneId?.takeIf { it.isNotBlank() } ?: return
                pendingUnlockTimeZoneId = null
                selectedTimeZoneId = pendingTz
                updateTimezoneViews()
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_CLEAR_DATA -> {
                setSwitchSilently(switchAllowAppsDataClearing, false)
                isClearAppDataAllowed = true
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_DUAL_APPS -> {
                setSwitchSilently(switchAllowDualApps, false)
                isDualAppsAllowed = true
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_TETHERING -> {
                setSwitchSilently(switchBlockTethering, false)
                isTetheringBlocked = false
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_KEEP_ALIVE -> {
                setSwitchSilently(switchBackgroundKeepAlive, false)
                isBackgroundKeepAliveEnabled = false
                updateBackgroundKeepAliveOemHint()
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_RECENTS_GUARD -> {
                setSwitchSilently(switchRecentsLockGuard, false)
                isRecentsLockGuardEnabled = false
                updateBackgroundKeepAliveOemHint()
                commitLocalOrDraftChange()
            }
        }
    }

    private fun requestTimezoneChange(newZoneId: String, onAfterAllowed: (() -> Unit)? = null) {
        if (newZoneId == selectedTimeZoneId || isSaving) return
        val applyChange: () -> Unit = {
            pendingUnlockTimeZoneId = null
            selectedTimeZoneId = newZoneId
            updateTimezoneViews()
            commitLocalOrDraftChange()
            onAfterAllowed?.invoke()
        }
        if (isRemote) {
            applyChange()
            return
        }
        pendingUnlockTimeZoneId = newZoneId
        lockDelegate.interceptSingleWeakening(
            initialPolicy = initialPolicy,
            candidatePolicy = buildCandidatePolicy(timeZoneId = newZoneId),
            targetId = LockTargetIds.OTHER_TIMEZONE,
            reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_TIMEZONE,
            onRevertUi = {
                pendingUnlockTimeZoneId = null
                updateTimezoneViews()
            },
            onAllowed = applyChange
        )
    }

    private fun setupListeners() {
        switchLockDateTime.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                if (isRemote) {
                    isDateTimeLocked = false
                    updateSaveButtonState()
                    return@setOnCheckedChangeListener
                }
                lockDelegate.interceptSingleWeakening(
                    initialPolicy = initialPolicy,
                    candidatePolicy = buildCandidatePolicy(dateTimeLocked = false),
                    targetId = LockTargetIds.OTHER_DATETIME,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_DATETIME,
                    onRevertUi = { setSwitchSilently(switchLockDateTime, true) }
                ) {
                    setSwitchSilently(switchLockDateTime, false)
                    isDateTimeLocked = false
                    commitLocalOrDraftChange()
                }
                return@setOnCheckedChangeListener
            }
            lockDelegate.interceptSingleStrengthening(
                targetId = LockTargetIds.OTHER_DATETIME,
                reqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_DATETIME,
                onRevertUi = { setSwitchSilently(switchLockDateTime, false) }
            ) {
                setSwitchSilently(switchLockDateTime, true)
                isDateTimeLocked = true
                commitLocalOrDraftChange()
            }
        }

        // UI-only polarity inversion: UI ON ("Prevent") == stored allow=false; UI OFF == stored allow=true (weakening).
        switchAllowAppsDataClearing.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            val newAllowClearData = OtherSettingsUiPolarity.toStoredAllowFlag(isChecked)
            if (newAllowClearData) {
                if (isRemote) {
                    isClearAppDataAllowed = true
                    updateSaveButtonState()
                    return@setOnCheckedChangeListener
                }
                lockDelegate.interceptSingleWeakening(
                    initialPolicy = initialPolicy,
                    candidatePolicy = buildCandidatePolicy(clearAppDataAllowed = true),
                    targetId = LockTargetIds.OTHER_CLEAR_DATA,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_CLEAR_DATA,
                    onRevertUi = { setSwitchSilently(switchAllowAppsDataClearing, true) }
                ) {
                    setSwitchSilently(switchAllowAppsDataClearing, false)
                    isClearAppDataAllowed = true
                    commitLocalOrDraftChange()
                }
                return@setOnCheckedChangeListener
            }
            lockDelegate.interceptSingleStrengthening(
                targetId = LockTargetIds.OTHER_CLEAR_DATA,
                reqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_CLEAR_DATA,
                onRevertUi = { setSwitchSilently(switchAllowAppsDataClearing, false) }
            ) {
                setSwitchSilently(switchAllowAppsDataClearing, true)
                isClearAppDataAllowed = false
                commitLocalOrDraftChange()
            }
        }

        switchBlockTethering.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (isChecked && !isTetheringBlocked) {
                showBlockTetheringConfirmDialog()
            } else if (!isChecked) {
                if (isRemote) {
                    isTetheringBlocked = false
                    updateSaveButtonState()
                    return@setOnCheckedChangeListener
                }
                lockDelegate.interceptSingleWeakening(
                    initialPolicy = initialPolicy,
                    candidatePolicy = buildCandidatePolicy(tetheringBlocked = false),
                    targetId = LockTargetIds.OTHER_TETHERING,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_TETHERING,
                    onRevertUi = { setSwitchSilently(switchBlockTethering, true) }
                ) {
                    setSwitchSilently(switchBlockTethering, false)
                    isTetheringBlocked = false
                    commitLocalOrDraftChange()
                }
            } else {
                isTetheringBlocked = isChecked
                commitLocalOrDraftChange()
            }
        }

        // UI-only polarity inversion: UI ON ("Prevent") == stored allow=false; UI OFF == stored allow=true (weakening).
        switchAllowDualApps.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            val newAllowDualApps = OtherSettingsUiPolarity.toStoredAllowFlag(isChecked)
            if (newAllowDualApps) {
                if (isRemote) {
                    isDualAppsAllowed = true
                    updateSaveButtonState()
                    return@setOnCheckedChangeListener
                }
                lockDelegate.interceptSingleWeakening(
                    initialPolicy = initialPolicy,
                    candidatePolicy = buildCandidatePolicy(dualAppsAllowed = true),
                    targetId = LockTargetIds.OTHER_DUAL_APPS,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_DUAL_APPS,
                    onRevertUi = { setSwitchSilently(switchAllowDualApps, true) }
                ) {
                    setSwitchSilently(switchAllowDualApps, false)
                    isDualAppsAllowed = true
                    commitLocalOrDraftChange()
                }
                return@setOnCheckedChangeListener
            }
            lockDelegate.interceptSingleStrengthening(
                targetId = LockTargetIds.OTHER_DUAL_APPS,
                reqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_DUAL_APPS,
                onRevertUi = { setSwitchSilently(switchAllowDualApps, false) }
            ) {
                setSwitchSilently(switchAllowDualApps, true)
                isDualAppsAllowed = false
                commitLocalOrDraftChange()
            }
        }

        switchBackgroundKeepAlive.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                if (isRemote) {
                    isBackgroundKeepAliveEnabled = false
                    updateBackgroundKeepAliveOemHint()
                    updateSaveButtonState()
                    return@setOnCheckedChangeListener
                }
                lockDelegate.interceptSingleWeakening(
                    initialPolicy = initialPolicy,
                    candidatePolicy = buildCandidatePolicy(backgroundKeepAliveEnabled = false),
                    targetId = LockTargetIds.OTHER_KEEP_ALIVE,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_KEEP_ALIVE,
                    onRevertUi = { setSwitchSilently(switchBackgroundKeepAlive, true) }
                ) {
                    setSwitchSilently(switchBackgroundKeepAlive, false)
                    isBackgroundKeepAliveEnabled = false
                    updateBackgroundKeepAliveOemHint()
                    commitLocalOrDraftChange()
                }
                return@setOnCheckedChangeListener
            }
            lockDelegate.interceptSingleStrengthening(
                targetId = LockTargetIds.OTHER_KEEP_ALIVE,
                reqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_KEEP_ALIVE,
                onRevertUi = { setSwitchSilently(switchBackgroundKeepAlive, false) }
            ) {
                setSwitchSilently(switchBackgroundKeepAlive, true)
                isBackgroundKeepAliveEnabled = true
                updateBackgroundKeepAliveOemHint()
                commitLocalOrDraftChange()
            }
        }

        switchRecentsLockGuard.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (isChecked && !isRecentsLockGuardEnabled) {
                showRecentsLockGuardConfirmDialog()
            } else if (!isChecked) {
                if (isRemote) {
                    isRecentsLockGuardEnabled = false
                    updateBackgroundKeepAliveOemHint()
                    updateSaveButtonState()
                    return@setOnCheckedChangeListener
                }
                lockDelegate.interceptSingleWeakening(
                    initialPolicy = initialPolicy,
                    candidatePolicy = buildCandidatePolicy(recentsLockGuardEnabled = false),
                    targetId = LockTargetIds.OTHER_RECENTS_GUARD,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_RECENTS_GUARD,
                    onRevertUi = { setSwitchSilently(switchRecentsLockGuard, true) }
                ) {
                    setSwitchSilently(switchRecentsLockGuard, false)
                    isRecentsLockGuardEnabled = false
                    updateBackgroundKeepAliveOemHint()
                    commitLocalOrDraftChange()
                }
            } else {
                isRecentsLockGuardEnabled = isChecked
                updateBackgroundKeepAliveOemHint()
                commitLocalOrDraftChange()
            }
        }

        btnRecentsLockGuardHowItWorks.setOnClickListener {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastGuideClickTime < 600L) return@setOnClickListener
            lastGuideClickTime = now
            showRecentsLockGuardGuide(FeatureGuideMode.PREVIEW)
        }

        actvTimezonePicker.setOnItemClickListener { parent, _, position, _ ->
            val option = parent.getItemAtPosition(position) as? IslamicTimeZoneRegistry.TimeZoneOption
            if (option != null && option.id != selectedTimeZoneId) {
                requestTimezoneChange(option.id)
            }
        }

        btnAutoDetectTimezone.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAutoDetectClickTime < 800L || isSaving) return@setOnClickListener
            lastAutoDetectClickTime = now
            val detected = IslamicTimeZoneRegistry.detectCurrentDeviceOption()
            val detectedMsg = getString(R.string.timezone_detected_toast, detected.displayText(isEnglishUiActive()))
            if (selectedTimeZoneId != detected.id) {
                requestTimezoneChange(detected.id) {
                    if (isRemote) {
                        HisnFeedback.show(rootLayout, detectedMsg, HisnFeedback.Severity.INFO)
                    }
                }
            } else {
                HisnFeedback.show(rootLayout, detectedMsg, HisnFeedback.Severity.INFO)
            }
        }

        btnResetToMakkah.setOnClickListener {
            if (selectedTimeZoneId != CurfewConfig.DEFAULT_TIMEZONE_ID) {
                requestTimezoneChange(CurfewConfig.DEFAULT_TIMEZONE_ID)
            }
        }

        btnSaveOtherSettingsChanges.setOnClickListener { saveChanges() }
    }

    private fun showBlockTetheringConfirmDialog() {
        val revertSwitch = {
            setSwitchSilently(switchBlockTethering, false)
            isTetheringBlocked = false
            updateSaveButtonState()
        }
        tetheringConfirmDialog = OtherSettingsDialogs.showBlockTetheringConfirmDialog(
            activity = this,
            existingDialog = tetheringConfirmDialog,
            isAlreadyBlocked = isTetheringBlocked,
            onConfirm = {
                lockDelegate.interceptSingleStrengthening(
                    targetId = LockTargetIds.OTHER_TETHERING,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_TETHERING,
                    onRevertUi = revertSwitch
                ) {
                    setSwitchSilently(switchBlockTethering, true)
                    isTetheringBlocked = true
                    commitLocalOrDraftChange()
                }
            },
            onRevert = revertSwitch
        )
    }

    private fun applyStrengthenedSingleTarget(targetId: String) {
        when (targetId) {
            LockTargetIds.OTHER_DATETIME -> {
                setSwitchSilently(switchLockDateTime, true)
                isDateTimeLocked = true
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_CLEAR_DATA -> {
                setSwitchSilently(switchAllowAppsDataClearing, true)
                isClearAppDataAllowed = false
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_DUAL_APPS -> {
                setSwitchSilently(switchAllowDualApps, true)
                isDualAppsAllowed = false
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_TETHERING -> {
                setSwitchSilently(switchBlockTethering, true)
                isTetheringBlocked = true
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_KEEP_ALIVE -> {
                setSwitchSilently(switchBackgroundKeepAlive, true)
                isBackgroundKeepAliveEnabled = true
                updateBackgroundKeepAliveOemHint()
                commitLocalOrDraftChange()
            }
            LockTargetIds.OTHER_RECENTS_GUARD -> {
                setSwitchSilently(switchRecentsLockGuard, true)
                isRecentsLockGuardEnabled = true
                updateBackgroundKeepAliveOemHint()
                commitLocalOrDraftChange()
            }
        }
    }

    private fun revertStrengthenedSingleTarget(targetId: String) {
        when (targetId) {
            LockTargetIds.OTHER_DATETIME -> setSwitchSilently(switchLockDateTime, false)
            LockTargetIds.OTHER_CLEAR_DATA -> setSwitchSilently(switchAllowAppsDataClearing, false)
            LockTargetIds.OTHER_DUAL_APPS -> setSwitchSilently(switchAllowDualApps, false)
            LockTargetIds.OTHER_TETHERING -> {
                setSwitchSilently(switchBlockTethering, false)
                isTetheringBlocked = false
                updateSaveButtonState()
            }
            LockTargetIds.OTHER_KEEP_ALIVE -> setSwitchSilently(switchBackgroundKeepAlive, false)
            LockTargetIds.OTHER_RECENTS_GUARD -> revertRecentsLockGuardSwitch()
        }
    }

    private fun revertRecentsLockGuardSwitch() {
        setSwitchSilently(switchRecentsLockGuard, false)
        isRecentsLockGuardEnabled = false
        updateBackgroundKeepAliveOemHint()
        updateSaveButtonState()
    }

    private fun showRecentsLockGuardConfirmDialog() =
        OtherSettingsDialogs.showRecentsLockGuardGuide(this, isRemote, FeatureGuideMode.CONFIRM)

    private fun showRecentsLockGuardGuide(mode: FeatureGuideMode) =
        OtherSettingsDialogs.showRecentsLockGuardGuide(this, isRemote, mode)

    private fun isEnglishUiActive(): Boolean = OtherSettingsDialogs.isEnglishUiActive(this)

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
                selectedTimeZoneId != initialPolicy.timeZoneId ||
                (isRemote && draftGuardianLockedTargets != initialPolicy.guardianLockedTargets)
    }

    private fun updateSaveButtonState() {
        val controlsEnabled = !isSaving
        switchLockDateTime.isEnabled = controlsEnabled
        switchAllowAppsDataClearing.isEnabled = controlsEnabled
        switchAllowDualApps.isEnabled = controlsEnabled
        switchBackgroundKeepAlive.isEnabled = controlsEnabled
        switchRecentsLockGuard.isEnabled = controlsEnabled
        switchBlockTethering.isEnabled = controlsEnabled
        actvTimezonePicker.isEnabled = controlsEnabled
        tilTimezonePicker.isEnabled = controlsEnabled
        btnAutoDetectTimezone.isEnabled = controlsEnabled
        btnResetToMakkah.isEnabled = controlsEnabled
        val dirty = hasUnsavedChanges()
        val canSave = dirty && controlsEnabled
        cardBottomBarOtherSettings.isVisible = isRemote && dirty
        btnSaveOtherSettingsChanges.isEnabled = canSave
        btnSaveOtherSettingsChanges.alpha = if (canSave) 1.0f else 0.5f
        backPressedCallback.isEnabled = isSaving || (isRemote && dirty)
    }

    private fun saveChanges() {
        if (!isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
            return
        }
        if (isSaving || !hasUnsavedChanges()) return
        val draft = initialPolicy.copy(
            isDateTimeLocked = isDateTimeLocked,
            isClearAppDataAllowed = isClearAppDataAllowed,
            isDualAppsAllowed = isDualAppsAllowed,
            isBackgroundKeepAliveEnabled = isBackgroundKeepAliveEnabled,
            isRecentsLockGuardEnabled = isRecentsLockGuardEnabled,
            isTetheringBlocked = isTetheringBlocked,
            timeZoneId = selectedTimeZoneId
        )
        lockDelegate.interceptSaveIfWeakened(
            initialPolicy = initialPolicy,
            draftPolicy = draft
        ) {
            executeSaveChanges()
        }
    }

    private fun executeSaveChanges() {
        if (isSaving || !hasUnsavedChanges()) return
        isSaving = true
        updateSaveButtonState()

        val prevBackgroundKeepAlive = initialPolicy.isBackgroundKeepAliveEnabled
        val snapshot = OtherSettingsPersistenceRunner.DraftSnapshot(
            isRemote = isRemote,
            wardId = wardId,
            initialPolicy = initialPolicy,
            dateTimeLocked = isDateTimeLocked,
            clearAppDataAllowed = isClearAppDataAllowed,
            dualAppsAllowed = isDualAppsAllowed,
            backgroundKeepAliveEnabled = isBackgroundKeepAliveEnabled,
            recentsLockGuardEnabled = isRecentsLockGuardEnabled,
            tetheringBlocked = isTetheringBlocked,
            timeZoneId = selectedTimeZoneId,
            draftGuardianLocks = draftGuardianLockedTargets
        )
        val app = applicationContext

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val outcome = OtherSettingsPersistenceRunner.persistAndReconcile(app, snapshot)
                val finalSavedPolicy = outcome.savedPolicy
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    isSaving = false
                    if (finalSavedPolicy != null) {
                        lockDelegate.clearAllDraftAuthorizations()
                        val updatedJson = finalSavedPolicy.toJson()
                        val resultIntent = Intent().apply {
                            RemotePolicyHandoffCache.writeToIntent(this, finalSavedPolicy, EXTRA_UPDATED_POLICY_JSON)
                        }
                        setResult(Activity.RESULT_OK, resultIntent)
                        if (!isRemote) {
                            initialPolicy = finalSavedPolicy
                            hasPendingResultOk = true
                            pendingResultPolicyJson = updatedJson
                            if (hasQueuedLocalSave && hasUnsavedChanges()) {
                                hasQueuedLocalSave = false
                                executeSaveChanges()
                                return@withContext
                            }
                            hasQueuedLocalSave = false
                            bindInitialPolicy()
                            updateSaveButtonState()
                            HisnFeedback.show(rootLayout, R.string.toast_self_policy_saved, HisnFeedback.Severity.SUCCESS)
                            if (outcome.isOwner && !prevBackgroundKeepAlive && finalSavedPolicy.isBackgroundKeepAliveEnabled) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastBatteryExemptionPromptTime > 800L) {
                                    lastBatteryExemptionPromptTime = now
                                    com.drmohammed.antiporn.core.util.BatteryExemptionHelper.requestExemptionIfNeeded(this@OtherSettingsActivity)
                                }
                            }
                            if (outcome.needsA11yOnboarding && !supportFragmentManager.isStateSaved) {
                                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                                    supportFragmentManager,
                                    AccessibilityOnboardingBottomSheet.REASON_RECENTS_LOCK_GUARD
                                )
                            }
                            return@withContext
                        }
                        Toast.makeText(applicationContext, getString(R.string.toast_guardian_policy_saved), Toast.LENGTH_SHORT).show()
                        backPressedCallback.isEnabled = false
                        finish()
                    } else {
                        hasQueuedLocalSave = false
                        showSaveFailed()
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving other settings")
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    isSaving = false
                    hasQueuedLocalSave = false
                    showSaveFailed()
                }
            }
        }
    }

    private fun showSaveFailed() {
        if (!isRemote) {
            lockDelegate.clearAllDraftAuthorizations()
            bindInitialPolicy()
        }
        updateSaveButtonState()
        val isOfflineFail = isRemote && (
            !NetworkConnectivityMonitor.isOnlineNow(this) ||
                PolicyRepository.getInstance(this).lastRemotePushFailureWasOffline
            )
        val failRes = when {
            isOfflineFail -> R.string.toast_remote_save_offline_draft_kept
            isRemote -> R.string.toast_guardian_policy_save_failed
            else -> R.string.toast_self_policy_save_failed
        }
        HisnFeedback.show(
            rootLayout,
            failRes,
            if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
        )
    }

    private fun showDiscardConfirmationDialog() =
        OtherSettingsDialogs.showDiscardConfirmationDialog(this)

    override fun onDestroy() {
        tetheringConfirmDialog?.dismiss()
        tetheringConfirmDialog = null
        teardownUiHelper.dismiss()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OtherSettings"
        private const val REQ_DISCARD_CHANGES = OtherSettingsDialogs.REQ_DISCARD_CHANGES
        private const val REQ_RECENTS_LOCK_GUARD_GUIDE = OtherSettingsDialogs.REQ_RECENTS_LOCK_GUARD_GUIDE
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
        private const val STATE_PENDING_UNLOCK_TIMEZONE_ID = "state_pending_unlock_timezone_id"
        private const val STATE_DRAFT_GUARDIAN_LOCKS_JSON = "state_draft_guardian_locks_json"
    }
}
