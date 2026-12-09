package com.drmohammed.antiporn.ui.accountability

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ActiveFreezeReason
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.databinding.ItemRemoteAppCardBinding

/**
 * DiffUtil-backed adapter rendering compact summary cards for managed applications.
 * Tapping any row opens [AppControlBottomSheet] for full per-app controls.
 */
internal class RemoteAppsAdapter(
    private val isLocalMode: Boolean,
    private val onAppClicked: (ManagedAppOverview) -> Unit
) : ListAdapter<ManagedAppOverview, RemoteAppsAdapter.AppViewHolder>(DiffCallback) {

    class AppViewHolder(val binding: ItemRemoteAppCardBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemRemoteAppCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AppViewHolder(binding)
    }

    override fun onViewRecycled(holder: AppViewHolder) {
        super.onViewRecycled(holder)
        AppIconResolver.cancelLoad(holder.binding.ivAppIcon)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        val item = getItem(position)
        val b = holder.binding
        val ctx = b.root.context

        b.tvAppName.text = item.appName
        b.tvPackageName.text = item.packageName
        b.tvHighRiskBadge.visibility = if (item.isHighRisk) View.VISIBLE else View.GONE

        AppIconResolver.loadIcon(
            imageView = b.ivAppIcon,
            packageName = item.packageName,
            appName = item.appName,
            isLocalMode = isLocalMode
        )

        val freezeText = if (item.isFrozenNow) {
            AppOverviewFormatter.formatFreezeReason(ctx, item.activeFreezeReason)
        } else null

        if (freezeText != null) {
            b.tvFreezeStatusBadge.visibility = View.VISIBLE
            b.tvFreezeStatusBadge.text = freezeText
            val isRed = item.isFrozen247 || item.activeFreezeReason == ActiveFreezeReason.BLACKLIST_247 ||
                item.activeFreezeReason == ActiveFreezeReason.APP_TIMER ||
                item.activeFreezeReason == ActiveFreezeReason.APP_SCHEDULE
            b.tvFreezeStatusBadge.setBackgroundResource(
                if (isRed) R.drawable.bg_shield_status_badge_red else R.drawable.bg_app_badge_amber
            )
            b.tvFreezeStatusBadge.setTextColor(
                ContextCompat.getColor(ctx, if (isRed) R.color.status_red else R.color.shield_amber_calm)
            )
        } else {
            b.tvFreezeStatusBadge.visibility = View.GONE
        }

        val timerBadge = AppOverviewFormatter.formatCompactTimerBadge(ctx, item)
        if (timerBadge != null) {
            b.tvTimerStatusBadge.visibility = View.VISIBLE
            b.tvTimerStatusBadge.text = timerBadge
            val isLowOrExhausted = item.isDailyTimerExhausted ||
                (item.dailyRemainingSeconds != null && item.dailyRemainingSeconds <= 300)
            b.tvTimerStatusBadge.setBackgroundResource(
                when {
                    item.isDailyTimerExhausted -> R.drawable.bg_shield_status_badge_red
                    isLowOrExhausted -> R.drawable.bg_app_badge_amber
                    else -> R.drawable.bg_app_badge_green
                }
            )
            b.tvTimerStatusBadge.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        item.isDailyTimerExhausted -> R.color.status_red
                        isLowOrExhausted -> R.color.shield_amber_calm
                        else -> R.color.status_green
                    }
                )
            )
        } else {
            b.tvTimerStatusBadge.visibility = View.GONE
        }

        val shieldsBadge = AppOverviewFormatter.formatCompactShieldsBadge(ctx, item)
        if (shieldsBadge != null) {
            b.tvShieldsBadge.visibility = View.VISIBLE
            b.tvShieldsBadge.text = shieldsBadge
        } else {
            b.tvShieldsBadge.visibility = View.GONE
        }

        val hasStatusBadges = freezeText != null || timerBadge != null || shieldsBadge != null
        val anyBadges = item.isHighRisk || hasStatusBadges
        b.layoutStatusBadges.visibility = if (anyBadges) View.VISIBLE else View.GONE
        b.tvCardHint.visibility = if (hasStatusBadges) View.GONE else View.VISIBLE

        b.cardApp.setOnClickListener { onAppClicked(item) }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ManagedAppOverview>() {
        override fun areItemsTheSame(oldItem: ManagedAppOverview, newItem: ManagedAppOverview): Boolean =
            oldItem.packageName == newItem.packageName

        override fun areContentsTheSame(oldItem: ManagedAppOverview, newItem: ManagedAppOverview): Boolean =
            oldItem == newItem
    }
}
