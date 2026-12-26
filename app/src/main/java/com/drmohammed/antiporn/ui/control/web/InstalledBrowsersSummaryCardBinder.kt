package com.drmohammed.antiporn.ui.control.web

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier
import com.drmohammed.antiporn.core.policy.BrowserComplianceTier
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Renders the Installed Browsers summary card off the main thread to avoid synchronous
 * PackageManager IPC inside [WebFilterSettingsActivity].
 */
internal class InstalledBrowsersSummaryCardBinder(
    private val context: Context,
    private val scope: LifecycleCoroutineScope,
    private val tvSummary: TextView,
    private val btnManage: MaterialButton,
    private val iconsCluster: LinearLayout? = null,
    private val onManageClick: () -> Unit
) {

    private data class BrowserIconPreview(
        val packageName: String,
        val icon: Drawable?,
        val isManaged: Boolean
    )

    private data class SummarySnapshot(
        val managedCount: Int,
        val unmanagedCount: Int,
        val previews: List<BrowserIconPreview>
    )

    private var cachedSnapshot: SummarySnapshot? = null
    private var refreshJob: Job? = null
    private var latestState: WebFilterUiState? = null
    private var pendingRefresh = false
    private var discoveryFailed = false

    init {
        btnManage.setOnClickListener { onManageClick() }
    }

    fun render(state: WebFilterUiState) {
        latestState = state
        if (state.isRemote) {
            pendingRefresh = false
            tvSummary.setText(R.string.installed_browsers_summary_remote)
            tvSummary.setTextColor(MaterialColors.getColor(tvSummary, R.attr.colorSuccess))
            iconsCluster?.isVisible = false
            return
        }
        val snapshot = cachedSnapshot
        if (snapshot != null) {
            bindSnapshot(snapshot, state)
        } else {
            iconsCluster?.isVisible = false
            if (!discoveryFailed) {
                tvSummary.setText(R.string.installed_browsers_summary_loading)
                tvSummary.setTextColor(
                    MaterialColors.getColor(tvSummary, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
                refreshAsync(state)
            }
        }
    }

    fun refreshAsync(state: WebFilterUiState) {
        latestState = state
        if (state.isRemote) {
            pendingRefresh = false
            return
        }
        if (refreshJob?.isActive == true) {
            pendingRefresh = true
            return
        }
        val appContext = context.applicationContext ?: context
        refreshJob = scope.launch {
            while (true) {
                pendingRefresh = false
                val snapshot = withContext(Dispatchers.IO) {
                    try {
                        val discovered = BrowserComplianceClassifier.discoverAll(
                            appContext,
                            includeManifestCheck = true
                        )
                        val managed = discovered.count { it.tier == BrowserComplianceTier.MANAGED_VERIFIED }
                        val unmanaged = discovered.count { it.tier == BrowserComplianceTier.UNMANAGED }
                        val pm = appContext.packageManager
                        val previews = discovered
                            .filter { it.tier == BrowserComplianceTier.MANAGED_VERIFIED || it.tier == BrowserComplianceTier.UNMANAGED }
                            .sortedBy { it.tier != BrowserComplianceTier.UNMANAGED }
                            .take(MAX_PREVIEW_ICONS)
                            .map { browser ->
                                val icon = try {
                                    pm.getApplicationIcon(browser.packageName)
                                } catch (e: Exception) {
                                    Timber.tag(TAG).w(e, "Failed loading icon for %s", browser.packageName)
                                    null
                                }
                                BrowserIconPreview(
                                    packageName = browser.packageName,
                                    icon = icon,
                                    isManaged = browser.tier == BrowserComplianceTier.MANAGED_VERIFIED
                                )
                            }
                        SummarySnapshot(managed, unmanaged, previews)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Failed discovering installed browser counts")
                        null
                    }
                }
                ensureActive()
                val currentState = latestState ?: state
                if (snapshot != null) {
                    discoveryFailed = false
                    cachedSnapshot = snapshot
                    if (!currentState.isRemote) {
                        bindSnapshot(snapshot, currentState)
                    }
                } else {
                    discoveryFailed = true
                }
                if (!pendingRefresh || currentState.isRemote) {
                    pendingRefresh = false
                    break
                }
            }
        }
    }

    private fun bindSnapshot(snapshot: SummarySnapshot, state: WebFilterUiState) {
        if (!state.isRemote && state.isPreviewMode) {
            tvSummary.text = context.getString(
                R.string.installed_browsers_summary_preview,
                snapshot.managedCount,
                snapshot.unmanagedCount
            )
            tvSummary.setTextColor(
                MaterialColors.getColor(tvSummary, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
            bindIconsCluster(snapshot.previews)
            return
        }
        val guardConfig = state.unmanagedBrowserGuardConfig
        val showAmberWarning = snapshot.unmanagedCount > 0 &&
            guardConfig.isEnabled &&
            state.engineMode == EngineMode.LIGHT_PRIVATE_DNS &&
            state.blockedUrls.isNotEmpty()
        tvSummary.text = context.getString(
            R.string.installed_browsers_summary_counts,
            snapshot.managedCount,
            snapshot.unmanagedCount
        )
        tvSummary.setTextColor(
            if (showAmberWarning) {
                MaterialColors.getColor(tvSummary, R.attr.colorCaution)
            } else {
                MaterialColors.getColor(tvSummary, com.google.android.material.R.attr.colorOnSurfaceVariant)
            }
        )
        bindIconsCluster(snapshot.previews)
    }

    private fun bindIconsCluster(previews: List<BrowserIconPreview>) {
        val cluster = iconsCluster ?: return
        if (previews.isEmpty()) {
            cluster.removeAllViews()
            cluster.isVisible = false
            return
        }
        val renderedTag = previews.joinToString("|") { "${it.packageName}:${it.isManaged}" }
        if (cluster.tag == renderedTag && cluster.childCount == previews.size) {
            cluster.isVisible = true
            return
        }
        cluster.removeAllViews()
        cluster.tag = renderedTag
        val density = context.resources.displayMetrics.density
        val containerSize = (28 * density).toInt()
        val iconSize = (24 * density).toInt()
        val dotSize = (9 * density).toInt()
        val dotStroke = (1.5f * density).toInt().coerceAtLeast(1)
        val itemSpacing = (6 * density).toInt()
        val successColor = MaterialColors.getColor(cluster, R.attr.colorSuccess)
        val cautionColor = MaterialColors.getColor(cluster, R.attr.colorCaution)
        val surfaceStroke = MaterialColors.getColor(
            cluster,
            com.google.android.material.R.attr.colorSurfaceContainer
        )

        previews.forEachIndexed { index, preview ->
            val wrapper = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(containerSize, containerSize).apply {
                    if (index < previews.lastIndex) {
                        marginEnd = itemSpacing
                    }
                }
            }
            val iconView = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.TOP or Gravity.START)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (preview.icon != null) {
                    setImageDrawable(preview.icon)
                } else {
                    setImageResource(R.drawable.ic_shield_dns)
                }
            }
            val dotView = View(context).apply {
                layoutParams = FrameLayout.LayoutParams(dotSize, dotSize, Gravity.BOTTOM or Gravity.END)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (preview.isManaged) successColor else cautionColor)
                    setStroke(dotStroke, surfaceStroke)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            wrapper.addView(iconView)
            wrapper.addView(dotView)
            cluster.addView(wrapper)
        }
        cluster.isVisible = true
    }

    companion object {
        private const val TAG = "AntiPorn_BrowsersCard"
        private const val MAX_PREVIEW_ICONS = 4
    }
}
