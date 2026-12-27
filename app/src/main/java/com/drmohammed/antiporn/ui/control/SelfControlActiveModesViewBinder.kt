package com.drmohammed.antiporn.ui.control

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.FragmentSelfControlBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.home.HomeFortressesViewBinder

/**
 * Renders the Active Modes Unlock alert card in [SelfControlFragment], enforcing the
 * psychological safety valve rule (Emergency Fortress unlock is hidden when no self-control lock is active).
 */
internal class SelfControlActiveModesViewBinder(
    private val contextProvider: () -> Context?,
    private val activityProvider: () -> FragmentActivity?,
    private val bindingProvider: () -> FragmentSelfControlBinding?,
    private val fragmentManager: FragmentManager,
    private val lifecycleOwner: LifecycleOwner,
    private val viewModel: SelfControlViewModel,
    private val selfControlGuard: SelfControlGuard,
    private val lockStore: SelfControlLockStore? = null,
    private val onEmergencyQrBypassTriggered: () -> Unit
) {
    private var lastClickElapsedMs = 0L

    private val isUnlockInFlight: Boolean
        get() = viewModel.uiState.value.isModeUnlockInFlight

    fun exportPendingFlows(outState: Bundle) {
        selfControlGuard.exportPendingFlow(TAG_UNLOCK_FORTRESS)?.let {
            outState.putBundle(KEY_PENDING_FORTRESS, it)
        }
        selfControlGuard.exportPendingFlow(TAG_UNLOCK_CURFEW)?.let {
            outState.putBundle(KEY_PENDING_CURFEW, it)
        }
    }

    fun registerListeners(savedInstanceState: Bundle? = null) {
        val activityForRestore = activityProvider()
        if (activityForRestore != null) {
            selfControlGuard.reattachPendingUnlock(
                activity = activityForRestore,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = TAG_UNLOCK_FORTRESS,
                savedPendingBundle = savedInstanceState?.getBundle(KEY_PENDING_FORTRESS),
                onResult = ::handleFortressUnlockResult
            )
            selfControlGuard.reattachPendingUnlock(
                activity = activityForRestore,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = TAG_UNLOCK_CURFEW,
                savedPendingBundle = savedInstanceState?.getBundle(KEY_PENDING_CURFEW),
                onResult = ::handleCurfewUnlockResult
            )
        }
        fragmentManager.setFragmentResultListener(REQ_CONFIRM_CURFEW, lifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                setUnlockInFlight(true)
                viewModel.unlockNightCurfewDirect { ok ->
                    setUnlockInFlight(false)
                    showUnlockFeedback(ok, R.string.toast_curfew_unlocked)
                }
            } else {
                selfControlGuard.revokeVerifiedAccess()
            }
        }
        fragmentManager.setFragmentResultListener(REQ_CONFIRM_FORTRESS, lifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                setUnlockInFlight(true)
                viewModel.unlockActiveFortressDirect { ok ->
                    setUnlockInFlight(false)
                    showUnlockFeedback(ok, R.string.toast_fortress_unlocked)
                }
            } else {
                selfControlGuard.revokeVerifiedAccess()
            }
        }
        bindingProvider()?.let { b ->
            b.btnUnlockFortressSelfControl.setOnClickListener {
                val activity = activityProvider() ?: return@setOnClickListener
                if (isUnlockInFlight || !passDebounce()) return@setOnClickListener
                selfControlGuard.requireUnlockForTarget(
                    activity = activity,
                    fragmentManager = fragmentManager,
                    lifecycleOwner = lifecycleOwner,
                    requestKey = TAG_UNLOCK_FORTRESS,
                    targetId = LockTargetIds.FORTRESS_EARLY_UNLOCK,
                    section = SelfControlSection.FORTRESS_UNLOCK,
                    onResult = ::handleFortressUnlockResult
                )
            }
            b.btnUnlockCurfewSelfControl.setOnClickListener {
                val activity = activityProvider() ?: return@setOnClickListener
                if (isUnlockInFlight || !passDebounce()) return@setOnClickListener
                selfControlGuard.requireUnlockForTarget(
                    activity = activity,
                    fragmentManager = fragmentManager,
                    lifecycleOwner = lifecycleOwner,
                    requestKey = TAG_UNLOCK_CURFEW,
                    targetId = LockTargetIds.CURFEW_EARLY_UNLOCK,
                    section = SelfControlSection.FORTRESS_UNLOCK,
                    onResult = ::handleCurfewUnlockResult
                )
            }
        }
    }

    private fun passDebounce(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastClickElapsedMs < CLICK_DEBOUNCE_MS) return false
        lastClickElapsedMs = now
        return true
    }

    private fun handleFortressUnlockResult(result: SelfControlGuard.UnlockResult) {
        if (!result.granted) return
        val ctx = contextProvider() ?: return
        if (result.isEmergencyBypass || result.isQrEmergencyBypass) {
            onEmergencyQrBypassTriggered()
        }
        if (result.scannedQrToken != null || result.isQrEmergencyBypass) {
            setUnlockInFlight(true)
            viewModel.unlockActiveFortressWithQr(
                rawScannedToken = result.scannedQrToken.orEmpty(),
                isEmergencyBypassCompleted = result.isQrEmergencyBypass
            ) { ok ->
                setUnlockInFlight(false)
                showUnlockFeedback(ok, R.string.toast_fortress_unlocked)
            }
        } else {
            val liveFortress = viewModel.uiState.value.activeModesSnapshot.activeFortress
            if (liveFortress != null) {
                if (liveFortress.isEmergency) {
                    setUnlockInFlight(true)
                    viewModel.unlockActiveFortressViaVerifiedGate { ok ->
                        setUnlockInFlight(false)
                        showUnlockFeedback(ok, R.string.toast_fortress_unlocked)
                    }
                } else {
                    showDirectFortressConfirm(liveFortress.resolveDisplayName(ctx))
                }
            } else {
                selfControlGuard.revokeVerifiedAccess()
            }
        }
    }

    private fun handleCurfewUnlockResult(result: SelfControlGuard.UnlockResult) {
        if (!result.granted) return
        if (result.isEmergencyBypass || result.isQrEmergencyBypass) {
            onEmergencyQrBypassTriggered()
        }
        if (result.scannedQrToken != null || result.isQrEmergencyBypass) {
            setUnlockInFlight(true)
            viewModel.unlockNightCurfewWithQr(
                rawScannedToken = result.scannedQrToken.orEmpty(),
                isEmergencyBypassCompleted = result.isQrEmergencyBypass
            ) { ok ->
                setUnlockInFlight(false)
                showUnlockFeedback(ok, R.string.toast_curfew_unlocked)
            }
        } else {
            showDirectCurfewConfirm()
        }
    }

    fun render(state: SelfControlUiState) {
        val b = bindingProvider() ?: return
        val ctx = contextProvider() ?: return
        val snapshot = state.activeModesSnapshot
        val policy = state.policy
        val isSupervised = policy.isSupervised || !policy.guardianUid.isNullOrBlank()
        val isUnlockPermitted = !isSupervised || policy.selfControlFortressUnlockAllowed

        if (!snapshot.isAnyModeActive || !isUnlockPermitted) {
            b.cardActiveModesUnlock.visibility = View.GONE
            return
        }

        val isFortressUnlockLocked = if (lockStore != null) {
            lockStore.isTargetEffectivelyLocked(LockTargetIds.FORTRESS_EARLY_UNLOCK, policy)
        } else {
            selfControlGuard.isLocked()
        }
        val showCurfewRow = snapshot.isNightCurfewActive
        val activeFortress = snapshot.activeFortress
        val showFortressRow = activeFortress != null &&
            !activeFortress.isStrictNoEarlyUnlock &&
            (!activeFortress.isEmergency || isFortressUnlockLocked)

        if (!showCurfewRow && !showFortressRow) {
            b.cardActiveModesUnlock.visibility = View.GONE
            return
        }

        b.cardActiveModesUnlock.visibility = View.VISIBLE

        val fortressSession = activeFortress?.takeIf { showFortressRow }
        val summaryParts = mutableListOf<String>()
        fortressSession?.let { session ->
            val displayName = session.resolveDisplayName(ctx)
            summaryParts.add(
                ctx.getString(
                    R.string.self_control_active_fortress_row,
                    displayName,
                    HomeFortressesViewBinder.formatCountdown(ctx, session.remainingMs)
                )
            )
        }
        if (showCurfewRow) {
            summaryParts.add(ctx.getString(R.string.self_control_active_curfew_row))
        }
        b.tvActiveModesSummary.isVisible = summaryParts.isNotEmpty()
        b.tvActiveModesSummary.text = summaryParts.joinToString(ctx.getString(R.string.fortress_meta_separator))

        val inFlight = state.isModeUnlockInFlight
        b.rowUnlockFortressSelfControl.isVisible = showFortressRow
        b.btnUnlockFortressSelfControl.isVisible = showFortressRow
        b.btnUnlockFortressSelfControl.isEnabled = !inFlight
        b.rowUnlockCurfewSelfControl.isVisible = showCurfewRow
        b.btnUnlockCurfewSelfControl.isVisible = showCurfewRow
        b.btnUnlockCurfewSelfControl.isEnabled = !inFlight
        val store = lockStore
        if (store != null) {
            if (showFortressRow) {
                b.pillLockFortressEarlyUnlock.bindForTarget(
                    targetId = LockTargetIds.FORTRESS_EARLY_UNLOCK,
                    lockStore = store,
                    policy = policy,
                    hideWhenUnlocked = true
                )
            } else {
                b.pillLockFortressEarlyUnlock.isVisible = false
            }
            if (showCurfewRow) {
                b.pillLockCurfewEarlyUnlock.bindForTarget(
                    targetId = LockTargetIds.CURFEW_EARLY_UNLOCK,
                    lockStore = store,
                    policy = policy,
                    hideWhenUnlocked = true
                )
            } else {
                b.pillLockCurfewEarlyUnlock.isVisible = false
            }
        } else {
            b.pillLockFortressEarlyUnlock.isVisible = false
            b.pillLockCurfewEarlyUnlock.isVisible = false
        }
    }

    private fun showDirectCurfewConfirm() {
        val ctx = contextProvider()
        val act = ctx as? android.app.Activity
        if (ctx == null || (act != null && (act.isFinishing || act.isDestroyed)) || isUnlockInFlight) {
            lockStore?.consumeVerifiedTargetAccess(LockTargetIds.CURFEW_EARLY_UNLOCK)
            selfControlGuard.revokeVerifiedAccess()
            return
        }
        val shown = fragmentManager.showSafely(TAG_CONFIRM_CURFEW) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_CURFEW,
                titleRes = R.string.self_control_unlock_curfew_confirm_title,
                messageRes = R.string.self_control_unlock_curfew_confirm_msg,
                positiveRes = R.string.self_control_btn_unlock_curfew_direct,
                negativeRes = R.string.dialog_btn_cancel
            )
        }
        if (!shown) {
            lockStore?.consumeVerifiedTargetAccess(LockTargetIds.CURFEW_EARLY_UNLOCK)
            selfControlGuard.revokeVerifiedAccess()
        }
    }

    private fun showDirectFortressConfirm(displayName: String) {
        val ctx = contextProvider()
        val act = ctx as? android.app.Activity
        if (ctx == null || (act != null && (act.isFinishing || act.isDestroyed)) || isUnlockInFlight) {
            lockStore?.consumeVerifiedTargetAccess(LockTargetIds.FORTRESS_EARLY_UNLOCK)
            selfControlGuard.revokeVerifiedAccess()
            return
        }
        val shown = fragmentManager.showSafely(TAG_CONFIRM_FORTRESS) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_FORTRESS,
                titleRes = R.string.self_control_unlock_fortress_confirm_title,
                messageText = ctx.getString(R.string.self_control_unlock_fortress_confirm_msg, displayName),
                positiveRes = R.string.self_control_btn_unlock_fortress_direct,
                negativeRes = R.string.dialog_btn_cancel
            )
        }
        if (!shown) {
            lockStore?.consumeVerifiedTargetAccess(LockTargetIds.FORTRESS_EARLY_UNLOCK)
            selfControlGuard.revokeVerifiedAccess()
        }
    }

    private fun setUnlockInFlight(inFlight: Boolean) {
        viewModel.setModeUnlockInFlight(inFlight)
        bindingProvider()?.let { b ->
            b.btnUnlockFortressSelfControl.isEnabled = !inFlight
            b.btnUnlockCurfewSelfControl.isEnabled = !inFlight
        }
    }

    private fun showUnlockFeedback(success: Boolean, successToastRes: Int) {
        val anchor = bindingProvider()?.root ?: return
        val msgRes = if (success) successToastRes else R.string.toast_mode_unlock_failed
        val severity = if (success) HisnFeedback.Severity.SUCCESS else HisnFeedback.Severity.ERROR
        HisnFeedback.show(anchor, msgRes, severity)
    }

    fun dismiss() = Unit

    companion object {
        private const val TAG_UNLOCK_CURFEW = "qr_unlock_curfew"
        private const val TAG_UNLOCK_FORTRESS = "qr_unlock_fortress"
        private const val TAG_CONFIRM_CURFEW = "tag_confirm_curfew"
        private const val TAG_CONFIRM_FORTRESS = "tag_confirm_fortress"
        private const val REQ_CONFIRM_CURFEW = "req_confirm_curfew"
        private const val REQ_CONFIRM_FORTRESS = "req_confirm_fortress"
        private const val KEY_PENDING_FORTRESS = "pending_fortress_guard"
        private const val KEY_PENDING_CURFEW = "pending_curfew_guard"
        private const val CLICK_DEBOUNCE_MS = 500L
    }
}
