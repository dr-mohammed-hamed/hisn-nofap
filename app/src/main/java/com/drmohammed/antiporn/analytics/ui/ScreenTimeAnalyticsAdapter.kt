package com.drmohammed.antiporn.analytics.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.model.AppUsageItem
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.databinding.ItemAnalyticsAppUsageBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver

internal class ScreenTimeAnalyticsAdapter(
    private val onAppClicked: (AppUsageItem) -> Unit
) : ListAdapter<ScreenTimeAnalyticsAdapter.AnalyticsRow, ScreenTimeAnalyticsAdapter.AppUsageHolder>(DIFF_CALLBACK) {

    internal data class AnalyticsRow(
        val item: AppUsageItem,
        val progressPercent: Int
    )

    @JvmName("submitAppUsageList")
    fun submitList(newItems: List<AppUsageItem>) {
        val topAppMillis = maxOf(1L, newItems.maxOfOrNull { it.usedMillis } ?: 1L)
        val rows = newItems.map { item ->
            val progressPercent = if (item.usedMillis > 0L) {
                ((item.usedMillis.toFloat() / topAppMillis.toFloat()) * 100f).toInt().coerceIn(2, 100)
            } else {
                0
            }
            AnalyticsRow(item = item, progressPercent = progressPercent)
        }
        super.submitList(rows)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppUsageHolder {
        val binding = ItemAnalyticsAppUsageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return AppUsageHolder(binding)
    }

    override fun onBindViewHolder(holder: AppUsageHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_PROGRESS_ONLY }) {
            holder.binding.progressAnalyticsApp.setProgressCompat(getItem(position).progressPercent, true)
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: AppUsageHolder, position: Int) {
        val row = getItem(position)
        val item = row.item
        val b = holder.binding
        val ctx = b.root.context

        b.tvAnalyticsAppName.text = item.appLabel
        AppIconResolver.loadIcon(
            imageView = b.ivAnalyticsAppIcon,
            packageName = item.packageName,
            appName = item.appLabel,
            isLocalMode = true
        )

        val durationText = formatDuration(ctx, item.usedMillis)
        b.tvAnalyticsAppUsage.text = if (item.launchCount > 0) {
            ctx.getString(R.string.analytics_app_usage_with_launches, durationText, item.launchCount)
        } else {
            durationText
        }

        b.progressAnalyticsApp.setProgressCompat(row.progressPercent, true)

        val badges = buildList {
            item.dailyLimitMinutes?.let { add(ctx.getString(R.string.analytics_badge_limit, it)) }
            if (item.hasActiveSchedule) add(ctx.getString(R.string.analytics_badge_scheduled))
            if (item.hasPageShield) add(ctx.getString(R.string.analytics_badge_page_shield))
        }
        if (badges.isEmpty()) {
            b.tvAnalyticsAppBadges.visibility = View.GONE
        } else {
            b.tvAnalyticsAppBadges.visibility = View.VISIBLE
            b.tvAnalyticsAppBadges.text = badges.joinToString(" • ")
        }

        b.root.setOnClickListener { onAppClicked(item) }
    }

    override fun onViewRecycled(holder: AppUsageHolder) {
        AppIconResolver.cancelLoad(holder.binding.ivAnalyticsAppIcon)
        super.onViewRecycled(holder)
    }

    class AppUsageHolder(val binding: ItemAnalyticsAppUsageBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val PAYLOAD_PROGRESS_ONLY = "payload_progress_only"

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<AnalyticsRow>() {
            override fun areItemsTheSame(oldItem: AnalyticsRow, newItem: AnalyticsRow): Boolean =
                oldItem.item.packageName == newItem.item.packageName

            override fun areContentsTheSame(oldItem: AnalyticsRow, newItem: AnalyticsRow): Boolean =
                oldItem == newItem

            override fun getChangePayload(oldItem: AnalyticsRow, newItem: AnalyticsRow): Any? =
                if (oldItem.item == newItem.item && oldItem.progressPercent != newItem.progressPercent) {
                    PAYLOAD_PROGRESS_ONLY
                } else {
                    null
                }
        }

        fun formatDuration(context: Context, millis: Long): String {
            val totalMinutes = (millis / 60_000L).toInt().coerceAtLeast(0)
            val hours = totalMinutes / 60
            val mins = totalMinutes % 60
            val raw = when {
                hours > 0 && mins > 0 -> context.getString(R.string.analytics_duration_hm, hours, mins)
                hours > 0 -> context.getString(R.string.analytics_duration_h, hours)
                else -> context.getString(R.string.analytics_duration_m, mins)
            }
            return HisnNumberFormatter.localizeDigits(context, raw)
        }
    }
}
