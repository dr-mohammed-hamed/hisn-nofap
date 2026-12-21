package com.drmohammed.antiporn.ui.control.web

import android.content.Context
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier
import com.drmohammed.antiporn.core.policy.BrowserComplianceTier
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val onManageClick: () -> Unit
) {

    private var cachedCounts: Pair<Int, Int>? = null
    private var refreshJob: Job? = null

    init {
        btnManage.setOnClickListener { onManageClick() }
    }

    fun render(state: WebFilterUiState) {
        if (state.isRemote) {
            tvSummary.setText(R.string.installed_browsers_summary_remote)
            tvSummary.setTextColor(context.getColor(R.color.status_green))
            return
        }
        val counts = cachedCounts
        if (counts != null) {
            bindCounts(counts.first, counts.second, state)
        } else {
            tvSummary.setText(R.string.installed_browsers_summary_loading)
            tvSummary.setTextColor(
                MaterialColors.getColor(tvSummary, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
            refreshAsync(state)
        }
    }

    fun refreshAsync(state: WebFilterUiState) {
        if (state.isRemote) return
        if (refreshJob?.isActive == true) return
        val appContext = context.applicationContext ?: context
        refreshJob = scope.launch {
            val counts = withContext(Dispatchers.IO) {
                runCatching {
                    val discovered = BrowserComplianceClassifier.discoverAll(
                        appContext,
                        includeManifestCheck = false
                    )
                    val managed = discovered.count { it.tier == BrowserComplianceTier.MANAGED_VERIFIED }
                    val unmanaged = discovered.count { it.tier == BrowserComplianceTier.UNMANAGED }
                    managed to unmanaged
                }.onFailure {
                    Timber.tag(TAG).d(it, "Failed discovering installed browser counts")
                }.getOrNull()
            } ?: return@launch
            cachedCounts = counts
            if (!state.isRemote) {
                bindCounts(counts.first, counts.second, state)
            }
        }
    }

    private fun bindCounts(managedCount: Int, unmanagedCount: Int, state: WebFilterUiState) {
        val guardConfig = state.unmanagedBrowserGuardConfig
        val showAmberWarning = unmanagedCount > 0 &&
            guardConfig.isEnabled &&
            state.engineMode == EngineMode.LIGHT_PRIVATE_DNS &&
            state.blockedUrls.isNotEmpty()
        tvSummary.text = context.getString(
            R.string.installed_browsers_summary_counts,
            managedCount,
            unmanagedCount
        )
        tvSummary.setTextColor(
            if (showAmberWarning) {
                context.getColor(R.color.status_orange)
            } else {
                MaterialColors.getColor(tvSummary, com.google.android.material.R.attr.colorOnSurfaceVariant)
            }
        )
    }

    companion object {
        private const val TAG = "AntiPorn_BrowsersCard"
    }
}
