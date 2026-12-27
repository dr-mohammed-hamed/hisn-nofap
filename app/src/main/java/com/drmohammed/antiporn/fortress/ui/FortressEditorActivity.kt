package com.drmohammed.antiporn.fortress.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityFortressEditorBinding
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.curfew.CurfewAppPickerBottomSheet
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.OptionLockConfigBottomSheet
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Dual-mode (Local Self-Control / Remote Guardian) editor for creating, editing,
 * and deleting Fortresses while enforcing Emergency Fortress & active-session guards.
 */
class FortressEditorActivity : AppCompatActivity() {

    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper
    private lateinit var binding: ActivityFortressEditorBinding
    private lateinit var viewBinder: FortressEditorViewBinder

    private var isRemote = false
    private var wardId: String = ""
    private var wardActiveFortressId: String? = null
    private var wardActiveFortressEndsAtWall: Long = 0L
    private var targetFortressId: String? = null
    private var existingProfile: FortressProfile? = null
    private lateinit var initialPolicy: DevicePolicyBundle
    private var draftGuardianLockedTargets: Map<String, String> = emptyMap()
    private var isSaving = false
    private var deleteDialog: AlertDialog? = null
    private var strictSaveWarningDialog: AlertDialog? = null

    private val backPressedCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (isSaving) return
            if (hasUnsavedChanges()) {
                showDiscardConfirmationDialog()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityFortressEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyWindowInsets()

        isRemote = intent.getBooleanExtra(FortressesListActivity.EXTRA_IS_REMOTE, false)
        wardId = intent.getStringExtra(FortressesListActivity.EXTRA_WARD_ID).orEmpty()
        targetFortressId = intent.getStringExtra(EXTRA_FORTRESS_ID)?.takeIf { it.isNotBlank() }

        if (!isRemote && !ensureLocalFortressPermission()) {
            finish()
            return
        }

        if (isRemote) {
            val parsed = RemotePolicyHandoffCache.resolveFromIntent(intent, FortressesListActivity.EXTRA_POLICY_JSON)
            if (wardId.isBlank() || parsed == null) {
                Timber.tag(TAG).e("Refusing remote FortressEditor launch: missing wardId or policyJson")
                Toast.makeText(applicationContext, getString(R.string.toast_guardian_policy_save_failed), Toast.LENGTH_LONG).show()
                finish()
                return
            }
            initialPolicy = parsed
            draftGuardianLockedTargets = parsed.guardianLockedTargets
            wardActiveFortressId = intent.getStringExtra(FortressesListActivity.EXTRA_WARD_ACTIVE_FORTRESS_ID)
                ?.takeIf { it.isNotBlank() }
                ?: parsed.wardActiveFortressId
            wardActiveFortressEndsAtWall = intent.getLongExtra(
                FortressesListActivity.EXTRA_WARD_ACTIVE_FORTRESS_ENDS_AT_WALL,
                parsed.wardActiveFortressEndsAtWall
            )
        } else {
            initialPolicy = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
            draftGuardianLockedTargets = initialPolicy.guardianLockedTargets
        }
        if (isRemote && savedInstanceState != null) {
            savedInstanceState.getString(KEY_DRAFT_GUARDIAN_LOCKS_JSON)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatching { GuardianTargetLocksCodec.fromJson(org.json.JSONObject(raw)) }
                        .getOrNull()
                        ?.let { draftGuardianLockedTargets = it }
                }
        }

        val profile = targetFortressId?.let { initialPolicy.fortressesConfig.findById(it) }
        existingProfile = profile
        if (profile != null && isTargetFortressActive(profile.id)) {
            Toast.makeText(applicationContext, getString(R.string.fortress_active_edit_blocked_toast), Toast.LENGTH_LONG).show()
            finish()
            return
        }

        optionLockHelper = SelfControlOptionLockHelper(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard
        )
        guardianOptionLockHelper = GuardianOptionLockHelper(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            currentModeProvider = { targetId ->
                GuardianTargetLockMode.fromWireValue(draftGuardianLockedTargets[targetId])
            },
            onModeSelected = { targetId, mode ->
                draftGuardianLockedTargets = draftGuardianLockedTargets.withGuardianLockMode(targetId, mode)
                updateSaveBarState()
            }
        )

        supportFragmentManager.setFragmentResultListener(
            CurfewAppPickerBottomSheet.REQUEST_KEY,
            this
        ) { _, bundle ->
            val resultMode = FortressAppMode.fromWire(
                bundle.getString(CurfewAppPickerBottomSheet.RESULT_PICKER_MODE)
            )
            if (resultMode == FortressAppMode.BLOCK_LIST && !viewBinder.isEmergency) {
                val blocked = bundle.getStringArrayList(CurfewAppPickerBottomSheet.RESULT_BLOCKLIST)?.toSet() ?: emptySet()
                viewBinder.selectedBlockedPackages = blocked
            } else {
                val allowed = bundle.getStringArrayList(CurfewAppPickerBottomSheet.RESULT_WHITELIST)?.toSet() ?: emptySet()
                val bypass = bundle.getStringArrayList(CurfewAppPickerBottomSheet.RESULT_VPN_BYPASS)?.toSet() ?: emptySet()
                viewBinder.selectedAllowedPackages = allowed
                viewBinder.selectedVpnBypassPackages = if (!viewBinder.isEmergency && viewBinder.isInternetCutEnabled) {
                    bypass
                } else {
                    emptySet()
                }
            }
            viewBinder.updateAllowedAppsSummary()
            updateSaveBarState()
        }

        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_UNLOCK_LOCK_CONFIG, this) { _, _ ->
            refreshUnlockLockSummary()
        }
        supportFragmentManager.setFragmentResultListener(REQ_REMOTE_UNLOCK_LOCK_CONFIG, this) { _, bundle ->
            val targetId = LockTargetIds.FORTRESS_EARLY_UNLOCK
            val modeWire = bundle.getString(
                com.drmohammed.antiporn.ui.accountability.GuardianOptionLockPickerBottomSheet.RESULT_KEY_MODE_WIRE
            )
            val parsedMode = GuardianTargetLockMode.fromWireValue(modeWire)
            draftGuardianLockedTargets = draftGuardianLockedTargets.withGuardianLockMode(targetId, parsedMode)
            refreshUnlockLockSummary()
            updateSaveBarState()
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        viewBinder = FortressEditorViewBinder(this, binding)
        viewBinder.bindInitialProfile(
            existingProfile = existingProfile,
            config = initialPolicy.fortressesConfig,
            savedInstanceState = savedInstanceState,
            isLocalMode = !isRemote
        )
        setupToolbarLockPill(existingProfile)
        refreshUnlockLockSummary()
        viewBinder.setupListeners(
            isRemote = isRemote,
            wardId = wardId,
            blacklistPackages = initialPolicy.customBlacklistPackages,
            canGoBack = { !isSaving },
            onDraftChanged = ::updateSaveBarState,
            onSaveClicked = ::handleSave,
            onDeleteClicked = { existingProfile?.let(::confirmDelete) },
            onConfigureUnlockLockClicked = ::openUnlockLockConfig
        )
        updateSaveBarState()
        if (!isRemote) {
            optionLockHelper.observeLockStoreUpdates()
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = binding.bannerLockStatus,
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(
                listOfNotNull(
                    LockTargetIds.PAGE_FORTRESSES,
                    existingProfile?.let(::fortressTargetId)
                )
            )
            optionLockHelper.registerSaveChainHandler(
                REQ_UNLOCK_FORTRESS_SAVE,
                SelfControlSection.FORTRESSES
            ) {
                val rebuilt = viewBinder.validateAndBuildProfile() ?: return@registerSaveChainHandler
                persistConfigMutation(
                    transform = { config -> config.upsert(rebuilt) },
                    successToastRes = R.string.fortress_toast_saved
                )
            }
            optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_FORTRESS_SAVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
            existingProfile?.let { existing ->
                optionLockHelper.registerSingleUnlockHandler(
                    REQ_UNLOCK_FORTRESS_DELETE,
                    fortressTargetId(existing)
                ) {
                    showDeleteConfirmDialog(existing)
                }
            }
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }
    }

    private fun setupToolbarLockPill(profile: FortressProfile?) {
        if (profile == null) return
        val targetId = fortressTargetId(profile)
        val toolbar = binding.toolbarFortressEditor
        val pill = toolbar.findViewWithTag<HisnLockPillView>(TAG_EDITOR_LOCK_PILL) ?: HisnLockPillView(this).apply {
            tag = TAG_EDITOR_LOCK_PILL
            val lp = Toolbar.LayoutParams(
                Toolbar.LayoutParams.WRAP_CONTENT,
                Toolbar.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                marginEnd = resources.getDimensionPixelSize(R.dimen.hisn_space_xs)
            }
            toolbar.addView(this, lp)
        }
        if (isRemote) {
            guardianOptionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = profile.resolveDisplayName(this),
                isCompactIconOnly = true
            )
        } else {
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = profile.resolveDisplayName(this),
                section = SelfControlSection.FORTRESSES,
                isCompactIconOnly = true,
                hideWhenUnlocked = false
            )
        }
    }

    private fun fortressTargetId(profile: FortressProfile): String =
        if (profile.isEmergency || profile.id == FortressProfile.EMERGENCY_FORTRESS_ID) {
            LockTargetIds.FORTRESS_EMERGENCY
        } else {
            LockTargetIds.fortress(profile.id)
        }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && !isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
        }
        if (isRemote) {
            outState.putString(
                KEY_DRAFT_GUARDIAN_LOCKS_JSON,
                GuardianTargetLocksCodec.toJsonObject(draftGuardianLockedTargets).toString()
            )
        }
        if (::viewBinder.isInitialized) {
            viewBinder.saveInstanceState(outState)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isRemote && !ensureLocalFortressPermission()) {
            finish()
            return
        }
        if (!isRemote && ::optionLockHelper.isInitialized) {
            optionLockHelper.refreshAllAttachedPills()
        } else if (isRemote && ::guardianOptionLockHelper.isInitialized) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
        refreshUnlockLockSummary()
    }

    override fun onDestroy() {
        if (::viewBinder.isInitialized) {
            viewBinder.dismissDialogs()
            viewBinder.cancelIconLoads()
        }
        deleteDialog?.dismiss()
        deleteDialog = null
        strictSaveWarningDialog?.dismiss()
        strictSaveWarningDialog = null
        super.onDestroy()
    }

    private fun openUnlockLockConfig() {
        if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return
        val targetId = LockTargetIds.FORTRESS_EARLY_UNLOCK
        val title = getString(R.string.fortress_editor_unlock_method_title)
        if (isRemote) {
            val currentMode = GuardianTargetLockMode.fromWireValue(draftGuardianLockedTargets[targetId])
            supportFragmentManager.showSafely(
                "${com.drmohammed.antiporn.ui.accountability.GuardianOptionLockPickerBottomSheet.TAG}_$targetId"
            ) {
                com.drmohammed.antiporn.ui.accountability.GuardianOptionLockPickerBottomSheet.newInstance(
                    targetId = targetId,
                    title = title,
                    currentModeWire = currentMode?.wireValue,
                    requestKey = REQ_REMOTE_UNLOCK_LOCK_CONFIG
                )
            }
        } else {
            supportFragmentManager.showSafely(OptionLockConfigBottomSheet.TAG) {
                OptionLockConfigBottomSheet.newInstance(
                    targetId = targetId,
                    title = title,
                    requestKey = REQ_UNLOCK_LOCK_CONFIG
                )
            }
        }
    }

    private fun refreshUnlockLockSummary() {
        if (!::viewBinder.isInitialized) return
        val targetId = LockTargetIds.FORTRESS_EARLY_UNLOCK
        val summary = if (isRemote) {
            when (GuardianTargetLockMode.fromWireValue(draftGuardianLockedTargets[targetId])) {
                GuardianTargetLockMode.APPROVAL_REQUIRED -> getString(R.string.guardian_lock_picker_mode_approval)
                GuardianTargetLockMode.HARD_LOCKED -> getString(R.string.guardian_lock_picker_mode_hard)
                null -> getString(R.string.fortress_unlock_locks_none)
            }
        } else {
            val rule = lockStore.getRuleFor(targetId)
            if (rule.activeLocks.isEmpty()) {
                getString(R.string.fortress_unlock_locks_none)
            } else {
                rule.activeLocks.joinToString(" · ") {
                    com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
                        .resolveLockTypeName(this, it)
                }
            }
        }
        viewBinder.updateUnlockLockSummary(summary)
    }

    private fun applyWindowInsets() {
        val root = binding.layoutRootFortressEditor
        val baseL = root.paddingLeft
        val baseT = root.paddingTop
        val baseR = root.paddingRight
        val baseB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(baseL + insets.left, baseT + insets.top, baseR + insets.right, baseB + insets.bottom)
            windowInsets
        }
    }

    private fun ensureLocalFortressPermission(): Boolean {
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.FORTRESSES)
        if (result != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            return false
        }
        return true
    }

    private fun isTargetFortressActive(fortressId: String): Boolean {
        return if (isRemote) {
            !wardActiveFortressId.isNullOrBlank() &&
                wardActiveFortressId == fortressId &&
                wardActiveFortressEndsAtWall > TrustedTimeProvider.currentTimeMillis(applicationContext)
        } else {
            FortressSessionController.getActiveSession(this)?.fortressId == fortressId
        }
    }

    private fun handleSave() {
        if (!isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
            return
        }
        if (isSaving) return
        val profile = viewBinder.validateAndBuildProfile() ?: return
        if (profile.id.isNotBlank() && isTargetFortressActive(profile.id)) {
            HisnFeedback.show(binding.root, R.string.fortress_active_edit_blocked_toast, HisnFeedback.Severity.WARNING)
            return
        }
        if (!isRemote &&
            shouldWarnStrictFortressSave(
                isStrictNoEarlyUnlock = profile.isStrictNoEarlyUnlock,
                isKioskModeEnabled = profile.isKioskModeEnabled,
                durationMinutes = profile.durationMinutes
            )
        ) {
            showStrictFortressSaveWarning(profile) {
                proceedSaveWithLockCheck(profile)
            }
            return
        }
        proceedSaveWithLockCheck(profile)
    }

    private fun showStrictFortressSaveWarning(profile: FortressProfile, onProceed: () -> Unit) {
        if (isFinishing || isDestroyed || strictSaveWarningDialog?.isShowing == true) return
        val kioskSuffix = if (profile.isKioskModeEnabled) {
            getString(R.string.fortress_strict_kiosk_warning_kiosk_suffix)
        } else {
            ""
        }
        val msg = getString(
            R.string.fortress_strict_kiosk_warning_msg,
            profile.durationMinutes,
            kioskSuffix
        )
        strictSaveWarningDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fortress_strict_kiosk_warning_title)
            .setMessage(msg)
            .setPositiveButton(R.string.btn_save_changes) { dialog, _ ->
                dialog.dismiss()
                onProceed()
            }
            .setNegativeButton(R.string.dialog_btn_cancel, null)
            .setOnDismissListener { strictSaveWarningDialog = null }
            .show()
    }

    private fun proceedSaveWithLockCheck(profile: FortressProfile) {
        val existing = existingProfile
        if (!isRemote && existing != null) {
            val targetId = fortressTargetId(existing)
            val draftConfig = initialPolicy.fortressesConfig.upsert(profile)
            val weakened = PolicyWeakeningDiffEvaluator.evaluateFortresses(initialPolicy.fortressesConfig, draftConfig)
            val strengthened = PolicyWeakeningDiffEvaluator.evaluateFortresses(draftConfig, initialPolicy.fortressesConfig) - weakened
            val livePolicy = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
            val needsWeakeningGate = targetId in weakened && lockStore.isTargetEffectivelyLocked(targetId, livePolicy)
            val needsStrengthenConfirm = targetId in strengthened && lockStore.isTargetEffectivelyLocked(targetId, livePolicy)
            if (needsWeakeningGate || needsStrengthenConfirm) {
                optionLockHelper.interceptSaveWithWeakeningDiff(
                    weakenedTargetIds = if (targetId in weakened) setOf(targetId) else emptySet(),
                    section = SelfControlSection.FORTRESSES,
                    requestKey = REQ_UNLOCK_FORTRESS_SAVE,
                    strengthenedTargetIds = if (targetId in strengthened) setOf(targetId) else emptySet(),
                    onExitRequested = {
                        backPressedCallback.isEnabled = false
                        finish()
                    }
                ) {
                    persistConfigMutation(
                        transform = { config -> config.upsert(profile) },
                        successToastRes = R.string.fortress_toast_saved
                    )
                }
                return
            }
        }
        persistConfigMutation(
            transform = { config -> config.upsert(profile) },
            successToastRes = R.string.fortress_toast_saved
        )
    }

    private fun confirmDelete(profile: FortressProfile) {
        if (!isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
            return
        }
        if (isSaving || profile.isEmergency) return
        if (isTargetFortressActive(profile.id)) {
            HisnFeedback.show(binding.root, R.string.fortress_active_edit_blocked_toast, HisnFeedback.Severity.WARNING)
            return
        }
        if (isFinishing || isDestroyed || deleteDialog?.isShowing == true) return
        val targetId = fortressTargetId(profile)
        if (!isRemote) {
            val livePolicy = runCatching {
                PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
            }.onFailure {
                Timber.tag(TAG).e(it, "Failed reading current policy")
            }.getOrNull()
            if (lockStore.isTargetEffectivelyLocked(targetId, livePolicy)) {
                optionLockHelper.interceptWeakeningAction(
                    targetId = targetId,
                    section = SelfControlSection.FORTRESSES,
                    requestKey = REQ_UNLOCK_FORTRESS_DELETE
                ) { showDeleteConfirmDialog(profile) }
                return
            }
        }
        showDeleteConfirmDialog(profile)
    }

    private fun showDeleteConfirmDialog(profile: FortressProfile) {
        if (isFinishing || isDestroyed || deleteDialog?.isShowing == true) return
        deleteDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fortress_delete_confirm_title)
            .setMessage(getString(R.string.fortress_delete_confirm_msg, profile.resolveDisplayName(this)))
            .setPositiveButton(R.string.fortress_btn_delete) { dialog, _ ->
                dialog.dismiss()
                persistConfigMutation(
                    transform = { config -> config.deleteCustom(profile.id) },
                    successToastRes = R.string.fortress_toast_deleted,
                    removedGuardianLockTargetId = if (profile.isEmergency) null else LockTargetIds.fortress(profile.id)
                )
            }
            .setNegativeButton(R.string.dialog_btn_cancel, null)
            .setOnDismissListener { deleteDialog = null }
            .show()
    }

    private fun persistConfigMutation(
        transform: (FortressesConfig) -> FortressesConfig,
        successToastRes: Int,
        removedGuardianLockTargetId: String? = null
    ) {
        isSaving = true
        viewBinder.setBusy(true)
        val app = applicationContext

        lifecycleScope.launch {
            try {
                val updatedPolicy = withContext(Dispatchers.IO + NonCancellable) {
                    val repo = PolicyRepository.getInstance(app)
                    if (isRemote) {
                        val accRepo = AccountabilityRepository.getInstance(app)
                        repo.mergeAndPushRemotePolicyPatch(
                            wardUid = wardId,
                            fallbackPolicy = initialPolicy,
                            guardianUidFallback = accRepo.getCachedUid(),
                            guardianNameFallback = accRepo.getMyDisplayName()
                        ) { latest ->
                            val now = TrustedTimeProvider.currentTimeMillis(app)
                            val mergedLocks = PolicyMergeUtils.mergeMap(
                                latest = latest.guardianLockedTargets,
                                base = initialPolicy.guardianLockedTargets,
                                draft = draftGuardianLockedTargets
                            ).let { locks ->
                                if (removedGuardianLockTargetId != null) locks - removedGuardianLockTargetId else locks
                            }
                            latest.copy(
                                fortressesConfig = transform(latest.fortressesConfig),
                                guardianLockedTargets = mergedLocks,
                                version = latest.version + 1,
                                updatedAt = now
                            )
                        }
                    } else {
                        repo.mergeAndSaveSelfPolicyPatch { latest ->
                            latest.copy(fortressesConfig = transform(latest.fortressesConfig))
                        }
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                isSaving = false
                viewBinder.setBusy(false)

                if (updatedPolicy != null) {
                    Toast.makeText(applicationContext, getString(successToastRes), Toast.LENGTH_SHORT).show()
                    val resultIntent = Intent().apply {
                        RemotePolicyHandoffCache.writeToIntent(
                            this,
                            updatedPolicy,
                            FortressesListActivity.EXTRA_UPDATED_POLICY_JSON
                        )
                    }
                    setResult(Activity.RESULT_OK, resultIntent)
                    backPressedCallback.isEnabled = false
                    finish()
                } else {
                    val isOfflineFail = isRemote && (!NetworkConnectivityMonitor.isOnlineNow(this@FortressEditorActivity) || PolicyRepository.getInstance(this@FortressEditorActivity).lastRemotePushFailureWasOffline)
                    val failRes = when {
                        isOfflineFail -> R.string.toast_remote_save_offline_draft_kept
                        isRemote -> R.string.toast_guardian_policy_save_failed
                        else -> R.string.toast_self_policy_save_failed
                    }
                    HisnFeedback.show(
                        binding.root,
                        failRes,
                        if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed persisting fortress config change")
                if (isFinishing || isDestroyed) return@launch
                isSaving = false
                viewBinder.setBusy(false)
                val isOfflineFail = isRemote && (!NetworkConnectivityMonitor.isOnlineNow(this@FortressEditorActivity) || PolicyRepository.getInstance(this@FortressEditorActivity).lastRemotePushFailureWasOffline)
                val failRes = when {
                    isOfflineFail -> R.string.toast_remote_save_offline_draft_kept
                    isRemote -> R.string.toast_guardian_policy_save_failed
                    else -> R.string.toast_self_policy_save_failed
                }
                HisnFeedback.show(
                    binding.root,
                    failRes,
                    if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                )
            }
        }
    }

    private fun hasUnsavedChanges(): Boolean {
        val draftDirty = ::viewBinder.isInitialized && viewBinder.hasUnsavedChanges()
        val guardianLocksDirty = isRemote && draftGuardianLockedTargets != initialPolicy.guardianLockedTargets
        return draftDirty || guardianLocksDirty
    }

    private fun updateSaveBarState() {
        if (!::viewBinder.isInitialized) return
        val shouldShow = viewBinder.isNewCustom || hasUnsavedChanges()
        viewBinder.updateSaveBarVisibility(shouldShow)
    }

    private fun showDiscardConfirmationDialog() {
        if (isFinishing || isDestroyed) return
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

    companion object {
        private const val TAG = "FortressEditor"
        private const val TAG_EDITOR_LOCK_PILL = "hisn_fortress_editor_lock_pill"
        private const val REQ_DISCARD_CHANGES = "req_fortress_editor_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_fortress_editor_discard_changes"
        private const val REQ_UNLOCK_FORTRESS_SAVE = "req_fortress_editor_unlock_save"
        private const val REQ_UNLOCK_FORTRESS_DELETE = "req_fortress_editor_unlock_delete"
        private const val REQ_UNLOCK_LOCK_CONFIG = "req_fortress_editor_unlock_lock_cfg"
        private const val REQ_REMOTE_UNLOCK_LOCK_CONFIG = "req_fortress_editor_remote_unlock_lock_cfg"
        private const val KEY_DRAFT_GUARDIAN_LOCKS_JSON = "key_fortress_editor_guardian_locks_json"
        const val EXTRA_FORTRESS_ID = "extra_fortress_id"

        internal fun shouldWarnStrictFortressSave(
            isStrictNoEarlyUnlock: Boolean,
            isKioskModeEnabled: Boolean,
            durationMinutes: Int
        ): Boolean = isStrictNoEarlyUnlock && (isKioskModeEnabled || durationMinutes > 120)
    }
}
