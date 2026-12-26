package com.drmohammed.antiporn.ui.home

import android.content.Context
import android.os.SystemClock
import android.util.TypedValue
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.DimenRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.databinding.FragmentHomeBinding
import com.drmohammed.antiporn.databinding.ItemFortressHomeRowBinding
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.ui.FortressStartConfirmationFormatter
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Renders the Emergency Fortress hero controls and dynamic custom Fortresses list
 * inside [HomeFragment], keeping 1-second countdown updates flicker-free.
 */
internal class HomeFortressesViewBinder(
    private val contextProvider: () -> Context?,
    private val bindingProvider: () -> FragmentHomeBinding?,
    private val onStartFortress: (FortressProfile, (Boolean) -> Unit) -> Unit,
    private val onExtendFortress: ((Boolean) -> Unit) -> Unit,
    private val onExtendCurfew: ((Boolean) -> Unit) -> Unit
) {
    private data class CustomRowViews(
        val profile: FortressProfile,
        val btnStart: MaterialButton,
        val layoutActive: android.view.View,
        val tvCountdown: TextView,
        val btnExtend: MaterialButton
    )

    private var lastTapMs = 0L
    private var confirmDialog: AlertDialog? = null
    private var isOperationPending = false
    private var isDismissed = false
    private var renderedCustomProfiles: List<FortressProfile> = emptyList()
    private val customRowMap = mutableMapOf<String, CustomRowViews>()
    private var currentState: HomeUiState = HomeUiState()
    private var appliedHeroHasCustomFortresses: Boolean? = null
    private var curfewExtendLabelLocalized = false

    fun setupListeners() {
        isDismissed = false
        val b = bindingProvider() ?: return
        b.homeCards.btnHeroEmergencyFortressStart.setOnClickListener {
            val emergency = currentState.fortressesConfig.getEmergencyFortress()
            promptAndStartFortress(emergency)
        }
        b.homeCards.btnEmergencyFortressExtend.setOnClickListener {
            handleExtendClicked()
        }
        b.homeCards.btnNightCurfewExtend.setOnClickListener {
            handleExtendCurfewClicked()
        }
    }

    fun render(state: HomeUiState) {
        currentState = state
        val ctx = contextProvider() ?: return
        val b = bindingProvider() ?: return
        val emergency = state.fortressesConfig.getEmergencyFortress()
        val customs = state.fortressesConfig.getCustomFortresses()
        val active = state.activeFortress

        val isEmergencyActive = active != null && (active.isEmergency || active.fortressId == emergency.id)
        val hasAnyActive = active != null
        val isCurfewActive = state.isCurfewActive
        val hasCustomFortresses = customs.isNotEmpty()

        b.homeCards.layoutNightCurfewActive.isVisible = isCurfewActive
        if (isCurfewActive) {
            b.homeCards.tvNightCurfewCountdown.isVisible = state.curfewRemainingMs > 0L
            if (state.curfewRemainingMs > 0L) {
                b.homeCards.tvNightCurfewCountdown.text = ctx.getString(
                    R.string.fortress_countdown_format,
                    formatCountdown(ctx, state.curfewRemainingMs)
                )
            }
            if (!curfewExtendLabelLocalized) {
                b.homeCards.btnNightCurfewExtend.text = HisnNumberFormatter.localizeDigits(
                    ctx,
                    ctx.getString(R.string.home_btn_extend_curfew_30m)
                )
                curfewExtendLabelLocalized = true
            }
            b.homeCards.btnNightCurfewExtend.isEnabled = !isOperationPending
        }

        if (appliedHeroHasCustomFortresses != hasCustomFortresses) {
            applyFortressButtonSizing(b.homeCards.btnHeroEmergencyFortressStart, ctx, hasCustomFortresses)
            appliedHeroHasCustomFortresses = hasCustomFortresses
        }

        b.homeCards.btnHeroEmergencyFortressStart.apply {
            val emergencyName = emergency.resolveDisplayName(ctx)
            text = if (isEmergencyActive) {
                ctx.getString(R.string.home_fortress_button_active_format, emergencyName)
            } else {
                ctx.getString(R.string.home_btn_start_emergency_fortress, emergencyName)
            }
            isEnabled = !isOperationPending
            alpha = if ((hasAnyActive || isCurfewActive) && !isEmergencyActive) 0.55f else 1.0f
        }

        b.homeCards.layoutEmergencyFortressActive.isVisible = isEmergencyActive
        if (isEmergencyActive) {
            val session = active
            b.homeCards.tvEmergencyFortressCountdown.text = ctx.getString(
                R.string.fortress_countdown_format,
                formatCountdown(ctx, session.remainingMs)
            )
            b.homeCards.btnEmergencyFortressExtend.text = HisnNumberFormatter.localizeDigits(
                ctx,
                ctx.getString(
                    R.string.home_btn_extend_fortress_minutes,
                    session.durationMinutes
                )
            )
            b.homeCards.btnEmergencyFortressExtend.isEnabled = !isOperationPending
        }

        if (customs != renderedCustomProfiles) {
            rebuildCustomRows(ctx, b.homeCards.layoutCustomFortressesContainer, customs)
        }
        b.homeCards.layoutCustomFortressesContainer.isVisible = customs.isNotEmpty()
        updateCustomRowsState(ctx, active, isCurfewActive)
    }

    private fun rebuildCustomRows(
        ctx: Context,
        container: LinearLayout,
        customs: List<FortressProfile>
    ) {
        container.removeAllViews()
        customRowMap.clear()
        renderedCustomProfiles = customs

        for (profile in customs) {
            val binding = ItemFortressHomeRowBinding.inflate(LayoutInflater.from(ctx), container, true)
            applyFortressButtonSizing(binding.btnFortressStart, ctx, hasCustomFortresses = true)
            binding.btnFortressStart.text = profile.resolveDisplayName(ctx)
            binding.btnFortressStart.setOnClickListener { promptAndStartFortress(profile) }
            binding.btnFortressExtend.setOnClickListener { handleExtendClicked() }

            customRowMap[profile.id] = CustomRowViews(
                profile,
                binding.btnFortressStart,
                binding.layoutFortressActive,
                binding.tvFortressCountdown,
                binding.btnFortressExtend
            )
        }
    }

    private fun updateCustomRowsState(
        ctx: Context,
        active: ActiveFortressSession?,
        isCurfewActive: Boolean
    ) {
        val hasAnyActive = active != null
        for ((id, row) in customRowMap) {
            val isThisActive = active != null && active.fortressId == id
            val displayName = row.profile.resolveDisplayName(ctx)
            row.btnStart.isEnabled = !isOperationPending
            row.btnStart.alpha = if ((hasAnyActive || isCurfewActive) && !isThisActive) 0.55f else 1.0f
            row.btnStart.text = if (isThisActive) {
                ctx.getString(R.string.home_fortress_button_active_format, displayName)
            } else {
                displayName
            }
            row.layoutActive.isVisible = isThisActive
            if (isThisActive) {
                val session = active
                row.tvCountdown.text = ctx.getString(
                    R.string.fortress_countdown_format,
                    formatCountdown(ctx, session.remainingMs)
                )
                row.btnExtend.text = HisnNumberFormatter.localizeDigits(
                    ctx,
                    ctx.getString(
                        R.string.home_btn_extend_fortress_minutes,
                        session.durationMinutes
                    )
                )
                row.btnExtend.isEnabled = !isOperationPending
            }
        }
    }

    private fun promptAndStartFortress(profile: FortressProfile) {
        if (isOperationPending) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTapMs < 700L) return
        lastTapMs = now

        val ctx = contextProvider() ?: return
        val act = ctx as? android.app.Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        val appCtx = ctx.applicationContext ?: ctx
        if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.isDeviceOwner(appCtx)) {
            val fragmentAct = act as? androidx.fragment.app.FragmentActivity
            if (fragmentAct != null) {
                com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(
                    activity = fragmentAct,
                    messageRes = R.string.do_save_gate_fortress_msg
                )
            } else {
                showFeedback(
                    appCtx,
                    appCtx.getString(R.string.status_no_device_owner_title),
                    HisnFeedback.Severity.WARNING,
                    HisnFeedback.HapticKind.REJECT
                )
            }
            return
        }
        val blockedMsgRes = resolveBlockedFeedbackMessageRes(
            isCurfewActive = currentState.isCurfewActive,
            isAnyFortressActive = FortressSessionController.isFortressActive(appCtx)
        )
        if (blockedMsgRes != null) {
            showFeedback(appCtx, appCtx.getString(blockedMsgRes), HisnFeedback.Severity.WARNING, HisnFeedback.HapticKind.REJECT)
            return
        }
        if (confirmDialog?.isShowing == true) return

        val displayName = profile.resolveDisplayName(ctx)
        val localizedAppCtx = appCtx.withAppLocale()
        val pm = appCtx.packageManager
        val msg = FortressStartConfirmationFormatter.format(
            context = ctx,
            profile = profile,
            appNameResolver = { pkg ->
                runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrNull()
            }
        )

        confirmDialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(ctx.getString(R.string.dialog_fortress_start_title, displayName))
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok) { dialog, _ ->
                dialog.dismiss()
                if (isOperationPending) return@setPositiveButton
                val blockedOnConfirm = resolveBlockedFeedbackMessageRes(
                    isCurfewActive = currentState.isCurfewActive,
                    isAnyFortressActive = FortressSessionController.isFortressActive(appCtx)
                )
                if (blockedOnConfirm != null) {
                    showFeedback(
                        appCtx,
                        localizedAppCtx.getString(blockedOnConfirm),
                        HisnFeedback.Severity.WARNING,
                        HisnFeedback.HapticKind.REJECT
                    )
                    return@setPositiveButton
                }
                isOperationPending = true
                render(currentState)
                onStartFortress(profile) { success ->
                    isOperationPending = false
                    val canUpdateUi = canUpdateAttachedUi()
                    if (success) {
                        val startedMsg = localizedAppCtx.getString(R.string.toast_fortress_started, displayName, profile.durationMinutes)
                        if (canUpdateUi) {
                            showFeedback(appCtx, startedMsg, HisnFeedback.Severity.SUCCESS, HisnFeedback.HapticKind.CONFIRM)
                        } else {
                            Toast.makeText(localizedAppCtx, startedMsg, Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val activeOther = FortressSessionController.getActiveSession(appCtx)?.let {
                            it.fortressId != profile.id
                        } == true
                        val errorRes = when {
                            currentState.isCurfewActive -> R.string.toast_curfew_blocks_fortress
                            activeOther -> R.string.toast_fortress_another_active
                            !ProtectionEngine.isDeviceOwner(appCtx) -> R.string.status_no_device_owner_title
                            else -> R.string.status_need_enforce_desc
                        }
                        val errorMsg = localizedAppCtx.getString(errorRes)
                        if (canUpdateUi) {
                            showFeedback(appCtx, errorMsg, HisnFeedback.Severity.ERROR, HisnFeedback.HapticKind.REJECT)
                        } else {
                            Toast.makeText(localizedAppCtx, errorMsg, Toast.LENGTH_SHORT).show()
                        }
                    }
                    if (canUpdateUi) {
                        render(currentState)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { confirmDialog = null }
            .show()
    }

    private fun handleExtendClicked() {
        if (isOperationPending) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTapMs < 700L) return
        lastTapMs = now

        val ctx = contextProvider() ?: return
        val act = ctx as? android.app.Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        val appCtx = ctx.applicationContext ?: ctx
        if (!FortressSessionController.isFortressActive(appCtx)) return

        isOperationPending = true
        render(currentState)
        val localizedAppCtx = appCtx.withAppLocale()
        onExtendFortress { success ->
            isOperationPending = false
            val canUpdateUi = canUpdateAttachedUi()
            if (success) {
                val extendedMsg = localizedAppCtx.getString(R.string.toast_fortress_extended)
                if (canUpdateUi) {
                    showFeedback(
                        appCtx,
                        extendedMsg,
                        HisnFeedback.Severity.SUCCESS,
                        HisnFeedback.HapticKind.CONFIRM
                    )
                } else {
                    Toast.makeText(localizedAppCtx, extendedMsg, Toast.LENGTH_SHORT).show()
                }
            } else {
                val errorRes = if (!ProtectionEngine.isDeviceOwner(appCtx)) {
                    R.string.status_no_device_owner_title
                } else {
                    R.string.status_need_enforce_desc
                }
                val errorMsg = localizedAppCtx.getString(errorRes)
                if (canUpdateUi) {
                    showFeedback(appCtx, errorMsg, HisnFeedback.Severity.ERROR, HisnFeedback.HapticKind.REJECT)
                } else {
                    Toast.makeText(localizedAppCtx, errorMsg, Toast.LENGTH_SHORT).show()
                }
            }
            if (canUpdateUi) {
                render(currentState)
            }
        }
    }

    private fun handleExtendCurfewClicked() {
        if (isOperationPending) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTapMs < 700L) return
        lastTapMs = now

        val ctx = contextProvider() ?: return
        val act = ctx as? android.app.Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        val appCtx = ctx.applicationContext ?: ctx
        if (!currentState.isCurfewActive) return

        isOperationPending = true
        render(currentState)
        val localizedAppCtx = appCtx.withAppLocale()
        onExtendCurfew { success ->
            isOperationPending = false
            val canUpdateUi = canUpdateAttachedUi()
            if (success) {
                val extendedMsg = localizedAppCtx.getString(R.string.toast_curfew_extended)
                if (canUpdateUi) {
                    showFeedback(
                        appCtx,
                        extendedMsg,
                        HisnFeedback.Severity.SUCCESS,
                        HisnFeedback.HapticKind.CONFIRM
                    )
                } else {
                    Toast.makeText(localizedAppCtx, extendedMsg, Toast.LENGTH_SHORT).show()
                }
            } else {
                val errorRes = if (!ProtectionEngine.isDeviceOwner(appCtx)) {
                    R.string.status_no_device_owner_title
                } else {
                    R.string.toast_curfew_extend_rejected
                }
                val errorMsg = localizedAppCtx.getString(errorRes)
                if (canUpdateUi) {
                    showFeedback(appCtx, errorMsg, HisnFeedback.Severity.ERROR, HisnFeedback.HapticKind.REJECT)
                } else {
                    Toast.makeText(localizedAppCtx, errorMsg, Toast.LENGTH_SHORT).show()
                }
            }
            if (canUpdateUi) {
                render(currentState)
            }
        }
    }

    private fun canUpdateAttachedUi(): Boolean {
        if (isDismissed) return false
        val ctx = contextProvider() ?: return false
        val act = ctx as? android.app.Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return false
        return bindingProvider() != null
    }

    private fun applyFortressButtonSizing(
        button: MaterialButton,
        ctx: Context,
        hasCustomFortresses: Boolean
    ) {
        val spec = resolveFortressButtonSizeSpec(hasCustomFortresses)
        val res = ctx.resources
        val heightPx = res.getDimensionPixelSize(spec.minHeightRes)
        button.minHeight = heightPx
        button.minimumHeight = heightPx
        button.cornerRadius = res.getDimensionPixelSize(spec.cornerRadiusRes)
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(spec.textSizeRes))
    }

    private fun showFeedback(
        appCtx: Context,
        message: CharSequence,
        severity: HisnFeedback.Severity,
        fallbackHaptic: HisnFeedback.HapticKind
    ) {
        val rootView = bindingProvider()?.root
        if (rootView != null && HisnFeedback.show(rootView, message, severity)) {
            return
        }
        if (rootView != null && rootView.isAttachedToWindow) {
            when (fallbackHaptic) {
                HisnFeedback.HapticKind.CONFIRM -> HisnHaptics.confirm(rootView)
                HisnFeedback.HapticKind.TOGGLE -> HisnHaptics.toggle(rootView)
                HisnFeedback.HapticKind.REJECT -> HisnHaptics.reject(rootView)
            }
        }
        Toast.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
    }

    fun dismiss() {
        isDismissed = true
        isOperationPending = false
        confirmDialog?.dismiss()
        confirmDialog = null
        customRowMap.clear()
        renderedCustomProfiles = emptyList()
        appliedHeroHasCustomFortresses = null
    }

    internal data class FortressButtonSizeSpec(
        @DimenRes val minHeightRes: Int,
        @DimenRes val cornerRadiusRes: Int,
        @DimenRes val textSizeRes: Int
    )

    companion object {
        internal fun resolveBlockedFeedbackMessageRes(
            isCurfewActive: Boolean,
            isAnyFortressActive: Boolean
        ): Int? = when {
            isCurfewActive -> R.string.toast_curfew_blocks_fortress
            isAnyFortressActive -> R.string.toast_fortress_another_active
            else -> null
        }

        internal fun resolveFortressButtonSizeSpec(hasCustomFortresses: Boolean): FortressButtonSizeSpec {
            return if (hasCustomFortresses) {
                FortressButtonSizeSpec(
                    minHeightRes = R.dimen.hisn_fortress_multi_height,
                    cornerRadiusRes = R.dimen.hisn_fortress_multi_corner_radius,
                    textSizeRes = R.dimen.hisn_fortress_multi_text_size
                )
            } else {
                FortressButtonSizeSpec(
                    minHeightRes = R.dimen.hisn_fortress_hero_height,
                    cornerRadiusRes = R.dimen.hisn_fortress_hero_corner_radius,
                    textSizeRes = R.dimen.hisn_fortress_hero_text_size
                )
            }
        }

        fun formatCountdown(ctx: Context, remainingMs: Long): String = HisnNumberFormatter.localizeDigits(
            ctx,
            formatCountdown(
                remainingMs = remainingMs,
                formatHoursMinutes = { hours, mins -> ctx.getString(R.string.countdown_hours_minutes_format, hours, mins) },
                formatMinutesOnly = { mins -> ctx.getString(R.string.countdown_minutes_only_format, mins) }
            )
        )

        internal fun formatCountdown(
            remainingMs: Long,
            formatHoursMinutes: (Long, Long) -> String,
            formatMinutesOnly: (Long) -> String
        ): String {
            val totalMinutes = if (remainingMs <= 0L) 0L else (remainingMs + 59_999L) / 60_000L
            val hours = totalMinutes / 60L
            val mins = totalMinutes % 60L
            return if (hours > 0L) formatHoursMinutes(hours, mins) else formatMinutesOnly(mins)
        }
    }
}
