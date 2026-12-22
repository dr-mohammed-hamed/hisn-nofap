package com.drmohammed.antiporn.ui.notification

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.ItemInAppNotificationBinding
import com.drmohammed.antiporn.databinding.ItemNotificationSectionHeaderBinding
import com.drmohammed.antiporn.notification.model.InAppNotification
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.google.android.material.color.MaterialColors

class NotificationAdapter(
    private val onNotificationClick: (InAppNotification) -> Unit
) : ListAdapter<NotificationFeedItem, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is NotificationFeedItem.SectionHeader -> VIEW_TYPE_HEADER
            is NotificationFeedItem.Entry -> VIEW_TYPE_ITEM
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_HEADER) {
            SectionHeaderViewHolder(
                ItemNotificationSectionHeaderBinding.inflate(inflater, parent, false)
            )
        } else {
            NotificationViewHolder(
                ItemInAppNotificationBinding.inflate(inflater, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is NotificationFeedItem.SectionHeader -> (holder as SectionHeaderViewHolder).bind(item)
            is NotificationFeedItem.Entry -> (holder as NotificationViewHolder).bind(item.notification)
        }
    }

    fun getNotificationAt(position: Int): InAppNotification? {
        if (position !in 0 until itemCount) return null
        return (getItem(position) as? NotificationFeedItem.Entry)?.notification
    }

    inner class SectionHeaderViewHolder(
        private val binding: ItemNotificationSectionHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(header: NotificationFeedItem.SectionHeader) {
            val resId = when (header.bucket) {
                NotificationTimeBucket.TODAY -> R.string.notif_section_today
                NotificationTimeBucket.YESTERDAY -> R.string.notif_section_yesterday
                NotificationTimeBucket.EARLIER -> R.string.notif_section_earlier
            }
            binding.tvSectionHeader.setText(resId)
        }
    }

    inner class NotificationViewHolder(
        private val binding: ItemInAppNotificationBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: InAppNotification) {
            val context = binding.root.context

            binding.tvNotificationTitle.text = item.title
            binding.tvNotificationTitle.setTypeface(
                null,
                if (item.isRead) Typeface.NORMAL else Typeface.BOLD
            )
            binding.tvNotificationMessage.text = item.message

            val now = TrustedTimeProvider.currentTimeMillis(context)
            val relativeTime = DateUtils.getRelativeTimeSpanString(
                item.timestamp,
                now,
                DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE
            )
            val categoryLabel = context.getString(resolveCategoryLabelRes(item.category))
            binding.tvNotificationMeta.text = context.getString(R.string.notif_meta_format, categoryLabel, relativeTime)

            val colorPrimary = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
            val colorSurfaceContainerLow = MaterialColors.getColor(
                binding.root,
                com.google.android.material.R.attr.colorSurfaceContainerLow
            )
            val colorSurfaceContainerHigh = MaterialColors.getColor(
                binding.root,
                com.google.android.material.R.attr.colorSurfaceContainerHigh
            )
            val statusRed = ContextCompat.getColor(context, R.color.status_red)
            val statusRedBg = ContextCompat.getColor(context, R.color.status_red_bg)
            val statusOrange = ContextCompat.getColor(context, R.color.status_orange)
            val statusOrangeBg = ContextCompat.getColor(context, R.color.status_orange_bg)
            val statusGreen = ContextCompat.getColor(context, R.color.status_green)
            val statusGreenBg = ContextCompat.getColor(context, R.color.status_green_bg)

            val iconRes: Int
            val iconTint: Int
            val circleTint: Int
            val unreadBarColor: Int

            when {
                item.importance >= 3 -> {
                    iconRes = if (item.category == NotificationCategory.GUARDIAN) {
                        R.drawable.ic_shield_device_owner
                    } else {
                        R.drawable.ic_warning_24
                    }
                    iconTint = statusRed
                    circleTint = statusRedBg
                    unreadBarColor = statusRed
                }
                item.category == NotificationCategory.APPROVALS &&
                    item.actionType == NotificationActionType.LAUNCH_APP -> {
                    iconRes = R.drawable.ic_check_small
                    iconTint = statusGreen
                    circleTint = statusGreenBg
                    unreadBarColor = colorPrimary
                }
                item.category == NotificationCategory.APPROVALS -> {
                    iconRes = R.drawable.ic_shield_freeze
                    iconTint = statusOrange
                    circleTint = statusOrangeBg
                    unreadBarColor = colorPrimary
                }
                else -> {
                    iconRes = resolveDefaultCategoryIcon(item.category)
                    iconTint = colorPrimary
                    circleTint = colorSurfaceContainerHigh
                    unreadBarColor = colorPrimary
                }
            }

            binding.ivCategoryIcon.setImageResource(iconRes)
            binding.ivCategoryIcon.imageTintList = ColorStateList.valueOf(iconTint)

            val circleDrawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(circleTint)
            }
            binding.layoutIconContainer.background = circleDrawable

            binding.viewUnreadBar.visibility = if (item.isRead) View.GONE else View.VISIBLE
            binding.viewUnreadBar.setBackgroundColor(unreadBarColor)

            if (item.isRead) {
                binding.rowNotification.setBackgroundColor(Color.TRANSPARENT)
            } else {
                val unreadSurface = if (item.importance >= 3) {
                    ColorUtils.setAlphaComponent(statusRedBg, 100)
                } else {
                    colorSurfaceContainerLow
                }
                binding.rowNotification.setBackgroundColor(unreadSurface)
            }

            binding.ivActionChevron.visibility =
                if (item.actionType != NotificationActionType.NONE) View.VISIBLE else View.GONE

            binding.rowNotification.setOnClickListener {
                onNotificationClick(item)
            }
        }
    }

    private fun resolveDefaultCategoryIcon(category: NotificationCategory): Int {
        return when (category) {
            NotificationCategory.APPROVALS -> R.drawable.ic_shield_freeze
            NotificationCategory.GUARDIAN -> R.drawable.ic_shield_device_owner
            NotificationCategory.CURFEW -> R.drawable.ic_shield_curfew
            NotificationCategory.SHIELDS -> R.drawable.ic_shield_dns
            NotificationCategory.AI -> R.drawable.ic_ai_shield
            NotificationCategory.OTA -> R.drawable.ic_system_update
            NotificationCategory.ANNOUNCEMENTS -> R.drawable.ic_notification_bell
            NotificationCategory.SYSTEM -> R.drawable.ic_warning_amber
        }
    }

    private fun resolveCategoryLabelRes(category: NotificationCategory): Int {
        return when (category) {
            NotificationCategory.ANNOUNCEMENTS -> R.string.filter_announcements
            NotificationCategory.APPROVALS -> R.string.filter_approvals
            NotificationCategory.GUARDIAN -> R.string.filter_guardian
            NotificationCategory.CURFEW -> R.string.filter_curfew
            NotificationCategory.SHIELDS -> R.string.filter_shields
            NotificationCategory.AI -> R.string.filter_ai
            NotificationCategory.OTA -> R.string.filter_ota
            NotificationCategory.SYSTEM -> R.string.filter_system
        }
    }

    companion object {
        const val VIEW_TYPE_HEADER = 0
        const val VIEW_TYPE_ITEM = 1

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<NotificationFeedItem>() {
            override fun areItemsTheSame(
                oldItem: NotificationFeedItem,
                newItem: NotificationFeedItem
            ): Boolean {
                return when {
                    oldItem is NotificationFeedItem.SectionHeader &&
                        newItem is NotificationFeedItem.SectionHeader -> oldItem.bucket == newItem.bucket
                    oldItem is NotificationFeedItem.Entry &&
                        newItem is NotificationFeedItem.Entry -> oldItem.notification.id == newItem.notification.id
                    else -> false
                }
            }

            override fun areContentsTheSame(
                oldItem: NotificationFeedItem,
                newItem: NotificationFeedItem
            ): Boolean = oldItem == newItem
        }
    }
}
