package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.common.smoothScrollChipIntoCenter
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

class GuardianApprovalsHubActivity : AppCompatActivity() {

    private lateinit var toolbar: MaterialToolbar
    private lateinit var tabLayout: TabLayout
    private lateinit var scrollTypeFilter: HorizontalScrollView
    private lateinit var chipGroupTypeFilter: ChipGroup
    private lateinit var chipFilterAll: Chip
    private lateinit var chipFilterApps: Chip
    private lateinit var chipFilterLocks: Chip
    private lateinit var scrollWardFilter: HorizontalScrollView
    private lateinit var chipGroupWards: ChipGroup
    private lateinit var rvApprovals: RecyclerView
    private lateinit var progressBar: ProgressBar
    private lateinit var layoutEmptyState: LinearLayout
    private lateinit var ivEmptyIcon: ImageView
    private lateinit var tvEmptyTitle: TextView

    private lateinit var adapter: GuardianApprovalsAdapter
    private val viewModel: GuardianApprovalsHubViewModel by viewModel()
    private var isProgrammaticTabUpdate = false
    private var isProgrammaticChipUpdate = false
    private var isProgrammaticTypeChipUpdate = false
    private var lastRenderedWardsFilter: List<Pair<String, String>> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_guardian_approvals_hub)

        applyWindowInsets()
        initViews()
        setupConfirmDialogResultListener()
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
        viewModel.initialize(
            targetWardId = intent.getStringExtra(EXTRA_WARD_ID),
            targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE),
            forceReset = true,
            targetLockId = intent.getStringExtra(EXTRA_TARGET_LOCK_ID),
            initialWardFilterId = intent.getStringExtra(EXTRA_INITIAL_WARD_ID)
        )
    }

    private fun applyWindowInsets() {
        findViewById<View>(R.id.layoutRootApprovalsHub)?.let { root ->
            ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
                val insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
                windowInsets
            }
        }
    }

    private fun initViews() {
        toolbar = findViewById(R.id.toolbar)
        toolbar.setTitle(R.string.title_approvals_hub)
        toolbar.setNavigationOnClickListener { finish() }

        tabLayout = findViewById(R.id.tabLayoutApprovals)
        scrollTypeFilter = findViewById(R.id.scrollTypeFilter)
        chipGroupTypeFilter = findViewById(R.id.chipGroupTypeFilter)
        chipFilterAll = findViewById(R.id.chipFilterAll)
        chipFilterApps = findViewById(R.id.chipFilterApps)
        chipFilterLocks = findViewById(R.id.chipFilterLocks)
        scrollWardFilter = findViewById(R.id.scrollWardFilter)
        chipGroupWards = findViewById(R.id.chipGroupWards)
        rvApprovals = findViewById(R.id.rvApprovals)
        progressBar = findViewById(R.id.progressBar)
        layoutEmptyState = findViewById(R.id.layoutEmptyState)
        ivEmptyIcon = findViewById(R.id.ivEmptyIcon)
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
    }

    private fun setupConfirmDialogResultListener() {
        supportFragmentManager.setFragmentResultListener(REQ_CONFIRM_REJECT_OR_REVOKE, this) { _, result ->
            if (result.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                return@setFragmentResultListener
            }
            val payload = result.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD) ?: return@setFragmentResultListener
            val wardId = payload.getString(EXTRA_CONFIRM_WARD_ID) ?: return@setFragmentResultListener
            val packageName = payload.getString(EXTRA_CONFIRM_PACKAGE) ?: return@setFragmentResultListener
            val targetItem = viewModel.uiState.value.allApprovals.firstOrNull {
                it.wardId == wardId && it.packageName == packageName
            } ?: return@setFragmentResultListener
            viewModel.resolveApproval(targetItem, approve = false)
        }
        supportFragmentManager.setFragmentResultListener(REQ_CONFIRM_REMOVE_LOCK, this) { _, result ->
            if (result.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                return@setFragmentResultListener
            }
            val payload = result.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD) ?: return@setFragmentResultListener
            val wardId = payload.getString(EXTRA_CONFIRM_WARD_ID) ?: return@setFragmentResultListener
            val targetLockId = payload.getString(EXTRA_CONFIRM_LOCK_ID) ?: return@setFragmentResultListener
            val targetItem = viewModel.uiState.value.allLockRequests.firstOrNull {
                it.wardId == wardId && it.request.targetId == targetLockId
            } ?: return@setFragmentResultListener
            if (targetItem.request.status != UnlockRequestStatus.PENDING) return@setFragmentResultListener
            viewModel.resolveLockUnlockRequest(targetItem, approve = true, removeLock = true)
        }
        supportFragmentManager.setFragmentResultListener(REQ_CONFIRM_REJECT_LOCK, this) { _, result ->
            if (result.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                return@setFragmentResultListener
            }
            val payload = result.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD) ?: return@setFragmentResultListener
            val wardId = payload.getString(EXTRA_CONFIRM_WARD_ID) ?: return@setFragmentResultListener
            val targetLockId = payload.getString(EXTRA_CONFIRM_LOCK_ID) ?: return@setFragmentResultListener
            val targetItem = viewModel.uiState.value.allLockRequests.firstOrNull {
                it.wardId == wardId && it.request.targetId == targetLockId
            } ?: return@setFragmentResultListener
            if (targetItem.request.status != UnlockRequestStatus.PENDING) return@setFragmentResultListener
            viewModel.resolveLockUnlockRequest(targetItem, approve = false, removeLock = false)
        }
    }

    private fun showRejectOrRevokeConfirmation(item: WardApprovalModel, isRevoke: Boolean) {
        if (isFinishing || isDestroyed) return
        val titleRes = if (isRevoke) R.string.dialog_confirm_revoke_app_title else R.string.dialog_confirm_reject_app_title
        val msgRes = if (isRevoke) R.string.dialog_confirm_revoke_app_msg else R.string.dialog_confirm_reject_app_msg
        val positiveRes = if (isRevoke) R.string.btn_revoke_approval else R.string.btn_reject_app
        val payload = Bundle().apply {
            putString(EXTRA_CONFIRM_WARD_ID, item.wardId)
            putString(EXTRA_CONFIRM_PACKAGE, item.packageName)
        }
        supportFragmentManager.showSafely("confirm_reject_or_revoke_${item.wardId}_${item.packageName}") {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_REJECT_OR_REVOKE,
                titleRes = titleRes,
                messageText = getString(msgRes, item.appName, item.wardName),
                positiveRes = positiveRes,
                negativeRes = R.string.dialog_btn_cancel,
                positiveDanger = true,
                payload = payload
            )
        }
    }

    private fun showRemoveLockConfirmation(item: GuardianApprovalHubItem.LockUnlockItem) {
        if (isFinishing || isDestroyed) return
        val locales = resources.configuration.locales
        val isEnglish = (if (locales.size() > 0) locales[0].language else "ar")
            .startsWith("en", ignoreCase = true)
        val req = item.request
        val targetLabel = req.localizedTargetLabel(isArabic = !isEnglish)
        val payload = Bundle().apply {
            putString(EXTRA_CONFIRM_WARD_ID, item.wardId)
            putString(EXTRA_CONFIRM_LOCK_ID, req.targetId)
        }
        supportFragmentManager.showSafely("confirm_remove_lock_${item.wardId}_${req.targetId}") {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_REMOVE_LOCK,
                titleRes = R.string.dialog_confirm_remove_lock_title,
                messageText = getString(R.string.dialog_confirm_remove_lock_msg, targetLabel, item.wardName),
                positiveRes = R.string.approvals_lock_btn_remove_lock,
                negativeRes = R.string.dialog_btn_cancel,
                positiveDanger = true,
                payload = payload
            )
        }
    }

    private fun showRejectLockConfirmation(item: GuardianApprovalHubItem.LockUnlockItem) {
        if (isFinishing || isDestroyed) return
        val locales = resources.configuration.locales
        val isEnglish = (if (locales.size() > 0) locales[0].language else "ar")
            .startsWith("en", ignoreCase = true)
        val req = item.request
        val targetLabel = req.localizedTargetLabel(isArabic = !isEnglish)
        val payload = Bundle().apply {
            putString(EXTRA_CONFIRM_WARD_ID, item.wardId)
            putString(EXTRA_CONFIRM_LOCK_ID, req.targetId)
        }
        supportFragmentManager.showSafely("confirm_reject_lock_${item.wardId}_${req.targetId}") {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_REJECT_LOCK,
                titleRes = R.string.dialog_confirm_reject_lock_title,
                messageText = getString(R.string.dialog_confirm_reject_lock_msg, targetLabel, item.wardName),
                positiveRes = R.string.btn_reject_app,
                negativeRes = R.string.dialog_btn_cancel,
                positiveDanger = true,
                payload = payload
            )
        }
    }

    private fun setupRecyclerView() {
        adapter = GuardianApprovalsAdapter(
            onApproveClick = { item ->
                viewModel.resolveApproval(item, approve = true)
            },
            onRejectClick = { item ->
                showRejectOrRevokeConfirmation(item, isRevoke = false)
            },
            onRevokeClick = { item ->
                showRejectOrRevokeConfirmation(item, isRevoke = true)
            },
            onReApproveClick = { item ->
                viewModel.resolveApproval(item, approve = true)
            },
            onOpenPlayStoreClick = { item ->
                openAppInPlayStore(item.packageName)
            },
            onLockApproveOnceClick = { item ->
                viewModel.resolveLockUnlockRequest(item, approve = true, removeLock = false)
            },
            onLockRejectClick = { item ->
                showRejectLockConfirmation(item)
            },
            onLockRemoveClick = { item ->
                showRemoveLockConfirmation(item)
            }
        )
        rvApprovals.layoutManager = LinearLayoutManager(this)
        rvApprovals.adapter = adapter
        (rvApprovals.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    private fun openAppInPlayStore(packageName: String) {
        val encodedPkg = android.net.Uri.encode(packageName)
        val marketIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$encodedPkg"))
        val webIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=$encodedPkg"))
        try {
            startActivity(marketIntent)
        } catch (_: android.content.ActivityNotFoundException) {
            try {
                startActivity(webIntent)
            } catch (_: android.content.ActivityNotFoundException) {
                HisnFeedback.show(
                    findViewById(R.id.layoutRootApprovalsHub),
                    R.string.error_no_browser_or_store,
                    HisnFeedback.Severity.WARNING
                )
            }
        }
    }

    override fun onDestroy() {
        AppIconResolver.clear()
        super.onDestroy()
    }

    private fun setupListeners() {
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                if (isProgrammaticTabUpdate) return
                tab?.let { viewModel.selectTab(it.position) }
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
        chipGroupTypeFilter.setOnCheckedStateChangeListener { group, checkedIds ->
            if (isProgrammaticTypeChipUpdate) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull()
            if (checkedId != null) {
                group.findViewById<Chip>(checkedId)?.let { scrollTypeFilter.smoothScrollChipIntoCenter(it) }
            }
            val filter = when (checkedId) {
                R.id.chipFilterApps -> ApprovalsHubTypeFilter.APPS
                R.id.chipFilterLocks -> ApprovalsHubTypeFilter.LOCKS
                else -> ApprovalsHubTypeFilter.ALL
            }
            viewModel.selectTypeFilter(filter)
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
                            is ApprovalsHubEvent.ShowToastRes -> {
                                val severity = when (event.resId) {
                                    R.string.toast_approval_granted,
                                    R.string.toast_lock_unlock_approved_once,
                                    R.string.toast_lock_unlock_removed -> HisnFeedback.Severity.SUCCESS
                                    R.string.toast_approval_failed,
                                    R.string.toast_lock_unlock_failed -> HisnFeedback.Severity.ERROR
                                    else -> HisnFeedback.Severity.INFO
                                }
                                HisnFeedback.show(
                                    findViewById(R.id.layoutRootApprovalsHub),
                                    event.resId,
                                    severity
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: GuardianApprovalsHubUiState) {
        progressBar.visibility = if (state.isLoading) View.VISIBLE else View.GONE
        adapter.setInFlightKeys(state.inFlightApprovalKeys)
        renderTypeFilterChips(state)
        renderWardFilterChips(state)
        updateTabBadges(state)

        if (tabLayout.selectedTabPosition != state.selectedTabIndex) {
            isProgrammaticTabUpdate = true
            tabLayout.getTabAt(state.selectedTabIndex)?.select()
            isProgrammaticTabUpdate = false
        }

        filterAndDisplay(state)
    }

    private fun renderTypeFilterChips(state: GuardianApprovalsHubUiState) {
        val targetChipId = when (state.selectedTypeFilter) {
            ApprovalsHubTypeFilter.ALL -> chipFilterAll.id
            ApprovalsHubTypeFilter.APPS -> chipFilterApps.id
            ApprovalsHubTypeFilter.LOCKS -> chipFilterLocks.id
        }
        if (chipGroupTypeFilter.checkedChipId == targetChipId) return
        isProgrammaticTypeChipUpdate = true
        try {
            chipGroupTypeFilter.check(targetChipId)
        } finally {
            isProgrammaticTypeChipUpdate = false
        }
    }

    private fun renderWardFilterChips(state: GuardianApprovalsHubUiState) {
        if (state.availableWards.size <= 1) {
            scrollWardFilter.visibility = View.GONE
            return
        }
        scrollWardFilter.visibility = View.VISIBLE
        if (lastRenderedWardsFilter != state.availableWards) {
            lastRenderedWardsFilter = state.availableWards
            chipGroupWards.setOnCheckedStateChangeListener(null)
            chipGroupWards.removeAllViews()

            val allChip = createFilterChip(getString(R.string.filter_all_wards), null)
            chipGroupWards.addView(allChip)
            for ((wardId, wardName) in state.availableWards) {
                val label = wardName.ifBlank { getString(R.string.status_ward_badge) }
                chipGroupWards.addView(createFilterChip(label, wardId))
            }

            chipGroupWards.setOnCheckedStateChangeListener { group, checkedIds ->
                if (isProgrammaticChipUpdate) return@setOnCheckedStateChangeListener
                val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
                val selectedChip = group.findViewById<Chip>(checkedId) ?: return@setOnCheckedStateChangeListener
                scrollWardFilter.smoothScrollChipIntoCenter(selectedChip)
                val selectedWardId = selectedChip.tag as? String
                viewModel.selectWardFilter(selectedWardId)
            }
        }

        isProgrammaticChipUpdate = true
        try {
            for (i in 0 until chipGroupWards.childCount) {
                val chip = chipGroupWards.getChildAt(i) as? Chip ?: continue
                val chipWardId = chip.tag as? String
                val shouldBeChecked = chipWardId == state.selectedWardFilterId
                if (chip.isChecked != shouldBeChecked) {
                    chip.isChecked = shouldBeChecked
                }
            }
        } finally {
            isProgrammaticChipUpdate = false
        }
    }

    private fun createFilterChip(label: String, wardId: String?): Chip {
        return Chip(this).apply {
            id = View.generateViewId()
            text = label
            tag = wardId
            isCheckable = true
            isClickable = true
        }
    }

    private fun updateTabBadges(state: GuardianApprovalsHubUiState) {
        val pendingCount = state.countForStatus("PENDING")
        val approvedCount = state.countForStatus("APPROVED")
        val rejectedCount = state.countForStatus("REJECTED")

        setTabTextIfChanged(
            0,
            if (pendingCount > 0) "${getString(R.string.tab_approvals_pending)} ($pendingCount)"
            else getString(R.string.tab_approvals_pending)
        )
        setTabTextIfChanged(
            1,
            if (approvedCount > 0) "${getString(R.string.tab_approvals_approved)} ($approvedCount)"
            else getString(R.string.tab_approvals_approved)
        )
        setTabTextIfChanged(
            2,
            if (rejectedCount > 0) "${getString(R.string.tab_approvals_rejected)} ($rejectedCount)"
            else getString(R.string.tab_approvals_rejected)
        )
    }

    private fun setTabTextIfChanged(index: Int, newText: String) {
        val tab = tabLayout.getTabAt(index) ?: return
        if (tab.text?.toString() != newText) {
            tab.text = newText
        }
    }

    private fun filterAndDisplay(state: GuardianApprovalsHubUiState) {
        val filtered = state.filteredItemsForSelectedTab()
        if (filtered.isEmpty() && !state.isLoading) {
            rvApprovals.visibility = View.GONE
            layoutEmptyState.visibility = View.VISIBLE
            tvEmptyTitle.text = when {
                state.selectedTabIndex == 0 && state.selectedTypeFilter == ApprovalsHubTypeFilter.LOCKS ->
                    getString(R.string.empty_approvals_locks_pending)
                state.selectedTabIndex == 1 && state.selectedTypeFilter == ApprovalsHubTypeFilter.LOCKS ->
                    getString(R.string.empty_approvals_locks_approved)
                state.selectedTabIndex == 2 && state.selectedTypeFilter == ApprovalsHubTypeFilter.LOCKS ->
                    getString(R.string.empty_approvals_locks_rejected)
                state.selectedTabIndex == 0 -> getString(R.string.empty_approvals_pending)
                state.selectedTabIndex == 1 -> getString(R.string.empty_approvals_approved)
                else -> getString(R.string.empty_approvals_rejected)
            }
            adapter.submitList(emptyList())
        } else if (filtered.isEmpty()) {
            rvApprovals.visibility = View.GONE
            layoutEmptyState.visibility = View.GONE
            adapter.submitList(emptyList())
        } else {
            layoutEmptyState.visibility = View.GONE
            rvApprovals.visibility = View.VISIBLE
            adapter.submitList(filtered) {
                if (state.hasScrolledToTarget) return@submitList
                val targetIndex = when {
                    !state.targetLockId.isNullOrBlank() -> filtered.indexOfFirst { item ->
                        item is GuardianApprovalHubItem.LockUnlockItem &&
                            item.request.targetId == state.targetLockId &&
                            matchesTargetWard(item.wardId, state)
                    }
                    !state.targetPackage.isNullOrBlank() -> filtered.indexOfFirst { item ->
                        item is GuardianApprovalHubItem.AppApprovalItem &&
                            item.model.packageName == state.targetPackage &&
                            matchesTargetWard(item.wardId, state)
                    }
                    else -> -1
                }
                if (targetIndex >= 0) {
                    viewModel.markScrolledToTarget()
                    rvApprovals.smoothScrollToPosition(targetIndex)
                }
            }
        }
    }

    private fun matchesTargetWard(wardId: String, state: GuardianApprovalsHubUiState): Boolean =
        state.targetWardId.isNullOrBlank() ||
            wardId == state.targetWardId ||
            wardId == state.canonicalTargetWardId

    companion object {
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_INITIAL_WARD_ID = "extra_initial_ward_id"
        const val EXTRA_TARGET_PACKAGE = "extra_target_package"
        const val EXTRA_TARGET_LOCK_ID = "extra_target_lock_id"
        private const val REQ_CONFIRM_REJECT_OR_REVOKE = "req_confirm_reject_or_revoke"
        private const val REQ_CONFIRM_REMOVE_LOCK = "req_confirm_remove_lock"
        private const val REQ_CONFIRM_REJECT_LOCK = "req_confirm_reject_lock"
        private const val EXTRA_CONFIRM_WARD_ID = "extra_confirm_ward_id"
        private const val EXTRA_CONFIRM_PACKAGE = "extra_confirm_package"
        private const val EXTRA_CONFIRM_LOCK_ID = "extra_confirm_lock_id"
    }
}
