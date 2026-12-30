package com.drmohammed.antiporn.ui.accountability

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.ActivityGuardianApprovalsHubBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.smoothScrollChipIntoCenter
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

class GuardianApprovalsHubActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGuardianApprovalsHubBinding
    private lateinit var adapter: GuardianApprovalsAdapter
    private val viewModel: GuardianApprovalsHubViewModel by viewModel()

    private var isProgrammaticTabUpdate = false
    private var isProgrammaticTypeChipUpdate = false
    private var isProgrammaticSearchUpdate = false
    private var skeletonAnimator: ObjectAnimator? = null
    private val searchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { collapseSearchBar() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityGuardianApprovalsHubBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()
        onBackPressedDispatcher.addCallback(this, searchBackCallback)
        setupToolbar()
        setupResultListeners()
        setupRecyclerView()
        setupListeners()
        observeViewModel()

        viewModel.initialize(
            targetWardId = intent.getStringExtra(EXTRA_WARD_ID),
            targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE),
            forceReset = false,
            targetLockId = intent.getStringExtra(EXTRA_TARGET_LOCK_ID),
            initialWardFilterId = intent.getStringExtra(EXTRA_INITIAL_WARD_ID)
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (binding.layoutSearchBar.visibility == View.VISIBLE) {
            collapseSearchBar()
        }
        viewModel.initialize(
            targetWardId = intent.getStringExtra(EXTRA_WARD_ID),
            targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE),
            forceReset = true,
            targetLockId = intent.getStringExtra(EXTRA_TARGET_LOCK_ID),
            initialWardFilterId = intent.getStringExtra(EXTRA_INITIAL_WARD_ID)
        )
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootApprovalsHub) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setTitle(R.string.title_approvals_hub)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnToggleSearch.setOnClickListener {
            if (binding.layoutSearchBar.visibility == View.VISIBLE) collapseSearchBar() else expandSearchBar()
        }
    }

    private fun expandSearchBar() {
        binding.layoutSearchBar.visibility = View.VISIBLE
        searchBackCallback.isEnabled = true
        binding.etSearchApprovals.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showSoftInput(binding.etSearchApprovals, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun collapseSearchBar() {
        isProgrammaticSearchUpdate = true
        binding.etSearchApprovals.setText("")
        isProgrammaticSearchUpdate = false
        viewModel.setSearchQuery("")
        searchBackCallback.isEnabled = false
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(binding.etSearchApprovals.windowToken, 0)
        binding.layoutSearchBar.visibility = View.GONE
    }

    private fun setupResultListeners() {
        val fm = supportFragmentManager
        fm.setFragmentResultListener(GuardianApprovalsWardPickerSheet.REQUEST_KEY, this) { _, result ->
            viewModel.selectWardFilter(result.getString(GuardianApprovalsWardPickerSheet.RESULT_WARD_ID))
        }
        fm.setFragmentResultListener(GuardianApprovalsHubNavigator.REQ_CONFIRM_REJECT_OR_REVOKE, this) { _, result ->
            if (result.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) return@setFragmentResultListener
            val payload = result.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD) ?: return@setFragmentResultListener
            val wardId = payload.getString(GuardianApprovalsHubNavigator.EXTRA_CONFIRM_WARD_ID) ?: return@setFragmentResultListener
            val pkg = payload.getString(GuardianApprovalsHubNavigator.EXTRA_CONFIRM_PACKAGE) ?: return@setFragmentResultListener
            val expectedStatus = payload.getString(GuardianApprovalsHubNavigator.EXTRA_CONFIRM_EXPECTED_STATUS)
            val target = viewModel.uiState.value.allApprovals.firstOrNull { it.wardId == wardId && it.packageName == pkg } ?: return@setFragmentResultListener
            if (!expectedStatus.isNullOrBlank() && !target.status.equals(expectedStatus, ignoreCase = true)) return@setFragmentResultListener
            viewModel.resolveApproval(target, approve = false)
        }
        fm.setFragmentResultListener(GuardianApprovalsHubNavigator.REQ_CONFIRM_REMOVE_LOCK, this) { _, result ->
            if (result.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) return@setFragmentResultListener
            val target = GuardianApprovalsHubNavigator.resolvePendingLockFromResult(result, viewModel.uiState.value.allLockRequests) ?: return@setFragmentResultListener
            viewModel.resolveLockUnlockRequest(target, approve = true, removeLock = true)
        }
        fm.setFragmentResultListener(GuardianApprovalsHubNavigator.REQ_CONFIRM_REJECT_LOCK, this) { _, result ->
            if (result.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) return@setFragmentResultListener
            val target = GuardianApprovalsHubNavigator.resolvePendingLockFromResult(result, viewModel.uiState.value.allLockRequests) ?: return@setFragmentResultListener
            viewModel.resolveLockUnlockRequest(target, approve = false, removeLock = false)
        }
    }

    private fun setupRecyclerView() {
        adapter = GuardianApprovalsAdapter(
            onApproveClick = { viewModel.resolveApproval(it, approve = true) },
            onRejectClick = { GuardianApprovalsHubNavigator.showRejectOrRevokeConfirmation(this, it, isRevoke = false) },
            onRevokeClick = { GuardianApprovalsHubNavigator.showRejectOrRevokeConfirmation(this, it, isRevoke = true) },
            onReApproveClick = { viewModel.resolveApproval(it, approve = true) },
            onOpenPlayStoreClick = { GuardianApprovalsHubNavigator.openAppInPlayStore(this, binding.layoutRootApprovalsHub, it.packageName) },
            onLockApproveOnceClick = { viewModel.resolveLockUnlockRequest(it, approve = true, removeLock = false) },
            onLockRejectClick = { GuardianApprovalsHubNavigator.showLockConfirmation(this, it, removeLock = false) },
            onLockRemoveClick = { GuardianApprovalsHubNavigator.showLockConfirmation(this, it, removeLock = true) },
            onAppCardClick = { GuardianApprovalsHubNavigator.openRemoteAppManagement(this, it) }
        )
        binding.rvApprovals.layoutManager = LinearLayoutManager(this)
        binding.rvApprovals.adapter = adapter
        (binding.rvApprovals.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    private fun setupListeners() {
        binding.tabLayoutApprovals.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) { if (!isProgrammaticTabUpdate) tab?.let { viewModel.selectTab(it.position) } }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
        binding.chipGroupTypeFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isProgrammaticTypeChipUpdate) return@setOnCheckedStateChangeListener
            val (filter, chip) = when (checkedIds.firstOrNull()) {
                R.id.chipFilterApps -> ApprovalsHubTypeFilter.APPS to binding.chipFilterApps
                R.id.chipFilterLocks -> ApprovalsHubTypeFilter.LOCKS to binding.chipFilterLocks
                else -> ApprovalsHubTypeFilter.ALL to binding.chipFilterAll
            }
            binding.scrollUnifiedFilters.smoothScrollChipIntoCenter(chip)
            viewModel.selectTypeFilter(filter)
        }
        val openWardPicker = View.OnClickListener { GuardianApprovalsHubNavigator.showWardPicker(this, viewModel.uiState.value) }
        binding.chipWardDropdown.closeIconContentDescription = getString(R.string.approvals_ward_picker_title)
        binding.chipWardDropdown.setOnClickListener(openWardPicker)
        binding.chipWardDropdown.setOnCloseIconClickListener(openWardPicker)
        binding.etSearchApprovals.doAfterTextChanged { editable ->
            if (!isProgrammaticSearchUpdate) viewModel.setSearchQuery(editable?.toString().orEmpty())
        }
        binding.btnResetFilters.setOnClickListener {
            collapseSearchBar()
            viewModel.clearAllFilters()
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect { renderState(it) } }
                launch {
                    viewModel.events.collect { event ->
                        if (event is ApprovalsHubEvent.ShowToastRes) {
                            val severity = when (event.resId) {
                                R.string.toast_approval_granted,
                                R.string.toast_lock_unlock_approved_once,
                                R.string.toast_lock_unlock_removed -> HisnFeedback.Severity.SUCCESS
                                R.string.toast_approval_failed,
                                R.string.toast_lock_unlock_failed -> HisnFeedback.Severity.ERROR
                                else -> HisnFeedback.Severity.INFO
                            }
                            HisnFeedback.show(binding.layoutRootApprovalsHub, event.resId, severity)
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: GuardianApprovalsHubUiState) {
        val hasCachedItems = state.allApprovals.isNotEmpty() || state.allLockRequests.isNotEmpty()
        val showSkeleton = state.isLoading && !hasCachedItems
        toggleSkeleton(showSkeleton)
        binding.progressSyncTop.visibility = if (state.isLoading && hasCachedItems) View.VISIBLE else View.GONE

        val currentText = binding.etSearchApprovals.text?.toString().orEmpty()
        if (currentText != state.searchQuery) {
            isProgrammaticSearchUpdate = true
            binding.etSearchApprovals.setText(state.searchQuery)
            binding.etSearchApprovals.setSelection(state.searchQuery.length.coerceAtMost(binding.etSearchApprovals.text?.length ?: 0))
            isProgrammaticSearchUpdate = false
        }
        if (state.searchQuery.isNotEmpty() && binding.layoutSearchBar.visibility != View.VISIBLE) {
            binding.layoutSearchBar.visibility = View.VISIBLE
            searchBackCallback.isEnabled = true
        }

        adapter.setInFlightKeys(state.inFlightApprovalKeys)
        renderTypeFilterChips(state)
        renderWardDropdownChip(state)
        updateTabBadges(state)

        if (binding.tabLayoutApprovals.selectedTabPosition != state.selectedTabIndex) {
            isProgrammaticTabUpdate = true
            binding.tabLayoutApprovals.getTabAt(state.selectedTabIndex)?.select()
            isProgrammaticTabUpdate = false
        }
        filterAndDisplay(state, showSkeleton)
    }

    private fun toggleSkeleton(show: Boolean) {
        val skeletonView = binding.layoutSkeleton.root
        if (show) {
            skeletonView.visibility = View.VISIBLE
            if (skeletonAnimator == null) {
                skeletonAnimator = ObjectAnimator.ofFloat(skeletonView, View.ALPHA, 0.45f, 0.95f).apply {
                    duration = 850L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            } else if (skeletonAnimator?.isRunning != true) {
                skeletonAnimator?.start()
            }
        } else {
            skeletonAnimator?.cancel()
            skeletonView.alpha = 1f
            skeletonView.visibility = View.GONE
        }
    }

    private fun renderTypeFilterChips(state: GuardianApprovalsHubUiState) {
        val targetId = when (state.selectedTypeFilter) {
            ApprovalsHubTypeFilter.ALL -> binding.chipFilterAll.id
            ApprovalsHubTypeFilter.APPS -> binding.chipFilterApps.id
            ApprovalsHubTypeFilter.LOCKS -> binding.chipFilterLocks.id
        }
        if (binding.chipGroupTypeFilter.checkedChipId == targetId) return
        isProgrammaticTypeChipUpdate = true
        try { binding.chipGroupTypeFilter.check(targetId) } finally { isProgrammaticTypeChipUpdate = false }
    }

    private fun renderWardDropdownChip(state: GuardianApprovalsHubUiState) {
        val hideDropdown = state.availableWards.size <= 1
        binding.chipWardDropdown.visibility = if (hideDropdown) View.GONE else View.VISIBLE
        binding.dividerWardFilter.visibility = if (hideDropdown) View.GONE else View.VISIBLE
        if (hideDropdown) return
        val selectedName = state.selectedWardFilterId?.let { id ->
            state.availableWards.firstOrNull { it.first == id }?.second?.ifBlank { getString(R.string.status_ward_badge) }
        }
        binding.chipWardDropdown.text = selectedName ?: getString(R.string.filter_all_wards)
        binding.chipWardDropdown.isChipIconVisible = false
    }

    private fun updateTabBadges(state: GuardianApprovalsHubUiState) {
        setTabTextIfChanged(0, formatTabBadge(R.string.tab_approvals_pending, state.countForStatus(GuardianApprovalHubItem.STATUS_BUCKET_PENDING)))
        setTabTextIfChanged(1, formatTabBadge(R.string.tab_approvals_approved, state.countForStatus(GuardianApprovalHubItem.STATUS_BUCKET_APPROVED)))
        setTabTextIfChanged(2, formatTabBadge(R.string.tab_approvals_rejected, state.countForStatus(GuardianApprovalHubItem.STATUS_BUCKET_REJECTED)))
    }

    private fun formatTabBadge(labelRes: Int, count: Int): String = getString(labelRes).let { label ->
        if (count > 0) "$label (${HisnNumberFormatter.formatInteger(this, count)})" else label
    }

    private fun setTabTextIfChanged(index: Int, newText: String) {
        val tab = binding.tabLayoutApprovals.getTabAt(index) ?: return
        if (tab.text?.toString() != newText) tab.text = newText
    }

    private fun filterAndDisplay(state: GuardianApprovalsHubUiState, showSkeleton: Boolean) {
        if (showSkeleton) {
            binding.rvApprovals.visibility = View.GONE
            binding.layoutEmptyState.visibility = View.GONE
            return
        }
        val filtered = state.filteredItemsForSelectedTab()
        if (filtered.isEmpty() && !state.isLoading) {
            binding.rvApprovals.visibility = View.GONE
            binding.layoutEmptyState.visibility = View.VISIBLE
            renderEmptyState(state)
            adapter.submitList(emptyList())
        } else if (filtered.isEmpty()) {
            binding.rvApprovals.visibility = View.GONE
            binding.layoutEmptyState.visibility = View.GONE
            adapter.submitList(emptyList())
        } else {
            binding.layoutEmptyState.visibility = View.GONE
            binding.rvApprovals.visibility = View.VISIBLE
            val rows = GuardianApprovalsListBuilder.buildRows(filtered, state.selectedTabIndex, TrustedTimeProvider.currentTimeMillis(this))
            adapter.submitList(rows) { scrollToTargetIfNeeded() }
        }
    }

    private fun renderEmptyState(state: GuardianApprovalsHubUiState) {
        if (state.searchQuery.isNotBlank() || state.selectedWardFilterId != null) {
            binding.tvEmptyTitle.setText(R.string.approvals_empty_filtered_title)
            binding.tvEmptySubtitle.setText(R.string.approvals_empty_filtered_subtitle)
            binding.tvEmptySubtitle.visibility = View.VISIBLE
            binding.btnResetFilters.visibility = View.VISIBLE
        } else {
            binding.btnResetFilters.visibility = View.GONE
            val titleRes = when {
                state.selectedTypeFilter == ApprovalsHubTypeFilter.LOCKS && state.selectedTabIndex == 0 -> R.string.empty_approvals_locks_pending
                state.selectedTypeFilter == ApprovalsHubTypeFilter.LOCKS && state.selectedTabIndex == 1 -> R.string.empty_approvals_locks_approved
                state.selectedTypeFilter == ApprovalsHubTypeFilter.LOCKS -> R.string.empty_approvals_locks_rejected
                state.selectedTabIndex == 0 -> R.string.empty_approvals_pending
                state.selectedTabIndex == 1 -> R.string.empty_approvals_approved
                else -> R.string.empty_approvals_rejected
            }
            binding.tvEmptyTitle.setText(titleRes)
            binding.tvEmptySubtitle.visibility = if (state.selectedTabIndex == 0 && state.selectedTypeFilter != ApprovalsHubTypeFilter.LOCKS) {
                binding.tvEmptySubtitle.setText(R.string.approvals_empty_pending_subtitle)
                View.VISIBLE
            } else View.GONE
        }
    }

    private fun scrollToTargetIfNeeded() {
        if (isFinishing || isDestroyed) return
        val latest = viewModel.uiState.value
        if (latest.hasScrolledToTarget) return
        val rows = adapter.currentList
        val targetIndex = rows.indexOfFirst { row ->
            val item = (row as? GuardianApprovalsRow.RequestRow)?.item ?: return@indexOfFirst false
            val wardMatch = latest.targetWardId.isNullOrBlank() || item.wardId == latest.targetWardId || item.wardId == latest.canonicalTargetWardId
            when {
                !latest.targetLockId.isNullOrBlank() -> item is GuardianApprovalHubItem.LockUnlockItem && item.request.targetId == latest.targetLockId && wardMatch
                !latest.targetPackage.isNullOrBlank() -> item is GuardianApprovalHubItem.AppApprovalItem && item.model.packageName == latest.targetPackage && wardMatch
                else -> false
            }
        }
        if (targetIndex in 0 until adapter.itemCount) {
            viewModel.markScrolledToTarget()
            binding.rvApprovals.smoothScrollToPosition(targetIndex)
        }
    }

    override fun onStop() {
        skeletonAnimator?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        skeletonAnimator?.cancel()
        skeletonAnimator = null
        if (::binding.isInitialized) {
            for (i in 0 until binding.rvApprovals.childCount) {
                val holder = binding.rvApprovals.getChildViewHolder(binding.rvApprovals.getChildAt(i))
                if (holder is GuardianApprovalAppViewHolder) holder.cancelIconLoad()
            }
            binding.rvApprovals.adapter = null
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_INITIAL_WARD_ID = "extra_initial_ward_id"
        const val EXTRA_TARGET_PACKAGE = "extra_target_package"
        const val EXTRA_TARGET_LOCK_ID = "extra_target_lock_id"
    }
}
