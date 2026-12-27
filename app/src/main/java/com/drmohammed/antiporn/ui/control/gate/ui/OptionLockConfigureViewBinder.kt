package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.BottomSheetOptionLockConfigBinding
import com.drmohammed.antiporn.databinding.ItemLockCategoryHeaderBinding
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.locks.NfcHardwareHelper
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import java.util.concurrent.TimeUnit

/**
 * Renders the editable lock-configuration cards and inline presets inside [OptionLockConfigBottomSheet].
 */
internal class OptionLockConfigureViewBinder(
    private val lockStore: SelfControlLockStore
) {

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

    private val lockCategoryGroups: List<Pair<Int, List<SelfControlLockType>>> = listOf(
        R.string.lock_category_time_and_delay to listOf(
            SelfControlLockType.DELAYED_UNLOCK,
            SelfControlLockType.TIME_LOCK_VAULT,
            SelfControlLockType.WILLPOWER_WINDOW
        ),
        R.string.lock_category_external_keys to listOf(
            SelfControlLockType.QR_CODE,
            SelfControlLockType.NFC_TAG,
            SelfControlLockType.RANDOM_SECRET_CODE
        ),
        R.string.lock_category_extra_conditions to listOf(
            SelfControlLockType.MOTIVATIONAL_PARAGRAPH,
            SelfControlLockType.CHARGER,
            SelfControlLockType.GUARDIAN_APPROVAL
        )
    )

    fun render(
        context: Context,
        binding: BottomSheetOptionLockConfigBinding,
        draft: DraftState,
        callbacks: Callbacks
    ) {
        val hasNfcHardware = NfcHardwareHelper.isNfcSupported(context)
        binding.layoutQuickPresets.isVisible =
            !draft.hasActiveTimeLock && !draft.isGuardianApprovalLockedByPolicyOrExisting
        stylePresetCard(
            binding.cardPresetGentle,
            isSelected = draft.selectedLocks == setOf(SelfControlLockType.MOTIVATIONAL_PARAGRAPH)
        )
        stylePresetCard(
            binding.cardPresetBalanced,
            isSelected = draft.selectedLocks == setOf(SelfControlLockType.DELAYED_UNLOCK) &&
                draft.selectedDelayHours == 24
        )
        stylePresetCard(
            binding.cardPresetStrict,
            isSelected = draft.selectedLocks == setOf(SelfControlLockType.TIME_LOCK_VAULT) &&
                draft.selectedTimeLockHours == 168
        )

        val inflater = LayoutInflater.from(context)
        binding.layoutLockTypeRows.removeAllViews()
        lockCategoryGroups.forEachIndexed { index, (headerRes, types) ->
            val visibleTypes = types.filter { type ->
                when (type) {
                    SelfControlLockType.NFC_TAG -> hasNfcHardware
                    SelfControlLockType.GUARDIAN_APPROVAL -> draft.isSupervised
                    else -> true
                }
            }
            if (visibleTypes.isEmpty()) return@forEachIndexed
            val headerBinding = ItemLockCategoryHeaderBinding.inflate(
                inflater,
                binding.layoutLockTypeRows,
                false
            )
            headerBinding.root.text = context.getString(headerRes)
            if (index == 0) {
                (headerBinding.root.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = 0
            }
            binding.layoutLockTypeRows.addView(headerBinding.root)
            visibleTypes.forEach { type ->
                binding.layoutLockTypeRows.addView(buildLockOptionCard(context, type, draft, callbacks))
            }
        }

        updateSmartAdvisoryCard(context, binding, draft)

        val showOnlyRemove = draft.selectedLocks.isEmpty() && draft.hasExistingLock &&
            !draft.hasActiveTimeLock && !draft.isGuardianApprovalLockedByPolicyOrExisting
        binding.btnSheetSave.isVisible = !showOnlyRemove
        binding.btnSheetSave.setText(R.string.lock_sheet_btn_save)
        binding.btnSheetRemove.isVisible =
            draft.hasExistingLock &&
                !draft.hasActiveTimeLock &&
                !draft.isGuardianApprovalLockedByPolicyOrExisting
    }

    private fun stylePresetCard(card: MaterialCardView, isSelected: Boolean) {
        val dp = card.resources.displayMetrics.density
        card.strokeColor = MaterialColors.getColor(
            card,
            if (isSelected) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorOutlineVariant
        )
        card.strokeWidth = ((if (isSelected) 1.5f else 1f) * dp).toInt()
        card.setCardBackgroundColor(
            MaterialColors.getColor(
                card,
                if (isSelected) com.google.android.material.R.attr.colorPrimaryContainer else com.google.android.material.R.attr.colorSurfaceContainerLow
            )
        )
    }

    fun isCredentialReady(type: SelfControlLockType): Boolean = when (type) {
        SelfControlLockType.RANDOM_SECRET_CODE -> lockStore.hasSecretCodeConfigured()
        SelfControlLockType.NFC_TAG -> lockStore.hasNfcTagConfigured()
        SelfControlLockType.QR_CODE -> lockStore.isQrReadyForUse()
        else -> true
    }

    private fun buildLockOptionCard(
        context: Context,
        type: SelfControlLockType,
        draft: DraftState,
        callbacks: Callbacks
    ): View {
        val dp = context.resources.displayMetrics.density
        val isGuardianImmutable = type == SelfControlLockType.GUARDIAN_APPROVAL &&
            draft.isGuardianApprovalLockedByPolicyOrExisting
        val isTimeLockImmutable = draft.hasActiveTimeLock && type in draft.existingActiveLocks
        val isImmutable = isGuardianImmutable || isTimeLockImmutable
        val isSelected = isImmutable || type in draft.selectedLocks
        val isCredentialReady = isCredentialReady(type)

        val card = MaterialCardView(context).apply {
            radius = 14 * dp
            cardElevation = 0f
            strokeColor = MaterialColors.getColor(
                this,
                if (isSelected) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorOutlineVariant
            )
            strokeWidth = ((if (isSelected) 1.5f else 1f) * dp).toInt()
            setCardBackgroundColor(
                MaterialColors.getColor(
                    this,
                    if (isSelected) com.google.android.material.R.attr.colorSurfaceContainer else com.google.android.material.R.attr.colorSurfaceContainerLow
                )
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (8 * dp).toInt()
            }
        }

        val rootCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (12 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (44 * dp).toInt()
        }

        val iconCircle = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt())
            background = ContextCompat.getDrawable(context, R.drawable.bg_circle_soft)?.mutate()
            val circleColorAttr = if (isSelected) com.google.android.material.R.attr.colorPrimaryContainer else com.google.android.material.R.attr.colorSurfaceContainerHigh
            backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(this, circleColorAttr))
        }
        val icon = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams((18 * dp).toInt(), (18 * dp).toInt(), Gravity.CENTER)
            setImageResource(LockTargetLabelResolver.resolveLockTypeIconRes(type))
            val tintAttr = if (isSelected) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorOnSurfaceVariant
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(MaterialColors.getColor(this, tintAttr)))
        }
        iconCircle.addView(icon)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (10 * dp).toInt()
                marginEnd = (6 * dp).toInt()
            }
        }
        val tvTitle = TextView(context).apply {
            text = LockTargetLabelResolver.resolveLockTypeName(context, type)
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_TitleSmall)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        val tvDesc = TextView(context).apply {
            text = if (isGuardianImmutable) {
                context.getString(R.string.lock_guardian_controlled_hint)
            } else {
                resolveOptionSubtitle(context, type, isCredentialReady, draft.customWillpowerConfig)
            }
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Caption)
            val descColor = if (isCredentialReady && type in CREDENTIAL_LOCK_TYPES) {
                ContextCompat.getColor(context, R.color.status_green)
            } else {
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
            }
            setTextColor(descColor)
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        textCol.addView(tvTitle)
        textCol.addView(tvDesc)

        val checkBox = MaterialCheckBox(context).apply {
            isChecked = isSelected
            isEnabled = !isImmutable
            minWidth = 0
            minHeight = 0
            if (isImmutable) {
                setOnClickListener(null)
            } else {
                setOnClickListener {
                    callbacks.onToggleLockType(type, isCredentialReady)
                }
            }
        }

        headerRow.addView(iconCircle)
        headerRow.addView(textCol)
        headerRow.addView(checkBox)
        if (isImmutable) {
            headerRow.isClickable = false
            headerRow.setOnClickListener(null)
        } else {
            headerRow.setOnClickListener {
                callbacks.onToggleLockType(type, isCredentialReady)
            }
        }
        rootCol.addView(headerRow)

        appendInlineSubControls(context, rootCol, type, isSelected, isCredentialReady, draft, dp, callbacks)
        card.addView(rootCol)
        return card
    }

    private fun appendInlineSubControls(
        context: Context,
        parent: LinearLayout,
        type: SelfControlLockType,
        isSelected: Boolean,
        isCredentialReady: Boolean,
        draft: DraftState,
        dp: Float,
        callbacks: Callbacks
    ) {
        when (type) {
            SelfControlLockType.TIME_LOCK_VAULT -> if (isSelected) {
                val tvEtaPreview = TextView(context).apply {
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Caption)
                    setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                    fontFeatureSettings = "tnum"
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (6 * dp).toInt() }
                }
                fun updateEtaPreview(selectedHours: Int) {
                    val requestedMs = TimeUnit.HOURS.toMillis(selectedHours.toLong().coerceAtLeast(1L))
                    val effectiveRemainingMs = resolveEffectiveTimeLockRemainingMs(
                        context = context,
                        targetId = draft.targetId,
                        hasActiveTimeLock = draft.hasActiveTimeLock,
                        requestedDurationMs = requestedMs
                    )
                    val etaText = LockTargetLabelResolver.formatUnlockEta(context, effectiveRemainingMs)
                    tvEtaPreview.text = context.getString(R.string.lock_timelock_eta_preview_formatted, etaText)
                }

                val chipGroup = ChipGroup(context).apply {
                    isSingleSelection = true
                    isSelectionRequired = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (8 * dp).toInt() }
                }
                TIMELOCK_PRESETS.forEach { (hours, labelRes) ->
                    val chip = Chip(context).apply {
                        text = context.getString(labelRes)
                        isCheckable = true
                        isChecked = draft.selectedTimeLockHours == hours
                        setOnClickListener {
                            HisnHaptics.toggle(this)
                            callbacks.onTimeLockHoursSelected(hours)
                            updateEtaPreview(hours)
                        }
                    }
                    chipGroup.addView(chip)
                }
                parent.addView(chipGroup)
                updateEtaPreview(draft.selectedTimeLockHours)
                parent.addView(tvEtaPreview)
            }

            SelfControlLockType.DELAYED_UNLOCK -> if (isSelected) {
                val chipGroup = ChipGroup(context).apply {
                    isSingleSelection = true
                    isSelectionRequired = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (8 * dp).toInt() }
                }
                DelayedUnlockBounds.PRESET_HOURS.forEach { hours ->
                    val chip = Chip(context).apply {
                        text = SelfControlLockSettingsRenderer.formatHoursLabel(context.resources, hours)
                        isCheckable = true
                        isChecked = draft.selectedDelayHours == hours
                        isEnabled = !draft.hasActiveTimeLock || hours >= draft.minAllowedDelayHours
                        setOnClickListener {
                            if (!isEnabled) return@setOnClickListener
                            HisnHaptics.toggle(this)
                            callbacks.onDelayHoursSelected(hours)
                        }
                    }
                    chipGroup.addView(chip)
                }
                parent.addView(chipGroup)
            }

            SelfControlLockType.WILLPOWER_WINDOW -> if (isSelected &&
                !(draft.hasActiveTimeLock && SelfControlLockType.WILLPOWER_WINDOW in draft.existingActiveLocks)
            ) {
                val btn = MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                    text = context.getString(R.string.lock_sheet_customize_window)
                    minHeight = (44 * dp).toInt()
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (4 * dp).toInt()
                        gravity = Gravity.END
                    }
                    setOnClickListener { callbacks.onCustomizeWillpowerClicked() }
                }
                parent.addView(btn)
            }

            SelfControlLockType.RANDOM_SECRET_CODE,
            SelfControlLockType.QR_CODE -> if (!isCredentialReady) {
                parent.addView(buildInlineActionButton(context, R.string.lock_sheet_action_setup_now, dp) {
                    callbacks.onOpenCredentialSetup(type)
                })
            }

            SelfControlLockType.NFC_TAG -> if (!isCredentialReady) {
                parent.addView(buildInlineActionButton(context, R.string.lock_sheet_action_register_now, dp) {
                    callbacks.onOpenCredentialSetup(type)
                })
            }

            else -> Unit
        }
    }

    private fun buildInlineActionButton(
        context: Context,
        labelRes: Int,
        dp: Float,
        onClick: () -> Unit
    ): MaterialButton {
        return MaterialButton(context, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
            text = context.getString(labelRes)
            minHeight = (42 * dp).toInt()
            cornerRadius = (10 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (6 * dp).toInt()
                gravity = Gravity.END
            }
            setOnClickListener { onClick() }
        }
    }

    private fun resolveOptionSubtitle(
        context: Context,
        type: SelfControlLockType,
        isCredentialReady: Boolean,
        customWillpowerConfig: WillpowerWindowConfig?
    ): String {
        return when (type) {
            SelfControlLockType.TIME_LOCK_VAULT -> context.getString(R.string.lock_sheet_desc_timelock)
            SelfControlLockType.DELAYED_UNLOCK -> context.getString(R.string.lock_sheet_desc_delayed)
            SelfControlLockType.WILLPOWER_WINDOW -> {
                if (customWillpowerConfig != null) {
                    context.getString(
                        R.string.lock_sheet_desc_willpower_custom,
                        OptionLockInspectViewBinder.formatWillpowerSummary(context, customWillpowerConfig)
                    )
                } else {
                    context.getString(
                        R.string.lock_sheet_desc_willpower_default,
                        OptionLockInspectViewBinder.formatWillpowerSummary(context, lockStore.getWillpowerWindowConfig())
                    )
                }
            }
            SelfControlLockType.CHARGER -> context.getString(R.string.lock_sheet_desc_charger)
            SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> context.getString(R.string.lock_sheet_desc_paragraph)
            SelfControlLockType.RANDOM_SECRET_CODE -> context.getString(
                if (isCredentialReady) R.string.lock_sheet_status_ready else R.string.lock_secret_not_configured
            )
            SelfControlLockType.NFC_TAG -> if (isCredentialReady) {
                val label = lockStore.getNfcTagLabel().orEmpty()
                if (label.isNotBlank()) context.getString(R.string.lock_nfc_configured, label)
                else context.getString(R.string.lock_sheet_status_ready)
            } else {
                context.getString(R.string.lock_nfc_not_configured)
            }
            SelfControlLockType.QR_CODE -> context.getString(
                if (isCredentialReady) R.string.lock_sheet_status_ready else R.string.lock_vault_qr_not_configured
            )
            SelfControlLockType.GUARDIAN_APPROVAL -> context.getString(R.string.lock_sheet_desc_guardian_approval)
        }
    }

    private fun resolveEffectiveTimeLockRemainingMs(
        context: Context,
        targetId: String,
        hasActiveTimeLock: Boolean,
        requestedDurationMs: Long
    ): Long {
        if (!hasActiveTimeLock) return requestedDurationMs
        val existingCfg = lockStore.getRuleFor(targetId).timeLockConfig ?: return requestedDurationMs
        val appCtx = context.applicationContext ?: context
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(appCtx)
        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
        val status = TimeLockVaultEvaluator().evaluate(
            existingCfg,
            nowTrusted,
            isTrusted,
            SystemClock.elapsedRealtime()
        )
        return if (status.isLocked && status.remainingMs > requestedDurationMs) {
            status.remainingMs
        } else {
            requestedDurationMs
        }
    }

    private fun updateSmartAdvisoryCard(
        context: Context,
        binding: BottomSheetOptionLockConfigBinding,
        draft: DraftState
    ) {
        if (draft.selectedLocks.isEmpty()) {
            binding.cardSmartAdvisory.isVisible = false
            return
        }
        val currentPolicy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
        }.getOrNull()
        val unlockedCompanions = LockTargetIds.advisoryLoopholeTargetsFor(draft.targetId)
            .filter { !lockStore.isTargetEffectivelyLocked(it, currentPolicy) }
        if (unlockedCompanions.isEmpty()) {
            binding.cardSmartAdvisory.isVisible = false
            return
        }
        val names = unlockedCompanions.joinToString(" • ") {
            LockTargetLabelResolver.resolveTargetLabel(context, it)
        }
        binding.cardSmartAdvisory.isVisible = true
        binding.tvSmartAdvisoryBody.text = context.getString(R.string.lock_sheet_advisory_body, names)
    }

    companion object {
        private val CREDENTIAL_LOCK_TYPES = setOf(
            SelfControlLockType.RANDOM_SECRET_CODE,
            SelfControlLockType.NFC_TAG,
            SelfControlLockType.QR_CODE
        )
        private val TIMELOCK_PRESETS = listOf(
            6 to R.string.lock_preset_6h,
            12 to R.string.lock_preset_12h,
            24 to R.string.lock_preset_24h,
            72 to R.string.lock_preset_3d,
            168 to R.string.lock_preset_7d,
            336 to R.string.lock_preset_14d,
            720 to R.string.lock_preset_30d
        )
    }
}
