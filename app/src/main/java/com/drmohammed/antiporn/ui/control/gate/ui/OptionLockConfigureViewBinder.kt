package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.BottomSheetOptionLockConfigBinding
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.locks.NfcHardwareHelper
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import timber.log.Timber

/**
 * Renders the outcome-first grouped lock list, isolated strict Time-Lock card,
 * and dynamic [HoldToConfirmButton] copy inside [OptionLockConfigBottomSheet].
 */
internal class OptionLockConfigureViewBinder(
    private val lockStore: SelfControlLockStore
) {

    private val rowBuilder = OptionLockConfigureRowBuilder(lockStore)

    interface Callbacks {
        fun onToggleLockType(type: SelfControlLockType, isCredentialReady: Boolean)
        fun onTimeLockHoursSelected(hours: Int)
        fun onDelayHoursSelected(hours: Int)
        fun onCustomizeWillpowerClicked()
        fun onOpenCredentialSetup(type: SelfControlLockType)
    }

    data class DraftState(
        val targetId: String,
        val selectedLocks: Set<SelfControlLockType>,
        val selectedTimeLockHours: Int,
        val selectedDelayHours: Int,
        val customWillpowerConfig: WillpowerWindowConfig?,
        val hasExistingLock: Boolean,
        val hasActiveTimeLock: Boolean,
        val isSupervised: Boolean = false,
        val isGuardianApprovalLockedByPolicyOrExisting: Boolean = false,
        val existingActiveLocks: Set<SelfControlLockType> = emptySet(),
        val minAllowedDelayHours: Int = 0
    )

    fun render(
        context: Context,
        binding: BottomSheetOptionLockConfigBinding,
        draft: DraftState,
        callbacks: Callbacks
    ) {
        val savedScrollPositions = mutableMapOf<String, Int>()
        captureHorizontalScrollPositions(binding.layoutStandardLockRows, savedScrollPositions)
        captureHorizontalScrollPositions(binding.layoutStrictTimeLockContainer, savedScrollPositions)

        val hasNfcHardware = NfcHardwareHelper.isNfcSupported(context)
        val visibleStandardTypes = LockTargetSemantics.STANDARD_LOCK_ORDER.filter { type ->
            when (type) {
                SelfControlLockType.NFC_TAG -> hasNfcHardware
                SelfControlLockType.GUARDIAN_APPROVAL -> draft.isSupervised
                else -> true
            }
        }

        binding.layoutStandardLockRows.removeAllViews()
        visibleStandardTypes.forEachIndexed { index, type ->
            if (index > 0) {
                binding.layoutStandardLockRows.addView(rowBuilder.buildHairlineDivider(context))
            }
            binding.layoutStandardLockRows.addView(
                rowBuilder.buildStandardRow(
                    context = context,
                    type = type,
                    draft = draft,
                    isCredentialReady = isCredentialReady(type),
                    savedScrollPositions = savedScrollPositions,
                    callbacks = callbacks
                )
            )
        }

        binding.layoutStrictTimeLockContainer.removeAllViews()
        binding.layoutStrictTimeLockContainer.addView(
            rowBuilder.buildStrictTimeLockCard(context, draft, savedScrollPositions, callbacks)
        )

        updateSmartAdvisoryCard(context, binding, draft)

        val showOnlyRemove = draft.selectedLocks.isEmpty() && draft.hasExistingLock &&
            !draft.hasActiveTimeLock && !draft.isGuardianApprovalLockedByPolicyOrExisting
        binding.btnSheetSave.isVisible = !showOnlyRemove
        updateHoldButton(context, binding, draft)
        binding.btnSheetRemove.isVisible =
            draft.hasExistingLock &&
                !draft.hasActiveTimeLock &&
                !draft.isGuardianApprovalLockedByPolicyOrExisting
    }

    fun updateHoldButton(
        context: Context,
        binding: BottomSheetOptionLockConfigBinding,
        draft: DraftState
    ) {
        if (draft.selectedLocks.isEmpty()) {
            binding.btnSheetSave.setHoldEnabled(
                enabled = false,
                disabledLabel = context.getString(R.string.lock_hold_cta_select_condition)
            )
            return
        }
        val label = if (draft.hasExistingLock) {
            context.getString(R.string.lock_hold_cta_save_changes)
        } else {
            context.getString(
                R.string.lock_hold_cta_activate_with_summary,
                buildHoldCtaSummary(context, draft)
            )
        }
        binding.btnSheetSave.setIdleLabel(label)
        binding.btnSheetSave.setHoldEnabled(enabled = true)
    }

    fun isCredentialReady(type: SelfControlLockType): Boolean = when (type) {
        SelfControlLockType.RANDOM_SECRET_CODE -> lockStore.hasSecretCodeConfigured()
        SelfControlLockType.NFC_TAG -> lockStore.hasNfcTagConfigured()
        SelfControlLockType.QR_CODE -> lockStore.isQrReadyForUse()
        else -> true
    }

    private fun buildHoldCtaSummary(context: Context, draft: DraftState): String {
        if (draft.selectedLocks.size >= 2) {
            return context.getString(R.string.lock_hold_cta_multi_summary, draft.selectedLocks.size)
        }
        val only = draft.selectedLocks.firstOrNull()
            ?: return context.getString(R.string.lock_hold_cta_select_condition)
        return when (only) {
            SelfControlLockType.DELAYED_UNLOCK -> SelfControlLockSettingsRenderer.formatHoursLabel(context.resources, draft.selectedDelayHours)
            SelfControlLockType.TIME_LOCK_VAULT -> SelfControlLockSettingsRenderer.formatHoursLabel(context.resources, draft.selectedTimeLockHours)
            else -> LockTargetLabelResolver.resolveLockTypeName(context, only)
        }
    }

    private fun updateSmartAdvisoryCard(context: Context, binding: BottomSheetOptionLockConfigBinding, draft: DraftState) {
        if (draft.selectedLocks.isEmpty()) {
            binding.cardSmartAdvisory.isVisible = false
            return
        }
        val policy = runCatching {
            PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
        }.onFailure {
            Timber.tag("OptionLockConfigure").w(it, "Failed loading current policy for smart advisory")
        }.getOrNull()
        val unlocked = LockTargetIds.advisoryLoopholeTargetsFor(draft.targetId).filter { !lockStore.isTargetEffectivelyLocked(it, policy) }
        binding.cardSmartAdvisory.isVisible = unlocked.isNotEmpty()
        if (unlocked.isNotEmpty()) {
            val names = unlocked.joinToString(" • ") { LockTargetLabelResolver.resolveTargetLabel(context, it) }
            binding.tvSmartAdvisoryBody.text = context.getString(R.string.lock_sheet_advisory_body, names)
        }
    }

    private fun captureHorizontalScrollPositions(root: View, out: MutableMap<String, Int>) {
        if (root is HorizontalScrollView) {
            val key = root.tag as? String
            if (!key.isNullOrBlank()) {
                out[key] = root.scrollX
            }
            return
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                captureHorizontalScrollPositions(root.getChildAt(i), out)
            }
        }
    }
}
