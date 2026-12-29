package com.drmohammed.antiporn.pageshield.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.ActivityPageShieldSettingsBinding
import com.drmohammed.antiporn.pageshield.model.PageShieldPolicyDiff
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import org.json.JSONObject
import timber.log.Timber

/**
 * Coordinates local self-control locks and remote guardian lock pills for [PageShieldSettingsActivity].
 */
internal class PageShieldLockCoordinator(
    private val activity: AppCompatActivity,
    private val binding: ActivityPageShieldSettingsBinding,
    private val viewModel: PageShieldSettingsViewModel,
    private val lockStore: SelfControlLockStore,
    private val selfControlGuard: SelfControlGuard,
    private val onExitRequested: () -> Unit
) {
    private val optionLockHelper = SelfControlOptionLockHelper(
        activity = activity,
        fragmentManager = activity.supportFragmentManager,
        lifecycleOwner = activity,
        lockStore = lockStore,
        selfControlGuard = selfControlGuard
    )
    private val guardianOptionLockHelper = GuardianOptionLockHelper(
        activity = activity,
        fragmentManager = activity.supportFragmentManager,
        lifecycleOwner = activity,
        currentModeProvider = { targetId ->
            GuardianTargetLockMode.fromWireValue(viewModel.uiState.value.guardianLockedTargets[targetId])
        },
        onModeSelected = { targetId, mode ->
            viewModel.setGuardianTargetLockMode(targetId, mode)
        }
    )
    private var lastRenderedGuardianLocks: Map<String, String>? = null

    fun setup(isRemote: Boolean, savedInstanceState: Bundle?) {
        if (!isRemote) {
            optionLockHelper.observeLockStoreUpdates()
            LockStatusBannerBinder(
                context = activity,
                binding = binding.bannerLockStatus,
                lockStore = lockStore,
                lifecycleOwner = activity
            ).bind(LockTargetIds.PAGE_PAGE_SHIELD)
            optionLockHelper.registerSaveChainHandler(
                REQ_UNLOCK_PAGE_SHIELD_SAVE,
                SelfControlSection.PAGE_SHIELD
            ) {
                binding.btnSavePageShieldSettings.isEnabled = false
                viewModel.saveSettings()
            }
            optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_PAGE_SHIELD_SAVE, onExitRequested)
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }
    }

    fun bindToolbarLock(isRemote: Boolean) {
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_PAGE_SHIELD,
                pageTitle = activity.getString(R.string.lock_target_page_page_shield)
            )
        } else {
            optionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_PAGE_SHIELD,
                pageTitle = activity.getString(R.string.lock_target_page_page_shield),
                section = SelfControlSection.PAGE_SHIELD
            )
        }
    }

    fun restoreDraftGuardianLocks(savedInstanceState: Bundle) {
        val raw = savedInstanceState.getString(KEY_DRAFT_GUARDIAN_LOCKS_JSON)
            ?.takeIf { it.isNotBlank() }
            ?: return
        val restored = runCatching { GuardianTargetLocksCodec.fromJson(JSONObject(raw)) }
            .onFailure { Timber.tag(TAG).w(it, "Failed restoring draft guardian locks") }
            .getOrNull()
            ?: return
        val current = viewModel.uiState.value.guardianLockedTargets
        if (current == restored) return
        for (removedKey in current.keys - restored.keys) {
            viewModel.setGuardianTargetLockMode(removedKey, null)
        }
        for ((key, wireValue) in restored) {
            if (current[key] != wireValue) {
                viewModel.setGuardianTargetLockMode(key, GuardianTargetLockMode.fromWireValue(wireValue))
            }
        }
    }

    fun onResume(isRemote: Boolean) {
        if (isRemote) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        } else {
            optionLockHelper.refreshAllAttachedPills()
        }
    }

    fun onRenderState(state: PageShieldSettingsUiState) {
        if (state.isRemote && state.guardianLockedTargets != lastRenderedGuardianLocks) {
            lastRenderedGuardianLocks = state.guardianLockedTargets
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
    }

    fun saveSettingsWithLockCheck() {
        val state = viewModel.uiState.value
        if (state.isRemote) {
            binding.btnSavePageShieldSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        val initialConfig = runCatching {
            PolicyRepository.getInstance(activity.applicationContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed reading current policy")
        }.getOrNull()?.pageShieldConfig ?: viewModel.getPolicyForRemoteHandoff()?.pageShieldConfig

        if (initialConfig == null) {
            Timber.tag(TAG).e("Refusing local PageShield save: baseline policy unavailable")
            com.drmohammed.antiporn.ui.common.HisnFeedback.show(
                binding.root,
                R.string.page_shield_save_failed_toast,
                com.drmohammed.antiporn.ui.common.HisnFeedback.Severity.ERROR
            )
            binding.btnSavePageShieldSettings.isEnabled = !state.isLoading && state.hasUnsavedChanges
            return
        }

        val weakened = if (PageShieldPolicyDiff.isWeakened(initialConfig, state.config)) {
            setOf(LockTargetIds.PAGE_PAGE_SHIELD)
        } else {
            emptySet()
        }
        val strengthened = if (
            PageShieldPolicyDiff.isWeakened(state.config, initialConfig) &&
            weakened.isEmpty()
        ) {
            setOf(LockTargetIds.PAGE_PAGE_SHIELD)
        } else {
            emptySet()
        }
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            binding.btnSavePageShieldSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.PAGE_SHIELD,
            requestKey = REQ_UNLOCK_PAGE_SHIELD_SAVE,
            strengthenedTargetIds = strengthened,
            onExitRequested = onExitRequested
        ) {
            binding.btnSavePageShieldSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    fun onSaveInstanceState(isRemote: Boolean, outState: Bundle) {
        if (!isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
        } else {
            outState.putString(
                KEY_DRAFT_GUARDIAN_LOCKS_JSON,
                GuardianTargetLocksCodec.toJsonObject(viewModel.uiState.value.guardianLockedTargets).toString()
            )
        }
    }

    companion object {
        private const val TAG = "PageShieldLockCoord"
        private const val KEY_DRAFT_GUARDIAN_LOCKS_JSON = "key_draft_guardian_locks_json"
        private const val REQ_UNLOCK_PAGE_SHIELD_SAVE = "req_page_shield_unlock_save"
    }
}
