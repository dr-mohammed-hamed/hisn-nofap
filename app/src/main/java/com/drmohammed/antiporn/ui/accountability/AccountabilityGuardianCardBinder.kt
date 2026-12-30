package com.drmohammed.antiporn.ui.accountability

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.databinding.ItemAccountabilityGuardianCardBinding
import com.google.android.material.button.MaterialButton
import java.util.Locale

internal class AccountabilityGuardianCardBinder(
    private val layoutInflater: LayoutInflater,
    private val onPlusBadgeClick: (String) -> Unit,
    private val onInitiateBreakout: () -> Unit,
    private val onCancelBreakout: (View) -> Unit,
    private val onCompleteBreakout: (View) -> Unit
) {
    private var breakoutCountdownTextView: TextView? = null
    private var breakoutCompleteBtn: MaterialButton? = null
    private var lastRenderedGuardians: List<PartnerEntity> = emptyList()
    private var lastRenderedGuardianPlusBadge = false
    private var lastBreakoutPendingState: Boolean? = null

    fun bind(
        container: LinearLayout,
        emptyView: TextView,
        guardians: List<PartnerEntity>,
        state: AccountabilityUiState
    ) {
        val resources = container.resources
        val isBreakoutPending =
            state.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_PENDING && state.breakoutUnlockAt != null
        val unchanged = lastRenderedGuardians == guardians &&
            lastRenderedGuardianPlusBadge == state.isGuardianPlusBadgeVisible

        if (unchanged && lastBreakoutPendingState == isBreakoutPending && breakoutCountdownTextView != null && isBreakoutPending) {
            breakoutCountdownTextView?.text =
                resources.getString(R.string.breakout_pending_time_remaining, formatHms(state.breakoutRemainingMs))
            breakoutCompleteBtn?.isVisible = state.breakoutRemainingMs <= 0L
            return
        }
        if (unchanged && lastBreakoutPendingState == isBreakoutPending && !isBreakoutPending && container.childCount > 0) {
            return
        }

        lastRenderedGuardians = guardians
        lastRenderedGuardianPlusBadge = state.isGuardianPlusBadgeVisible
        lastBreakoutPendingState = isBreakoutPending
        breakoutCountdownTextView = null
        breakoutCompleteBtn = null

        container.removeAllViews()
        if (guardians.isEmpty()) {
            container.addView(emptyView)
            return
        }
        for (guardian in guardians) {
            container.addView(createGuardianCard(container, guardian, state, isBreakoutPending))
        }
    }

    private fun createGuardianCard(
        container: ViewGroup,
        guardian: PartnerEntity,
        state: AccountabilityUiState,
        isBreakoutPending: Boolean
    ): View {
        val item = ItemAccountabilityGuardianCardBinding.inflate(layoutInflater, container, false)
        item.tvGuardianName.text = guardian.displayName
        item.pillGuardianPlusBadge.isVisible = state.isGuardianPlusBadgeVisible
        item.pillGuardianPlusBadge.setOnClickListener { onPlusBadgeClick(guardian.displayName) }
        AccountabilityWardsAdapter.expandPlusBadgeTouchTarget(
            item.pillGuardianPlusBadge,
            state.isGuardianPlusBadgeVisible
        )

        item.layoutBreakoutBox.isVisible = isBreakoutPending
        item.btnInitiateBreakout.isVisible = !isBreakoutPending
        if (isBreakoutPending) {
            item.tvBreakoutCountdown.text = container.resources.getString(
                R.string.breakout_pending_time_remaining,
                formatHms(state.breakoutRemainingMs)
            )
            breakoutCountdownTextView = item.tvBreakoutCountdown
            item.btnCancelBreakout.setOnClickListener { onCancelBreakout(it) }
            item.btnCompleteBreakout.isVisible = state.breakoutRemainingMs <= 0L
            item.btnCompleteBreakout.setOnClickListener { onCompleteBreakout(it) }
            breakoutCompleteBtn = item.btnCompleteBreakout
        } else {
            item.btnInitiateBreakout.setOnClickListener { onInitiateBreakout() }
        }
        return item.root
    }

    fun clear() {
        breakoutCountdownTextView = null
        breakoutCompleteBtn = null
        lastRenderedGuardians = emptyList()
        lastRenderedGuardianPlusBadge = false
        lastBreakoutPendingState = null
    }

    private fun formatHms(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        return String.format(
            Locale.US,
            "%02d:%02d:%02d",
            safeMs / 3_600_000L,
            (safeMs % 3_600_000L) / 60_000L,
            (safeMs % 60_000L) / 1000L
        )
    }
}
