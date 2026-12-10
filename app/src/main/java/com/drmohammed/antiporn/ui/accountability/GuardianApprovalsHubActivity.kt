package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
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
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

class GuardianApprovalsHubActivity : AppCompatActivity() {

    private lateinit var toolbar: MaterialToolbar
    private lateinit var tabLayout: TabLayout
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
            forceReset = false
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.initialize(
            targetWardId = intent.getStringExtra(EXTRA_WARD_ID),
            targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE),
            forceReset = true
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
        toolbar.setNavigationOnClickListener { finish() }

        tabLayout = findViewById(R.id.tabLayoutApprovals)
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
    }

    private fun showRejectOrRevokeConfirmation(item: WardApprovalModel, isRevoke: Boolean) {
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
                negativeRes = android.R.string.cancel,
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
                Toast.makeText(this, R.string.error_no_browser_or_store, Toast.LENGTH_SHORT).show()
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
                                Toast.makeText(
                                    this@GuardianApprovalsHubActivity,
                                    event.resId,
                                    Toast.LENGTH_SHORT
                                ).show()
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
        renderWardFilterChips(state)
        updateTabBadges(state)

        if (tabLayout.selectedTabPosition != state.selectedTabIndex) {
            isProgrammaticTabUpdate = true
            tabLayout.getTabAt(state.selectedTabIndex)?.select()
            isProgrammaticTabUpdate = false
        }

        filterAndDisplay(state)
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
        val filtered = state.filteredApprovalsForSelectedTab()
        if (filtered.isEmpty() && !state.isLoading) {
            rvApprovals.visibility = View.GONE
            layoutEmptyState.visibility = View.VISIBLE
            tvEmptyTitle.text = when (state.selectedTabIndex) {
                0 -> getString(R.string.empty_approvals_pending)
                1 -> getString(R.string.empty_approvals_approved)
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
                if (!state.hasScrolledToTarget && !state.targetPackage.isNullOrBlank()) {
                    val targetIndex = filtered.indexOfFirst {
                        it.packageName == state.targetPackage &&
                            (state.targetWardId.isNullOrBlank() ||
                                it.wardId == state.targetWardId ||
                                it.wardId == state.canonicalTargetWardId)
                    }
                    if (targetIndex >= 0) {
                        viewModel.markScrolledToTarget()
                        rvApprovals.smoothScrollToPosition(targetIndex)
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_TARGET_PACKAGE = "extra_target_package"
        private const val REQ_CONFIRM_REJECT_OR_REVOKE = "req_confirm_reject_or_revoke"
        private const val EXTRA_CONFIRM_WARD_ID = "extra_confirm_ward_id"
        private const val EXTRA_CONFIRM_PACKAGE = "extra_confirm_package"
    }
}
