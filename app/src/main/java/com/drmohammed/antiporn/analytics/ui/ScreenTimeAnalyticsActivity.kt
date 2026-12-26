package com.drmohammed.antiporn.analytics.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.model.ScreenTimeDashboardData
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.databinding.ActivityScreenTimeAnalyticsBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

class ScreenTimeAnalyticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityScreenTimeAnalyticsBinding
    private val viewModel: ScreenTimeAnalyticsViewModel by viewModel()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var adapter: ScreenTimeAnalyticsAdapter
    private var excludedAppsDialog: AlertDialog? = null
    private var lastUnlockClickElapsedMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityScreenTimeAnalyticsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val root = binding.layoutRootScreenTimeAnalytics
        val baseL = root.paddingLeft
        val baseT = root.paddingTop
        val baseR = root.paddingRight
        val baseB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(baseL + sys.left, baseT + sys.top, baseR + sys.right, baseB + sys.bottom)
            insets
        }

        binding.toolbarScreenTime.setNavigationOnClickListener { finish() }
        adapter = ScreenTimeAnalyticsAdapter { item ->
            runWithAppManagerPermission(TAG_QR_OPEN_APP_MGR, item.packageName)
        }
        binding.rvAnalyticsApps.layoutManager = LinearLayoutManager(this)
        binding.rvAnalyticsApps.adapter = adapter

        binding.chartWeeklyUsage.onDaySelected = { idx -> viewModel.selectDay(idx) }

        binding.btnGrantUsageAccess.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        }
        binding.btnOpenAppGroups.setOnClickListener {
            runWithAppManagerPermission(TAG_QR_OPEN_GROUPS, null)
        }
        binding.btnExcludedApps.setOnClickListener {
            runWithAppManagerPermission(TAG_QR_EXCLUDED_APPS, null)
        }

        reattachPendingUnlocks(savedInstanceState)
        observeUiState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        listOf(TAG_QR_OPEN_APP_MGR, TAG_QR_OPEN_GROUPS, TAG_QR_EXCLUDED_APPS).forEach { tag ->
            selfControlGuard.exportPendingFlow(tag)?.let {
                outState.putBundle("$KEY_PENDING_GUARD_PREFIX$tag", it)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        selfControlGuard.revokeVerifiedAccess()
        viewModel.refresh()
    }

    override fun onDestroy() {
        excludedAppsDialog?.dismiss()
        excludedAppsDialog = null
        binding.rvAnalyticsApps.adapter = null
        super.onDestroy()
    }

    private fun reattachPendingUnlocks(savedInstanceState: Bundle?) {
        listOf(TAG_QR_OPEN_APP_MGR, TAG_QR_OPEN_GROUPS, TAG_QR_EXCLUDED_APPS).forEach { tag ->
            selfControlGuard.reattachPendingUnlock(
                activity = this,
                fragmentManager = supportFragmentManager,
                lifecycleOwner = this,
                requestKey = tag,
                savedPendingBundle = savedInstanceState?.getBundle("$KEY_PENDING_GUARD_PREFIX$tag")
            ) { result ->
                dispatchAppManagerAction(tag, result)
            }
        }
    }

    private fun runWithAppManagerPermission(qrTag: String, focusPkg: String?) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastUnlockClickElapsedMs < 500L) return
        lastUnlockClickElapsedMs = now

        val isGroups = qrTag == TAG_QR_OPEN_GROUPS
        val section = if (isGroups) SelfControlSection.APP_GROUPS else SelfControlSection.APP_MANAGER
        if (!SelfControlAccessGateRegistry.isSectionPermitted(this, section)) {
            Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }
        val targetId = if (isGroups) {
            LockTargetIds.PAGE_APP_GROUPS
        } else {
            LockTargetIds.PAGE_APP_MANAGER
        }
        selfControlGuard.requireUnlockForTarget(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            requestKey = qrTag,
            targetId = targetId,
            section = section,
            payload = focusPkg
        ) { result ->
            dispatchAppManagerAction(qrTag, result)
        }
    }

    private fun dispatchAppManagerAction(tag: String, result: SelfControlGuard.UnlockResult) {
        if (!result.granted || isFinishing || isDestroyed) return
        when (tag) {
            TAG_QR_OPEN_GROUPS -> startActivity(Intent(this, AppGroupsActivity::class.java))
            TAG_QR_EXCLUDED_APPS -> {
                selfControlGuard.revokeVerifiedAccess()
                showExcludedAppsDialog()
            }
            TAG_QR_OPEN_APP_MGR -> startActivity(
                Intent(this, RemoteAppManagerActivity::class.java)
                    .putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
                    .apply {
                        result.payload?.let { putExtra(RemoteAppManagerActivity.EXTRA_FOCUS_PACKAGE, it) }
                    }
            )
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val data = state.dashboard ?: return@collect
                    renderDashboard(data, state.selectedDayIndex)
                }
            }
        }
    }

    private fun renderDashboard(data: ScreenTimeDashboardData, selectedIndex: Int) {
        val hasPerm = data.hasUsageStatsPermission
        binding.cardUsagePermissionBanner.isVisible = !hasPerm
        binding.cardHeroRing.isVisible = hasPerm
        binding.cardWeeklyChart.isVisible = hasPerm
        binding.btnExcludedApps.isVisible = hasPerm
        (binding.btnOpenAppGroups.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val desiredEnd = if (hasPerm) (6 * resources.displayMetrics.density).toInt() else 0
            if (lp.marginEnd != desiredEnd) {
                lp.marginEnd = desiredEnd
                binding.btnOpenAppGroups.layoutParams = lp
            }
        }
        binding.tvTopAppsHeader.isVisible = hasPerm
        binding.rvAnalyticsApps.isVisible = hasPerm && data.topApps.isNotEmpty()
        binding.tvAnalyticsEmpty.isVisible = hasPerm && data.topApps.isEmpty()
        if (!hasPerm) return

        val selectedPoint = data.weeklyPoints.getOrNull(selectedIndex)
        val displayMs = selectedPoint?.totalMillis ?: data.todayTotalMillis
        val displayUnlocks = selectedPoint?.unlockCount ?: data.todayUnlockCount
        val subtitle = selectedPoint?.dayShortLabel ?: getString(R.string.analytics_today_label)

        // Normalize ring against an 8-hour (480 min) ceiling so visual arc scales meaningfully
        val targetProgress = (displayMs.toFloat() / RING_FULL_SCALE_MS.toFloat()).coerceIn(0f, 1f)
        binding.ringScreenTime.setProgressAnimated(
            targetProgress = targetProgress,
            formattedTime = ScreenTimeAnalyticsAdapter.formatDuration(this, displayMs),
            subtitle = subtitle
        )

        binding.chipUnlocksToday.text = HisnNumberFormatter.localizeDigits(
            this,
            getString(R.string.analytics_unlocks_chip, displayUnlocks)
        )

        val isTodaySelected = selectedIndex == data.weeklyPoints.lastIndex
        val delta = if (isTodaySelected) data.deltaPercentVsYesterday else null
        if (delta == null) {
            binding.chipDeltaYesterday.visibility = View.GONE
        } else {
            binding.chipDeltaYesterday.visibility = View.VISIBLE
            val isLower = delta <= 0
            val deltaText = if (isLower) {
                getString(R.string.analytics_delta_down, kotlin.math.abs(delta.toLong()))
            } else {
                getString(R.string.analytics_delta_up, delta)
            }
            binding.chipDeltaYesterday.text = HisnNumberFormatter.localizeDigits(this, deltaText)
            val color = ContextCompat.getColor(this, if (isLower) R.color.status_green else R.color.status_orange)
            binding.chipDeltaYesterday.setTextColor(color)
            binding.chipDeltaYesterday.chipStrokeColor = ColorStateList.valueOf(color)
        }

        val avgFormatted = ScreenTimeAnalyticsAdapter.formatDuration(this, data.weeklyAverageMillis)
        binding.chartWeeklyUsage.setData(
            points = data.weeklyPoints,
            selectedIndex = selectedIndex,
            weeklyAverageMillis = data.weeklyAverageMillis,
            avgLabel = HisnNumberFormatter.localizeDigits(
                this,
                getString(R.string.analytics_avg_label, avgFormatted)
            )
        )

        binding.tvAnalyticsEmpty.visibility = if (data.topApps.isEmpty()) View.VISIBLE else View.GONE
        adapter.submitList(data.topApps)
    }

    private fun showExcludedAppsDialog() {
        if (isFinishing || isDestroyed) return
        val apps = viewModel.uiState.value.installedApps
        if (apps.isEmpty()) {
            Toast.makeText(this, R.string.analytics_excluded_apps_loading, Toast.LENGTH_SHORT).show()
            return
        }
        val excluded = viewModel.uiState.value.excludedPackages.toMutableSet()
        val labels = apps.map { it.appLabel }.toTypedArray()
        val checked = BooleanArray(apps.size) { i -> apps[i].packageName in excluded }

        excludedAppsDialog?.dismiss()
        excludedAppsDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.analytics_btn_excluded_apps)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val pkg = apps[which].packageName
                if (isChecked) excluded.add(pkg) else excluded.remove(pkg)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                viewModel.saveExcludedPackages(excluded)
            }
            .show()
    }

    companion object {
        private const val KEY_PENDING_GUARD_PREFIX = "pending_guard_"
        private const val RING_FULL_SCALE_MS = 8L * 60L * 60_000L
        private const val TAG_QR_OPEN_GROUPS = "analytics_qr_open_groups"
        private const val TAG_QR_OPEN_APP_MGR = "analytics_qr_open_app_mgr"
        private const val TAG_QR_EXCLUDED_APPS = "analytics_qr_excluded_apps"
    }
}
