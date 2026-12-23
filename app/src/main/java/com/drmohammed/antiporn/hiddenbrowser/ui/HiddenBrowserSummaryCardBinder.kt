package com.drmohammed.antiporn.hiddenbrowser.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ViewHiddenBrowserSummaryCardBinding
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * Reusable binder for the Hidden Browser Shield summary card embedded in Page Shield and Web Filter screens.
 */
object HiddenBrowserSummaryCardBinder {

    private const val MAX_BINDER_JSON_CHARS = 100_000

    fun bind(
        binding: ViewHiddenBrowserSummaryCardBinding,
        config: HiddenBrowserShieldConfig,
        isLockedByGuardian: Boolean,
        onOpenSettings: () -> Unit
    ) {
        val context = binding.root.context
        val statusView = binding.tvHiddenBrowserSummaryStatus

        when {
            isLockedByGuardian -> {
                statusView.setText(R.string.hidden_browser_summary_status_locked)
                statusView.setBackgroundResource(R.drawable.bg_shield_status_badge_amber)
                statusView.setTextColor(ContextCompat.getColor(context, R.color.status_orange))
                binding.cardHiddenBrowserSummary.alpha = 0.72f
            }
            config.isEffectivelyActive() -> {
                statusView.text = context.getString(
                    R.string.hidden_browser_summary_status_active,
                    config.appRules.size
                )
                statusView.setBackgroundResource(R.drawable.bg_shield_status_badge)
                statusView.setTextColor(ContextCompat.getColor(context, R.color.status_green))
                binding.cardHiddenBrowserSummary.alpha = 1.0f
            }
            else -> {
                statusView.setText(R.string.hidden_browser_summary_status_inactive)
                statusView.setBackgroundResource(R.drawable.bg_shield_status_badge)
                statusView.backgroundTintList = android.content.res.ColorStateList.valueOf(
                    MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
                )
                statusView.setTextColor(
                    MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
                binding.cardHiddenBrowserSummary.alpha = 1.0f
            }
        }

        if (!isLockedByGuardian && config.isEffectivelyActive()) {
            statusView.backgroundTintList = null
        } else if (isLockedByGuardian) {
            statusView.backgroundTintList = null
        }

        binding.cardHiddenBrowserSummary.setOnClickListener {
            if (isLockedByGuardian) {
                Toast.makeText(context, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            onOpenSettings()
        }
    }

    fun createLaunchIntent(
        context: Context,
        isRemote: Boolean,
        wardId: String?,
        policy: DevicePolicyBundle?
    ): Intent {
        return Intent(context, HiddenBrowserShieldSettingsActivity::class.java).apply {
            putExtra(HiddenBrowserShieldSettingsActivity.EXTRA_IS_REMOTE, isRemote)
            if (!wardId.isNullOrBlank()) {
                putExtra(HiddenBrowserShieldSettingsActivity.EXTRA_WARD_ID, wardId)
            }
            if (isRemote && policy != null) {
                putExtra(
                    RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN,
                    RemotePolicyHandoffCache.put(policy)
                )
                val json = policy.toJson()
                if (json.length <= MAX_BINDER_JSON_CHARS) {
                    putExtra(HiddenBrowserShieldSettingsActivity.EXTRA_POLICY_JSON, json)
                }
            }
        }
    }

    fun extractUpdatedPolicy(data: Intent?): DevicePolicyBundle? {
        if (data == null) return null
        val token = data.getStringExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN)
        RemotePolicyHandoffCache.get(token)?.let { return it }
        val json = data.getStringExtra(HiddenBrowserShieldSettingsActivity.EXTRA_UPDATED_POLICY_JSON)
        return if (!json.isNullOrBlank()) DevicePolicyBundle.fromJsonOrNull(json) else null
    }

    fun bindEngineStatus(
        card: MaterialCardView,
        textView: TextView,
        iconView: ImageView,
        state: HiddenBrowserShieldUiState
    ) {
        val context = card.context
        val greenColor = ContextCompat.getColor(context, R.color.status_green)
        val greenBg = ContextCompat.getColor(context, R.color.status_green_bg)
        val amberColor = ContextCompat.getColor(context, R.color.status_orange)
        val amberBg = ContextCompat.getColor(context, R.color.status_orange_bg)
        val onSecondary = MaterialColors.getColor(card, com.google.android.material.R.attr.colorOnSecondaryContainer)
        val secondaryBg = MaterialColors.getColor(card, com.google.android.material.R.attr.colorSecondaryContainer)

        val (textRes, tintColor, bgColor) = if (state.isRemote) {
            when {
                state.wardHasAccessibilityService == true ->
                    Triple(R.string.hidden_browser_engine_status_remote_active, greenColor, greenBg)
                state.wardCanWriteSecureSettings == true ->
                    Triple(R.string.hidden_browser_engine_status_remote_auto_ready, onSecondary, secondaryBg)
                else ->
                    Triple(R.string.hidden_browser_engine_status_remote_needs_manual, amberColor, amberBg)
            }
        } else {
            when {
                state.isAccessibilityActive ->
                    Triple(R.string.hidden_browser_engine_status_active, greenColor, greenBg)
                state.canWriteSecureSettings ->
                    Triple(R.string.hidden_browser_engine_status_auto_ready, onSecondary, secondaryBg)
                else ->
                    Triple(R.string.hidden_browser_engine_status_needs_manual, amberColor, amberBg)
            }
        }
        textView.setText(textRes)
        textView.setTextColor(tintColor)
        iconView.imageTintList = ColorStateList.valueOf(tintColor)
        card.setCardBackgroundColor(bgColor)
        card.strokeColor = tintColor
    }
}
