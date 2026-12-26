package com.drmohammed.antiporn.ui.settings

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DiagnosticEventDto
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.scrollChipIntoCenterIfInScrollView
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import timber.log.Timber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modern In-App Black Box Diagnostic Flight Log Viewer.
 * Displays local SQLite diagnostic events with category filtering,
 * execution latency tracking, one-click Markdown export, and manual clear capability.
 */
class DiagnosticLogViewerActivity : AppCompatActivity() {

    private lateinit var toolbar: MaterialToolbar
    private lateinit var chipGroupFilters: ChipGroup
    private lateinit var tvLogsCount: TextView
    private lateinit var tvActivePolicySummary: TextView
    private lateinit var rvLogs: RecyclerView
    private lateinit var tvEmptyLogs: TextView

    private val adapter = DiagnosticLogAdapter()
    private var currentFilter: String? = null
    private var loadJob: Job? = null
    private var isExporting = false
    @Volatile
    private var isClearing = false
    private var suppressFilterListener = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostic_log_viewer)

        findViewById<View>(R.id.layoutRootLogViewer)?.let { root ->
            ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
                val insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
                windowInsets
            }
        }

        initViews()
        setupFragmentResultListeners()
        restoreOrApplyInitialFilter(savedInstanceState, intent)
        setupListeners()
        loadLogs()
        loadPolicySummary()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_FILTER, currentFilter)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        restoreOrApplyInitialFilter(savedInstanceState = null, sourceIntent = intent)
        loadLogs()
    }

    private fun restoreOrApplyInitialFilter(savedInstanceState: Bundle?, sourceIntent: Intent?) {
        val tagToApply = if (savedInstanceState != null && savedInstanceState.containsKey(KEY_CURRENT_FILTER)) {
            savedInstanceState.getString(KEY_CURRENT_FILTER)
        } else {
            sourceIntent?.getStringExtra(EXTRA_FILTER_TAG)
        }
        val chipId = mapTagToChipId(tagToApply)
        suppressFilterListener = true
        try {
            if (chipId != null) {
                currentFilter = tagToApply
                chipGroupFilters.check(chipId)
            } else {
                currentFilter = null
                chipGroupFilters.check(R.id.chipFilterAll)
            }
        } finally {
            suppressFilterListener = false
        }
    }

    private fun initViews() {
        toolbar = findViewById(R.id.toolbarLogViewer)
        toolbar.setNavigationOnClickListener { finish() }

        // Setup Toolbar Menu (Share & Clear) directly without unnecessary inflate
        toolbar.menu.clear()
        toolbar.menu.add(0, MENU_SEND_TO_DEVELOPER, 0, R.string.diag_send_developer_title).apply {
            setIcon(R.drawable.ic_system_update)
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
        toolbar.menu.add(0, MENU_SHARE, 1, R.string.btn_share_telemetry).apply {
            setIcon(R.drawable.ic_share)
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        toolbar.menu.add(0, MENU_CLEAR, 2, R.string.menu_clear_logs).apply {
            setIcon(R.drawable.ic_delete)
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }

        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_SEND_TO_DEVELOPER -> {
                    lifecycleScope.launch {
                        DiagnosticUploadUiHelper.uploadWithUi(this@DiagnosticLogViewerActivity) {
                            !isFinishing && !isDestroyed
                        }
                    }
                    true
                }
                MENU_SHARE -> {
                    exportAndShareReport()
                    true
                }
                MENU_CLEAR -> {
                    showClearConfirmationDialog()
                    true
                }
                else -> false
            }
        }

        chipGroupFilters = findViewById(R.id.chipGroupFilters)
        tvLogsCount = findViewById(R.id.tvLogsCount)
        tvActivePolicySummary = findViewById(R.id.tvActivePolicySummary)
        rvLogs = findViewById(R.id.rvDiagnosticLogs)
        tvEmptyLogs = findViewById(R.id.tvEmptyLogs)

        rvLogs.layoutManager = LinearLayoutManager(this)
        rvLogs.adapter = adapter
    }

    private fun setupListeners() {
        chipGroupFilters.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressFilterListener || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            chipGroupFilters.findViewById<Chip>(checkedIds.first())?.let {
                chipGroupFilters.scrollChipIntoCenterIfInScrollView(it)
            }
            currentFilter = mapChipIdToTag(checkedIds.first())
            loadLogs()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun loadLogs() {
        // Red-Teaming Scenario 1: Cancel any in-flight query to prevent race conditions on rapid taps
        loadJob?.cancel()
        val filterSnapshot = currentFilter
        loadJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                BlackBoxRecorder.awaitPendingWritesBlocking(timeoutMs = 500L)
                val eventDao = HisnRoomDatabase.getInstance(applicationContext).diagnosticEventDao()
                val tag = if (filterSnapshot.isNullOrBlank() || filterSnapshot == BlackBoxRecorder.CATEGORY_ALL) null else filterSnapshot
                val entities = eventDao.getDiagnosticEvents(limit = 300, tag = tag)
                val events = entities.map { it.toDto() }
                val totalCount = eventDao.getEventsCount()

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    adapter.submitList(events)
                    tvLogsCount.text = getString(R.string.total_events_count_format, events.size, totalCount)
                    tvEmptyLogs.visibility = if (events.isEmpty()) View.VISIBLE else View.GONE
                    rvLogs.visibility = if (events.isEmpty()) View.GONE else View.VISIBLE
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error loading diagnostic logs")
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    HisnFeedback.show(findViewById(android.R.id.content), R.string.error_unknown, HisnFeedback.Severity.ERROR)
                }
            }
        }
    }

    private fun loadPolicySummary() {
        lifecycleScope.launch(Dispatchers.IO) {
            val policy = try {
                PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
            } catch (e: Exception) {
                Timber.w(e, "Failed loading current policy for log viewer summary")
                null
            }
            var statusUnavailable = false
            val isCurfewRunning = try {
                CurfewEnforcer.isEffectiveBlockActive(applicationContext)
            } catch (e: Exception) {
                Timber.w(e, "Failed evaluating active curfew block state for log viewer summary")
                statusUnavailable = true
                false
            }

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (policy == null) {
                    tvActivePolicySummary.visibility = View.GONE
                    return@withContext
                }
                tvActivePolicySummary.visibility = View.VISIBLE
                val statusStr = when {
                    statusUnavailable -> getString(R.string.error_unknown)
                    isCurfewRunning -> getString(R.string.status_curfew_active)
                    else -> getString(R.string.status_curfew_normal)
                }
                tvActivePolicySummary.text = getString(
                    R.string.policy_summary_format,
                    policy.version,
                    statusStr,
                    policy.curfewStartHour,
                    policy.curfewStartMinute
                )
            }
        }
    }

    private fun exportAndShareReport() {
        if (isExporting) return
        isExporting = true
        lifecycleScope.launch {
            try {
                val reportFile = withContext(Dispatchers.IO) {
                    AiTelemetryReporter.exportReportToFile(applicationContext)
                }
                if (isFinishing || isDestroyed) return@launch
                val chooser = AiTelemetryReporter.createShareFileIntent(applicationContext, reportFile)
                try {
                    startActivity(chooser)
                } catch (e: Exception) {
                    Timber.e(e, "Error launching share chooser")
                    if (!isFinishing && !isDestroyed) {
                        HisnFeedback.show(findViewById(android.R.id.content), R.string.error_share_report_failed, HisnFeedback.Severity.ERROR)
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.e(e, "Error generating telemetry report file")
                if (!isFinishing && !isDestroyed) {
                    HisnFeedback.show(findViewById(android.R.id.content), R.string.error_share_report_failed, HisnFeedback.Severity.ERROR)
                }
            } finally {
                isExporting = false
            }
        }
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_CLEAR_LOGS, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                if (isClearing) return@setFragmentResultListener
                isClearing = true
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        BlackBoxRecorder.awaitPendingWritesBlocking(timeoutMs = 500L)
                        val eventDao = HisnRoomDatabase.getInstance(applicationContext).diagnosticEventDao()
                        eventDao.clearAllEvents()
                        withContext(Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            HisnFeedback.show(findViewById(android.R.id.content), R.string.toast_logs_cleared, HisnFeedback.Severity.SUCCESS)
                            loadLogs()
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Timber.e(e, "Error clearing diagnostic logs")
                        withContext(Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            HisnFeedback.show(findViewById(android.R.id.content), R.string.error_unknown, HisnFeedback.Severity.ERROR)
                        }
                    } finally {
                        isClearing = false
                    }
                }
            }
        }
    }

    private fun showClearConfirmationDialog() {
        if (isClearing || isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_CLEAR_LOGS) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CLEAR_LOGS,
                titleRes = R.string.dialog_clear_logs_title,
                messageRes = R.string.dialog_clear_logs_msg,
                positiveRes = R.string.btn_delete,
                negativeRes = android.R.string.cancel
            )
        }
    }

    companion object {
        const val EXTRA_FILTER_TAG = "extra_filter_tag"
        private const val KEY_CURRENT_FILTER = "key_current_filter"
        private const val MENU_SHARE = 101
        private const val MENU_CLEAR = 102
        private const val MENU_SEND_TO_DEVELOPER = 103
        private const val REQ_CLEAR_LOGS = "req_log_viewer_clear"
        private const val TAG_CLEAR_LOGS = "tag_log_viewer_clear"

        internal fun mapChipIdToTag(chipId: Int): String? = when (chipId) {
            R.id.chipFilterShield -> BlackBoxRecorder.TAG_SHIELD
            R.id.chipFilterCurfew -> BlackBoxRecorder.TAG_CURFEW
            R.id.chipFilterCloud -> BlackBoxRecorder.TAG_CLOUD_SYNC
            R.id.chipFilterTime -> BlackBoxRecorder.TAG_TIME
            R.id.chipFilterDpm -> BlackBoxRecorder.TAG_DPM
            R.id.chipFilterPairing -> BlackBoxRecorder.TAG_PAIRING
            R.id.chipFilterNetwork -> BlackBoxRecorder.TAG_NETWORK
            R.id.chipFilterPerf -> BlackBoxRecorder.TAG_PERF
            else -> null
        }

        internal fun mapTagToChipId(tag: String?): Int? = when (tag) {
            BlackBoxRecorder.TAG_SHIELD -> R.id.chipFilterShield
            BlackBoxRecorder.TAG_CURFEW -> R.id.chipFilterCurfew
            BlackBoxRecorder.TAG_CLOUD_SYNC -> R.id.chipFilterCloud
            BlackBoxRecorder.TAG_TIME -> R.id.chipFilterTime
            BlackBoxRecorder.TAG_DPM -> R.id.chipFilterDpm
            BlackBoxRecorder.TAG_PAIRING -> R.id.chipFilterPairing
            BlackBoxRecorder.TAG_NETWORK -> R.id.chipFilterNetwork
            BlackBoxRecorder.TAG_PERF -> R.id.chipFilterPerf
            else -> null
        }
    }
}

/**
 * Modern ListAdapter utilizing DiffUtil for flicker-free and performant list updates.
 */
class DiagnosticLogAdapter : ListAdapter<DiagnosticEventDto, DiagnosticLogAdapter.LogViewHolder>(DiagnosticEventDiffCallback) {

    private val tagColorCache = HashMap<String, Pair<Int, Int>>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_diagnostic_log, parent, false)
        return LogViewHolder(view, tagColorCache)
    }

    override fun onBindViewHolder(holder: LogViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class LogViewHolder(
        itemView: View,
        private val tagColorCache: MutableMap<String, Pair<Int, Int>>
    ) : RecyclerView.ViewHolder(itemView) {
        private val viewStatusDot: View = itemView.findViewById(R.id.viewStatusDot)
        private val tvLogTag: TextView = itemView.findViewById(R.id.tvLogTag)
        private val tvLogAction: TextView = itemView.findViewById(R.id.tvLogAction)
        private val tvLogLatency: TextView = itemView.findViewById(R.id.tvLogLatency)
        private val tvLogTime: TextView = itemView.findViewById(R.id.tvLogTime)
        private val tvLogDetails: TextView = itemView.findViewById(R.id.tvLogDetails)
        private val tvLogError: TextView = itemView.findViewById(R.id.tvLogError)

        fun bind(event: DiagnosticEventDto) {
            tvLogTag.text = event.tag
            tvLogAction.text = event.actionName
            tvLogTime.text = formatTimeOnly(event.timestamp)

            val context = itemView.context
            styleTagBadge(context, event.tag)
            val successColor = ContextCompat.getColor(context, R.color.status_green)
            val fallbackErrorColor = ContextCompat.getColor(context, R.color.status_red)
            val failureColor = MaterialColors.getColor(
                context,
                androidx.appcompat.R.attr.colorError,
                fallbackErrorColor
            )

            if (event.isSuccess) {
                viewStatusDot.backgroundTintList = ColorStateList.valueOf(successColor)
                tvLogError.visibility = View.GONE
            } else {
                viewStatusDot.backgroundTintList = ColorStateList.valueOf(failureColor)
                if (!event.errorDetails.isNullOrBlank()) {
                    tvLogError.text = AiTelemetryReporter.redactSensitiveIdentifiers(event.errorDetails)
                    tvLogError.visibility = View.VISIBLE
                } else {
                    tvLogError.visibility = View.GONE
                }
            }

            if (event.executionTimeMs > 0L) {
                tvLogLatency.text = context.getString(R.string.log_latency_format, event.executionTimeMs)
                tvLogLatency.visibility = View.VISIBLE
            } else {
                tvLogLatency.visibility = View.GONE
            }

            val meta = event.contextMetadata
            if (!meta.isNullOrBlank()) {
                tvLogDetails.text = AiTelemetryReporter.redactSensitiveIdentifiers(meta)
                tvLogDetails.visibility = View.VISIBLE
            } else {
                tvLogDetails.visibility = View.GONE
            }
        }

        private fun styleTagBadge(context: android.content.Context, tag: String) {
            val (bgColor, fgColor) = tagColorCache.getOrPut(tag) {
                val (bgAttr, fgAttr, fallbackBg, fallbackFg) = when (tag) {
                    BlackBoxRecorder.TAG_NETWORK -> TagBadgeColors(
                        bgAttr = com.google.android.material.R.attr.colorSecondaryContainer,
                        fgAttr = com.google.android.material.R.attr.colorOnSecondaryContainer,
                        fallbackBg = R.color.md_theme_light_secondaryContainer,
                        fallbackFg = R.color.md_theme_light_onSecondaryContainer
                    )
                    BlackBoxRecorder.TAG_TIME -> TagBadgeColors(
                        bgAttr = com.google.android.material.R.attr.colorPrimaryContainer,
                        fgAttr = com.google.android.material.R.attr.colorOnPrimaryContainer,
                        fallbackBg = R.color.md_theme_light_primaryContainer,
                        fallbackFg = R.color.md_theme_light_onPrimaryContainer
                    )
                    BlackBoxRecorder.TAG_PERF -> TagBadgeColors(
                        bgAttr = com.google.android.material.R.attr.colorTertiaryContainer,
                        fgAttr = com.google.android.material.R.attr.colorOnTertiaryContainer,
                        fallbackBg = R.color.md_theme_light_tertiaryContainer,
                        fallbackFg = R.color.md_theme_light_onTertiaryContainer
                    )
                    else -> TagBadgeColors(
                        bgAttr = com.google.android.material.R.attr.colorSurfaceVariant,
                        fgAttr = com.google.android.material.R.attr.colorOnSurfaceVariant,
                        fallbackBg = R.color.md_theme_light_surfaceVariant,
                        fallbackFg = R.color.md_theme_light_onSurfaceVariant
                    )
                }
                val resolvedBg = MaterialColors.getColor(context, bgAttr, ContextCompat.getColor(context, fallbackBg))
                val resolvedFg = MaterialColors.getColor(context, fgAttr, ContextCompat.getColor(context, fallbackFg))
                resolvedBg to resolvedFg
            }
            val cornerRadiusPx = 6f * context.resources.displayMetrics.density
            val badgeDrawable = (tvLogTag.background as? GradientDrawable) ?: GradientDrawable().also {
                it.shape = GradientDrawable.RECTANGLE
                tvLogTag.background = it
            }
            badgeDrawable.cornerRadius = cornerRadiusPx
            badgeDrawable.setColor(bgColor)
            tvLogTag.setTextColor(fgColor)
        }

        private data class TagBadgeColors(
            val bgAttr: Int,
            val fgAttr: Int,
            val fallbackBg: Int,
            val fallbackFg: Int
        )

        companion object {
            private val timeFormat = ThreadLocal.withInitial {
                SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
            }

            private fun formatTimeOnly(timestamp: Long): String {
                return try {
                    timeFormat.get()?.format(Date(timestamp)) ?: timestamp.toString()
                } catch (e: Exception) {
                    Timber.w(e, "Failed formatting diagnostic log timestamp %d", timestamp)
                    timestamp.toString()
                }
            }
        }
    }

    private object DiagnosticEventDiffCallback : DiffUtil.ItemCallback<DiagnosticEventDto>() {
        override fun areItemsTheSame(oldItem: DiagnosticEventDto, newItem: DiagnosticEventDto): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: DiagnosticEventDto, newItem: DiagnosticEventDto): Boolean {
            return oldItem == newItem
        }
    }
}
