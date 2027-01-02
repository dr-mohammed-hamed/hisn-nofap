package com.drmohammed.antiporn.ui.control.other

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ViewHisnLockStatusBannerBinding
import com.drmohammed.antiporn.ui.accountability.GuardianRemoteTeardownUiHelper
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Dedicated Sub-Screen for Other Settings (Date & Time Lock, Timezone,
 * and Guardian-only Immediate Device Owner Removal Danger Zone).
 */
class OtherSettingsActivity : AppCompatActivity() {

    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var lockDelegate: OtherSettingsOptionLockDelegate
    private lateinit var views: OtherSettingsViewBinder
    private lateinit var draft: OtherSettingsDraftController
    private lateinit var listenersBinder: OtherSettingsListenersBinder

    private var isRemote = false
    private var wardId: String = ""
    private var wardName: String = ""
    private val teardownUiHelper = GuardianRemoteTeardownUiHelper()

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (draft.isSaving) return
            if (draft.hasUnsavedChanges()) {
                OtherSettingsDialogs.showDiscardConfirmationDialog(this@OtherSettingsActivity)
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
                GuardianTargetLockMode.fromWireValue(draft.draftGuardianLockedTargets[targetId])
            },
            onGuardianModeSelected = { targetId, mode ->
                draft.draftGuardianLockedTargets = draft.draftGuardianLockedTargets.withGuardianLockMode(targetId, mode)
                draft.updateSaveButtonState()
            }
        )
        if (!lockDelegate.ensureLocalAccessPermitted()) return

        if (!isRemote) {
            LockStatusBannerBinder(
                context = this,
                binding = ViewHisnLockStatusBannerBinding.bind(findViewById(R.id.bannerLockStatus)),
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

        val initialPolicy = resolveInitialPolicy() ?: return
        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        views = OtherSettingsViewBinder(this, isRemote)
        draft = OtherSettingsDraftController(
            activity = this,
            views = views,
            lockDelegate = lockDelegate,
            isRemote = isRemote,
            wardId = wardId,
            initialPolicy = initialPolicy,
            onBackEnabledChanged = { enabled -> backPressedCallback.isEnabled = enabled },
            onFinishAfterSave = {
                backPressedCallback.isEnabled = false
                finish()
            }
        )
        listenersBinder = OtherSettingsListenersBinder(this, views, draft, lockDelegate, isRemote)

        draft.restorePendingResult(savedInstanceState)
        setupFragmentResultListeners()
        views.bindViews(draft.initialPolicy)
        lockDelegate.bindOptionLocks(views.toolbar)
        draft.bindInitialPolicy()
        draft.restoreDraftState(savedInstanceState)
        listenersBinder.setupListeners()
        lockDelegate.startObservingAndReattach(
            savedInstanceState = savedInstanceState,
            onSingleTargetAllowed = draft::applyUnlockedSingleTarget,
            onSaveChainAllowed = draft::executeSaveChanges,
            onSaveChainExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            },
            onSingleStrengthenAllowed = draft::applyStrengthenedSingleTarget,
            onSingleStrengthenDenied = draft::revertStrengthenedSingleTarget
        )
        draft.updateSaveButtonState()
    }

    private fun resolveInitialPolicy(): DevicePolicyBundle? {
        if (!isRemote) return PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
        val parsed = if (wardId.isNotBlank()) {
            RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON)
        } else null
        if (parsed == null) {
            Timber.tag(TAG).e("Refusing remote launch: missing/invalid wardId or policy handoff")
            Toast.makeText(applicationContext, getString(R.string.toast_guardian_policy_save_failed), Toast.LENGTH_LONG).show()
            finish()
        }
        return parsed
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
                        onRevertUi = { draft.revertRecentsLockGuardSwitch() }
                    ) {
                        views.setSwitchSilently(views.switchRecentsLockGuard, true)
                        draft.isRecentsLockGuardEnabled = true
                        views.updateBackgroundKeepAliveOemHint(draft.isBackgroundKeepAliveEnabled)
                        views.updateRecentsLockGuardBankingHint(true)
                        draft.commitLocalOrDraftChange()
                    }
                }
                FeatureGuideBottomSheet.ACTION_CANCEL -> draft.revertRecentsLockGuardSwitch()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::lockDelegate.isInitialized) lockDelegate.exportPendingUnlocks(outState)
        if (::draft.isInitialized) draft.saveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!isRemote) {
            if (lockDelegate.ensureLocalAccessPermitted()) {
                lockDelegate.refreshAllAttachedPills()
                if (!draft.isSaving && draft.pendingUnlockTimeZoneId == null) {
                    val latestLocal = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
                    if (latestLocal != draft.initialPolicy) {
                        draft.initialPolicy = latestLocal
                        lockDelegate.clearAllDraftAuthorizations()
                        draft.bindInitialPolicy()
                        draft.updateSaveButtonState()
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

    override fun onDestroy() {
        if (::listenersBinder.isInitialized) listenersBinder.dismissDialogs()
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
    }
}
