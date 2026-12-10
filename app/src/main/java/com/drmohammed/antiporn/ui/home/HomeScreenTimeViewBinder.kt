package com.drmohammed.antiporn.ui.home

import android.content.Intent
import android.os.SystemClock
import android.view.View
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsActivity
import com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsAdapter
import com.drmohammed.antiporn.databinding.FragmentHomeBinding

data class HomeScreenTimeUiState(
    val todayTotalMillis: Long = 0L,
    val deltaPercentVsYesterday: Int? = null,
    val todayUnlockCount: Int = 0,
    val isLoaded: Boolean = false
)

internal class HomeScreenTimeViewBinder(
    private val bindingProvider: () -> FragmentHomeBinding?
) {
    private var lastCardClickMs = 0L

    fun setupClickListener() {
        val b = bindingProvider() ?: return
        b.cardHomeScreenTime?.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastCardClickMs < 500L) return@setOnClickListener
            lastCardClickMs = now
            val ctx = b.root.context
            ctx.startActivity(Intent(ctx, ScreenTimeAnalyticsActivity::class.java))
        }
    }

    fun render(state: HomeScreenTimeUiState) {
        val b = bindingProvider() ?: return
        val ctx = b.root.context
        b.tvHomeScreenTimeValue?.text = ScreenTimeAnalyticsAdapter.formatDuration(ctx, state.todayTotalMillis)
        b.tvHomeUnlockCount?.text = ctx.getString(R.string.analytics_unlocks_chip, state.todayUnlockCount)

        val delta = state.deltaPercentVsYesterday
        if (delta == null) {
            b.tvHomeScreenTimeDelta?.visibility = View.GONE
        } else {
            b.tvHomeScreenTimeDelta?.visibility = View.VISIBLE
            val isLower = delta <= 0
            b.tvHomeScreenTimeDelta?.text = if (isLower) {
                ctx.getString(R.string.analytics_delta_down, kotlin.math.abs(delta))
            } else {
                ctx.getString(R.string.analytics_delta_up, delta)
            }
            b.tvHomeScreenTimeDelta?.setTextColor(
                ContextCompat.getColor(ctx, if (isLower) R.color.status_green else R.color.status_orange)
            )
        }

        val pct = ((state.todayTotalMillis.toFloat() / (8f * 60f * 60_000f)) * 100f).toInt().coerceIn(0, 100)
        b.progressHomeScreenTime?.setProgressCompat(pct, true)
    }
}
