package com.drmohammed.antiporn.ui.accountability

import android.view.Gravity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockBadgeState
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.appbar.MaterialToolbar
import java.lang.ref.WeakReference

/**
 * Reusable helper mirroring [SelfControlOptionLockHelper] for remote Guardian mode.
 * Attaches interactive lock pills to toolbars and controls so Guardians can choose
 * Unlocked, Approval Required, or Hard Locked per target.
 */
class GuardianOptionLockHelper(
    private val activity: FragmentActivity,
    private val fragmentManager: FragmentManager,
    private val lifecycleOwner: LifecycleOwner,
    private val currentModeProvider: (targetId: String) -> GuardianTargetLockMode?,
    private val onModeSelected: (targetId: String, mode: GuardianTargetLockMode?) -> Unit
) {

    private data class AttachedPill(
        val pillRef: WeakReference<HisnLockPillView>,
        val targetId: String,
        val showUnlockedLabel: Boolean,
        val isCompactIconOnly: Boolean
    )

    private val attachedPills = mutableListOf<AttachedPill>()
    private val registeredListenerKeys = mutableSetOf<String>()

    fun attachTargetLockPill(
        pill: HisnLockPillView,
        targetId: String,
        title: String,
        showUnlockedLabel: Boolean = false,
        isCompactIconOnly: Boolean = false
    ) {
        attachedPills.removeAll { it.pillRef.get() == null || it.pillRef.get() === pill }
        val entry = AttachedPill(
            pillRef = WeakReference(pill),
            targetId = targetId,
            showUnlockedLabel = showUnlockedLabel,
            isCompactIconOnly = isCompactIconOnly
        )
        attachedPills.add(entry)
        pill.isVisible = true
        bindPillState(pill, entry)

        val requestKey = requestKeyFor(targetId)
        if (registeredListenerKeys.add(requestKey)) {
            fragmentManager.setFragmentResultListener(requestKey, lifecycleOwner) { _, bundle ->
                val resultTarget = bundle.getString(GuardianOptionLockPickerBottomSheet.RESULT_KEY_TARGET_ID)
                    .orEmpty()
                    .ifBlank { return@setFragmentResultListener }
                val modeWire = bundle.getString(GuardianOptionLockPickerBottomSheet.RESULT_KEY_MODE_WIRE)
                val parsedMode = GuardianTargetLockMode.fromWireValue(modeWire)
                onModeSelected(resultTarget, parsedMode)
                refreshAllAttachedPills()
            }
        }

        pill.isClickable = true
        pill.isFocusable = true
        pill.setOnClickListener {
            if (activity.isFinishing || activity.isDestroyed) return@setOnClickListener
            val currentMode = currentModeProvider(targetId)
            fragmentManager.showSafely("${GuardianOptionLockPickerBottomSheet.TAG}_$targetId") {
                GuardianOptionLockPickerBottomSheet.newInstance(
                    targetId = targetId,
                    title = title,
                    currentModeWire = currentMode?.wireValue,
                    requestKey = requestKey
                )
            }
        }
    }

    fun bindToolbarPageLock(
        toolbar: MaterialToolbar,
        pageTargetId: String,
        pageTitle: String
    ): HisnLockPillView {
        val existing = toolbar.findViewWithTag<HisnLockPillView>(SelfControlOptionLockHelper.TAG_TOOLBAR_PILL)
        val pill = existing ?: HisnLockPillView(activity).apply {
            tag = SelfControlOptionLockHelper.TAG_TOOLBAR_PILL
            val lp = Toolbar.LayoutParams(
                Toolbar.LayoutParams.WRAP_CONTENT,
                Toolbar.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                marginEnd = activity.resources.getDimensionPixelSize(R.dimen.hisn_space_xs)
            }
            toolbar.addView(this, lp)
        }
        attachTargetLockPill(
            pill = pill,
            targetId = pageTargetId,
            title = pageTitle,
            showUnlockedLabel = true,
            isCompactIconOnly = false
        )
        return pill
    }

    fun refreshAllAttachedPills() {
        val iterator = attachedPills.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val pill = entry.pillRef.get()
            if (pill == null) {
                iterator.remove()
                continue
            }
            bindPillState(pill, entry)
        }
    }

    private fun bindPillState(pill: HisnLockPillView, entry: AttachedPill) {
        val mode = currentModeProvider(entry.targetId)
        val (badgeState, label, cdOverride) = when (mode) {
            null -> Triple(
                LockBadgeState.UNLOCKED,
                if (entry.showUnlockedLabel) {
                    activity.getString(R.string.guardian_lock_picker_page_unlocked_label)
                } else {
                    null
                },
                null
            )
            GuardianTargetLockMode.APPROVAL_REQUIRED -> Triple(
                LockBadgeState.GUARDIAN_APPROVAL_IDLE,
                null,
                activity.getString(R.string.lock_pill_cd_guardian_manage_approval)
            )
            GuardianTargetLockMode.HARD_LOCKED -> Triple(
                LockBadgeState.GUARDIAN_HARD_LOCKED,
                null,
                activity.getString(R.string.lock_pill_cd_guardian_manage_hard)
            )
        }
        pill.bindState(
            state = badgeState,
            rule = null,
            primaryLabel = label,
            isCompactIconOnly = entry.isCompactIconOnly,
            showUnlockedLabel = entry.showUnlockedLabel,
            animate = true,
            contentDescriptionOverride = cdOverride
        )
    }

    private fun requestKeyFor(targetId: String): String = "$REQUEST_KEY_PREFIX$targetId"

    companion object {
        private const val REQUEST_KEY_PREFIX = "req_guardian_lock_pick_"
    }
}

/**
 * Returns a copy of this `guardianLockedTargets` map with [targetId] set to [mode],
 * or removed when [mode] is `null` (Unlocked).
 */
fun Map<String, String>.withGuardianLockMode(
    targetId: String,
    mode: GuardianTargetLockMode?
): Map<String, String> {
    val cleanTarget = targetId.trim()
    if (cleanTarget.isEmpty()) return this
    return if (mode == null) {
        this - cleanTarget
    } else {
        this + (cleanTarget to mode.wireValue)
    }
}
