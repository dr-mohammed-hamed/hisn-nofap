package com.drmohammed.antiporn.ui.control.curfew

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Dedicated Sub-Screen for Night Curfew Settings.
 * Supports both Local (Self-Control) and Remote (Guardian) modes.
 */
class CurfewSettingsActivity : AppCompatActivity() {

    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper

    private var isRemote = false
    private var wardId: String = ""
    private lateinit var initialPolicy: DevicePolicyBundle
    private var draftGuardianLockedTargets: Map<String, String> = emptyMap()
    private lateinit var viewBinder: CurfewSettingsViewBinder

    private var isSaving = false
    private var isLoadingInitialPolicy = false
    private var isStateCapturedAfterLoad = false
    private var pendingRevertCurfewDisable = false

    private val authorizedInDraft = mutableSetOf<String>()
    private var authorizedScheduleWindow: List<Int>? = null
    private var authorizedWeekendWindow: List<Int>? = null
    private var authorizedWeekendDisable = false
    private var authorizedCurfewAppsSnapshot: Triple<Set<String>, Set<String>, Set<String>>? = null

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
        setContentView(R.layout.activity_curfew_settings)

        applyWindowInsets()

        isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        wardId = intent.getStringExtra(EXTRA_WARD_ID).orEmpty()

        if (!isRemote) {
            val accessResult = SelfControlAccessGateRegistry.checkLocalSectionAccess(
                this,
                com.drmohammed.antiporn.ui.control.gate.SelfControlSection.CURFEW
            )
            if (accessResult != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
                SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, accessResult)
                finish()
                return
            }
        }

        if (isRemote) {
            val parsed = RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON)
            if (wardId.isBlank() || parsed == null) {
                Timber.tag(TAG).e("Refusing remote curfew settings launch: missing/invalid wardId or policy handoff")
                Toast.makeText(applicationContext, getString(R.string.toast_guardian_policy_save_failed), Toast.LENGTH_LONG).show()
                finish()
                return
            }
            initialPolicy = parsed
            draftGuardianLockedTargets = parsed.guardianLockedTargets
            isStateCapturedAfterLoad = true
        } else {
            val repo = PolicyRepository.getInstance(applicationContext)
            initialPolicy = repo.getCurrentPolicy()
            draftGuardianLockedTargets = initialPolicy.guardianLockedTargets
            if (!repo.isInitialReconciliationComplete) {
                isLoadingInitialPolicy = true
            } else {
                isStateCapturedAfterLoad = true
            }
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        viewBinder = CurfewSettingsViewBinder(this, isRemote)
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
                updateSaveButtonState()
            }
        )

        supportFragmentManager.setFragmentResultListener(
            CurfewAppPickerBottomSheet.REQUEST_KEY,
            this
        ) { _, bundle ->
            val resultMode = FortressAppMode.fromWire(
                bundle.getString(CurfewAppPickerBottomSheet.RESULT_PICKER_MODE)
            )
            val newBlacklist = if (resultMode == FortressAppMode.BLOCK_LIST) {
                bundle.getStringArrayList(CurfewAppPickerBottomSheet.RESULT_BLOCKLIST)?.toSet() ?: emptySet()
            } else {
                viewBinder.selectedCurfewBlacklist
            }
            val newWhitelist = if (resultMode == FortressAppMode.BLOCK_LIST) {
                viewBinder.selectedCurfewWhitelist
            } else {
                bundle.getStringArrayList(CurfewAppPickerBottomSheet.RESULT_WHITELIST)?.toSet() ?: emptySet()
            }
            val newVpnBypass = if (resultMode == FortressAppMode.BLOCK_LIST) {
                viewBinder.selectedCurfewVpnBypass
            } else {
                bundle.getStringArrayList(CurfewAppPickerBottomSheet.RESULT_VPN_BYPASS)?.toSet() ?: emptySet()
            }

            val applySelection = {
                if (resultMode == FortressAppMode.BLOCK_LIST) {
                    viewBinder.selectedCurfewBlacklist = newBlacklist
                } else {
                    viewBinder.selectedCurfewWhitelist = newWhitelist
                    viewBinder.selectedCurfewVpnBypass = newVpnBypass
                }
                viewBinder.updateAllowedAppsLabel()
                updateSaveButtonState()
            }

            val candidate = initialPolicy.copy(
                customCurfewBlacklistPackages = newBlacklist,
                customCurfewWhitelistPackages = newWhitelist,
                curfewVpnBypassPackages = newVpnBypass
            )
            val appsWeakened = !isRemote &&
                LockTargetIds.CURFEW_APPS in PolicyWeakeningDiffEvaluator.evaluateCurfew(initialPolicy, candidate)
            val snapshot = Triple(newWhitelist, newBlacklist, newVpnBypass)
            if (appsWeakened && snapshot != authorizedCurfewAppsSnapshot && isLocalTargetLocked(LockTargetIds.CURFEW_APPS)) {
                optionLockHelper.interceptWeakeningAction(
                    targetId = LockTargetIds.CURFEW_APPS,
                    section = SelfControlSection.CURFEW,
                    requestKey = REQ_UNLOCK_CURFEW_APPS
                ) {
                    authorizedCurfewAppsSnapshot = snapshot
                    applySelection()
                }
            } else {
                applySelection()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_IMMEDIATE_CURFEW_CONFIRM, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                pendingRevertCurfewDisable = false
                performSaveChanges()
            } else {
                revertPendingCurfewEnableIfNeeded()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }

        ShieldSaveActivationGuard.attachResultListener(
            activity = this,
            requestKey = REQ_INACTIVE_SAVE_GUARD,
            onEnableAndSave = {
                pendingRevertCurfewDisable = true
                viewBinder.applyCurfewEnabled(true)
                updateSaveButtonState()
                attemptSaveChanges(bypassInactiveGuard = true)
            },
            onSaveWithoutEnabling = {
                performSaveChanges()
            }
        )

        pendingRevertCurfewDisable = savedInstanceState?.getBoolean(KEY_PENDING_REVERT_CURFEW_DISABLE, false) == true
        authorizedWeekendDisable = savedInstanceState?.getBoolean(KEY_AUTHORIZED_WEEKEND_DISABLE, false) == true
        savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_IN_DRAFT)?.let { authorizedInDraft.addAll(it) }
        authorizedScheduleWindow = savedInstanceState?.getIntArray(KEY_AUTHORIZED_SCHEDULE_WINDOW)?.toList()
        authorizedWeekendWindow = savedInstanceState?.getIntArray(KEY_AUTHORIZED_WEEKEND_WINDOW)?.toList()
        if (savedInstanceState?.getBoolean(KEY_HAS_AUTHORIZED_CURFEW_APPS, false) == true) {
            authorizedCurfewAppsSnapshot = Triple(
                savedInstanceState.getStringArrayList(KEY_AUTHORIZED_CURFEW_ALLOW).orEmpty().toSet(),
                savedInstanceState.getStringArrayList(KEY_AUTHORIZED_CURFEW_BLOCK).orEmpty().toSet(),
                savedInstanceState.getStringArrayList(KEY_AUTHORIZED_CURFEW_GLOBAL_BLACKLIST).orEmpty().toSet()
            )
        }
        val wasStateCapturedAfterLoad = savedInstanceState?.getBoolean(KEY_STATE_CAPTURED_AFTER_LOAD, false) == true
        if (isRemote && savedInstanceState != null) {
            savedInstanceState.getString(KEY_DRAFT_GUARDIAN_LOCKS_JSON)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatching { GuardianTargetLocksCodec.fromJson(org.json.JSONObject(raw)) }
                        .getOrNull()
                        ?.let { draftGuardianLockedTargets = it }
                }
        }
        viewBinder.bindViews(canGoBack = { !isSaving })
        setupSelfControlOptionLocks()
        viewBinder.applyInitialPolicy(initialPolicy)
        if (savedInstanceState != null && wasStateCapturedAfterLoad) {
            viewBinder.restoreInstanceState(savedInstanceState)
        }
        attachViewBinderListeners(initialPolicy.customBlacklistPackages)
        viewBinder.updateTimingLabels()
        updateSaveButtonState()
        if (!isRemote) {
            optionLockHelper.observeLockStoreUpdates()
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = com.drmohammed.antiporn.databinding.ViewHisnLockStatusBannerBinding.bind(
                    findViewById(R.id.bannerLockStatus)
                ),
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(
                listOf(
                    LockTargetIds.PAGE_CURFEW,
                    LockTargetIds.CURFEW_MASTER,
                    LockTargetIds.CURFEW_SCHEDULE,
                    LockTargetIds.CURFEW_WEEKEND,
                    LockTargetIds.CURFEW_APP_MODE,
                    LockTargetIds.CURFEW_INTERNET_KILL,
                    LockTargetIds.CURFEW_APPS,
                    LockTargetIds.CURFEW_EARLY_UNLOCK
                )
            )
            optionLockHelper.registerSaveChainHandler(
                REQ_UNLOCK_CURFEW_SAVE,
                SelfControlSection.CURFEW
            ) {
                executePerformSaveChanges()
            }
            optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_CURFEW_SAVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }

        if (isLoadingInitialPolicy) {
            val repo = PolicyRepository.getInstance(applicationContext)
            lifecycleScope.launch {
                try {
                    val loaded = withContext(Dispatchers.IO) { repo.awaitInitialPolicy() }
                    if (isFinishing || isDestroyed) return@launch
                    initialPolicy = loaded
                    isStateCapturedAfterLoad = true
                    if (!wasStateCapturedAfterLoad) {
                        viewBinder.applyInitialPolicy(loaded)
                    } else {
                        viewBinder.updateAllowedAppsLabel()
                    }
                    attachViewBinderListeners(loaded.customBlacklistPackages)
                    viewBinder.updateTimingLabels()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Timber.tag(TAG).e(e, "Failed loading initial curfew policy")
                } finally {
                    if (!isFinishing && !isDestroyed) {
                        isLoadingInitialPolicy = false
                        updateSaveButtonState()
                    }
                }
            }
        }
    }

    private fun attachViewBinderListeners(initialBlacklist: Set<String>) {
        viewBinder.setupListeners(
            isRemote = isRemote,
            wardId = wardId,
            initialBlacklist = initialBlacklist,
            onDirtyStateChanged = ::updateSaveButtonState,
            onSaveClicked = ::saveChanges,
            onWeakeningIntercept = { targetId, reqKey, onAllowed ->
                val alreadyAuthorized = when {
                    targetId == LockTargetIds.CURFEW_WEEKEND &&
                        reqKey == CurfewSettingsViewBinder.REQ_UNLOCK_WEEKEND -> authorizedWeekendDisable
                    else -> targetId in authorizedInDraft
                }
                if (isRemote || alreadyAuthorized || !isLocalTargetLocked(targetId)) {
                    onAllowed()
                } else {
                    optionLockHelper.interceptWeakeningAction(
                        targetId = targetId,
                        section = SelfControlSection.CURFEW,
                        requestKey = reqKey
                    ) {
                        if (targetId == LockTargetIds.CURFEW_WEEKEND &&
                            reqKey == CurfewSettingsViewBinder.REQ_UNLOCK_WEEKEND
                        ) {
                            authorizedWeekendDisable = true
                        } else if (targetId != LockTargetIds.CURFEW_SCHEDULE &&
                            targetId != LockTargetIds.CURFEW_WEEKEND
                        ) {
                            authorizedInDraft += targetId
                        }
                        onAllowed()
                    }
                }
            },
            shouldInterceptWeakening = { targetId ->
                val alreadyAuthorized = if (targetId == LockTargetIds.CURFEW_WEEKEND) {
                    authorizedWeekendDisable
                } else {
                    targetId in authorizedInDraft
                }
                !isRemote && !alreadyAuthorized && isLocalTargetLocked(targetId)
            },
            onStrengthened = { targetId ->
                authorizedInDraft.remove(targetId)
                if (targetId == LockTargetIds.CURFEW_WEEKEND) {
                    authorizedWeekendDisable = false
                    authorizedWeekendWindow = null
                } else if (targetId == LockTargetIds.CURFEW_SCHEDULE) {
                    authorizedScheduleWindow = null
                }
            },
            isTimeWeakening = { isWeekend, newStartH, newStartM, newEndH, newEndM ->
                if (isRemote) {
                    false
                } else {
                    val targetId = if (isWeekend) LockTargetIds.CURFEW_WEEKEND else LockTargetIds.CURFEW_SCHEDULE
                    if (!isLocalTargetLocked(targetId)) {
                        false
                    } else if (isWeekend) {
                        initialPolicy.isWeekendCurfewEnabled &&
                            authorizedWeekendWindow != listOf(newStartH, newStartM, newEndH, newEndM) &&
                            !PolicyWeakeningDiffEvaluator.coversDailyWindow(
                                initialPolicy.weekendCurfewStartHour, initialPolicy.weekendCurfewStartMinute,
                                initialPolicy.weekendCurfewEndHour, initialPolicy.weekendCurfewEndMinute,
                                newStartH, newStartM, newEndH, newEndM
                            )
                    } else {
                        initialPolicy.isCurfewEnabled &&
                            authorizedScheduleWindow != listOf(newStartH, newStartM, newEndH, newEndM) &&
                            !PolicyWeakeningDiffEvaluator.coversDailyWindow(
                                initialPolicy.curfewStartHour, initialPolicy.curfewStartMinute,
                                initialPolicy.curfewEndHour, initialPolicy.curfewEndMinute,
                                newStartH, newStartM, newEndH, newEndM
                            )
                    }
                }
            },
            onTimeWeakeningAuthorized = { isWeekend, startH, startM, endH, endM ->
                if (isWeekend) {
                    authorizedWeekendWindow = listOf(startH, startM, endH, endM)
                } else {
                    authorizedScheduleWindow = listOf(startH, startM, endH, endM)
                }
            }
        )
    }

    private fun setupSelfControlOptionLocks() {
        val controlPills: List<Pair<HisnLockPillView, String>> = listOf(
            findViewById<HisnLockPillView>(R.id.pillLockCurfewMaster) to LockTargetIds.CURFEW_MASTER,
            findViewById<HisnLockPillView>(R.id.pillLockCurfewSchedule) to LockTargetIds.CURFEW_SCHEDULE,
            findViewById<HisnLockPillView>(R.id.pillLockCurfewWeekend) to LockTargetIds.CURFEW_WEEKEND,
            findViewById<HisnLockPillView>(R.id.pillLockCurfewAppMode) to LockTargetIds.CURFEW_APP_MODE,
            findViewById<HisnLockPillView>(R.id.pillLockCurfewInternetKill) to LockTargetIds.CURFEW_INTERNET_KILL,
            findViewById<HisnLockPillView>(R.id.pillLockCurfewApps) to LockTargetIds.CURFEW_APPS
        )
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = viewBinder.toolbar,
                pageTargetId = LockTargetIds.PAGE_CURFEW,
                pageTitle = getString(R.string.lock_target_page_curfew)
            )
            controlPills.forEach { (pill, targetId) ->
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = targetId,
                    title = LockTargetLabelResolver.resolveTargetLabel(this, targetId),
                    isCompactIconOnly = true
                )
            }
            return
        }
        optionLockHelper.bindToolbarPageLock(
            toolbar = viewBinder.toolbar,
            pageTargetId = LockTargetIds.PAGE_CURFEW,
            pageTitle = getString(R.string.lock_target_page_curfew),
            section = SelfControlSection.CURFEW
        )
        controlPills.forEach { (pill, targetId) ->
            pill.isVisible = true
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(this, targetId),
                section = SelfControlSection.CURFEW,
                isCompactIconOnly = true,
                hideWhenUnlocked = false
            )
        }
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
        outState.putBoolean(KEY_STATE_CAPTURED_AFTER_LOAD, isStateCapturedAfterLoad && !isLoadingInitialPolicy)
        outState.putBoolean(KEY_PENDING_REVERT_CURFEW_DISABLE, pendingRevertCurfewDisable)
        outState.putBoolean(KEY_AUTHORIZED_WEEKEND_DISABLE, authorizedWeekendDisable)
        if (authorizedInDraft.isNotEmpty()) {
            outState.putStringArrayList(KEY_AUTHORIZED_IN_DRAFT, ArrayList(authorizedInDraft))
        }
        authorizedScheduleWindow?.let { outState.putIntArray(KEY_AUTHORIZED_SCHEDULE_WINDOW, it.toIntArray()) }
        authorizedWeekendWindow?.let { outState.putIntArray(KEY_AUTHORIZED_WEEKEND_WINDOW, it.toIntArray()) }
        authorizedCurfewAppsSnapshot?.let { (allow, block, blacklist) ->
            outState.putBoolean(KEY_HAS_AUTHORIZED_CURFEW_APPS, true)
            outState.putStringArrayList(KEY_AUTHORIZED_CURFEW_ALLOW, ArrayList(allow))
            outState.putStringArrayList(KEY_AUTHORIZED_CURFEW_BLOCK, ArrayList(block))
            outState.putStringArrayList(KEY_AUTHORIZED_CURFEW_GLOBAL_BLACKLIST, ArrayList(blacklist))
        }
        if (::viewBinder.isInitialized) {
            viewBinder.saveInstanceState(outState)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isRemote) {
            val accessResult = SelfControlAccessGateRegistry.checkLocalSectionAccess(
                this,
                com.drmohammed.antiporn.ui.control.gate.SelfControlSection.CURFEW
            )
            if (accessResult != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
                SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, accessResult)
                finish()
                return
            }
            if (::optionLockHelper.isInitialized) {
                optionLockHelper.refreshAllAttachedPills()
            }
        } else if (::guardianOptionLockHelper.isInitialized) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
    }

    override fun onDestroy() {
        if (::viewBinder.isInitialized) {
            viewBinder.cancelIconLoads()
        }
        super.onDestroy()
    }

    private fun applyWindowInsets() {
        findViewById<View>(R.id.layoutRootCurfewSettings)?.let { root ->
            ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
                val insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
                windowInsets
            }
        }
    }

    private fun isLocalTargetLocked(targetId: String): Boolean {
        if (isRemote) return false
        val currentPolicy = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
        return lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)
    }

    private fun hasUnsavedChanges(): Boolean =
        viewBinder.hasUnsavedChanges(initialPolicy) ||
            (isRemote && draftGuardianLockedTargets != initialPolicy.guardianLockedTargets)

    private fun updateSaveButtonState() {
        val dirty = hasUnsavedChanges()
        viewBinder.updateSaveButton(dirty = dirty, isSaving = isSaving || isLoadingInitialPolicy)
        viewBinder.setControlsEnabled(!isSaving && !isLoadingInitialPolicy)
        backPressedCallback.isEnabled = (dirty && !isLoadingInitialPolicy) || isSaving
    }

    private fun saveChanges() {
        if (!isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
            return
        }
        attemptSaveChanges(bypassInactiveGuard = false)
    }

    private fun attemptSaveChanges(bypassInactiveGuard: Boolean) {
        if (isLoadingInitialPolicy || isSaving || !hasUnsavedChanges()) return

        val hasEffectiveRules = viewBinder.selectedAppMode != FortressAppMode.BLOCK_LIST ||
            viewBinder.selectedCurfewBlacklist.isNotEmpty()
        if (!bypassInactiveGuard &&
            ShieldSaveActivationGuard.shouldPromptMasterActivation(
                wasEnabledInitially = initialPolicy.isCurfewEnabled,
                isEnabledNow = viewBinder.isCurfewEnabled,
                hasRuleChanges = viewBinder.hasUnsavedChanges(initialPolicy),
                hasEffectiveRules = hasEffectiveRules
            )
        ) {
            ShieldSaveActivationGuard.showInactiveShieldSaveDialog(
                activity = this,
                requestKey = REQ_INACTIVE_SAVE_GUARD,
                dialogTag = TAG_INACTIVE_SAVE_GUARD,
                shieldNameRes = R.string.shield_name_curfew,
                isRemote = isRemote
            )
            return
        }

        if (viewBinder.isCurfewEnabled &&
            viewBinder.selectedAppMode == FortressAppMode.BLOCK_LIST &&
            viewBinder.selectedCurfewBlacklist.isEmpty()
        ) {
            revertPendingCurfewEnableIfNeeded()
            HisnFeedback.show(findViewById(R.id.layoutRootCurfewSettings), R.string.curfew_error_blocklist_empty, HisnFeedback.Severity.WARNING)
            return
        }

        if (viewBinder.isCurfewEnabled &&
            viewBinder.selectedStartHour == viewBinder.selectedEndHour &&
            viewBinder.selectedStartMinute == viewBinder.selectedEndMinute
        ) {
            revertPendingCurfewEnableIfNeeded()
            HisnFeedback.show(findViewById(R.id.layoutRootCurfewSettings), R.string.toast_curfew_invalid_same_start_end, HisnFeedback.Severity.WARNING)
            return
        }
        if (viewBinder.isCurfewEnabled &&
            viewBinder.isWeekendCurfewEnabled &&
            viewBinder.selectedWeekendStartHour == viewBinder.selectedWeekendEndHour &&
            viewBinder.selectedWeekendStartMinute == viewBinder.selectedWeekendEndMinute
        ) {
            revertPendingCurfewEnableIfNeeded()
            HisnFeedback.show(findViewById(R.id.layoutRootCurfewSettings), R.string.toast_curfew_invalid_same_start_end, HisnFeedback.Severity.WARNING)
            return
        }

        if (shouldConfirmImmediateCurfewActivation()) {
            if (isFinishing || isDestroyed) {
                revertPendingCurfewEnableIfNeeded()
                return
            }
            showImmediateCurfewConfirmationDialog()
            return
        }

        pendingRevertCurfewDisable = false
        performSaveChanges()
    }

    private fun revertPendingCurfewEnableIfNeeded() {
        if (!pendingRevertCurfewDisable) return
        pendingRevertCurfewDisable = false
        viewBinder.applyCurfewEnabled(false)
        updateSaveButtonState()
    }

    /**
     * Returns true when saving local curfew settings will immediately engage restrictions
     * because the current time is inside the selected schedule window and curfew was not active.
     */
    private fun shouldConfirmImmediateCurfewActivation(): Boolean {
        if (isRemote || !viewBinder.isCurfewEnabled || !ProtectionEngine.isDeviceOwner(this)) return false
        val targetWindowActive = CurfewEnforcer.isScheduleWindowActive(
            calendar = CurfewConfig.getCurfewCalendar(this),
            startHour = viewBinder.selectedStartHour,
            startMinute = viewBinder.selectedStartMinute,
            endHour = viewBinder.selectedEndHour,
            endMinute = viewBinder.selectedEndMinute,
            isWeekendCurfewEnabled = viewBinder.isWeekendCurfewEnabled,
            weekendStartHour = viewBinder.selectedWeekendStartHour,
            weekendStartMinute = viewBinder.selectedWeekendStartMinute,
            weekendEndHour = viewBinder.selectedWeekendEndHour,
            weekendEndMinute = viewBinder.selectedWeekendEndMinute
        )
        return shouldPromptImmediateCurfewConfirmation(
            isRemote = isRemote,
            targetCurfewEnabled = viewBinder.isCurfewEnabled,
            initialCurfewEnabled = initialPolicy.isCurfewEnabled,
            isCurrentlyCurfewActive = CurfewEnforcer.isCurfewActive(this),
            isDeviceOwner = true,
            isTargetScheduleActiveNow = targetWindowActive
        )
    }

    private fun showImmediateCurfewConfirmationDialog() {
        if (isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_IMMEDIATE_CURFEW_CONFIRM) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_IMMEDIATE_CURFEW_CONFIRM,
                titleRes = R.string.dialog_curfew_immediate_title,
                messageRes = R.string.dialog_curfew_immediate_msg,
                positiveRes = R.string.btn_curfew_enable_now,
                negativeRes = R.string.dialog_btn_cancel
            )
        }
    }

    private fun performSaveChanges() {
        if (isLoadingInitialPolicy || isSaving || !hasUnsavedChanges()) return
        if (isRemote && wardId.isBlank()) {
            Timber.tag(TAG).e("Refusing remote policy push: wardId is blank")
            HisnFeedback.show(findViewById(R.id.layoutRootCurfewSettings), R.string.toast_guardian_policy_save_failed, HisnFeedback.Severity.ERROR)
            return
        }
        if (!isRemote) {
            val draft = viewBinder.buildMergedPolicy(initialPolicy, initialPolicy)
            val rawWeakened = PolicyWeakeningDiffEvaluator.evaluateCurfew(initialPolicy, draft)
            val weakened = computeUnverifiedWeakenedTargets()
            val strengthened = PolicyWeakeningDiffEvaluator.evaluateCurfew(draft, initialPolicy) - rawWeakened
            if (weakened.isNotEmpty() || strengthened.isNotEmpty()) {
                optionLockHelper.interceptSaveWithWeakeningDiff(
                    weakenedTargetIds = weakened,
                    section = SelfControlSection.CURFEW,
                    requestKey = REQ_UNLOCK_CURFEW_SAVE,
                    strengthenedTargetIds = strengthened,
                    onExitRequested = {
                        backPressedCallback.isEnabled = false
                        finish()
                    }
                ) {
                    executePerformSaveChanges()
                }
                return
            }
        }
        executePerformSaveChanges()
    }

    private fun computeUnverifiedWeakenedTargets(): Set<String> {
        val draft = viewBinder.buildMergedPolicy(initialPolicy, initialPolicy)
        val weakened = PolicyWeakeningDiffEvaluator.evaluateCurfew(initialPolicy, draft).toMutableSet()
        weakened.removeAll(authorizedInDraft)
        if (LockTargetIds.CURFEW_SCHEDULE in weakened &&
            authorizedScheduleWindow == listOf(
                viewBinder.selectedStartHour,
                viewBinder.selectedStartMinute,
                viewBinder.selectedEndHour,
                viewBinder.selectedEndMinute
            )
        ) {
            weakened.remove(LockTargetIds.CURFEW_SCHEDULE)
        }
        if (LockTargetIds.CURFEW_WEEKEND in weakened &&
            ((!viewBinder.isWeekendCurfewEnabled && authorizedWeekendDisable) ||
                (viewBinder.isWeekendCurfewEnabled &&
                    authorizedWeekendWindow == listOf(
                        viewBinder.selectedWeekendStartHour,
                        viewBinder.selectedWeekendStartMinute,
                        viewBinder.selectedWeekendEndHour,
                        viewBinder.selectedWeekendEndMinute
                    )))
        ) {
            weakened.remove(LockTargetIds.CURFEW_WEEKEND)
        }
        val appsSnapshot = Triple(
            viewBinder.selectedCurfewWhitelist,
            viewBinder.selectedCurfewBlacklist,
            viewBinder.selectedCurfewVpnBypass
        )
        if (LockTargetIds.CURFEW_APPS in weakened && authorizedCurfewAppsSnapshot == appsSnapshot) {
            weakened.remove(LockTargetIds.CURFEW_APPS)
        }
        return weakened
    }

    private fun executePerformSaveChanges() {
        if (isLoadingInitialPolicy || isSaving || !hasUnsavedChanges()) return

        isSaving = true
        updateSaveButtonState()

        val app = applicationContext
        val policyRepo = PolicyRepository.getInstance(app)

        lifecycleScope.launch {
            try {
                val savedPolicy = withContext(Dispatchers.IO + NonCancellable) {
                    if (isRemote) {
                        val accRepo = AccountabilityRepository.getInstance(app)
                        policyRepo.mergeAndPushRemotePolicyPatch(
                            wardUid = wardId,
                            fallbackPolicy = initialPolicy,
                            guardianUidFallback = accRepo.getCachedUid(),
                            guardianNameFallback = accRepo.getMyDisplayName()
                        ) { latest ->
                            viewBinder.buildMergedPolicy(latest, initialPolicy).copy(
                                guardianLockedTargets = PolicyMergeUtils.mergeMap(
                                    latest = latest.guardianLockedTargets,
                                    base = initialPolicy.guardianLockedTargets,
                                    draft = draftGuardianLockedTargets
                                ),
                                version = latest.version + 1,
                                updatedAt = TrustedTimeProvider.currentTimeMillis(app)
                            )
                        }
                    } else {
                        policyRepo.mergeAndSaveSelfPolicyPatch { latest ->
                            viewBinder.buildMergedPolicy(latest, initialPolicy)
                        }
                    }
                }

                if (isFinishing || isDestroyed) return@launch
                isSaving = false
                if (savedPolicy != null) {
                    authorizedInDraft.clear()
                    authorizedScheduleWindow = null
                    authorizedWeekendWindow = null
                    authorizedWeekendDisable = false
                    authorizedCurfewAppsSnapshot = null
                    if (!savedPolicy.isCurfewEnabled) {
                        ShieldSaveActivationGuard.showSavedWhileDisabledToast(
                            context = applicationContext,
                            shieldNameRes = R.string.shield_name_curfew,
                            isRemote = isRemote
                        )
                    } else {
                        val successRes = if (isRemote) R.string.toast_guardian_policy_saved else R.string.toast_self_policy_saved
                        Toast.makeText(applicationContext, getString(successRes), Toast.LENGTH_SHORT).show()
                    }
                    val resultIntent = Intent().apply {
                        RemotePolicyHandoffCache.writeToIntent(this, savedPolicy, EXTRA_UPDATED_POLICY_JSON)
                    }
                    setResult(Activity.RESULT_OK, resultIntent)
                    backPressedCallback.isEnabled = false
                    finish()
                } else {
                    updateSaveButtonState()
                    val isOfflineFail = isRemote && (
                        !NetworkConnectivityMonitor.isOnlineNow(this@CurfewSettingsActivity) ||
                            policyRepo.lastRemotePushFailureWasOffline
                        )
                    val failRes = when {
                        isOfflineFail -> R.string.toast_remote_save_offline_draft_kept
                        isRemote -> R.string.toast_guardian_policy_save_failed
                        else -> R.string.toast_self_policy_save_failed
                    }
                    HisnFeedback.show(
                        findViewById(R.id.layoutRootCurfewSettings),
                        failRes,
                        if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving curfew settings")
                if (isFinishing || isDestroyed) return@launch
                isSaving = false
                updateSaveButtonState()
                val isOfflineFail = isRemote && (
                    !NetworkConnectivityMonitor.isOnlineNow(this@CurfewSettingsActivity) ||
                        PolicyRepository.getInstance(this@CurfewSettingsActivity).lastRemotePushFailureWasOffline
                    )
                val failRes = when {
                    isOfflineFail -> R.string.toast_remote_save_offline_draft_kept
                    isRemote -> R.string.toast_guardian_policy_save_failed
                    else -> R.string.toast_self_policy_save_failed
                }
                HisnFeedback.show(
                    findViewById(R.id.layoutRootCurfewSettings),
                    failRes,
                    if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                )
            }
        }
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
        private const val TAG = "CurfewSettings"
        private const val REQ_IMMEDIATE_CURFEW_CONFIRM = "req_curfew_immediate_confirm"
        private const val TAG_IMMEDIATE_CURFEW_CONFIRM = "tag_curfew_immediate_confirm"
        private const val REQ_DISCARD_CHANGES = "req_curfew_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_curfew_discard_changes"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_curfew_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_curfew_inactive_save_guard"
        private const val REQ_UNLOCK_CURFEW_APPS = "req_curfew_unlock_apps"
        private const val REQ_UNLOCK_CURFEW_SAVE = "req_curfew_unlock_save"
        private const val KEY_STATE_CAPTURED_AFTER_LOAD = "key_state_captured_after_load"
        private const val KEY_PENDING_REVERT_CURFEW_DISABLE = "key_pending_revert_curfew_disable"
        private const val KEY_AUTHORIZED_WEEKEND_DISABLE = "key_curfew_authorized_weekend_disable"
        private const val KEY_AUTHORIZED_IN_DRAFT = "key_curfew_authorized_in_draft"
        private const val KEY_AUTHORIZED_SCHEDULE_WINDOW = "key_curfew_authorized_schedule_window"
        private const val KEY_AUTHORIZED_WEEKEND_WINDOW = "key_curfew_authorized_weekend_window"
        private const val KEY_HAS_AUTHORIZED_CURFEW_APPS = "key_curfew_has_authorized_apps"
        private const val KEY_AUTHORIZED_CURFEW_ALLOW = "key_curfew_authorized_allow"
        private const val KEY_AUTHORIZED_CURFEW_BLOCK = "key_curfew_authorized_block"
        private const val KEY_AUTHORIZED_CURFEW_GLOBAL_BLACKLIST = "key_curfew_authorized_global_blacklist"
        private const val KEY_DRAFT_GUARDIAN_LOCKS_JSON = "key_draft_guardian_locks_json"
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        const val EXTRA_UPDATED_POLICY_JSON = "extra_updated_policy_json"

        /**
         * Returns true when saving local curfew settings will immediately engage restrictions
         * inside the active window (either newly enabled or newly covering the current hour).
         */
        internal fun shouldPromptImmediateCurfewConfirmation(
            isRemote: Boolean,
            targetCurfewEnabled: Boolean,
            initialCurfewEnabled: Boolean,
            isCurrentlyCurfewActive: Boolean,
            isDeviceOwner: Boolean,
            isTargetScheduleActiveNow: Boolean
        ): Boolean =
            !isRemote &&
                targetCurfewEnabled &&
                (!initialCurfewEnabled || !isCurrentlyCurfewActive) &&
                isDeviceOwner &&
                isTargetScheduleActiveNow
    }
}
