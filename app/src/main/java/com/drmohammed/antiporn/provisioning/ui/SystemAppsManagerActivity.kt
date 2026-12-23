package com.drmohammed.antiporn.provisioning.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.scrollChipIntoCenterIfInScrollView
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.util.concurrent.ConcurrentHashMap

/**
 * Standalone, lightweight System Apps Manager & Freezer Activity.
 * Runs seamlessly during OOBE Setup Wizard without relying on network or MainActivity state.
 */
class SystemAppsManagerActivity : AppCompatActivity() {

    private val viewModel: SystemAppsManagerViewModel by viewModel()

    private lateinit var rootLayout: View
    private lateinit var toolbar: MaterialToolbar
    private lateinit var etSearch: TextInputEditText
    private lateinit var chipGroupFilter: ChipGroup
    private lateinit var chipFilterAll: Chip
    private lateinit var chipFilterSystem: Chip
    private lateinit var chipFilterFrozen: Chip
    private lateinit var chipShowCritical: Chip
    private lateinit var progressBar: ProgressBar
    private lateinit var tvEmptyState: TextView
    private lateinit var rvAppsList: RecyclerView
    private lateinit var cardBottomBar: View
    private lateinit var btnDiscardChanges: MaterialButton
    private lateinit var btnSaveChanges: MaterialButton

    private lateinit var adapter: SystemAppsAdapter
    private var isProgrammaticUiUpdate = false
    private var isReadOnlyMode = false

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (viewModel.uiState.value.pendingChanges.isNotEmpty()) {
                supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
                    ConfirmActionDialogFragment.newInstance(
                        requestKey = REQ_DISCARD_CHANGES,
                        titleRes = R.string.dialog_unsaved_changes_title,
                        messageRes = R.string.dialog_unsaved_changes_msg,
                        positiveRes = R.string.btn_discard_changes,
                        negativeRes = R.string.btn_keep_editing
                    )
                }
            } else {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_system_apps_manager)
        isReadOnlyMode = intent.getBooleanExtra(EXTRA_READ_ONLY, false)

        findViewById<View>(R.id.layoutRootSystemAppsManager)?.let { rootView ->
            ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
                val insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
                windowInsets
            }
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        initViews()
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
        viewModel.loadInstalledApplicationsIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshHiddenStates()
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_CRITICAL_FREEZE_CONFIRM, this) { _, bundle ->
            val pkg = bundle.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD)
                ?.getString(KEY_CRITICAL_PKG)
                .orEmpty()
            if (pkg.isBlank()) return@setFragmentResultListener
            if (isReadOnlyMode) {
                HisnFeedback.show(rootLayout, R.string.toast_system_apps_read_only, HisnFeedback.Severity.WARNING)
                adapter.notifyItemChangedByPackage(pkg)
                return@setFragmentResultListener
            }
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                val targetItem = viewModel.uiState.value.masterAppList.firstOrNull { it.packageName == pkg }
                    ?: return@setFragmentResultListener
                viewModel.togglePendingChange(targetItem, targetHidden = true)
            } else {
                adapter.notifyItemChangedByPackage(pkg)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.discardPendingChanges()
                backPressedCallback.isEnabled = false
                finish()
            }
        }
    }

    private fun initViews() {
        rootLayout = findViewById(R.id.layoutRootSystemAppsManager)
        toolbar = findViewById(R.id.toolbarSystemAppsManager)
        etSearch = findViewById(R.id.etSearchSystemApps)
        chipGroupFilter = findViewById(R.id.chipGroupFilterSystemApps)
        chipFilterAll = findViewById(R.id.chipFilterAll)
        chipFilterSystem = findViewById(R.id.chipFilterSystem)
        chipFilterFrozen = findViewById(R.id.chipFilterFrozen)
        chipShowCritical = findViewById(R.id.chipShowCriticalSystemApps)
        progressBar = findViewById(R.id.pbLoadingSystemApps)
        tvEmptyState = findViewById(R.id.tvEmptySystemApps)
        rvAppsList = findViewById(R.id.rvSystemAppsList)
        cardBottomBar = findViewById(R.id.cardBottomBarSystemApps)
        btnDiscardChanges = findViewById(R.id.btnDiscardSystemAppsChanges)
        btnSaveChanges = findViewById(R.id.btnSaveSystemAppsChanges)

        chipFilterAll.text = getString(R.string.chip_filter_all, 0)
        chipFilterSystem.text = getString(R.string.chip_filter_system, 0)
        chipFilterFrozen.text = getString(R.string.chip_filter_frozen, 0)

        toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        adapter = SystemAppsAdapter(
            context = this,
            isReadOnly = isReadOnlyMode,
            onToggleFreeze = { item ->
                handleToggleFreeze(item)
            }
        )
        rvAppsList.layoutManager = LinearLayoutManager(this)
        rvAppsList.adapter = adapter
    }

    private fun setupListeners() {
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!isProgrammaticUiUpdate) {
                    viewModel.setSearchQuery(s?.toString().orEmpty())
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isProgrammaticUiUpdate) return@setOnCheckedStateChangeListener
            if (checkedIds.isNotEmpty()) {
                chipGroupFilter.findViewById<Chip>(checkedIds.first())?.let {
                    chipGroupFilter.scrollChipIntoCenterIfInScrollView(it)
                }
            }
            val mode = when {
                checkedIds.contains(R.id.chipFilterSystem) -> SystemAppsFilterMode.SYSTEM
                checkedIds.contains(R.id.chipFilterFrozen) -> SystemAppsFilterMode.FROZEN
                else -> SystemAppsFilterMode.ALL
            }
            viewModel.setFilterMode(mode)
        }

        chipShowCritical.setOnCheckedChangeListener { _, isChecked ->
            if (!isProgrammaticUiUpdate) {
                viewModel.setShowCriticalPackages(isChecked)
            }
        }

        btnDiscardChanges.setOnClickListener {
            viewModel.discardPendingChanges()
        }

        btnSaveChanges.setOnClickListener {
            if (isReadOnlyMode) {
                HisnFeedback.show(rootLayout, R.string.toast_system_apps_read_only, HisnFeedback.Severity.WARNING)
                return@setOnClickListener
            }
            viewModel.savePendingChanges()
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderState(state)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is SystemAppsManagerEvent.FreezeSuccess -> {
                                val msg = if (event.isFrozen) {
                                    getString(R.string.toast_freeze_success, event.appLabel)
                                } else {
                                    getString(R.string.toast_unfreeze_success, event.appLabel)
                                }
                                HisnFeedback.show(rootLayout, msg, HisnFeedback.Severity.SUCCESS)
                            }
                            is SystemAppsManagerEvent.FreezeFailed -> {
                                adapter.notifyItemChangedByPackage(event.packageName)
                                HisnFeedback.show(rootLayout, event.errorResId, HisnFeedback.Severity.ERROR)
                            }
                            is SystemAppsManagerEvent.DraftSaveCompleted -> {
                                val msg = if (event.failedCount > 0) {
                                    getString(
                                        R.string.system_apps_draft_saved_partial,
                                        event.succeededCount,
                                        event.failedCount
                                    )
                                } else {
                                    getString(R.string.system_apps_draft_saved_summary, event.succeededCount)
                                }
                                val severity = if (event.failedCount > 0) {
                                    HisnFeedback.Severity.WARNING
                                } else {
                                    HisnFeedback.Severity.SUCCESS
                                }
                                HisnFeedback.show(rootLayout, msg, severity)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: SystemAppsManagerUiState) {
        progressBar.visibility = if (state.isLoading) View.VISIBLE else View.GONE
        rvAppsList.visibility = if (state.isLoading) View.GONE else View.VISIBLE
        tvEmptyState.visibility = if (!state.isLoading && state.filteredApps.isEmpty()) View.VISIBLE else View.GONE

        chipFilterAll.text = getString(R.string.chip_filter_all, state.totalCount)
        chipFilterSystem.text = getString(R.string.chip_filter_system, state.systemCount)
        chipFilterFrozen.text = getString(R.string.chip_filter_frozen, state.frozenCount)

        val expectedChipId = when (state.currentFilterMode) {
            SystemAppsFilterMode.ALL -> R.id.chipFilterAll
            SystemAppsFilterMode.SYSTEM -> R.id.chipFilterSystem
            SystemAppsFilterMode.FROZEN -> R.id.chipFilterFrozen
        }
        isProgrammaticUiUpdate = true
        if (chipGroupFilter.checkedChipId != expectedChipId) {
            chipGroupFilter.check(expectedChipId)
        }
        if (chipShowCritical.isChecked != state.showCriticalPackages) {
            chipShowCritical.isChecked = state.showCriticalPackages
        }
        if (etSearch.text?.toString()?.trim().orEmpty() != state.currentSearchQuery) {
            etSearch.setText(state.currentSearchQuery)
            etSearch.setSelection(state.currentSearchQuery.length)
        }
        isProgrammaticUiUpdate = false

        val pendingCount = state.pendingChanges.size
        cardBottomBar.isVisible = !isReadOnlyMode && pendingCount > 0
        btnSaveChanges.text = getString(R.string.system_apps_btn_save_draft, pendingCount)
        btnSaveChanges.isEnabled = !state.isSavingDraft && pendingCount > 0
        btnDiscardChanges.isEnabled = !state.isSavingDraft
        backPressedCallback.isEnabled = !isReadOnlyMode && pendingCount > 0

        adapter.updateDraftState(
            pending = state.pendingChanges,
            inFlight = state.inFlightPackages,
            savingDraft = state.isSavingDraft
        )
        adapter.submitList(state.filteredApps)
    }

    private fun handleToggleFreeze(item: SystemAppItem) {
        if (isReadOnlyMode) {
            HisnFeedback.show(rootLayout, R.string.toast_system_apps_read_only, HisnFeedback.Severity.WARNING)
            adapter.notifyItemChangedByPackage(item.packageName)
            return
        }

        if (item.isSelfApp) {
            HisnFeedback.show(rootLayout, R.string.self_app_protected_hint, HisnFeedback.Severity.INFO)
            adapter.notifyItemChangedByPackage(item.packageName)
            return
        }

        val state = viewModel.uiState.value
        if (state.isSavingDraft || state.inFlightPackages.contains(item.packageName)) {
            adapter.notifyItemChangedByPackage(item.packageName)
            return
        }

        val currentEffective = state.pendingChanges[item.packageName] ?: item.isHidden
        val targetHidden = !currentEffective
        if (targetHidden && item.isCritical && !state.pendingChanges.containsKey(item.packageName)) {
            supportFragmentManager.showSafely(TAG_CRITICAL_FREEZE_CONFIRM) {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = REQ_CRITICAL_FREEZE_CONFIRM,
                    titleRes = R.string.critical_system_warning_title,
                    messageText = getString(R.string.critical_system_warning_message, item.label),
                    positiveRes = R.string.btn_confirm_freeze,
                    negativeRes = android.R.string.cancel,
                    payload = bundleOf(KEY_CRITICAL_PKG to item.packageName)
                )
            }
        } else {
            viewModel.togglePendingChange(item, targetHidden)
        }
    }

    companion object {
        const val EXTRA_FROM_APP_MANAGER = "extra_from_app_manager"
        const val EXTRA_READ_ONLY = "extra_read_only"
        private const val REQ_CRITICAL_FREEZE_CONFIRM = "req_sys_apps_critical_freeze"
        private const val TAG_CRITICAL_FREEZE_CONFIRM = "tag_sys_apps_critical_freeze"
        private const val REQ_DISCARD_CHANGES = "req_sys_apps_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_sys_apps_discard_changes"
        private const val KEY_CRITICAL_PKG = "key_critical_pkg"
    }

    private class SystemAppsAdapter(
        private val context: Context,
        private val isReadOnly: Boolean,
        private val onToggleFreeze: (SystemAppItem) -> Unit
    ) : ListAdapter<SystemAppItem, SystemAppsAdapter.AppViewHolder>(AppDiffCallback()) {

        private val iconCache = ConcurrentHashMap<String, Drawable>()
        private var inFlightPackages: Set<String> = emptySet()
        private var pendingChanges: Map<String, Boolean> = emptyMap()
        private var isSavingDraft: Boolean = false

        fun updateDraftState(
            pending: Map<String, Boolean>,
            inFlight: Set<String>,
            savingDraft: Boolean
        ) {
            val pendingChanged = pendingChanges != pending
            val inFlightChanged = inFlightPackages != inFlight
            val savingChanged = isSavingDraft != savingDraft
            if (!pendingChanged && !inFlightChanged && !savingChanged) return

            val dirtyPackages = mutableSetOf<String>()
            if (inFlightChanged) {
                dirtyPackages += (inFlightPackages - inFlight) + (inFlight - inFlightPackages)
            }
            if (pendingChanged) {
                val allKeys = pendingChanges.keys + pending.keys
                allKeys.forEach { key ->
                    if (pendingChanges[key] != pending[key]) dirtyPackages += key
                }
            }
            pendingChanges = pending
            inFlightPackages = inFlight
            isSavingDraft = savingDraft

            if (savingChanged) {
                notifyDataSetChanged()
            } else {
                currentList.forEachIndexed { index, item ->
                    if (item.packageName in dirtyPackages) {
                        notifyItemChanged(index)
                    }
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_system_app, parent, false)
            return AppViewHolder(view)
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        fun notifyItemChangedByPackage(packageName: String) {
            val position = currentList.indexOfFirst { it.packageName == packageName }
            if (position != -1) {
                notifyItemChanged(position)
            }
        }

        inner class AppViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val ivIcon: ShapeableImageView = itemView.findViewById(R.id.ivAppIcon)
            private val tvName: TextView = itemView.findViewById(R.id.tvAppName)
            private val tvPackage: TextView = itemView.findViewById(R.id.tvAppPackage)
            private val tvBadge: TextView = itemView.findViewById(R.id.tvAppBadge)
            private val tvCriticalBadge: TextView = itemView.findViewById(R.id.tvCriticalBadge)
            private val tvStatusSubtitle: TextView = itemView.findViewById(R.id.tvAppStatusSubtitle)
            private val switchFrozen: MaterialSwitch = itemView.findViewById(R.id.switchAppFrozen)

            fun bind(item: SystemAppItem) {
                tvName.text = item.label
                tvPackage.text = item.packageName
                tvCriticalBadge.isVisible = item.isCritical

                tvBadge.visibility = View.VISIBLE
                if (item.isSelfApp) {
                    tvBadge.setText(R.string.self_app_protected_hint)
                    tvBadge.setTextColor(ContextCompat.getColor(context, R.color.shield_emerald_radiant))
                } else if (item.isSystem) {
                    tvBadge.setText(R.string.badge_system_app)
                    tvBadge.setTextColor(ContextCompat.getColor(context, R.color.shield_amber_calm))
                } else {
                    tvBadge.setText(R.string.badge_user_app)
                    tvBadge.setTextColor(
                        MaterialColors.getColor(
                            itemView,
                            androidx.appcompat.R.attr.colorPrimary,
                            ContextCompat.getColor(context, R.color.md_theme_light_primary)
                        )
                    )
                }

                val pendingTarget = pendingChanges[item.packageName]
                val effectiveHidden = pendingTarget ?: item.isHidden
                tvStatusSubtitle.text = when {
                    pendingTarget == true -> context.getString(R.string.system_apps_pending_freeze)
                    pendingTarget == false -> context.getString(R.string.system_apps_pending_unfreeze)
                    item.freezeSource == SystemAppFreezeSource.DPM_HIDDEN -> context.getString(R.string.app_hidden_by_hisn_status)
                    item.freezeSource == SystemAppFreezeSource.SYSTEM_DISABLED -> context.getString(R.string.app_disabled_by_system_status)
                    else -> context.getString(R.string.app_active_status)
                }
                tvStatusSubtitle.setTextColor(
                    when {
                        pendingTarget != null -> MaterialColors.getColor(
                            itemView,
                            androidx.appcompat.R.attr.colorPrimary,
                            ContextCompat.getColor(context, R.color.md_theme_light_primary)
                        )
                        item.isHidden -> ContextCompat.getColor(context, R.color.shield_amber_calm)
                        else -> MaterialColors.getColor(
                            itemView,
                            com.google.android.material.R.attr.colorOnSurfaceVariant,
                            ContextCompat.getColor(context, R.color.md_theme_light_onSurfaceVariant)
                        )
                    }
                )

                switchFrozen.setOnCheckedChangeListener(null)
                switchFrozen.isChecked = effectiveHidden
                switchFrozen.isEnabled = !item.isSelfApp && !isSavingDraft && !inFlightPackages.contains(item.packageName)
                switchFrozen.alpha = if (isReadOnly) 0.5f else 1.0f
                switchFrozen.setOnClickListener {
                    onToggleFreeze(item)
                }

                loadAppIcon(item.packageName, ivIcon)
            }

            private fun loadAppIcon(packageName: String, targetView: ShapeableImageView) {
                targetView.tag = packageName
                val cached = iconCache[packageName]
                if (cached != null) {
                    targetView.setImageDrawable(cached)
                    return
                }

                targetView.setImageResource(android.R.drawable.sym_def_app_icon)
                (context as? AppCompatActivity)?.lifecycleScope?.launch(Dispatchers.IO) {
                    val icon = try {
                        context.packageManager.getApplicationIcon(packageName)
                    } catch (_: Throwable) {
                        null
                    } ?: ContextCompat.getDrawable(context, android.R.drawable.sym_def_app_icon)

                    if (icon != null) {
                        iconCache[packageName] = icon
                        withContext(Dispatchers.Main) {
                            if (targetView.tag == packageName) {
                                targetView.setImageDrawable(icon)
                            }
                        }
                    }
                }
            }
        }
    }

    private class AppDiffCallback : DiffUtil.ItemCallback<SystemAppItem>() {
        override fun areItemsTheSame(oldItem: SystemAppItem, newItem: SystemAppItem): Boolean =
            oldItem.packageName == newItem.packageName

        override fun areContentsTheSame(oldItem: SystemAppItem, newItem: SystemAppItem): Boolean =
            oldItem == newItem
    }
}
