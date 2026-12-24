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
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.databinding.BottomSheetNewInstallFreezeBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber

class NewInstallFreezeConfigBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetNewInstallFreezeBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private lateinit var baselineConfig: NewInstallFreezeConfig
    private var selectedMode: NewInstallFreezeMode = NewInstallFreezeMode.OFF
    private var isRemoteMode: Boolean = false
    private val selectedCategories = LinkedHashSet<String>()
    private val customPackages = LinkedHashSet<String>()
    private val displayNameByPackage = HashMap<String, String>()
    private val installedPackageSet = HashSet<String>()
    private val fetchingMetadataPackages = HashSet<String>()

    private val discardGuard = NewInstallFreezeDiscardGuard(
        hasDraftChanges = { _binding != null && hasDraftChanges() },
        isCancelableProvider = { isCancelable },
        onConfirmDiscard = { dismissAllowingStateLoss() }
    )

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

        playInputHelper.setupSpecificAppsInput(arguments?.getStringArrayList(ARG_INSTALLED_APPS).orEmpty())
        setupSmartSwitches(initialConfig)
        setupModeCards()
        setupCategoryRows()
        playInputHelper.setupPlayStoreActions()
        discardGuard.attachKeyListener(dialog)
        applyPrefillIfNeeded(savedInstanceState)

        renderModeSelection()
        renderCustomPackagesList()
        updateLiveBlockedSummary()
        updateDirtyState()

        binding.btnCancelFreezeConfig.setOnClickListener { requestDismiss() }
        binding.btnApplyFreezeConfig.setOnClickListener { applySelection() }
    }

    override fun onStart() {
        super.onStart()
        discardGuard.attachTouchAndDragGuards(dialog)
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
        if (discardGuard.shouldInterceptDismiss()) {
            discardGuard.showDiscardDialog(context)
            return
        }
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        discardGuard.release()
        _binding = null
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
        customPackages = customPackages.toSet()
    )

    private fun hasDraftChanges(): Boolean = currentDraftConfig().normalized() != baselineConfig

    private fun updateDirtyState() {
        val dirty = hasDraftChanges()
        isCancelable = !dirty
        binding.btnApplyFreezeConfig.isEnabled = dirty
    }

    private fun requestDismiss() {
        if (discardGuard.shouldInterceptDismiss()) {
            discardGuard.showDiscardDialog(context)
        } else {
            dismiss()
        }
    }

    private fun applyPrefillIfNeeded(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        val prefillPkg = arguments?.getString(ARG_PREFILL_PACKAGE)
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        if (selectedMode == NewInstallFreezeMode.OFF) selectedMode = NewInstallFreezeMode.CUSTOM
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

    private fun setupModeCards() {
        binding.cardModeOff.setOnClickListener { selectMode(NewInstallFreezeMode.OFF) }
        binding.cardModeAll.setOnClickListener { selectMode(NewInstallFreezeMode.ALL) }
        binding.cardModeCustom.setOnClickListener { selectMode(NewInstallFreezeMode.CUSTOM) }
    }

    private fun selectMode(mode: NewInstallFreezeMode) {
        selectedMode = mode
        renderModeSelection()
        updateLiveBlockedSummary()
        updateDirtyState()
    }

    private fun renderModeSelection() {
        val ctx = requireContext()
        NewInstallFreezeRulesRenderer.applyModeCardStyle(ctx, binding.cardModeOff, binding.ivCheckModeOff, selectedMode == NewInstallFreezeMode.OFF)
        NewInstallFreezeRulesRenderer.applyModeCardStyle(ctx, binding.cardModeAll, binding.ivCheckModeAll, selectedMode == NewInstallFreezeMode.ALL)
        NewInstallFreezeRulesRenderer.applyModeCardStyle(ctx, binding.cardModeCustom, binding.ivCheckModeCustom, selectedMode == NewInstallFreezeMode.CUSTOM)
        binding.containerCustomRules.isVisible = (selectedMode == NewInstallFreezeMode.CUSTOM)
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
        NewInstallFreezeRulesRenderer.renderCategories(
            inflater = layoutInflater,
            container = binding.layoutCategoryList,
            smartVpnEnabled = smartVpnEnabled,
            selectedCategories = selectedCategories,
            onPreviewClick = { categoryId ->
                FreezeAppsPreviewBottomSheet.newCategoryInstance(
                    categoryId = categoryId,
                    installedPackages = ArrayList(installedPackageSet),
                    isRemote = isRemoteMode
                ).show(childFragmentManager, FreezeAppsPreviewBottomSheet.TAG)
            },
            onSelectionChanged = {
                updateLiveBlockedSummary()
                updateDirtyState()
            }
        )
    }

    private fun addCustomPackage(pkg: String, showToast: Boolean = false) {
        val normalized = pkg.trim().lowercase().takeIf { it.isNotEmpty() } ?: return
        customPackages.add(normalized)
        if (showToast) {
            HisnFeedback.show(
                binding.root,
                getString(R.string.freeze_added_app_toast, resolveDisplayName(normalized)),
                HisnFeedback.Severity.SUCCESS,
                anchorView = binding.cardFreezeFooter
            )
        }
        fetchAndApplyPlayMetadata(normalized)
        renderCustomPackagesList()
        updateLiveBlockedSummary()
        updateDirtyState()
    }

    private fun resolveDisplayName(pkg: String): String =
        displayNameByPackage[pkg] ?: PlayStoreAppMetadataFetcher.getCached(pkg)?.appName ?: pkg

    private fun renderCustomPackagesList() {
        NewInstallFreezeRulesRenderer.renderCustomPackages(
            inflater = layoutInflater,
            container = binding.layoutCustomPackagesList,
            customPackages = customPackages,
            installedPackageSet = installedPackageSet,
            isRemoteMode = isRemoteMode,
            resolveDisplayName = ::resolveDisplayName,
            onRequestMetadata = ::fetchAndApplyPlayMetadata,
            onRemoveClick = { pkg ->
                customPackages.remove(pkg)
                renderCustomPackagesList()
                updateLiveBlockedSummary()
                updateDirtyState()
            }
        )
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
        val hasCustomRules = selectedCategories.isNotEmpty() || customPackages.isNotEmpty() ||
            binding.switchVpnApps.isChecked || binding.switchUnmanagedBrowsers.isChecked
        binding.tvLiveBlockedSummary.text = NewInstallFreezeRulesRenderer.buildLiveSummaryText(
            context = requireContext(),
            mode = selectedMode,
            selectedCategories = selectedCategories,
            vpnSmartEnabled = binding.switchVpnApps.isChecked,
            browsersSmartEnabled = binding.switchUnmanagedBrowsers.isChecked,
            customPackagesCount = customPackages.size
        )
        val canOpenUnified = selectedMode == NewInstallFreezeMode.CUSTOM && hasCustomRules
        binding.llSummaryViewAll.isVisible = canOpenUnified
        binding.cardLiveBlockedSummary.isClickable = canOpenUnified
        binding.cardLiveBlockedSummary.isFocusable = canOpenUnified
        binding.cardLiveBlockedSummary.setOnClickListener(
            if (canOpenUnified) View.OnClickListener { openUnifiedPreviewSheet() } else null
        )
    }

    private fun openUnifiedPreviewSheet() {
        val namePairs = ArrayList<String>(customPackages.size)
        for (pkg in customPackages) {
            val label = displayNameByPackage[pkg]
            if (!label.isNullOrBlank() && label != pkg) namePairs.add("$label|$pkg")
        }
        FreezeAppsPreviewBottomSheet.newUnifiedInstance(
            config = currentDraftConfig(),
            installedPackages = ArrayList(installedPackageSet),
            displayNamePairs = namePairs,
            isRemote = isRemoteMode
        ).show(childFragmentManager, FreezeAppsPreviewBottomSheet.TAG)
    }

    private fun applySelection() {
        val draft = currentDraftConfig().normalized()
        if (selectedMode == NewInstallFreezeMode.CUSTOM && !draft.hasAnyCustomRule()) {
            HisnFeedback.show(
                binding.root,
                R.string.freeze_custom_empty_warning,
                HisnFeedback.Severity.WARNING,
                anchorView = binding.cardFreezeFooter
            )
            return
        }
        setFragmentResult(REQUEST_KEY, Bundle().apply { putString(RESULT_CONFIG_JSON, draft.toJson().toString()) })
        discardGuard.markImmediateDismissAllowed()
        dismiss()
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

        fun newInstance(
            initialConfig: NewInstallFreezeConfig,
            installedApps: ArrayList<String> = arrayListOf(),
            prefillPackage: String? = null,
            isRemote: Boolean = false
        ): NewInstallFreezeConfigBottomSheet = NewInstallFreezeConfigBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_CONFIG_JSON, initialConfig.normalized().toJson().toString())
                putStringArrayList(ARG_INSTALLED_APPS, installedApps)
                putBoolean(ARG_IS_REMOTE, isRemote)
                if (!prefillPackage.isNullOrBlank()) putString(ARG_PREFILL_PACKAGE, prefillPackage.trim().lowercase())
            }
        }
    }
}
