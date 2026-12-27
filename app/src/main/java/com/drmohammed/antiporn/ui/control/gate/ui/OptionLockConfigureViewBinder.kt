package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import androidx.transition.TransitionManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.BottomSheetOptionLockConfigBinding
import com.drmohammed.antiporn.databinding.ItemLockEtaPreviewBinding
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
 * Renders the outcome-first grouped lock list, isolated strict Time-Lock card,
 * and dynamic [HoldToConfirmButton] copy inside [OptionLockConfigBottomSheet].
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

    fun render(
        context: Context,
        binding: BottomSheetOptionLockConfigBinding,
        draft: DraftState,
        callbacks: Callbacks
    ) {
        if (binding.layoutConfigureMode.isLaidOut) {
            TransitionManager.endTransitions(binding.layoutConfigureMode)
            TransitionManager.beginDelayedTransition(binding.layoutConfigureMode)
        }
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
                binding.layoutStandardLockRows.addView(buildHairlineDivider(context))
            }
            binding.layoutStandardLockRows.addView(buildStandardRow(context, type, draft, callbacks))
        }

        binding.layoutStrictTimeLockContainer.removeAllViews()
        binding.layoutStrictTimeLockContainer.addView(buildStrictTimeLockCard(context, draft, callbacks))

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

    private fun buildStandardRow(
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

        val rowRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (14 * dp).toInt()
            val padV = (8 * dp).toInt()
            setPadding(padH, padV, padH, padV)
        }

        val touchMinPx = context.resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchMinPx
        }

        val iconCircle = buildIconCircle(context, type, isSelected, dp)
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (12 * dp).toInt()
                marginEnd = (8 * dp).toInt()
            }
        }
        textCol.addView(TextView(context).apply {
            setText(LockTargetSemantics.outcomeLabelRes(type))
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodyMedium)
            if (isSelected) setTypeface(typeface, Typeface.BOLD)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        })

        val showWillpowerInline = isSelected &&
            type == SelfControlLockType.WILLPOWER_WINDOW &&
            !isTimeLockImmutable
        val caption = resolveQuietCaption(
            context,
            type,
            isGuardianImmutable,
            isCredentialReady,
            if (showWillpowerInline) null else draft.customWillpowerConfig
        )
        if (!caption.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = caption
                TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Caption)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            })
        }

        val trailing: View = if (type in CREDENTIAL_LOCK_TYPES && !isCredentialReady) {
            MaterialButton(context, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                setText(R.string.lock_sheet_action_setup_short)
                minHeight = touchMinPx
                minimumHeight = touchMinPx
                cornerRadius = (18 * dp).toInt()
                setOnClickListener { callbacks.onOpenCredentialSetup(type) }
            }
        } else {
            MaterialCheckBox(context).apply {
                isChecked = isSelected
                isEnabled = !isImmutable
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }

        headerRow.addView(iconCircle)
        headerRow.addView(textCol)
        headerRow.addView(trailing)
        if (!isImmutable) {
            headerRow.setOnClickListener { callbacks.onToggleLockType(type, isCredentialReady) }
        }
        rowRoot.addView(headerRow)

        if (isSelected) {
            when (type) {
                SelfControlLockType.DELAYED_UNLOCK -> rowRoot.addView(buildDelayChips(context, draft, dp, callbacks))
                SelfControlLockType.WILLPOWER_WINDOW -> if (!(draft.hasActiveTimeLock && type in draft.existingActiveLocks)) {
                    rowRoot.addView(buildWillpowerInlineAction(context, draft.customWillpowerConfig, dp, callbacks))
                }
                else -> Unit
            }
        }
        return rowRoot
    }

    private fun buildStrictTimeLockCard(
        context: Context,
        draft: DraftState,
        callbacks: Callbacks
    ): View {
        val dp = context.resources.displayMetrics.density
        val type = SelfControlLockType.TIME_LOCK_VAULT
        val isImmutable = draft.hasActiveTimeLock && type in draft.existingActiveLocks
        val isSelected = isImmutable || type in draft.selectedLocks
        val cautionColor = MaterialColors.getColor(
            context,
            R.attr.colorCaution,
            MaterialColors.getColor(context, com.google.android.material.R.attr.colorTertiary, 0)
        )

        val card = MaterialCardView(context).apply {
            radius = resources.getDimension(R.dimen.hisn_radius_lg)
            cardElevation = 0f
            strokeColor = cautionColor
            strokeWidth = (1.25f * dp).toInt()
            setCardBackgroundColor(
                MaterialColors.getColor(
                    this,
                    if (isSelected) com.google.android.material.R.attr.colorSurfaceContainer else com.google.android.material.R.attr.colorSurfaceContainerLow
                )
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (14 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val touchMinPx = context.resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchMinPx
        }
        val iconCircle = buildIconCircle(context, type, isSelected, dp, overrideTint = cautionColor)
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (12 * dp).toInt()
                marginEnd = (8 * dp).toInt()
            }
        }
        textCol.addView(TextView(context).apply {
            setText(R.string.lock_outcome_timelock_title)
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_TitleSmall)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        })
        textCol.addView(TextView(context).apply {
            setText(R.string.lock_outcome_timelock_desc)
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Caption)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        })
        val checkBox = MaterialCheckBox(context).apply {
            isChecked = isSelected
            isEnabled = !isImmutable
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        header.addView(iconCircle)
        header.addView(textCol)
        header.addView(checkBox)
        if (!isImmutable) {
            header.setOnClickListener { callbacks.onToggleLockType(type, true) }
        }
        root.addView(header)

        if (isSelected) {
            val tvEta = ItemLockEtaPreviewBinding.inflate(
                LayoutInflater.from(context),
                root,
                false
            ).root.apply {
                setTextColor(cautionColor)
            }
            fun updateEta(hours: Int) {
                val reqMs = TimeUnit.HOURS.toMillis(hours.toLong().coerceAtLeast(1L))
                val remMs = resolveEffectiveTimeLockRemainingMs(context, draft.targetId, draft.hasActiveTimeLock, reqMs)
                tvEta.text = context.getString(R.string.lock_timelock_eta_preview_formatted, LockTargetLabelResolver.formatUnlockEta(context, remMs))
            }
            val scroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength((24 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (8 * dp).toInt()
                }
            }
            val group = ChipGroup(context).apply { isSingleLine = true; isSingleSelection = true; isSelectionRequired = true }
            TIMELOCK_PRESETS.forEach { (hours, labelRes) ->
                group.addView(Chip(context).apply {
                    setText(labelRes)
                    isCheckable = true
                    isChecked = draft.selectedTimeLockHours == hours
                    setOnClickListener {
                        HisnHaptics.toggle(this)
                        callbacks.onTimeLockHoursSelected(hours)
                        updateEta(hours)
                    }
                })
            }
            scroll.addView(group)
            root.addView(scroll)
            updateEta(draft.selectedTimeLockHours)
            root.addView(tvEta)
        }
        card.addView(root)
        return card
    }

    private fun buildDelayChips(context: Context, draft: DraftState, dp: Float, callbacks: Callbacks): View {
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength((24 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (6 * dp).toInt()
                marginStart = (48 * dp).toInt()
            }
        }
        val group = ChipGroup(context).apply { isSingleLine = true; isSingleSelection = true; isSelectionRequired = true }
        DelayedUnlockBounds.PRESET_HOURS.forEach { hours ->
            group.addView(Chip(context).apply {
                text = SelfControlLockSettingsRenderer.formatHoursLabel(context.resources, hours)
                isCheckable = true
                isChecked = draft.selectedDelayHours == hours
                isEnabled = !draft.hasActiveTimeLock || hours >= draft.minAllowedDelayHours
                setOnClickListener {
                    if (!isEnabled) return@setOnClickListener
                    HisnHaptics.toggle(this)
                    callbacks.onDelayHoursSelected(hours)
                }
            })
        }
        scroll.addView(group)
        return scroll
    }

    private fun buildWillpowerInlineAction(context: Context, custom: WillpowerWindowConfig?, dp: Float, callbacks: Callbacks): View {
        val cfg = custom ?: lockStore.getWillpowerWindowConfig()
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (4 * dp).toInt()
                marginStart = (48 * dp).toInt()
            }
            addView(TextView(context).apply {
                text = OptionLockInspectViewBinder.formatWillpowerSummary(context, cfg)
                TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Caption)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * dp).toInt()
                }
            })
            val touchMinPx = context.resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
            addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                setText(R.string.lock_sheet_action_change_short)
                minHeight = touchMinPx
                minimumHeight = touchMinPx
                setOnClickListener { callbacks.onCustomizeWillpowerClicked() }
            })
        }
    }

    private fun buildIconCircle(context: Context, type: SelfControlLockType, isSelected: Boolean, dp: Float, overrideTint: Int? = null): View {
        val circle = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt())
            background = ContextCompat.getDrawable(context, R.drawable.bg_circle_soft)?.mutate()
            val bgAttr = if (isSelected) com.google.android.material.R.attr.colorPrimaryContainer else com.google.android.material.R.attr.colorSurfaceContainerHigh
            backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(this, bgAttr))
        }
        circle.addView(ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams((18 * dp).toInt(), (18 * dp).toInt(), Gravity.CENTER)
            setImageResource(LockTargetLabelResolver.resolveLockTypeIconRes(type))
            val tint = overrideTint ?: MaterialColors.getColor(this, if (isSelected) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorOnSurfaceVariant)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(tint))
        })
        return circle
    }

    private fun buildHairlineDivider(context: Context): View {
        val dp = context.resources.displayMetrics.density
        return View(context).apply {
            alpha = 0.45f
            setBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1 * dp).toInt().coerceAtLeast(1)).apply {
                marginStart = (16 * dp).toInt()
                marginEnd = (16 * dp).toInt()
            }
        }
    }

    private fun resolveQuietCaption(context: Context, type: SelfControlLockType, isGuardianImmutable: Boolean, isReady: Boolean, customWp: WillpowerWindowConfig?): String? = when {
        isGuardianImmutable -> context.getString(R.string.lock_guardian_controlled_hint)
        type == SelfControlLockType.NFC_TAG && isReady -> lockStore.getNfcTagLabel()?.takeIf { it.isNotBlank() }
        type == SelfControlLockType.WILLPOWER_WINDOW && customWp != null -> OptionLockInspectViewBinder.formatWillpowerSummary(context, customWp)
        else -> null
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

    private fun resolveEffectiveTimeLockRemainingMs(context: Context, targetId: String, hasActiveTimeLock: Boolean, requestedDurationMs: Long): Long {
        if (!hasActiveTimeLock) return requestedDurationMs
        val existingCfg = lockStore.getRuleFor(targetId).timeLockConfig ?: return requestedDurationMs
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context)
        val status = TimeLockVaultEvaluator().evaluate(existingCfg, nowTrusted, TrustedTimeProvider.isTrusted() && nowTrusted > 0L, SystemClock.elapsedRealtime())
        return if (status.isLocked && status.remainingMs > requestedDurationMs) status.remainingMs else requestedDurationMs
    }

    private fun updateSmartAdvisoryCard(context: Context, binding: BottomSheetOptionLockConfigBinding, draft: DraftState) {
        if (draft.selectedLocks.isEmpty()) {
            binding.cardSmartAdvisory.isVisible = false
            return
        }
        val policy = runCatching {
            PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
        }.onFailure {
            timber.log.Timber.tag("OptionLockConfigure").w(it, "Failed loading current policy for smart advisory")
        }.getOrNull()
        val unlocked = LockTargetIds.advisoryLoopholeTargetsFor(draft.targetId).filter { !lockStore.isTargetEffectivelyLocked(it, policy) }
        binding.cardSmartAdvisory.isVisible = unlocked.isNotEmpty()
        if (unlocked.isNotEmpty()) {
            val names = unlocked.joinToString(" • ") { LockTargetLabelResolver.resolveTargetLabel(context, it) }
            binding.tvSmartAdvisoryBody.text = context.getString(R.string.lock_sheet_advisory_body, names)
        }
    }

    companion object {
        private val CREDENTIAL_LOCK_TYPES = setOf(SelfControlLockType.RANDOM_SECRET_CODE, SelfControlLockType.NFC_TAG, SelfControlLockType.QR_CODE)
        private val TIMELOCK_PRESETS = listOf(
            6 to R.string.lock_preset_6h, 12 to R.string.lock_preset_12h, 24 to R.string.lock_preset_24h,
            72 to R.string.lock_preset_3d, 168 to R.string.lock_preset_7d, 336 to R.string.lock_preset_14d, 720 to R.string.lock_preset_30d
        )
    }
}
