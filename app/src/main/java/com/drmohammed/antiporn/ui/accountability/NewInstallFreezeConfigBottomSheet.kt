package com.drmohammed.antiporn.ui.accountability

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.BottomSheetNewInstallFreezeBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber
import java.util.Locale

class NewInstallFreezeConfigBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetNewInstallFreezeBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private lateinit var baselineConfig: NewInstallFreezeConfig
    private var selectedMode: NewInstallFreezeMode = NewInstallFreezeMode.OFF
    private var isRemoteMode: Boolean = false
    private var isAdvancedExpanded: Boolean = false
    private var suppressModeListener: Boolean = false
    private val selectedCategories = LinkedHashSet<String>()
    private val customPackages = LinkedHashSet<String>()
    private val excludedPackages = LinkedHashSet<String>()
    private val displayNameByPackage = HashMap<String, String>()
    private val installedPackageSet = HashSet<String>()
    private val fetchingMetadataPackages = HashSet<String>()

    private var dismissGuard: HisnSheetDismissGuard? = null

    private val playInputHelper = NewInstallFreezePlayInputHelper(
        contextProvider = { context },
        bindingProvider = { _binding },
        displayNameByPackage = displayNameByPackage,
        installedPackageSet = installedPackageSet,
        customPackages = customPackages,
        resolveDisplayName = ::resolveDisplayName,
        onAddPackage = ::addCustomPackage,
        onRequestMetadata = ::fetchAndApplyPlayMetadata,
        onStartPlayStore = { intent -> startActivity(intent) }
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetNewInstallFreezeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true)

        isRemoteMode = arguments?.getBoolean(ARG_IS_REMOTE, false) ?: false
        binding.btnApplyFreezeConfig.setText(
            if (isRemoteMode) R.string.app_control_btn_apply_draft else R.string.btn_apply
        )

        baselineConfig = parseInitialConfig(null).normalized()
        val initialConfig = parseInitialConfig(savedInstanceState)
        selectedMode = initialConfig.mode
        selectedCategories.clear()
        selectedCategories.addAll(initialConfig.frozenCategories)
        customPackages.clear()
        customPackages.addAll(initialConfig.customPackages)
        excludedPackages.clear()
        excludedPackages.addAll(initialConfig.excludedPackages)
        isAdvancedExpanded = NewInstallFreezeCatalog.CAT_LOCAL_ADB in selectedCategories

        playInputHelper.setupSpecificAppsInput(arguments?.getStringArrayList(ARG_INSTALLED_APPS).orEmpty())
        setupSmartSwitches(initialConfig)
        setupModeToggle()
        setupRecommendedPack()
        setupAdvancedToggle()
        setupCategoryRows()
        playInputHelper.setupPlayStoreActions()
        setupPreviewMutationListener()

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { _binding != null && hasDraftChanges() },
            disableSwipeToDismiss = true
        ).also { it.attach() }
        applyPrefillIfNeeded(savedInstanceState)

        renderModeSelection()
        renderAdvancedState()
        renderCustomPackagesList()
        updateLiveBlockedSummary()
        updateDirtyState()

        binding.btnCancelFreezeConfig.setOnClickListener { dismissGuard?.requestClose() }
        binding.btnApplyFreezeConfig.setOnClickListener { applySelection() }
        binding.btnOpenActiveList.setOnClickListener { openUnifiedPreviewSheet() }
    }

    override fun onResume() {
        super.onResume()
        playInputHelper.onHostResumed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) {
            outState.putString(STATE_DRAFT_CONFIG_JSON, currentDraftConfig().toJson().toString())
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        super.onDestroyView()
        _binding = null
    }

    private fun setupPreviewMutationListener() {
        childFragmentManager.setFragmentResultListener(FreezeAppsPreviewBottomSheet.REQUEST_KEY_MUTATIONS, viewLifecycleOwner) { _, bundle ->
            bundle.getStringArrayList(FreezeAppsPreviewBottomSheet.RESULT_CUSTOM_PACKAGES)?.let { list ->
                customPackages.clear()
                customPackages.addAll(list.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() })
            }
            bundle.getStringArrayList(FreezeAppsPreviewBottomSheet.RESULT_EXCLUDED_PACKAGES)?.let { list ->
                excludedPackages.clear()
                excludedPackages.addAll(list.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() })
            }
            setupCategoryRows(); renderCustomPackagesList(); updateLiveBlockedSummary(); updateDirtyState()
        }
    }

    private fun parseInitialConfig(savedInstanceState: Bundle?): NewInstallFreezeConfig {
        val raw = savedInstanceState?.getString(STATE_DRAFT_CONFIG_JSON)
            ?: arguments?.getString(ARG_CONFIG_JSON)
            ?: return NewInstallFreezeConfig()
        return runCatching { NewInstallFreezeConfig.fromJson(JSONObject(raw)) }
            .onFailure { Timber.tag(TAG).w(it, "Failed parsing initial NewInstallFreezeConfig JSON") }
            .getOrDefault(NewInstallFreezeConfig())
    }

    private fun currentDraftConfig(): NewInstallFreezeConfig = NewInstallFreezeConfig(
        mode = selectedMode,
        frozenCategories = selectedCategories.toSet(),
        freezeUnmanagedBrowsers = binding.switchUnmanagedBrowsers.isChecked,
        freezeVpnApps = binding.switchVpnApps.isChecked,
        customPackages = customPackages.toSet(),
        excludedPackages = excludedPackages.toSet()
    )

    private fun hasDraftChanges(): Boolean = currentDraftConfig().normalized() != baselineConfig

    private fun updateDirtyState() {
        binding.btnApplyFreezeConfig.isEnabled = hasDraftChanges()
        dismissGuard?.syncState()
    }

    private fun applyPrefillIfNeeded(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        val prefillPkg = arguments?.getString(ARG_PREFILL_PACKAGE)
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        if (selectedMode == NewInstallFreezeMode.OFF) selectedMode = NewInstallFreezeMode.CUSTOM
        excludedPackages.remove(prefillPkg)
        customPackages.add(prefillPkg)
        val label = resolveDisplayName(prefillPkg)
        binding.root.post {
            _binding?.let { b ->
                HisnFeedback.show(
                    anchorContainer = b.root,
                    message = getString(R.string.freeze_added_app_toast, label),
                    severity = HisnFeedback.Severity.SUCCESS,
                    anchorView = b.cardFreezeFooter
                )
            }
        }
        fetchAndApplyPlayMetadata(prefillPkg)
    }

    private fun setupModeToggle() {
        binding.toggleModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressModeListener) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnModeSmart -> NewInstallFreezeMode.CUSTOM
                R.id.btnModeAll -> NewInstallFreezeMode.ALL
                else -> NewInstallFreezeMode.OFF
            }
            selectMode(mode)
        }
    }

    private fun selectMode(mode: NewInstallFreezeMode) {
        selectedMode = mode
        renderModeSelection()
        updateLiveBlockedSummary()
        updateDirtyState()
    }

    private fun renderModeSelection() {
        val targetId = when (selectedMode) {
            NewInstallFreezeMode.OFF -> R.id.btnModeOff
            NewInstallFreezeMode.CUSTOM -> R.id.btnModeSmart
            NewInstallFreezeMode.ALL -> R.id.btnModeAll
        }
        if (binding.toggleModeGroup.checkedButtonId != targetId) {
            suppressModeListener = true
            binding.toggleModeGroup.check(targetId)
            suppressModeListener = false
        }
        binding.tvModeDescription.setText(
            when (selectedMode) {
                NewInstallFreezeMode.OFF -> R.string.freeze_mode_hint_off
                NewInstallFreezeMode.CUSTOM -> R.string.freeze_mode_hint_smart
                NewInstallFreezeMode.ALL -> R.string.freeze_mode_hint_all
            }
        )
        binding.containerCustomRules.isVisible = (selectedMode == NewInstallFreezeMode.CUSTOM)
    }

    private fun setupRecommendedPack() {
        binding.btnApplyRecommendedPack.setOnClickListener {
            selectedCategories.addAll(DevicePolicyBundle.DEFAULT_AUTO_FREEZE_CATEGORIES)
            val vpnChanged = !binding.switchVpnApps.isChecked
            binding.switchVpnApps.isChecked = true
            binding.switchUnmanagedBrowsers.isChecked = true
            if (!vpnChanged) { setupCategoryRows(); updateLiveBlockedSummary(); updateDirtyState() }
            HisnFeedback.show(binding.root, R.string.freeze_recommended_pack_applied_toast, HisnFeedback.Severity.SUCCESS, anchorView = binding.cardFreezeFooter)
        }
    }

    private fun setupAdvancedToggle() {
        binding.rowAdvancedToggle.setOnClickListener {
            isAdvancedExpanded = !isAdvancedExpanded
            renderAdvancedState()
        }
    }

    private fun renderAdvancedState() {
        binding.layoutAdvancedCategoryList.isVisible = isAdvancedExpanded
        binding.ivAdvancedChevron.rotation = if (isAdvancedExpanded) 180f else 0f
    }

    private fun setupSmartSwitches(initialConfig: NewInstallFreezeConfig) {
        binding.switchUnmanagedBrowsers.isChecked = initialConfig.freezeUnmanagedBrowsers
        binding.switchVpnApps.isChecked = initialConfig.freezeVpnApps
        binding.switchUnmanagedBrowsers.setOnCheckedChangeListener { _, _ ->
            updateLiveBlockedSummary(); updateDirtyState()
        }
        binding.switchVpnApps.setOnCheckedChangeListener { _, _ ->
            setupCategoryRows(); updateLiveBlockedSummary(); updateDirtyState()
        }
    }

    private fun setupCategoryRows() {
        val smartVpnEnabled = binding.switchVpnApps.isChecked
        binding.tvVpnCoveredNotice.isVisible = smartVpnEnabled
        NewInstallFreezeRulesRenderer.renderGroupedCategories(
            layoutInflater, binding.layoutEssentialCategoryList, binding.layoutSocialCategoryList,
            binding.layoutAdvancedCategoryList, smartVpnEnabled, selectedCategories, excludedPackages,
            onPreviewClick = { categoryId ->
                childFragmentManager.showSafely(FreezeAppsPreviewBottomSheet.TAG) {
                    FreezeAppsPreviewBottomSheet.newCategoryInstance(categoryId, ArrayList(installedPackageSet), isRemoteMode, ArrayList(excludedPackages), ArrayList(customPackages))
                }
            },
            onSelectionChanged = { updateLiveBlockedSummary(); updateDirtyState() }
        )
    }

    private fun addCustomPackage(pkg: String, showToast: Boolean = false) {
        val normalized = pkg.trim().lowercase().takeIf { it.isNotEmpty() } ?: return
        excludedPackages.remove(normalized)
        customPackages.add(normalized)
        if (showToast) {
            HisnFeedback.show(binding.root, getString(R.string.freeze_added_app_toast, resolveDisplayName(normalized)), HisnFeedback.Severity.SUCCESS, anchorView = binding.cardFreezeFooter)
        }
        fetchAndApplyPlayMetadata(normalized); setupCategoryRows(); renderCustomPackagesList(); updateLiveBlockedSummary(); updateDirtyState()
    }

    private fun resolveDisplayName(pkg: String): String =
        displayNameByPackage[pkg] ?: PlayStoreAppMetadataFetcher.getCached(pkg)?.appName ?: pkg

    private fun renderCustomPackagesList() {
        NewInstallFreezeRulesRenderer.renderCustomPackages(
            layoutInflater, binding.layoutCustomPackagesList, customPackages, installedPackageSet, isRemoteMode,
            ::resolveDisplayName, ::fetchAndApplyPlayMetadata
        ) { pkg ->
            customPackages.remove(pkg); renderCustomPackagesList(); updateLiveBlockedSummary(); updateDirtyState()
        }
    }

    private fun fetchAndApplyPlayMetadata(pkg: String) {
        if (pkg in installedPackageSet || PlayStoreAppMetadataFetcher.isRecentlyFailed(pkg)) return
        PlayStoreAppMetadataFetcher.getCached(pkg)?.appName?.let {
            displayNameByPackage[pkg] = it
            return
        }
        if (!fetchingMetadataPackages.add(pkg)) return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val appName = PlayStoreAppMetadataFetcher.fetchMetadata(pkg)?.appName ?: return@launch
                if (_binding == null) return@launch
                displayNameByPackage[pkg] = appName
                if (playInputHelper.pendingClipboardPackage == pkg) binding.tvClipboardAppLabel.text = appName
                if (pkg in customPackages) renderCustomPackagesList()
            } finally {
                fetchingMetadataPackages.remove(pkg)
            }
        }
    }

    private fun updateLiveBlockedSummary() {
        val vpnOn = binding.switchVpnApps.isChecked
        val browsersOn = binding.switchUnmanagedBrowsers.isChecked
        binding.cardRecommendedPack.isVisible = !NewInstallFreezeRulesRenderer.isRecommendedPackFullyApplied(
            vpnOn, browsersOn, selectedCategories
        )
        val hasRules = selectedCategories.isNotEmpty() || customPackages.isNotEmpty() || vpnOn || browsersOn
        binding.tvLiveBlockedSummary.text = NewInstallFreezeRulesRenderer.buildLiveSummaryText(
            requireContext(), selectedMode, selectedCategories, vpnOn, browsersOn, customPackages.size
        )
        val showFooterSummary = selectedMode == NewInstallFreezeMode.CUSTOM && hasRules
        binding.layoutFooterSummary.isVisible = showFooterSummary
        if (showFooterSummary) {
            binding.tvLiveBlockedSummary.text = NewInstallFreezeRulesRenderer.buildLiveSummaryText(
                requireContext(), selectedMode, selectedCategories, vpnOn, browsersOn, customPackages.size, excludedPackages
            )
            val activeCount = NewInstallFreezeRulesRenderer.countActiveBlockedApps(
                selectedCategories, customPackages, vpnOn, browsersOn, excludedPackages
            )
            binding.btnOpenActiveList.text = if (activeCount > 0) {
                getString(R.string.freeze_footer_edit_list, activeCount)
            } else {
                getString(R.string.freeze_footer_edit_list_smart)
            }
        }
    }

    private fun openUnifiedPreviewSheet() {
        val namePairs = ArrayList(customPackages.mapNotNull { pkg -> displayNameByPackage[pkg]?.takeIf { it.isNotBlank() && it != pkg }?.let { "$it|$pkg" } })
        childFragmentManager.showSafely(FreezeAppsPreviewBottomSheet.TAG) {
            FreezeAppsPreviewBottomSheet.newUnifiedInstance(currentDraftConfig(), ArrayList(installedPackageSet), namePairs, isRemoteMode, ArrayList(excludedPackages))
        }
    }

    private fun applySelection() {
        val draft = currentDraftConfig().normalized()
        if (selectedMode == NewInstallFreezeMode.CUSTOM && !draft.hasAnyCustomRule()) {
            HisnFeedback.show(binding.root, R.string.freeze_custom_empty_warning, HisnFeedback.Severity.WARNING, anchorView = binding.cardFreezeFooter)
            return
        }
        setFragmentResult(REQUEST_KEY, Bundle().apply { putString(RESULT_CONFIG_JSON, draft.toJson().toString()) })
        dismissGuard?.markCompletedAndDismiss()
    }

    companion object {
        const val TAG = "NewInstallFreezeConfigBottomSheet"
        const val REQUEST_KEY = "req_new_install_freeze_config"
        const val RESULT_CONFIG_JSON = "result_config_json"
        private const val ARG_CONFIG_JSON = "arg_config_json"
        private const val ARG_INSTALLED_APPS = "arg_installed_apps"
        private const val ARG_PREFILL_PACKAGE = "arg_prefill_package"
        private const val ARG_IS_REMOTE = "arg_is_remote"
        private const val STATE_DRAFT_CONFIG_JSON = "state_draft_config_json"

        fun newInstance(initialConfig: NewInstallFreezeConfig, installedApps: ArrayList<String> = arrayListOf(), prefillPackage: String? = null, isRemote: Boolean = false): NewInstallFreezeConfigBottomSheet =
            NewInstallFreezeConfigBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_CONFIG_JSON, initialConfig.normalized().toJson().toString())
                    putStringArrayList(ARG_INSTALLED_APPS, installedApps)
                    putBoolean(ARG_IS_REMOTE, isRemote)
                    if (!prefillPackage.isNullOrBlank()) putString(ARG_PREFILL_PACKAGE, prefillPackage.trim().lowercase(Locale.ROOT))
                }
            }
    }
}
