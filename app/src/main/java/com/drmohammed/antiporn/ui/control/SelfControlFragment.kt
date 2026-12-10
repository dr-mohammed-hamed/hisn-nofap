package com.drmohammed.antiporn.ui.control

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsActivity
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.FragmentSelfControlBinding
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.OpenAccessGate
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockChooserHelper
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockMode
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity
import com.drmohammed.antiporn.ui.control.qr.QrExportDialog
import com.drmohammed.antiporn.ui.control.qr.QrScannerBottomSheet
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Self-Control Hub Fragment providing multi-level gated access (Typing Challenge, PIN, QR)
 * to protection sub-screens and active Fortress / Night Curfew unlock controls.
 */
class SelfControlFragment : Fragment() {

    private var _binding: FragmentSelfControlBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val selfControlViewModel: SelfControlViewModel by viewModel()
    private val lockPrefs: SelfControlLockPrefs by inject()
    private var approvalsViewBinder: SelfControlApprovalsViewBinder? = null
    private var activeModesViewBinder: SelfControlActiveModesViewBinder? = null
    private var isLockUiSyncing = false
    private var lastLockState: Boolean? = null
    private var lastRenderedApprovalsCount: Int? = null
    private var lastTileClickTime = 0L
    private var lastQuickAddClickTime = 0L

    private val subScreenLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) selfControlViewModel.checkGateAndRefresh()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FragmentSelfControlBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        initViews()
        registerPersistentResultListeners()
        setupListeners()
        observeViewModel()
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) {
            selfControlViewModel.checkGateAndRefresh()
            syncLockCardUi()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            lockPrefs.lockSession()
        } else {
            selfControlViewModel.checkGateAndRefresh()
            syncLockCardUi()
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { selfControlViewModel.uiState.collect { render(it) } }
                launch {
                    while (isActive) {
                        val hasFortress = selfControlViewModel.uiState.value.activeModesSnapshot.activeFortress != null
                        delay(if (hasFortress) 1_000L else 5_000L)
                        if (!isHidden) selfControlViewModel.refreshActiveModesSnapshot()
                    }
                }
            }
        }
    }

    private fun render(state: SelfControlUiState) {
        if (_binding == null) return
        updateLockState(state.isLocked)
        if (state.isLocked) return

        val policy = state.policy
        val isSupervised = policy.isSupervised || !policy.guardianUid.isNullOrBlank()
        activeModesViewBinder?.render(state)

        if (state.pendingApprovalsCount == 0 || (isSupervised && !policy.selfControlNewAppsAllowed)) {
            lastRenderedApprovalsCount = 0
            binding.cardPendingApps.visibility = View.GONE
            binding.tvNoPendingApps.visibility = View.GONE
        } else {
            binding.cardPendingApps.visibility = View.VISIBLE
            if (lastRenderedApprovalsCount != state.pendingApprovalsCount) {
                lastRenderedApprovalsCount = state.pendingApprovalsCount
                loadPendingApprovals()
            }
        }

        binding.tileFortresses.alpha = if (isSupervised && !policy.selfControlFortressesAllowed) 0.45f else 1f
        binding.tileCurfew.alpha = if (isSupervised && !policy.selfControlCurfewAllowed) 0.45f else 1f
        binding.tileWebFilter.alpha = if (isSupervised && !policy.selfControlWebAllowed) 0.45f else 1f
        binding.tileAppManager.alpha = if (isSupervised && !policy.selfControlAppsAllowed) 0.45f else 1f
        binding.tileWaqfa.alpha = if (isSupervised && !policy.selfControlWaqfaAllowed) 0.45f else 1f
        binding.tilePageShield.alpha = if (isSupervised && !policy.selfControlPageShieldAllowed) 0.45f else 1f
        binding.tileWordShield.alpha = if (isSupervised && !policy.selfControlWordShieldAllowed) 0.45f else 1f
        val quickAddPermitted = SelfControlAccessGateRegistry.isSectionPermitted(policy, SelfControlSection.WORD_SHIELD)
        val parentTileDimmed = isSupervised && !policy.selfControlWordShieldAllowed
        binding.btnQuickAddWord.isEnabled = quickAddPermitted
        binding.btnQuickAddWord.alpha = if (quickAddPermitted || parentTileDimmed) 1f else 0.45f
        binding.tileOtherSettings.alpha = if (isSupervised && !policy.selfControlOtherSettingsAllowed) 0.45f else 1f

        syncLockCardUi()
    }

    private fun resolveEffectiveLockMode(): SelfControlLockMode {
        val ctx = context?.applicationContext ?: return lockPrefs.getLockMode()
        val qrEnabled = SelfControlQrManager.getInstance(ctx).isQrLockEnabled()
        val stored = lockPrefs.getLockMode()
        return when {
            qrEnabled && stored != SelfControlLockMode.QR -> {
                lockPrefs.setLockMode(SelfControlLockMode.QR)
                SelfControlAccessGateRegistry.setActiveGate(lockPrefs.resolveActiveGate())
                SelfControlLockMode.QR
            }
            !qrEnabled && stored == SelfControlLockMode.QR -> {
                lockPrefs.setLockMode(SelfControlLockMode.NONE)
                SelfControlAccessGateRegistry.setActiveGate(lockPrefs.resolveActiveGate())
                SelfControlLockMode.NONE
            }
            else -> stored
        }
    }

    private fun syncLockCardUi() {
        val b = _binding ?: return
        val mode = resolveEffectiveLockMode()
        isLockUiSyncing = true
        b.switchQrLockEnabled.isChecked = mode != SelfControlLockMode.NONE
        b.layoutQrActionButtons.isVisible = mode == SelfControlLockMode.QR
        b.btnShowQrCode.isVisible = false
        b.btnRegenerateQrCode.isVisible = mode == SelfControlLockMode.QR
        b.tvSelfControlLockTitle.setText(
            when (mode) {
                SelfControlLockMode.NONE -> R.string.gate_mode_chooser_title
                SelfControlLockMode.TEXT_CHALLENGE -> R.string.gate_text_challenge_title
                SelfControlLockMode.PIN -> R.string.gate_pin_title
                SelfControlLockMode.QR -> R.string.qr_card_title_concise
            }
        )
        b.tvSelfControlLockDesc.setText(
            when (mode) {
                SelfControlLockMode.NONE -> R.string.gate_mode_active_none
                SelfControlLockMode.TEXT_CHALLENGE -> R.string.gate_mode_active_text_challenge
                SelfControlLockMode.PIN -> R.string.gate_mode_active_pin
                SelfControlLockMode.QR -> R.string.gate_mode_active_qr
            }
        )
        isLockUiSyncing = false
    }

    private fun updateLockState(isLocked: Boolean) {
        if (lastLockState == isLocked) return
        lastLockState = isLocked
        _binding?.let { b ->
            b.layoutSelfControlLocked.isVisible = isLocked
            b.scrollSelfControl.isVisible = !isLocked
        }
    }

    private fun initViews() {
        binding.toolbarSelfControl.navigationIcon = null
        binding.btnGoToAccountability.setOnClickListener {
            (activity as? MainActivity)?.navigateToTab(R.id.nav_accountability)
        }
        (activity as? AppCompatActivity)?.let { act ->
            approvalsViewBinder = SelfControlApprovalsViewBinder(
                activity = act,
                layoutPendingApps = binding.layoutPendingApps,
                tvNoPendingApps = binding.tvNoPendingApps,
                cardPendingApps = binding.cardPendingApps,
                onReloadRequested = { loadPendingApprovals() },
                lifecycleOwner = viewLifecycleOwner
            )
        }
        activeModesViewBinder = SelfControlActiveModesViewBinder(
            contextProvider = { context },
            activityProvider = { activity },
            bindingProvider = { _binding },
            fragmentManager = childFragmentManager,
            lifecycleOwner = viewLifecycleOwner,
            viewModel = selfControlViewModel,
            lockPrefs = lockPrefs,
            onEmergencyQrBypassTriggered = {
                lockPrefs.setLockMode(SelfControlLockMode.NONE)
                SelfControlAccessGateRegistry.setActiveGate(OpenAccessGate)
                syncLockCardUi()
            }
        ).also { it.registerListeners() }
    }

    private fun setupListeners() {
        binding.cardQrBarrier.setOnClickListener { openLockModeFlow() }

        binding.switchQrLockEnabled.setOnCheckedChangeListener { buttonView, isChecked ->
            if (isLockUiSyncing || !buttonView.isPressed) return@setOnCheckedChangeListener
            val mode = resolveEffectiveLockMode()
            if (isChecked) {
                syncLockCardUi()
                openLockModeFlow()
            } else if (mode != SelfControlLockMode.NONE) {
                isLockUiSyncing = true
                _binding?.switchQrLockEnabled?.isChecked = true
                isLockUiSyncing = false
                SelfControlLockChooserHelper.requestUnlockForMode(
                    activity = requireActivity(),
                    lockPrefs = lockPrefs,
                    onQrRequired = { showQrScannerWithFallback(TAG_DISABLE_QR_BARRIER) },
                    onGranted = { disableCurrentLock() },
                    forceChallenge = true
                )
            }
        }

        binding.btnRegenerateQrCode.setOnClickListener {
            val ctx = context?.applicationContext ?: return@setOnClickListener
            if (SelfControlQrManager.getInstance(ctx).isQrLockEnabled()) {
                showQrScannerWithFallback(TAG_REGENERATE_QR_AUTH)
            } else {
                performAuthorizedAction(TAG_REGENERATE_QR_AUTH)
            }
        }

        binding.tileScreenTimeProductivity.setOnClickListener {
            startActivity(Intent(requireContext(), ScreenTimeAnalyticsActivity::class.java))
        }
        binding.tileFortresses.setOnClickListener { executeWithGateProtection(TAG_NAV_FORTRESSES) }
        binding.tileCurfew.setOnClickListener { executeWithGateProtection(TAG_NAV_CURFEW) }
        binding.tileWebFilter.setOnClickListener { executeWithGateProtection(TAG_NAV_WEB) }
        binding.tileAppManager.setOnClickListener { executeWithGateProtection(TAG_NAV_APPS) }
        binding.tileWaqfa.setOnClickListener { executeWithGateProtection(TAG_NAV_WAQFA) }
        binding.tilePageShield.setOnClickListener { executeWithGateProtection(TAG_NAV_PAGE_SHIELD) }
        binding.tileWordShield.setOnClickListener { executeWithGateProtection(TAG_NAV_WORD_SHIELD) }
        binding.btnQuickAddWord.setOnClickListener { launchQuickAddWordDialog() }
        binding.tileOtherSettings.setOnClickListener { executeWithGateProtection(TAG_NAV_OTHER) }
    }

    private var lastLockFlowClickElapsedMs: Long = 0L

    private fun openLockModeFlow() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastLockFlowClickElapsedMs < 500L) return
        lastLockFlowClickElapsedMs = now
        val mode = resolveEffectiveLockMode()
        if (mode == SelfControlLockMode.NONE) {
            showLockChooser()
        } else {
            SelfControlLockChooserHelper.requestUnlockForMode(
                activity = requireActivity(),
                lockPrefs = lockPrefs,
                onQrRequired = { showQrScannerWithFallback(TAG_CHANGE_LOCK_MODE) },
                onGranted = { showLockChooser() },
                forceChallenge = true
            )
        }
    }

    private fun showLockChooser() {
        SelfControlLockChooserHelper.showModeChooser(
            activity = requireActivity(),
            lockPrefs = lockPrefs,
            onStartQrSetup = {
                val ctx = context?.applicationContext ?: return@showModeChooser
                val qrManager = SelfControlQrManager.getInstance(ctx)
                if (!qrManager.hasToken()) qrManager.generateAndSaveNewToken()
                childFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
            },
            onModeChanged = { newMode ->
                if (newMode != SelfControlLockMode.QR) {
                    context?.applicationContext?.let { SelfControlQrManager.getInstance(it).setQrLockEnabled(false) }
                }
                syncLockCardUi()
            }
        )
    }

    private fun disableCurrentLock() {
        context?.applicationContext?.let { SelfControlQrManager.getInstance(it).setQrLockEnabled(false) }
        lockPrefs.setLockMode(SelfControlLockMode.NONE)
        SelfControlAccessGateRegistry.setActiveGate(OpenAccessGate)
        syncLockCardUi()
        selfControlViewModel.refreshActiveModesSnapshot()
        Toast.makeText(requireContext(), R.string.gate_mode_disabled_toast, Toast.LENGTH_SHORT).show()
    }

    private fun registerPersistentResultListeners() {
        childFragmentManager.setFragmentResultListener(QrExportDialog.REQUEST_KEY_SETUP_COMPLETED, viewLifecycleOwner) { _, bundle ->
            val enabled = bundle.getBoolean(QrExportDialog.RESULT_KEY_ENABLED, false)
            val ctx = context?.applicationContext ?: return@setFragmentResultListener
            if (enabled && SelfControlQrManager.getInstance(ctx).isQrLockEnabled()) {
                lockPrefs.setLockMode(SelfControlLockMode.QR)
                SelfControlAccessGateRegistry.setActiveGate(OpenAccessGate)
            }
            syncLockCardUi()
        }
        childFragmentManager.setFragmentResultListener(REQ_QUICK_ADD_WORD, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED)) {
                bundle.getString(TextInputDialogFragment.RESULT_TEXT).orEmpty().let(::performQuickAddWord)
            }
        }
        val allTags = listOf(
            TAG_DISABLE_QR_BARRIER, TAG_CHANGE_LOCK_MODE, TAG_REGENERATE_QR_AUTH,
            TAG_NAV_FORTRESSES, TAG_NAV_CURFEW, TAG_NAV_WEB,
            TAG_NAV_APPS, TAG_NAV_WAQFA, TAG_NAV_PAGE_SHIELD, TAG_NAV_WORD_SHIELD, TAG_NAV_OTHER
        )
        for (tag in allTags) {
            childFragmentManager.setFragmentResultListener(tag, viewLifecycleOwner) { _, bundle ->
                val verified = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_VERIFIED, false)
                val bypass = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
                if (bypass) {
                    lockPrefs.setLockMode(SelfControlLockMode.NONE)
                    SelfControlAccessGateRegistry.setActiveGate(OpenAccessGate)
                    syncLockCardUi()
                }
                if (verified || bypass) performAuthorizedAction(tag)
            }
        }
        childFragmentManager.setFragmentResultListener(REQ_REGENERATE_QR_CONFIRM, viewLifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                val appCtx = context?.applicationContext ?: return@setFragmentResultListener
                SelfControlQrManager.getInstance(appCtx).apply {
                    generateAndSaveNewToken()
                    setQrLockEnabled(false)
                }
                lockPrefs.setLockMode(SelfControlLockMode.NONE)
                syncLockCardUi()
                childFragmentManager.showSafely(QrExportDialog.TAG) { QrExportDialog.newInstance() }
            }
        }
    }

    private fun launchQuickAddWordDialog() {
        val policy = selfControlViewModel.uiState.value.policy
        if (!SelfControlAccessGateRegistry.isSectionPermitted(policy, SelfControlSection.WORD_SHIELD)) {
            Toast.makeText(requireContext(), R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastQuickAddClickTime < 600L) return
        lastQuickAddClickTime = now
        childFragmentManager.showSafely(TAG_QUICK_ADD_WORD) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_QUICK_ADD_WORD,
                titleRes = R.string.word_shield_quick_add_title,
                messageRes = R.string.word_shield_quick_add_message,
                hintRes = R.string.word_shield_add_word_hint,
                positiveRes = R.string.word_shield_add_btn,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                singleLine = false,
                validationMode = TextInputDialogFragment.VALIDATION_NON_BLANK,
                maxLength = MAX_QUICK_ADD_LENGTH
            )
        }
    }

    private fun performQuickAddWord(raw: String) {
        val appCtx = context?.applicationContext ?: return
        selfControlViewModel.quickAddWordShieldWords(raw) { result ->
            if (!isAdded || _binding == null) return@quickAddWordShieldWords
            when (result) {
                is SelfControlViewModel.QuickAddWordResult.Success -> {
                    Toast.makeText(appCtx, R.string.word_shield_quick_add_success_toast, Toast.LENGTH_SHORT).show()
                    if (!result.isWordShieldEnabled) {
                        Toast.makeText(appCtx, R.string.word_shield_quick_add_disabled_toast, Toast.LENGTH_SHORT).show()
                    }
                }
                SelfControlViewModel.QuickAddWordResult.Failed ->
                    Toast.makeText(appCtx, R.string.word_shield_quick_add_failed_toast, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun executeWithGateProtection(tag: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTileClickTime < 600L) return
        lastTileClickTime = now

        val policy = selfControlViewModel.uiState.value.policy
        val section = when (tag) {
            TAG_NAV_FORTRESSES -> SelfControlSection.FORTRESSES
            TAG_NAV_CURFEW -> SelfControlSection.CURFEW
            TAG_NAV_WEB -> SelfControlSection.WEB_FILTER
            TAG_NAV_APPS -> SelfControlSection.APP_MANAGER
            TAG_NAV_WAQFA -> SelfControlSection.WAQFA
            TAG_NAV_PAGE_SHIELD -> SelfControlSection.PAGE_SHIELD
            TAG_NAV_WORD_SHIELD -> SelfControlSection.WORD_SHIELD
            TAG_NAV_OTHER -> SelfControlSection.OTHER_SETTINGS
            else -> SelfControlSection.GENERAL
        }
        if (!SelfControlAccessGateRegistry.isSectionPermitted(policy, section)) {
            Toast.makeText(requireContext(), R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }
        SelfControlLockChooserHelper.requestUnlockForMode(
            activity = requireActivity(),
            lockPrefs = lockPrefs,
            onQrRequired = { showQrScannerWithFallback(tag) },
            onGranted = { performAuthorizedAction(tag) }
        )
    }

    private fun showQrScannerWithFallback(tag: String) {
        if (childFragmentManager.isStateSaved || childFragmentManager.findFragmentByTag(tag) != null) return
        QrScannerBottomSheet.newInstance(tag).show(childFragmentManager, tag)
    }

    private fun performAuthorizedAction(tag: String) {
        val ctx = context?.applicationContext ?: return
        when (tag) {
            TAG_DISABLE_QR_BARRIER -> {
                SelfControlQrManager.getInstance(ctx).setQrLockEnabled(false)
                lockPrefs.setLockMode(SelfControlLockMode.NONE)
                SelfControlAccessGateRegistry.setActiveGate(OpenAccessGate)
                syncLockCardUi()
                selfControlViewModel.refreshActiveModesSnapshot()
                Toast.makeText(context ?: ctx, R.string.self_control_qr_disabled_toast, Toast.LENGTH_SHORT).show()
            }
            TAG_CHANGE_LOCK_MODE -> showLockChooser()
            TAG_REGENERATE_QR_AUTH -> childFragmentManager.showSafely(TAG_REGENERATE_QR_CONFIRM) {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = REQ_REGENERATE_QR_CONFIRM,
                    titleRes = R.string.self_control_qr_regenerate_confirm_title,
                    messageRes = R.string.self_control_qr_regenerate_confirm_message,
                    positiveRes = R.string.self_control_qr_btn_regenerate_confirm,
                    negativeRes = android.R.string.cancel
                )
            }
            TAG_NAV_FORTRESSES -> launchSubScreen(FortressesListActivity::class.java)
            TAG_NAV_CURFEW -> launchSubScreen(CurfewSettingsActivity::class.java)
            TAG_NAV_WEB -> launchSubScreen(WebFilterSettingsActivity::class.java)
            TAG_NAV_APPS -> subScreenLauncher.launch(
                Intent(requireContext(), RemoteAppManagerActivity::class.java)
                    .putExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, true)
            )
            TAG_NAV_WAQFA -> launchSubScreen(WaqfaSettingsActivity::class.java)
            TAG_NAV_PAGE_SHIELD -> launchSubScreen(PageShieldSettingsActivity::class.java)
            TAG_NAV_WORD_SHIELD -> launchSubScreen(WordShieldSettingsActivity::class.java)
            TAG_NAV_OTHER -> launchSubScreen(OtherSettingsActivity::class.java)
        }
    }

    private fun launchSubScreen(targetClass: Class<*>) {
        val policy = selfControlViewModel.uiState.value.policy
        val intent = Intent(requireContext(), targetClass).apply {
            putExtra(CurfewSettingsActivity.EXTRA_IS_REMOTE, false)
            if (targetClass == WordShieldSettingsActivity::class.java) {
                putExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN, RemotePolicyHandoffCache.put(policy))
                val json = policy.toJson()
                if (json.length <= 100_000) putExtra(WordShieldSettingsActivity.EXTRA_POLICY_JSON, json)
            } else {
                putExtra(CurfewSettingsActivity.EXTRA_POLICY_JSON, policy.toJson())
            }
        }
        subScreenLauncher.launch(intent)
    }

    private fun loadPendingApprovals() {
        val ctx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val pendingList = ApprovalRepository.getInstance(ctx).getLocalPendingApprovals()
                .filter { !it.isApproved && !it.isRejected }
            val pm = ctx.packageManager
            val items = pendingList.map { entity ->
                val appName = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(entity.packageName, 0)).toString()
                }.getOrDefault(entity.packageName)
                entity.packageName to appName
            }
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                approvalsViewBinder?.renderPendingApprovals(items)
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        lastLockState = null
        lastRenderedApprovalsCount = null
        activeModesViewBinder?.dismiss()
        activeModesViewBinder = null
        approvalsViewBinder = null
        _binding = null
    }

    companion object {
        private const val TAG_DISABLE_QR_BARRIER = "qr_scanner_disable_barrier"
        private const val TAG_CHANGE_LOCK_MODE = "qr_scanner_change_lock_mode"
        private const val TAG_REGENERATE_QR_AUTH = "qr_scanner_regenerate_auth"
        private const val TAG_NAV_FORTRESSES = "qr_nav_fortresses"
        private const val TAG_NAV_CURFEW = "qr_nav_curfew"
        private const val TAG_NAV_WEB = "qr_nav_web"
        private const val TAG_NAV_APPS = "qr_nav_apps"
        private const val TAG_NAV_WAQFA = "qr_nav_waqfa"
        private const val TAG_NAV_PAGE_SHIELD = "qr_nav_page_shield"
        private const val TAG_NAV_WORD_SHIELD = "qr_nav_word_shield"
        private const val TAG_NAV_OTHER = "qr_nav_other"
        private const val REQ_REGENERATE_QR_CONFIRM = "req_regenerate_qr_confirm"
        private const val TAG_REGENERATE_QR_CONFIRM = "tag_regenerate_qr_confirm"
        private const val REQ_QUICK_ADD_WORD = "req_quick_add_word"
        private const val TAG_QUICK_ADD_WORD = "tag_quick_add_word"
        private const val MAX_QUICK_ADD_LENGTH = 2000
    }
}
