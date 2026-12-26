package com.drmohammed.antiporn.ui.accountability

import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.google.android.material.color.MaterialColors

/**
 * View binder responsible for rendering the live sync & delivery badge
 * indicating whether the guardian's policies have been acknowledged and applied
 * on the ward's device, or whether the device is pending/offline.
 */
class GuardianLiveSyncViewBinder(
    private val activity: AppCompatActivity,
    private val layoutLiveSyncBadge: LinearLayout,
    private val ivLiveSyncIcon: ImageView,
    private val tvLiveSyncText: TextView
) {
    fun updateLiveSyncBadge(
        version: Long,
        acknowledgedVersion: Long,
        lastAcknowledgedAt: Long,
        lastHeartbeat: Long,
        isGuardianOffline: Boolean = false,
        hasPendingWrites: Boolean = false,
        lastServerSyncWallMs: Long = 0L
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        layoutLiveSyncBadge.visibility = View.VISIBLE
        val pStart = layoutLiveSyncBadge.paddingStart
        val pTop = layoutLiveSyncBadge.paddingTop
        val pEnd = layoutLiveSyncBadge.paddingEnd
        val pBottom = layoutLiveSyncBadge.paddingBottom
        val cautionColor = MaterialColors.getColor(
            activity,
            R.attr.colorCaution,
            ContextCompat.getColor(activity, R.color.status_orange)
        )
        when {
            hasPendingWrites -> {
                layoutLiveSyncBadge.setBackgroundResource(R.drawable.bg_shield_status_badge_amber)
                layoutLiveSyncBadge.setPaddingRelative(pStart, pTop, pEnd, pBottom)
                ivLiveSyncIcon.setImageResource(R.drawable.ic_warning_amber)
                ivLiveSyncIcon.imageTintList = ColorStateList.valueOf(cautionColor)
                tvLiveSyncText.setTextColor(cautionColor)
                tvLiveSyncText.text = activity.getString(R.string.guardian_sync_pending_writes)
            }
            isGuardianOffline -> {
                layoutLiveSyncBadge.setBackgroundResource(R.drawable.bg_shield_status_badge_amber)
                layoutLiveSyncBadge.setPaddingRelative(pStart, pTop, pEnd, pBottom)
                ivLiveSyncIcon.setImageResource(R.drawable.ic_warning_amber)
                ivLiveSyncIcon.imageTintList = ColorStateList.valueOf(cautionColor)
                tvLiveSyncText.setTextColor(cautionColor)
                val now = TrustedTimeProvider.currentTimeMillis(activity)
                val refTs = if (lastServerSyncWallMs > 0L) lastServerSyncWallMs else lastAcknowledgedAt
                val minutesAgo = if (refTs > 0L && now > refTs) (now - refTs) / 60000L else 0L
                tvLiveSyncText.text = if (minutesAgo >= 1L) {
                    activity.getString(R.string.guardian_sync_last_received_minutes, minutesAgo)
                } else {
                    activity.getString(R.string.guardian_sync_last_received)
                }
            }
            acknowledgedVersion >= version && version > 0 -> {
                layoutLiveSyncBadge.setBackgroundResource(R.drawable.bg_shield_status_badge)
                layoutLiveSyncBadge.setPaddingRelative(pStart, pTop, pEnd, pBottom)
                ivLiveSyncIcon.setImageResource(R.drawable.ic_verified)
                val successColor = MaterialColors.getColor(
                    activity,
                    R.attr.colorSuccess,
                    ContextCompat.getColor(activity, R.color.status_green)
                )
                ivLiveSyncIcon.imageTintList = ColorStateList.valueOf(successColor)
                tvLiveSyncText.setTextColor(successColor)
                tvLiveSyncText.text = activity.getString(R.string.guardian_sync_applied)
            }
            else -> {
                layoutLiveSyncBadge.setBackgroundResource(R.drawable.bg_shield_status_badge_amber)
                layoutLiveSyncBadge.setPaddingRelative(pStart, pTop, pEnd, pBottom)
                ivLiveSyncIcon.setImageResource(R.drawable.ic_warning_amber)
                ivLiveSyncIcon.imageTintList = ColorStateList.valueOf(cautionColor)
                tvLiveSyncText.setTextColor(cautionColor)
                val now = TrustedTimeProvider.currentTimeMillis(activity)
                val offlineMinutes = if (lastHeartbeat > 0L && now > lastHeartbeat) (now - lastHeartbeat) / 60000L else 0L
                if (offlineMinutes >= 15L) {
                    tvLiveSyncText.text = activity.getString(R.string.guardian_sync_offline_minutes, offlineMinutes)
                } else {
                    tvLiveSyncText.text = activity.getString(R.string.guardian_sync_pending)
                }
            }
        }
    }
}
