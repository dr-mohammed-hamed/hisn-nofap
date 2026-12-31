package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.cloud.auth.GoogleAuthManager
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityErrorResolver
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.SupervisionRevocationOutcome
import com.drmohammed.antiporn.databinding.FragmentAccountabilityBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.FloatingNavInsets
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

class AccountabilityFragment : Fragment() {

    interface AccountabilityNavigationListener {
        fun onNavigateToSelfControl()
    }

    private var navListener: AccountabilityNavigationListener? = null
    private var _binding: FragmentAccountabilityBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding invalid outside view lifecycle")
    private val viewModel: AccountabilityViewModel by viewModel()
    private lateinit var googleAuthManager: GoogleAuthManager
    private lateinit var wardsAdapter: AccountabilityWardsAdapter
    private var guardianBinder: AccountabilityGuardianCardBinder? = null
    private var activeWardMenu: PopupMenu? = null
    private var isLinkingGoogle = false
    private var lastOpenedControlWardId: String? = null
    private val clickTimestamps = mutableMapOf<String, Long>()

    override fun onAttach(context: Context) { super.onAttach(context); if (context is AccountabilityNavigationListener) navListener = context }
    override fun onDetach() { super.onDetach(); navListener = null }
    override fun onResume() {
        super.onResume()
        val editedWardId = lastOpenedControlWardId; lastOpenedControlWardId = null
        if (!editedWardId.isNullOrBlank()) viewModel.invalidateWardPolicy(editedWardId)
        viewModel.refreshAll()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentAccountabilityBinding.inflate(inflater, container, false)
        googleAuthManager = GoogleAuthManager.getInstance(requireContext().applicationContext)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        FloatingNavInsets.bindScrollClearance(this, binding.scrollAccountabilityHub)
        guardianBinder = AccountabilityGuardianCardBinder(
            layoutInflater = layoutInflater,
            onPlusBadgeClick = { if (isAdded && _binding != null) AccountabilityDialogsHelper.showPlusSubscriberDialog(childFragmentManager, requireContext(), it) },
            onInitiateBreakout = { if (isAdded && _binding != null && allowClick("breakout", 1000L)) AccountabilityDialogsHelper.showEmergencyBreakoutDialog(childFragmentManager) },
            onCancelBreakout = { if (isAdded && _binding != null && allowClick("cancel_breakout", 1000L)) handleBreakoutAction(it, complete = false) },
            onCompleteBreakout = { if (isAdded && _binding != null && allowClick("complete_breakout", 1000L)) handleBreakoutAction(it, complete = true) }
        )
        setupWardsList()
        setupSwipeRefresh()
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
    }

    private fun setupWardsList() {
        wardsAdapter = AccountabilityWardsAdapter(
            onOpenControl = { partner ->
                if (!isAdded || _binding == null || !allowClick("manage", 800L)) return@AccountabilityWardsAdapter
                lastOpenedControlWardId = partner.id
                startActivity(Intent(requireContext(), GuardianControlActivity::class.java).apply {
                    putExtra(GuardianControlActivity.EXTRA_WARD_ID, partner.id)
                    putExtra(GuardianControlActivity.EXTRA_WARD_NAME, partner.displayName)
                })
            },
            onOpenPendingApprovals = { if (isAdded && _binding != null && allowClick("approvals", 800L)) openApprovalsHub(it.id) },
            onPlusBadgeClick = { if (isAdded && _binding != null) AccountabilityDialogsHelper.showPlusSubscriberDialog(childFragmentManager, requireContext(), it) },
            onOverflowClick = { anchor, partner ->
                if (!isAdded || _binding == null) return@AccountabilityWardsAdapter
                activeWardMenu?.dismiss()
                activeWardMenu = AccountabilityWardMenuHelper.showWardOverflowMenu(
                    anchor = anchor, partner = partner,
                    onRename = { if (isAdded && _binding != null && allowClick("edit_name", 800L)) AccountabilityDialogsHelper.showEditWardNameDialog(childFragmentManager, it) },
                    onCopyCode = ::copyToClipboard,
                    onRevoke = { if (isAdded && _binding != null) AccountabilityDialogsHelper.showRevokeWardDialog(childFragmentManager, requireContext(), it) }
                )
            }
        )
        binding.rvWardsList.layoutManager = LinearLayoutManager(requireContext())
        binding.rvWardsList.itemAnimator = null
        binding.rvWardsList.adapter = wardsAdapter
    }

    private fun setupSwipeRefresh() {
        val sr = binding.swipeRefreshAccountability
        sr.setColorSchemeColors(MaterialColors.getColor(sr, androidx.appcompat.R.attr.colorPrimary))
        sr.setProgressBackgroundColorSchemeColor(MaterialColors.getColor(sr, com.google.android.material.R.attr.colorSurfaceContainer))
        sr.setOnRefreshListener { viewModel.onPullToRefresh() }
    }

    private fun onResult(key: String, block: (Bundle) -> Unit) = childFragmentManager.setFragmentResultListener(key, viewLifecycleOwner) { _, b -> block(b) }

    private fun setupFragmentResultListeners() {
        onResult(AccountabilityDialogsHelper.REQ_ADD_PARTNER) { bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.trim()?.takeIf { it.isNotEmpty() }?.let { performPairing(it, PartnerEntity.ROLE_WARD) }
            } else if (bundle.getBoolean(TextInputDialogFragment.RESULT_CANCELLED, false) && !viewModel.uiState.value.isPairingInProgress) {
                (activity?.application ?: context?.applicationContext)?.let { CloudSyncManager.checkAndAutoRollbackIfUnsupervised(it) }
            }
        }
        onResult(AccountabilityDialogsHelper.REQ_EDIT_WARD_NAME) { bundle ->
            if (!bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) return@onResult
            val payload = bundle.getBundle(TextInputDialogFragment.RESULT_PAYLOAD) ?: return@onResult
            val partnerId = payload.getString(AccountabilityDialogsHelper.KEY_PARTNER_ID).orEmpty()
            val originalName = payload.getString(AccountabilityDialogsHelper.KEY_ORIGINAL_NAME).orEmpty()
            val newName = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.trim().orEmpty()
            if (partnerId.isNotBlank() && newName.isNotBlank() && newName != originalName) {
                viewModel.renamePartner(partnerId, newName, PartnerEntity.ROLE_WARD) { result ->
                    if (!isAdded || _binding == null) return@renamePartner
                    result.onSuccess { showFeedback(R.string.toast_name_saved, HisnFeedback.Severity.SUCCESS) }
                        .onFailure { e -> Timber.tag(TAG).e(e, "Failed to rename partner"); showFeedback(getString(R.string.toast_partner_failed, getString(R.string.error_unknown)), HisnFeedback.Severity.ERROR) }
                }
            }
        }
        onResult(AccountabilityDialogsHelper.REQ_EMERGENCY_BREAKOUT) { bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) return@onResult
            viewModel.requestEmergencyBreakout { result ->
                if (isAdded && _binding != null) result.fold(
                    onSuccess = { showFeedback(R.string.toast_breakout_requested, HisnFeedback.Severity.INFO) },
                    onFailure = { err -> Timber.tag(TAG).w(err, "Breakout request failed"); showFeedback(AccountabilityErrorResolver.resolveMessage(requireContext(), err), HisnFeedback.Severity.ERROR) }
                )
            }
        }
        AccountabilityDialogsHelper.registerRevokeResultListeners(childFragmentManager, viewLifecycleOwner, ::performRevokeWard) { partnerId ->
            viewModel.removeWardFromListOnly(partnerId) { result ->
                if (isAdded && _binding != null) result.fold(
                    onSuccess = { showFeedback(R.string.toast_ward_removed_list_only, HisnFeedback.Severity.INFO) },
                    onFailure = { err -> Timber.tag(TAG).w(err, "Remove ward from list only failed"); showFeedback(getString(R.string.toast_partner_delete_failed, AccountabilityErrorResolver.resolveMessage(requireContext(), err)), HisnFeedback.Severity.ERROR) }
                )
            }
        }
        onResult(AccountabilityDialogsHelper.REQ_PROMPT_ACCOUNT_SECURITY) { bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) handleGoogleSecurityLinking()
        }
    }

    private fun performRevokeWard(partnerId: String) {
        viewModel.revokeSupervisionWithOutcome(partnerId) { outcome ->
            if (!isAdded || _binding == null) return@revokeSupervisionWithOutcome
            when (outcome) {
                is SupervisionRevocationOutcome.RevokedOnServer -> showFeedback(R.string.toast_supervision_revoked, HisnFeedback.Severity.SUCCESS)
                is SupervisionRevocationOutcome.UnverifiedPermissionDenied -> Unit // Rendered via viewModel.pendingUnverifiedRevoke
                is SupervisionRevocationOutcome.Failed -> { Timber.tag(TAG).w(outcome.cause, "Revoke failed"); showFeedback(getString(R.string.toast_partner_delete_failed, AccountabilityErrorResolver.resolveMessage(requireContext(), outcome.cause)), HisnFeedback.Severity.ERROR) }
            }
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect(::render) }
                launch { viewModel.pairingCodeAutoRefreshedPending.collect { if (it && isAdded && _binding != null) { viewModel.consumePairingCodeAutoRefreshed(); showFeedback(R.string.pairing_code_auto_refreshed, HisnFeedback.Severity.INFO) } } }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.pendingUnverifiedRevoke.collect { pending ->
                    if (pending != null && isAdded && _binding != null) {
                        val ward = viewModel.uiState.value.wards.firstOrNull { it.id == pending.wardId }
                        val name = if (ward != null) AccountabilityDialogsHelper.resolveWardIdentity(requireContext(), ward) else pending.wardName.ifBlank { getString(R.string.status_ward_badge) }
                        if (AccountabilityDialogsHelper.showRevokeUnverifiedDialog(childFragmentManager, requireContext(), pending.wardId, name)) viewModel.consumePendingUnverifiedRevoke()
                    }
                }
            }
        }
    }

    private fun render(state: AccountabilityUiState) {
        if (_binding == null) return
        binding.swipeRefreshAccountability.isRefreshing = state.isRefreshing

        val showSecurity = state.wards.isNotEmpty() && !state.isGoogleLinked
        binding.cardAccountSecurity.isVisible = showSecurity
        if (showSecurity) {
            binding.tvAccountSecurityStatus.text = getString(R.string.account_unsecured_warning)
            binding.btnSecureAccount.text = getString(R.string.btn_secure_with_google)
            binding.btnSecureAccount.isEnabled = !isLinkingGoogle
        }
        binding.btnAddPartner.isEnabled = !state.isPairingInProgress
        binding.btnAddPartnerHeader.isEnabled = !state.isPairingInProgress

        val hasPending = state.pendingApprovalsCount > 0
        binding.tvApprovalsBadge.isVisible = hasPending
        binding.cardPendingApprovalsBanner.isVisible = hasPending
        if (hasPending) {
            binding.tvApprovalsBadge.text = HisnNumberFormatter.formatBadgeCount(binding.root.context, state.pendingApprovalsCount)
            binding.tvPendingBannerTitle.text = resources.getQuantityString(
                R.plurals.hub_pending_banner_title, state.pendingApprovalsCount, state.pendingApprovalsCount
            )
        }

        applySmartSectionOrdering(state)
        guardianBinder?.bind(binding.layoutGuardiansList, binding.tvEmptyGuardians, state.guardians, state)
        AccountabilityProtectionCardBinder.bind(binding, state)
        renderWardsSection(state)
    }

    private fun applySmartSectionOrdering(state: AccountabilityUiState) =
        AccountabilityProtectionCardBinder.applySmartSectionOrdering(binding, state)

    private fun renderWardsSection(state: AccountabilityUiState) {
        val ctx = binding.root.context; val hasWards = state.wards.isNotEmpty()
        binding.tvSectionWards.text = if (hasWards) {
            getString(R.string.section_my_wards_with_count, HisnNumberFormatter.formatInteger(ctx, state.wards.size))
        } else getString(R.string.section_my_wards)
        binding.btnAddPartnerHeader.isVisible = hasWards
        binding.btnAddPartner.isVisible = !hasWards
        binding.tvEmptyWards.isVisible = !hasWards
        binding.rvWardsList.isVisible = hasWards
        wardsAdapter.submitList(state.wards.map { ward ->
            val canonicalUid = state.wardCanonicalUidById[ward.id]
            WardCardUiModel(
                partner = ward,
                isPlusBadgeVisible = state.wardPlusBadgeVisibility[ward.id] == true,
                policySummary = state.wardPolicySummaries[ward.id] ?: WardPolicySummary(),
                pendingRequestsCount = state.pendingCountsByWard[ward.id] ?: canonicalUid?.let { state.pendingCountsByWard[it] } ?: 0
            )
        })
    }

    private fun setupListeners() {
        val openApprovals = View.OnClickListener { if (allowClick("approvals", 800L)) openApprovalsHub(null) }
        binding.btnApprovalsHub.setOnClickListener(openApprovals)
        binding.cardPendingApprovalsBanner.setOnClickListener(openApprovals)
        val addWard = View.OnClickListener {
            if (!allowClick("add_partner", 800L)) return@OnClickListener
            viewModel.enableCloudAsGuardian()
            AccountabilityDialogsHelper.showAddPartnerDialog(childFragmentManager)
        }
        binding.btnAddPartner.setOnClickListener(addWard)
        binding.btnAddPartnerHeader.setOnClickListener(addWard)
        binding.btnSecureAccount.setOnClickListener {
            if (allowClick("secure", 1000L)) { binding.btnSecureAccount.isEnabled = false; handleGoogleSecurityLinking() }
        }
        binding.btnCopyCode.setOnClickListener { copyToClipboard(binding.tvMyPairingCode.text?.toString().orEmpty()) }
        binding.btnShareCode.setOnClickListener { sharePairingCode(binding.tvMyPairingCode.text?.toString().orEmpty()) }
        binding.btnEnableSupervisionWard.setOnClickListener { startPairingCodeGeneration(binding.btnEnableSupervisionWard, R.string.error_unknown) }
        binding.btnGeneratePairingCodeForMe.setOnClickListener { startPairingCodeGeneration(binding.btnGeneratePairingCodeForMe, R.string.error_pairing_code_publish_failed) }
        binding.btnCancelPairingSession.setOnClickListener {
            binding.btnCancelPairingSession.isEnabled = false
            viewModel.cancelTemporaryPairingSession { cancelledOk ->
                if (isAdded && _binding != null) {
                    binding.btnCancelPairingSession.isEnabled = true
                    if (cancelledOk) showFeedback(R.string.pairing_session_cancelled, HisnFeedback.Severity.INFO)
                    else showFeedback(R.string.error_unknown, HisnFeedback.Severity.ERROR)
                }
            }
        }
    }

    private fun openApprovalsHub(initialWardId: String?) {
        val ctx = context ?: return
        startActivity(Intent(ctx, GuardianApprovalsHubActivity::class.java).apply {
            if (!initialWardId.isNullOrBlank()) putExtra(GuardianApprovalsHubActivity.EXTRA_INITIAL_WARD_ID, initialWardId)
        })
    }

    private fun copyToClipboard(code: String) {
        val ctx = context ?: return
        if (AccountabilityDialogsHelper.copyPairingCode(ctx, code, PLACEHOLDER_CODE)) {
            showFeedback(R.string.toast_code_copied, HisnFeedback.Severity.SUCCESS)
        }
    }

    private fun sharePairingCode(code: String) {
        val ctx = context ?: return
        if (code.isBlank() || code == PLACEHOLDER_CODE || code == AccountabilityRepository.CODE_LOCKED) return
        if (!AccountabilityDialogsHelper.sharePairingCode(ctx, code, PLACEHOLDER_CODE, TAG)) {
            showFeedback(R.string.error_unknown, HisnFeedback.Severity.WARNING)
        }
    }

    private fun startPairingCodeGeneration(button: MaterialButton, fallbackErrorRes: Int) {
        if (viewModel.uiState.value.isGeneratingPairingCode || !allowClick("gen_code", 800L)) return
        button.isEnabled = false
        viewModel.startTemporaryPairingSession { result ->
            if (!isAdded || _binding == null) return@startTemporaryPairingSession
            if (!viewModel.uiState.value.isGeneratingPairingCode && !button.isEnabled) render(viewModel.uiState.value)
            result.exceptionOrNull()?.let { showFeedback(it.message ?: getString(fallbackErrorRes), HisnFeedback.Severity.ERROR) }
        }
    }

    private fun handleGoogleSecurityLinking() {
        val act = activity ?: run { isLinkingGoogle = false; _binding?.btnSecureAccount?.isEnabled = true; return }
        isLinkingGoogle = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                _binding?.btnSecureAccount?.isEnabled = false
                googleAuthManager.signInOrLinkWithGoogle(act).fold(
                    onSuccess = { if (isAdded && _binding != null) { showFeedback(R.string.toast_account_secured_success, HisnFeedback.Severity.SUCCESS); viewModel.refreshAll() } },
                    onFailure = { err ->
                        Timber.tag(TAG).w(err, "Google security linking failed")
                        if (isAdded && _binding != null && err !is androidx.credentials.exceptions.GetCredentialCancellationException) {
                            showFeedback(getString(R.string.toast_account_secured_failed, getString(R.string.error_unknown)), HisnFeedback.Severity.ERROR)
                        }
                    }
                )
            } finally {
                isLinkingGoogle = false; _binding?.btnSecureAccount?.isEnabled = true
                if (isAdded && _binding != null) viewModel.updateGoogleSecurityState()
            }
        }
    }

    private fun handleBreakoutAction(btn: View, complete: Boolean) {
        btn.isEnabled = false
        val btnRef = java.lang.ref.WeakReference(btn)
        val cb: (Result<Unit>) -> Unit = { result ->
            btnRef.get()?.isEnabled = true
            if (isAdded && _binding != null) {
                result.fold(
                    onSuccess = { showFeedback(if (complete) R.string.toast_breakout_completed else R.string.toast_breakout_cancelled, HisnFeedback.Severity.SUCCESS) },
                    onFailure = { err -> Timber.tag(TAG).w(err, "Breakout action failed"); showFeedback(AccountabilityErrorResolver.resolveMessage(requireContext(), err), HisnFeedback.Severity.ERROR) }
                )
            }
        }
        if (complete) viewModel.executeEmergencyBreakout(cb) else viewModel.cancelEmergencyBreakout(cb)
    }

    private fun performPairing(code: String, role: String) {
        if (viewModel.uiState.value.isPairingInProgress) return
        binding.btnAddPartner.isEnabled = false
        binding.btnAddPartnerHeader.isEnabled = false
        viewModel.pairWithCode(code, role) { result ->
            if (!isAdded || _binding == null) return@pairWithCode
            binding.btnAddPartner.isEnabled = true
            binding.btnAddPartnerHeader.isEnabled = true
            result.fold(
                onSuccess = {
                    showFeedback(R.string.toast_partner_added, HisnFeedback.Severity.SUCCESS)
                    if (!googleAuthManager.isLinkedWithGoogle()) AccountabilityDialogsHelper.showAccountSecurityPrompt(childFragmentManager)
                },
                onFailure = { err ->
                    (activity?.application ?: context?.applicationContext)?.let { CloudSyncManager.checkAndAutoRollbackIfUnsupervised(it) }
                    Timber.tag(TAG).w(err, "Pairing failed")
                    val msg = getString(R.string.error_unknown)
                    if (!AccountabilityDialogsHelper.showAddPartnerDialog(childFragmentManager, code, msg)) {
                        showFeedback(getString(R.string.toast_partner_failed, msg), HisnFeedback.Severity.ERROR)
                    }
                }
            )
        }
    }

    private fun allowClick(key: String, minGapMs: Long): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - (clickTimestamps[key] ?: 0L) < minGapMs) return false
        clickTimestamps[key] = now
        return true
    }

    private fun showFeedback(messageRes: Int, severity: HisnFeedback.Severity = HisnFeedback.Severity.INFO) { _binding?.root?.let { HisnFeedback.show(it, messageRes, severity) } }
    private fun showFeedback(message: CharSequence, severity: HisnFeedback.Severity = HisnFeedback.Severity.INFO) { _binding?.root?.let { HisnFeedback.show(it, message, severity) } }

    override fun onDestroyView() {
        activeWardMenu?.dismiss(); activeWardMenu = null
        _binding?.rvWardsList?.adapter = null
        super.onDestroyView()
        guardianBinder?.clear(); guardianBinder = null
        _binding = null
    }

    companion object {
        private const val TAG = "AntiPorn_AccFrag"
        private const val PLACEHOLDER_CODE = "------"
    }
}
