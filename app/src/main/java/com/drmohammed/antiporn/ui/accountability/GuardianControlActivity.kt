package com.drmohammed.antiporn.ui.accountability

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.settings.AiShieldSettingsBottomSheet
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Guardian Control Hub Activity providing 1:1 4-group parity with SelfControlFragment,
 * deduplicated ward header, self-control diff banner, Binder-safe Remote AI Shield sheet,
 * and unified Requests & Approvals Center summary card.
 */
class GuardianControlActivity : AppCompatActivity() {

    private val viewModel: GuardianControlViewModel by viewModel()

    private lateinit var wardId: String
    private lateinit var wardName: String

    private lateinit var rootView: View
    private lateinit var toolbar: MaterialToolbar
    private lateinit var tvWardFullName: TextView
    private lateinit var btnEditWardName: MaterialButton
    private lateinit var ivWardPlusStar: ImageView
    private lateinit var layoutLiveSyncBadge: LinearLayout
    private lateinit var ivLiveSyncIcon: ImageView
    private lateinit var tvLiveSyncText: TextView
    private lateinit var cardOfflineBanner: MaterialCardView
    private lateinit var tvOfflineStatus: TextView
    private lateinit var btnRetryLoadPolicy: MaterialButton
    private lateinit var tvSelfControlDiffSummary: TextView

    private lateinit var cardWardApprovalsSummary: MaterialCardView
    private lateinit var cardWardApprovalsBadge: MaterialCardView
    private lateinit var tvWardApprovalsBadge: TextView
    private lateinit var tvWardApprovalsSummary: TextView
    private lateinit var btnOpenWardApprovalsHub: MaterialButton
    private lateinit var tileSupervisionManagement: MaterialCardView

    private lateinit var alertsViewBinder: GuardianAlertsViewBinder
    private lateinit var liveSyncViewBinder: GuardianLiveSyncViewBinder
    private lateinit var policyTilesViewBinder: GuardianPolicyTilesViewBinder
    private lateinit var activeModesViewBinder: GuardianActiveModesViewBinder

    private var lastEditNameClickTime = 0L
    private var lastTileClickTime = 0L

    private val subScreenLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val resolvedPolicy = RemotePolicyHandoffCache.resolveFromIntent(
                result.data,
                FortressesListActivity.EXTRA_UPDATED_POLICY_JSON
            ) ?: RemotePolicyHandoffCache.resolveFromIntent(
                result.data,
                GuardianSelfControlSettingsActivity.EXTRA_POLICY_JSON
            )
            if (resolvedPolicy != null) {
                viewModel.applyUpdatedPolicyFromSubScreen(resolvedPolicy)
            }
            viewModel.loadWardPolicy()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_guardian_control)

        applyWindowInsets()

        wardId = intent.getStringExtra(EXTRA_WARD_ID) ?: ""
        wardName = intent.getStringExtra(EXTRA_WARD_NAME) ?: getString(R.string.status_ward_badge)

        if (wardId.isBlank()) {
            finish()
            return
        }

        initViews()
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()

        viewModel.initialize(wardId, wardName)
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_EDIT_WARD_NAME, this) { _, bundle ->
            if (!bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) return@setFragmentResultListener
            val newName = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.trim().orEmpty()
            viewModel.renameWard(newName)
        }

        supportFragmentManager.setFragmentResultListener(RemoteTeardownDialogFragment.REQUEST_KEY, this) { _, bundle ->
            when (bundle.getString(RemoteTeardownDialogFragment.RESULT_ACTION)) {
                RemoteTeardownDialogFragment.ACTION_CONFIRM_TEARDOWN -> alertsViewBinder.executeApprovedImmediateTeardown()
                RemoteTeardownDialogFragment.ACTION_CANCEL_PENDING_TEARDOWN -> alertsViewBinder.executeCancelPendingTeardown()
            }
        }

        supportFragmentManager.setFragmentResultListener(SupervisionManagementBottomSheet.REQUEST_KEY, this) { _, bundle ->
            when (bundle.getString(SupervisionManagementBottomSheet.RESULT_ACTION)) {
                SupervisionManagementBottomSheet.ACTION_END_SUPERVISION -> showConfirmEndSupervisionDialog()
                SupervisionManagementBottomSheet.ACTION_START_FULL_TEARDOWN -> alertsViewBinder.openStartTeardownDialog()
                SupervisionManagementBottomSheet.ACTION_CANCEL_PENDING_TEARDOWN -> alertsViewBinder.openCancelTeardownDialog()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_CONFIRM_END_SUPERVISION, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) ==
                ConfirmActionDialogFragment.BUTTON_POSITIVE
            ) {
                viewModel.revokeSupervision()
            }
        }

        supportFragmentManager.setFragmentResultListener(
            AccountabilityDialogsHelper.REQ_REVOKE_UNVERIFIED,
            this
        ) { _, bundle ->
            when (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)) {
                ConfirmActionDialogFragment.BUTTON_POSITIVE -> viewModel.removeWardFromListOnly()
                ConfirmActionDialogFragment.BUTTON_NEGATIVE -> viewModel.revokeSupervision()
            }
        }

        supportFragmentManager.setFragmentResultListener(
            AiShieldSettingsBottomSheet.RESULT_KEY_REMOTE_AI_SAVED,
            this
        ) { _, bundle ->
            val resultWardId = bundle.getString(AiShieldSettingsBottomSheet.RESULT_REMOTE_WARD_ID)
            val activeWardId = viewModel.uiState.value.wardId.ifBlank { wardId }
            if (!resultWardId.isNullOrBlank() && resultWardId != activeWardId) {
                return@setFragmentResultListener
            }
            val enabled = if (bundle.containsKey(AiShieldSettingsBottomSheet.RESULT_REMOTE_AI_ENABLED)) {
                bundle.getBoolean(AiShieldSettingsBottomSheet.RESULT_REMOTE_AI_ENABLED)
            } else {
                null
            }
            val sensitivity = if (bundle.containsKey(AiShieldSettingsBottomSheet.RESULT_REMOTE_AI_SENSITIVITY)) {
                bundle.getString(AiShieldSettingsBottomSheet.RESULT_REMOTE_AI_SENSITIVITY)
            } else {
                null
            }
            val protectionLevel = if (bundle.containsKey(AiShieldSettingsBottomSheet.RESULT_REMOTE_AI_PROTECTION_LEVEL)) {
                bundle.getString(AiShieldSettingsBottomSheet.RESULT_REMOTE_AI_PROTECTION_LEVEL)
            } else {
                null
            }
            val baseEnabled = if (bundle.containsKey(AiShieldSettingsBottomSheet.RESULT_REMOTE_BASE_ENABLED)) {
                bundle.getBoolean(AiShieldSettingsBottomSheet.RESULT_REMOTE_BASE_ENABLED)
            } else {
                null
            }
            val baseSensitivity = bundle.getString(AiShieldSettingsBottomSheet.RESULT_REMOTE_BASE_SENSITIVITY)
            val baseProtectionLevel = bundle.getString(AiShieldSettingsBottomSheet.RESULT_REMOTE_BASE_PROTECTION_LEVEL)
            viewModel.updateScreenAiSettingsFromSheet(
                enabled = enabled,
                sensitivity = sensitivity,
                protectionLevel = protectionLevel,
                targetWardIdOverride = resultWardId,
                baseEnabledOverride = baseEnabled,
                baseSensitivityOverride = baseSensitivity,
                baseProtectionLevelOverride = baseProtectionLevel
            )
        }
    }

    private fun applyWindowInsets() {
        findViewById<View>(R.id.layoutRootGuardianControl)?.let { root ->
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
        rootView = findViewById(R.id.layoutRootGuardianControl)
        toolbar = findViewById(R.id.toolbarGuardianControl)
        toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        tvWardFullName = findViewById(R.id.tvWardFullName)
        btnEditWardName = findViewById(R.id.btnEditWardName)
        ivWardPlusStar = findViewById(R.id.ivWardPlusStar)
        updateWardTitle(wardName)

        layoutLiveSyncBadge = findViewById(R.id.layoutLiveSyncBadge)
        ivLiveSyncIcon = findViewById(R.id.ivLiveSyncIcon)
        tvLiveSyncText = findViewById(R.id.tvLiveSyncText)
        liveSyncViewBinder = GuardianLiveSyncViewBinder(
            activity = this,
            layoutLiveSyncBadge = layoutLiveSyncBadge,
            ivLiveSyncIcon = ivLiveSyncIcon,
            tvLiveSyncText = tvLiveSyncText
        )

        cardOfflineBanner = findViewById(R.id.cardOfflineBanner)
        tvOfflineStatus = findViewById(R.id.tvOfflineStatus)
        btnRetryLoadPolicy = findViewById(R.id.btnRetryLoadPolicy)
        tvSelfControlDiffSummary = findViewById(R.id.tvSelfControlDiffSummary)

        cardWardApprovalsSummary = findViewById(R.id.cardWardApprovalsSummary)
        cardWardApprovalsBadge = findViewById(R.id.cardWardApprovalsBadge)
        tvWardApprovalsBadge = findViewById(R.id.tvWardApprovalsBadge)
        tvWardApprovalsSummary = findViewById(R.id.tvWardApprovalsSummary)
        btnOpenWardApprovalsHub = findViewById(R.id.btnOpenWardApprovalsHub)
        tileSupervisionManagement = findViewById(R.id.tileSupervisionManagement)

        alertsViewBinder = GuardianAlertsViewBinder(
            activity = this,
            cardSelfControlAlertBanner = findViewById(R.id.cardSelfControlAlertBanner),
            tvSelfControlAlertMsg = findViewById(R.id.tvSelfControlAlertMsg),
            btnRevertSelfControlChanges = findViewById(R.id.btnRevertSelfControlChanges),
            btnDismissSelfControlAlert = findViewById(R.id.btnDismissSelfControlAlert),
            cardBreakoutAlertBanner = findViewById(R.id.cardBreakoutAlertBanner),
            tvBreakoutAlertMsg = findViewById(R.id.tvBreakoutAlertMsg),
            btnRejectBreakout = findViewById(R.id.btnRejectBreakout),
            wardNameProvider = { viewModel.uiState.value.wardName },
            wardIdProvider = { viewModel.uiState.value.wardId },
            wardPairingCodeProvider = { viewModel.uiState.value.wardPairingCode },
            policyProvider = { viewModel.uiState.value.currentPolicy },
            isSelfControlAllowedProvider = { viewModel.uiState.value.isSelfControlAllowed },
            onPolicyReverted = { reverted -> viewModel.onPolicyReverted(reverted) },
            onPolicyAcknowledged = { acknowledged -> viewModel.onPolicyAcknowledged(acknowledged) },
            onStartImmediateTeardown = { viewModel.executeApprovedImmediateTeardown() },
            onCancelPendingTeardown = { viewModel.executeCancelPendingTeardown() }
        )

        policyTilesViewBinder = GuardianPolicyTilesViewBinder(
            activity = this,
            stateProvider = { viewModel.uiState.value },
            onLaunchSubScreen = { intentProvider -> launchSubScreen(intentProvider) },
            onOpenAiShieldSheet = { state -> openRemoteAiShieldSheet(state) }
        )
        activeModesViewBinder = GuardianActiveModesViewBinder(
            activity = this,
            onUnlockModeRequested = { target -> viewModel.unlockWardActiveMode(target) }
        )
    }

    private fun setupListeners() {
        alertsViewBinder.setupListeners()
        policyTilesViewBinder.setupListeners()

        btnEditWardName.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastEditNameClickTime < 800L) return@setOnClickListener
            lastEditNameClickTime = now
            showEditWardNameDialog()
        }

        btnRetryLoadPolicy.setOnClickListener {
            btnRetryLoadPolicy.isEnabled = false
            viewModel.loadWardPolicy()
        }

        val openApprovalsHub = View.OnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTileClickTime < 600L) return@OnClickListener
            lastTileClickTime = now
            val currentWardId = viewModel.uiState.value.wardId.ifBlank { wardId }
            val intent = Intent(this, GuardianApprovalsHubActivity::class.java).apply {
                putExtra(GuardianApprovalsHubActivity.EXTRA_INITIAL_WARD_ID, currentWardId)
            }
            startActivity(intent)
        }
        cardWardApprovalsSummary.setOnClickListener(openApprovalsHub)

        tileSupervisionManagement.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTileClickTime < 600L) return@setOnClickListener
            lastTileClickTime = now
            val state = viewModel.uiState.value
            if (state.isLoading || state.initialPolicySnapshot == null) return@setOnClickListener
            if (state.isSaving) {
                HisnFeedback.show(
                    rootView,
                    R.string.guardian_policy_save_in_progress,
                    HisnFeedback.Severity.WARNING
                )
                return@setOnClickListener
            }
            val currentPolicy = state.currentPolicy
            val isPendingTeardown = (
                currentPolicy.deactivationStatus == DevicePolicyBundle.DEACTIVATION_STATUS_PENDING &&
                    (currentPolicy.remoteTeardownRequestedAt ?: 0L) > 0L
                ) || state.hasPendingLocalTeardown
            supportFragmentManager.showSafely(SupervisionManagementBottomSheet.TAG) {
                SupervisionManagementBottomSheet.newInstance(
                    wardId = state.wardId.ifBlank { wardId },
                    wardName = state.wardName.ifBlank { wardName },
                    pairingCode = state.wardPairingCode,
                    isPendingTeardown = isPendingTeardown
                )
            }
        }
    }

    private fun showConfirmEndSupervisionDialog() {
        val state = viewModel.uiState.value
        val identity = WardIdentityFormatter.formatWardIdentity(
            name = state.wardName.ifBlank { wardName },
            wardId = state.wardId.ifBlank { wardId },
            pairingCode = state.wardPairingCode,
            fallbackName = getString(R.string.status_ward_badge)
        )
        supportFragmentManager.showSafely(TAG_CONFIRM_END_SUPERVISION) {
            com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_END_SUPERVISION,
                titleRes = R.string.dialog_revoke_ward_title,
                messageText = getString(R.string.dialog_revoke_ward_msg, identity),
                positiveRes = R.string.btn_end_supervision,
                negativeRes = R.string.dialog_btn_cancel
            )
        }
    }

    private fun openRemoteAiShieldSheet(state: GuardianControlUiState) {
        if (state.isLoading || state.initialPolicySnapshot == null) {
            if (!state.isLoading && state.isAccessDenied) {
                HisnFeedback.show(
                    rootView,
                    R.string.guardian_access_denied_banner_desc,
                    HisnFeedback.Severity.WARNING
                )
            } else if (!state.isLoading && state.isOffline) {
                HisnFeedback.show(
                    rootView,
                    R.string.toast_offline_policy_edit_note,
                    HisnFeedback.Severity.WARNING
                )
            }
            return
        }
        if (state.isSaving) {
            HisnFeedback.show(
                rootView,
                R.string.guardian_policy_save_in_progress,
                HisnFeedback.Severity.WARNING
            )
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastTileClickTime < 600L) return
        lastTileClickTime = now

        val currentPolicy = state.currentPolicy
        supportFragmentManager.showSafely(AiShieldSettingsBottomSheet.TAG) {
            AiShieldSettingsBottomSheet.newRemoteInstance(
                wardId = state.wardId,
                initialEnabled = currentPolicy.isScreenAiEnabledGlobally,
                initialSensitivity = currentPolicy.screenAiSensitivity,
                initialProtectionLevel = currentPolicy.screenAiProtectionLevel
            )
        }
    }

    private fun launchSubScreen(intentProvider: () -> Intent) {
        val state = viewModel.uiState.value
        if (state.isLoading || state.initialPolicySnapshot == null) {
            if (!state.isLoading && state.isAccessDenied) {
                HisnFeedback.show(
                    rootView,
                    R.string.guardian_access_denied_banner_desc,
                    HisnFeedback.Severity.WARNING
                )
            } else if (!state.isLoading && state.isOffline) {
                HisnFeedback.show(
                    rootView,
                    R.string.toast_offline_policy_edit_note,
                    HisnFeedback.Severity.WARNING
                )
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastTileClickTime < 600L) return
        lastTileClickTime = now
        subScreenLauncher.launch(intentProvider())
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderUiState(state)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        handleEvent(event)
                    }
                }
                launch {
                    while (isActive) {
                        delay(1_000L)
                        val state = viewModel.uiState.value
                        if (activeModesViewBinder.needsCountdownTick(state)) {
                            activeModesViewBinder.render(state)
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.pendingUnverifiedRevoke.collect { pending ->
                    if (pending == null || isFinishing || isDestroyed) return@collect
                    val state = viewModel.uiState.value
                    val resolvedWardId = pending.wardId.ifBlank { state.wardId.ifBlank { wardId } }
                    val identity = WardIdentityFormatter.formatWardIdentity(
                        name = pending.wardName.ifBlank { state.wardName.ifBlank { wardName } },
                        wardId = resolvedWardId,
                        pairingCode = state.wardPairingCode,
                        fallbackName = getString(R.string.status_ward_badge)
                    )
                    val shown = AccountabilityDialogsHelper.showRevokeUnverifiedDialog(
                        fragmentManager = supportFragmentManager,
                        context = this@GuardianControlActivity,
                        wardId = resolvedWardId,
                        wardDisplayName = identity
                    )
                    if (shown) {
                        viewModel.consumePendingUnverifiedRevoke()
                    }
                }
            }
        }
    }

    private fun renderUiState(state: GuardianControlUiState) {
        updateWardTitle(state.wardName)
        ivWardPlusStar.isVisible = state.isWardPlusBadgeVisible
        cardOfflineBanner.visibility =
            if (state.isOffline || state.isAccessDenied || state.hasPendingRemoteWrites) View.VISIBLE else View.GONE
        tvOfflineStatus.text = when {
            state.isAccessDenied -> getString(R.string.guardian_access_denied_banner_desc)
            state.hasPendingRemoteWrites -> getString(R.string.guardian_pending_writes_banner_desc)
            else -> {
                val now = TrustedTimeProvider.currentTimeMillis(this)
                val refTs = if (state.lastServerSyncWallMs > 0L) state.lastServerSyncWallMs else state.lastAcknowledgedAt
                val minutesAgo = if (refTs > 0L && now > refTs) (now - refTs) / 60000L else 0L
                if (minutesAgo >= 1L) {
                    getString(R.string.guardian_offline_last_received_minutes, minutesAgo)
                } else {
                    getString(R.string.guardian_offline_last_received_now)
                }
            }
        }
        btnRetryLoadPolicy.isEnabled = !state.isLoading

        val policyReady = !state.isLoading && state.initialPolicySnapshot != null
        policyTilesViewBinder.renderPolicyReadyState(policyReady)
        policyTilesViewBinder.renderSummaries(state.hubSummaries)
        policyTilesViewBinder.renderLockPills(state)

        renderApprovalsSummaryCard(state.pendingApprovalsCount, state.hasApprovalsCountError)
        activeModesViewBinder.render(state)
        alertsViewBinder.renderPolicyAlerts(state.currentPolicy)
        alertsViewBinder.setInputsEnabled(!state.isSaving)
        tileSupervisionManagement.isEnabled = policyReady && !state.isSaving
        renderSelfControlDiffSummary(state.selfControlDiffLines)
        activeModesViewBinder.renderWardCapabilityAlert(state)

        liveSyncViewBinder.updateLiveSyncBadge(
            version = state.version,
            acknowledgedVersion = state.acknowledgedVersion,
            lastAcknowledgedAt = state.lastAcknowledgedAt,
            lastHeartbeat = state.lastHeartbeat,
            isGuardianOffline = state.isOffline,
            hasPendingWrites = state.hasPendingRemoteWrites,
            lastServerSyncWallMs = state.lastServerSyncWallMs
        )
    }

    private fun renderApprovalsSummaryCard(pendingCount: Int, hasError: Boolean) {
        when {
            pendingCount > 0 -> {
                cardWardApprovalsBadge.isVisible = true
                tvWardApprovalsBadge.text = HisnNumberFormatter.formatBadgeCount(this, pendingCount)
                tvWardApprovalsSummary.text = HisnNumberFormatter.localizeDigits(
                    this,
                    resources.getQuantityString(
                        R.plurals.guardian_approvals_card_pending_count,
                        pendingCount,
                        pendingCount
                    )
                )
            }
            hasError -> {
                cardWardApprovalsBadge.isVisible = false
                tvWardApprovalsSummary.setText(R.string.error_loading_pending_apps)
            }
            else -> {
                cardWardApprovalsBadge.isVisible = false
                tvWardApprovalsSummary.setText(R.string.guardian_approvals_card_empty)
            }
        }
    }

    private fun renderSelfControlDiffSummary(diffLines: List<String>) {
        if (diffLines.isEmpty()) {
            tvSelfControlDiffSummary.isVisible = false
            tvSelfControlDiffSummary.text = ""
        } else {
            tvSelfControlDiffSummary.isVisible = true
            val header = getString(R.string.guardian_self_control_diff_header)
            tvSelfControlDiffSummary.text = buildString {
                append(header)
                for (line in diffLines) {
                    append('\n')
                    append(line)
                }
            }
        }
    }

    private fun updateWardTitle(name: String) {
        val displayName = name.trim().ifBlank { getString(R.string.status_ward_badge) }
        toolbar.title = getString(R.string.title_guardian_control_short)
        tvWardFullName.text = displayName
    }

    private fun handleEvent(event: GuardianControlEvent) {
        when (event) {
            is GuardianControlEvent.ShowFeedbackRes -> {
                HisnFeedback.show(rootView, event.resId, event.severity)
            }
            is GuardianControlEvent.ShowActionFeedbackRes -> {
                HisnFeedback.show(
                    rootView,
                    event.resId,
                    event.severity,
                    actionTextRes = event.actionResId,
                    onAction = { viewModel.loadWardPolicy() }
                )
            }
            is GuardianControlEvent.ShowFeedbackString -> {
                HisnFeedback.show(rootView, event.message, event.severity)
            }
            is GuardianControlEvent.WardTeardownCompleted -> {
                Toast.makeText(
                    applicationContext,
                    getString(R.string.toast_guardian_remote_teardown_completed),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
            is GuardianControlEvent.SupervisionEnded -> {
                Toast.makeText(
                    applicationContext,
                    getString(R.string.toast_guardian_supervision_ended),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
            is GuardianControlEvent.RevokeUnverifiedPermissionDenied -> {
                val state = viewModel.uiState.value
                val resolvedWardId = event.wardId.ifBlank { state.wardId.ifBlank { wardId } }
                val identity = WardIdentityFormatter.formatWardIdentity(
                    name = event.wardName.ifBlank { state.wardName.ifBlank { wardName } },
                    wardId = resolvedWardId,
                    pairingCode = state.wardPairingCode,
                    fallbackName = getString(R.string.status_ward_badge)
                )
                AccountabilityDialogsHelper.showRevokeUnverifiedDialog(
                    fragmentManager = supportFragmentManager,
                    context = this,
                    wardId = resolvedWardId,
                    wardDisplayName = identity
                )
            }
            is GuardianControlEvent.RemovedFromListOnly -> {
                Toast.makeText(
                    applicationContext,
                    getString(R.string.toast_ward_removed_list_only),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun showEditWardNameDialog() {
        val currentName = viewModel.uiState.value.wardName
        supportFragmentManager.showSafely(TAG_EDIT_WARD_NAME) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_EDIT_WARD_NAME,
                titleRes = R.string.dialog_edit_ward_name_title,
                hintRes = R.string.dialog_edit_ward_name_hint,
                initialText = currentName,
                positiveRes = R.string.btn_save,
                negativeRes = R.string.dialog_btn_cancel,
                maxLength = 28,
                singleLine = true
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || isDestroyed) return
        viewModel.startPolicyListener()
    }

    override fun onPause() {
        viewModel.stopPolicyListener()
        super.onPause()
    }

    override fun onDestroy() {
        activeModesViewBinder.onDestroy()
        alertsViewBinder.onDestroy()
        viewModel.stopPolicyListener()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_WARD_NAME = "extra_ward_name"
        private const val REQ_EDIT_WARD_NAME = "req_guardian_edit_ward_name"
        private const val TAG_EDIT_WARD_NAME = "tag_guardian_edit_ward_name"
        private const val REQ_CONFIRM_END_SUPERVISION = "req_guardian_confirm_end_supervision"
        private const val TAG_CONFIRM_END_SUPERVISION = "tag_guardian_confirm_end_supervision"
    }
}
