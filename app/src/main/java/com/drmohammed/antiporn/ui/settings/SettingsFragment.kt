package com.drmohammed.antiporn.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.locale.AppLanguage
import com.drmohammed.antiporn.core.locale.AppLocaleManager
import com.drmohammed.antiporn.core.theme.AppThemeManager
import com.drmohammed.antiporn.core.theme.AppThemeMode
import com.drmohammed.antiporn.databinding.FragmentSettingsBinding
import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.common.CommunityLinkOpener
import com.drmohammed.antiporn.ui.common.FloatingNavInsets
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.plus.data.PlusConfigRepository
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.ui.HisnPlusActivity
import com.drmohammed.antiporn.plus.ui.PlusCustomizationActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Central Settings Hub Fragment displaying grouped Material 3 cards, live search,
 * and progressive-disclosure bottom sheets for AI Vision, OTA updates, and Diagnostics.
 */
class SettingsFragment : Fragment() {

    interface SettingsActionListener {
        fun onToggleAiRequested(enable: Boolean)
        fun onCheckOtaRequested()
        fun onForceCheckOtaRequested() = onCheckOtaRequested()
        fun onForceRedownloadOtaRequested() = onCheckOtaRequested()
        fun onInstallCachedOtaRequested() = onCheckOtaRequested()
        fun onLinkGoogleRequested()
    }

    private var actionListener: SettingsActionListener? = null
    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val settingsViewModel: SettingsViewModel by viewModel()
    private val selfControlGuard: SelfControlGuard by inject()
    private val plusEntitlementManager: PlusEntitlementManager by inject()
    private val plusConfigRepository: PlusConfigRepository by inject()
    private val viewModel get() = settingsViewModel

    private var hubAdapter: SettingsHubAdapter? = null
    private var currentSearchQuery: String = ""

    override fun onAttach(context: Context) {
        super.onAttach(context)
        if (context is SettingsActionListener) {
            actionListener = context
        }
    }

    override fun onDetach() {
        super.onDetach()
        actionListener = null
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        FloatingNavInsets.bindScrollClearance(this, binding.rvSettingsHub)
        currentSearchQuery = savedInstanceState?.getString(KEY_SEARCH_QUERY).orEmpty()

        setupRecyclerView()
        setupSearchControls()
        setupFragmentResultListeners()
        observeViewModel()
        viewLifecycleOwner.lifecycleScope.launch {
            plusConfigRepository.prefetchIfStale()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SEARCH_QUERY, currentSearchQuery)
    }

    override fun onResume() {
        super.onResume()
        settingsViewModel.refreshAll()
    }

    private fun setupRecyclerView() {
        val adapter = SettingsHubAdapter(
            onEditDeviceName = { openEditDeviceNameDialog() },
            onLinkGoogle = { actionListener?.onLinkGoogleRequested() },
            onRowClick = { action -> handleRowAction(action) },
            onRowInlineAction = { action ->
                if (action == SettingsRowAction.OTA_UPDATES) {
                    val otaState = viewModel.uiState.value.otaState
                    if (otaState is OtaUpdateState.ReadyToInstall) {
                        actionListener?.onInstallCachedOtaRequested()
                    } else {
                        actionListener?.onCheckOtaRequested()
                    }
                }
            },
            onSupportClick = {
                val ctx = context ?: return@SettingsHubAdapter
                startActivity(Intent(ctx, HisnPlusActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
            },
            onFooterClick = { copyPayload -> copyVersionToClipboard(copyPayload) }
        )
        hubAdapter = adapter
        binding.rvSettingsHub.layoutManager = LinearLayoutManager(requireContext())
        binding.rvSettingsHub.adapter = adapter
    }

    private fun setupSearchControls() {
        if (currentSearchQuery.isNotEmpty()) {
            binding.layoutSearchBar.visibility = View.VISIBLE
            binding.btnToggleSearch.contentDescription = getString(R.string.settings_search_close_cd)
            binding.etSettingsSearch.setText(currentSearchQuery)
        }

        binding.btnToggleSearch.setOnClickListener {
            val isVisible = binding.layoutSearchBar.visibility == View.VISIBLE
            if (isVisible) {
                closeSearchBar()
            } else {
                binding.layoutSearchBar.visibility = View.VISIBLE
                binding.btnToggleSearch.contentDescription = getString(R.string.settings_search_close_cd)
                binding.etSettingsSearch.requestFocus()
                val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(binding.etSettingsSearch, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        binding.etSettingsSearch.doAfterTextChanged { editable ->
            val nextQuery = editable?.toString().orEmpty()
            if (nextQuery != currentSearchQuery) {
                currentSearchQuery = nextQuery
                submitHubList(viewModel.uiState.value)
            }
        }

        binding.etSettingsSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                true
            } else {
                false
            }
        }
    }

    private fun closeSearchBar() {
        currentSearchQuery = ""
        binding.etSettingsSearch.setText("")
        binding.layoutSearchBar.visibility = View.GONE
        binding.btnToggleSearch.contentDescription = getString(R.string.settings_search_cd)
        val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSettingsSearch.windowToken, 0)
        submitHubList(viewModel.uiState.value)
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> submitHubList(state) }
                }
                launch {
                    plusEntitlementManager.snapshot.collect { submitHubList(viewModel.uiState.value) }
                }
            }
        }
    }

    private fun submitHubList(state: SettingsUiState) {
        if (_binding == null) return
        val ctx = context ?: return
        val strings = SettingsHubStrings.fromContext(ctx)
        val languageLabel = AppLocaleManager.getSelectedLanguage(ctx).getDisplayLabel(ctx)
        val themeLabel = AppThemeManager.getSelectedTheme(ctx).getDisplayLabel(ctx)
        val plusState = plusEntitlementManager.snapshot.value.state
        val activePlus = plusState as? PlusEntitlementState.Active
        val isPlusActive = activePlus != null
        val plusDaysRemaining = activePlus?.daysRemaining ?: 0
        val isPartner = activePlus?.payload?.planId?.startsWith(
            com.drmohammed.antiporn.plus.model.PlusPlan.PARTNER_PLAN_PREFIX
        ) == true
        val items = SettingsHubListBuilder.build(
            state = state,
            strings = strings,
            currentLanguageLabel = languageLabel,
            currentThemeLabel = themeLabel,
            searchQuery = currentSearchQuery,
            isPlusActive = isPlusActive,
            plusDaysRemaining = plusDaysRemaining,
            isPartner = isPartner
        )
        hubAdapter?.submitList(items)
    }

    private fun handleRowAction(action: SettingsRowAction) {
        val ctx = context ?: return
        when (action) {
            SettingsRowAction.DEVICE_OWNER -> {
                if (!ProtectionEngine.isDeviceOwner(ctx)) {
                    startActivity(Intent(ctx, ProvisioningWizardActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                    })
                } else {
                    childFragmentManager.showSafely(DeviceOwnerDetailsBottomSheet.TAG) {
                        DeviceOwnerDetailsBottomSheet.newInstance()
                    }
                }
            }
            SettingsRowAction.AI_SHIELD -> childFragmentManager.showSafely(AiShieldSettingsBottomSheet.TAG) {
                AiShieldSettingsBottomSheet.newInstance()
            }
            SettingsRowAction.BANKING_APPS -> childFragmentManager.showSafely(BankingAppsBottomSheet.TAG) {
                BankingAppsBottomSheet.newInstance()
            }
            SettingsRowAction.LANGUAGE -> childFragmentManager.showSafely(LanguagePickerDialogFragment.TAG) {
                LanguagePickerDialogFragment.newInstance(REQ_SELECT_LANGUAGE)
            }
            SettingsRowAction.THEME -> childFragmentManager.showSafely(ThemePickerDialogFragment.TAG) {
                ThemePickerDialogFragment.newInstance(REQ_SELECT_THEME)
            }
            SettingsRowAction.NOTIFICATIONS -> startActivity(
                Intent(ctx, NotificationSettingsActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
            SettingsRowAction.PLUS_THEMES -> startActivity(
                PlusCustomizationActivity.createIntent(ctx, PlusCustomizationActivity.SECTION_THEMES)
            )
            SettingsRowAction.PLUS_FONTS -> startActivity(
                PlusCustomizationActivity.createIntent(ctx, PlusCustomizationActivity.SECTION_FONTS)
            )
            SettingsRowAction.PLUS_ICONS -> startActivity(
                PlusCustomizationActivity.createIntent(ctx, PlusCustomizationActivity.SECTION_ICONS)
            )
            SettingsRowAction.PLUS_APP_LOCK -> startActivity(
                PlusCustomizationActivity.createIntent(ctx, PlusCustomizationActivity.SECTION_APP_LOCK)
            )
            SettingsRowAction.PLUS_HOME_LOCK -> startActivity(
                PlusCustomizationActivity.createIntent(ctx, PlusCustomizationActivity.SECTION_HERO_DO)
            )
            SettingsRowAction.PLUS_WAQFA_THEMES -> startActivity(
                PlusCustomizationActivity.createIntent(ctx, PlusCustomizationActivity.SECTION_WAQFA)
            )
            SettingsRowAction.OTA_UPDATES -> childFragmentManager.showSafely(OtaUpdatesBottomSheet.TAG) {
                OtaUpdatesBottomSheet.newInstance()
            }
            SettingsRowAction.DIAGNOSTICS -> childFragmentManager.showSafely(DiagnosticLogsBottomSheet.TAG) {
                DiagnosticLogsBottomSheet.newInstance()
            }
            SettingsRowAction.COMMUNITY_REPORT -> {
                val configuredSupportUrl = org.koin.core.context.GlobalContext.getOrNull()
                    ?.getOrNull<com.drmohammed.antiporn.plus.data.PlusConfigRepository>()
                    ?.snapshot?.value?.config?.supportTelegramUrl
                CommunityLinkOpener.openTelegramCommunity(
                    context = ctx,
                    anchorView = view,
                    url = configuredSupportUrl
                )
            }
        }
    }

    private fun setupFragmentResultListeners() {
        val handleDiagnosticsAction: (String?) -> Unit = { action ->
            when (action) {
                DeviceOwnerDetailsBottomSheet.ACTION_VIEW_LOGS -> openDiagnosticLogViewer()
                DeviceOwnerDetailsBottomSheet.ACTION_SHARE_TELEMETRY -> context?.let { shareDiagnosticReport(it) }
                DeviceOwnerDetailsBottomSheet.ACTION_SEND_TO_DEVELOPER -> sendDiagnosticReportToDeveloper()
            }
        }
        childFragmentManager.setFragmentResultListener(DeviceOwnerDetailsBottomSheet.REQUEST_KEY, viewLifecycleOwner) { _, bundle ->
            handleDiagnosticsAction(bundle.getString(DeviceOwnerDetailsBottomSheet.RESULT_ACTION))
        }
        childFragmentManager.setFragmentResultListener(DiagnosticLogsBottomSheet.REQUEST_KEY, viewLifecycleOwner) { _, bundle ->
            handleDiagnosticsAction(bundle.getString(DiagnosticLogsBottomSheet.RESULT_ACTION))
        }

        childFragmentManager.setFragmentResultListener(AiShieldSettingsBottomSheet.REQUEST_KEY, viewLifecycleOwner) { _, bundle ->
            when (bundle.getString(AiShieldSettingsBottomSheet.RESULT_ACTION)) {
                AiShieldSettingsBottomSheet.ACTION_MANAGE_TARGET_APPS -> openAiTargetAppsManager()
                AiShieldSettingsBottomSheet.ACTION_REFRESH_AI_STATE -> Unit
                else -> actionListener?.onToggleAiRequested(
                    bundle.getBoolean(AiShieldSettingsBottomSheet.RESULT_ENABLE_AI, false)
                )
            }
            settingsViewModel.refreshAiState()
        }

        childFragmentManager.setFragmentResultListener(OtaUpdatesBottomSheet.REQUEST_KEY, viewLifecycleOwner) { _, bundle ->
            when (bundle.getString(OtaUpdatesBottomSheet.RESULT_ACTION)) {
                OtaUpdatesBottomSheet.ACTION_CHECK_OTA -> actionListener?.onCheckOtaRequested()
                OtaUpdatesBottomSheet.ACTION_FORCE_CHECK_OTA -> actionListener?.onForceCheckOtaRequested()
                OtaUpdatesBottomSheet.ACTION_INSTALL_CACHED_OTA -> actionListener?.onInstallCachedOtaRequested()
                OtaUpdatesBottomSheet.ACTION_FORCE_REDOWNLOAD_OTA -> actionListener?.onForceRedownloadOtaRequested()
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_EDIT_DEVICE_NAME, viewLifecycleOwner) { _, bundle ->
            if (!bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) return@setFragmentResultListener
            val newName = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.trim().orEmpty()
            val currentName = viewModel.uiState.value.myDisplayName
            if (newName.isNotBlank() && newName != currentName) {
                viewModel.setMyDisplayName(newName) { result ->
                    if (!isAdded || _binding == null) return@setMyDisplayName
                    result.onSuccess {
                        HisnFeedback.show(binding.root, R.string.toast_name_saved, HisnFeedback.Severity.SUCCESS)
                    }.onFailure { e ->
                        Timber.e(e, "Failed to update display name")
                        val errMsg = e.localizedMessage ?: getString(R.string.error_unknown)
                        HisnFeedback.show(binding.root, getString(R.string.toast_partner_failed, errMsg), HisnFeedback.Severity.ERROR)
                    }
                }
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_SELECT_LANGUAGE, viewLifecycleOwner) { _, bundle ->
            val selectedLanguage = AppLanguage.fromTag(bundle.getString(LanguagePickerDialogFragment.RESULT_LANGUAGE_TAG))
            context?.let { ctx ->
                AppLocaleManager.applyLanguage(ctx, selectedLanguage)
                submitHubList(viewModel.uiState.value)
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_SELECT_THEME, viewLifecycleOwner) { _, bundle ->
            val selectedMode = AppThemeMode.fromStorageKey(bundle.getString(ThemePickerDialogFragment.RESULT_THEME_KEY))
            context?.let { ctx ->
                AppThemeManager.setTheme(ctx, selectedMode)
                submitHubList(viewModel.uiState.value)
            }
        }
    }

    private fun openAiTargetAppsManager() {
        val ctx = context ?: return
        val act = activity ?: return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.APP_MANAGER)) {
            HisnFeedback.show(binding.root, R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING)
            return
        }
        selfControlGuard.requireUnlockForTarget(
            activity = act,
            fragmentManager = childFragmentManager,
            lifecycleOwner = viewLifecycleOwner,
            requestKey = REQ_AI_TARGET_APPS,
            targetId = com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.PAGE_APP_MANAGER,
            section = SelfControlSection.APP_MANAGER
        ) { result ->
            if (!result.granted || !isAdded) return@requireUnlockForTarget
            val currentCtx = context ?: return@requireUnlockForTarget
            startActivity(
                Intent(currentCtx, RemoteAppManagerActivity::class.java).apply {
                    putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        }
    }

    private fun openEditDeviceNameDialog() {
        childFragmentManager.showSafely(TAG_EDIT_DEVICE_NAME) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_EDIT_DEVICE_NAME,
                titleRes = R.string.dialog_edit_device_name_title,
                hintRes = R.string.dialog_edit_device_name_hint,
                initialText = viewModel.uiState.value.myDisplayName,
                positiveRes = R.string.btn_save,
                negativeRes = R.string.dialog_btn_cancel,
                maxLength = 28,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_NONE
            )
        }
    }

    private fun copyVersionToClipboard(copyPayload: String) {
        val ctx = context ?: return
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Hisn Version", copyPayload))
        HisnFeedback.show(binding.root, R.string.settings_footer_copied, HisnFeedback.Severity.SUCCESS)
    }

    private fun openDiagnosticLogViewer() {
        val currentCtx = context ?: return
        startActivity(Intent(currentCtx, DiagnosticLogViewerActivity::class.java))
    }

    private fun sendDiagnosticReportToDeveloper() {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            DiagnosticUploadUiHelper.uploadWithUi(ctx) { isAdded && _binding != null }
        }
    }

    private fun shareDiagnosticReport(context: Context) {
        val appContext = context.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val reportFile = withContext(Dispatchers.IO) {
                    AiTelemetryReporter.exportReportToFile(appContext)
                }
                if (!isAdded || _binding == null) return@launch
                try {
                    startActivity(AiTelemetryReporter.createShareFileIntent(appContext, reportFile))
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error launching share chooser")
                    HisnFeedback.show(binding.root, R.string.error_share_report_failed, HisnFeedback.Severity.ERROR)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error generating telemetry report file")
                if (_binding != null) {
                    HisnFeedback.show(binding.root, R.string.error_share_report_failed, HisnFeedback.Severity.ERROR)
                }
            }
        }
    }

    fun updateAllStates() = settingsViewModel.refreshAll()
    fun updateAiUi() { if (isAdded) settingsViewModel.refreshAiState() }
    fun updateGoogleUi() = settingsViewModel.refreshGoogleState()
    fun updateDeviceOwnerUi() = settingsViewModel.refreshDeviceOwnerState()
    fun bindOtaState(state: OtaUpdateState, versionName: String, versionCode: Long) = settingsViewModel.refreshAll()

    override fun onDestroyView() {
        super.onDestroyView()
        hubAdapter = null
        _binding = null
    }

    companion object {
        private const val TAG = "AntiPorn_SettingsFrag"
        private const val KEY_SEARCH_QUERY = "key_settings_search_query"
        private const val REQ_EDIT_DEVICE_NAME = "req_edit_device_name"
        private const val TAG_EDIT_DEVICE_NAME = "tag_edit_device_name"
        private const val REQ_SELECT_LANGUAGE = "req_select_language"
        private const val REQ_SELECT_THEME = "req_select_theme"
        private const val REQ_AI_TARGET_APPS = "req_ai_target_apps"
    }
}
