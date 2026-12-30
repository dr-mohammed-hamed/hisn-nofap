package com.drmohammed.antiporn.ui.accountability

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.setFragmentResult
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.policy.FreezeCatalogSearchHelper
import com.drmohammed.antiporn.databinding.BottomSheetFreezeAppsPreviewBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.json.JSONObject
import timber.log.Timber
import java.util.Locale

class FreezeAppsPreviewBottomSheet : BottomSheetDialogFragment() {

    private enum class PreviewFilter { ALL, INSTALLED, EXCLUDED }

    private var _binding: BottomSheetFreezeAppsPreviewBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private val adapter = FreezeAppsPreviewAdapter(
        onExcludeOrRemoveClick = ::handleExcludeOrRemove,
        onRestoreClick = ::handleRestore
    )

    private var dismissGuard: HisnSheetDismissGuard? = null
    private var isUnifiedMode: Boolean = false
    private var isRemoteMode: Boolean = false
    private var categoryId: String = ""
    private var baseConfig: NewInstallFreezeConfig = NewInstallFreezeConfig()
    private var installedSet: Set<String> = emptySet()
    private var displayNameOverrides: Map<String, String> = emptyMap()
    private val mutableCustomPackages = LinkedHashSet<String>()
    private val mutableExcludedPackages = LinkedHashSet<String>()
    private var allRows: List<FreezePreviewRow> = emptyList()
    private var activeFilter: PreviewFilter = PreviewFilter.ALL

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetFreezeAppsPreviewBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.FREE_DISMISS,
            disableSwipeToDismiss = true
        ).also { it.attach() }

        binding.rvPreviewApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvPreviewApps.adapter = adapter
        binding.btnClosePreview.setOnClickListener { dismissGuard?.markCompletedAndDismiss() }

        readArgsAndState(savedInstanceState)
        setupFilterChips()
        rebuildRows()
        syncFilterChipSelection()

        binding.etPreviewSearch.doAfterTextChanged { editable ->
            applyFilter(editable?.toString().orEmpty())
        }
        applyFilter(binding.etPreviewSearch.text?.toString().orEmpty())
    }

    private fun readArgsAndState(savedInstanceState: Bundle?) {
        installedSet = arguments?.getStringArrayList(ARG_INSTALLED_PACKAGES).orEmpty()
            .map { it.trim().lowercase(Locale.ROOT) }.toSet()
        isRemoteMode = arguments?.getBoolean(ARG_IS_REMOTE, false) ?: false
        isUnifiedMode = arguments?.getString(ARG_MODE) == MODE_UNIFIED
        categoryId = arguments?.getString(ARG_CATEGORY_ID).orEmpty()
        displayNameOverrides = parseDisplayNamePairs(
            arguments?.getStringArrayList(ARG_DISPLAY_NAME_PAIRS).orEmpty()
        )
        val configRaw = arguments?.getString(ARG_CONFIG_JSON).orEmpty()
        baseConfig = if (configRaw.isNotBlank()) {
            runCatching { NewInstallFreezeConfig.fromJson(JSONObject(configRaw)) }
                .onFailure { Timber.tag(TAG).w(it, "Failed parsing config JSON in preview sheet") }
                .getOrDefault(NewInstallFreezeConfig())
        } else {
            NewInstallFreezeConfig()
        }

        mutableCustomPackages.clear()
        val savedCustom = savedInstanceState?.getStringArrayList(STATE_CUSTOM_PACKAGES)
        val argCustom = arguments?.getStringArrayList(ARG_CUSTOM_PACKAGES)
        when {
            savedCustom != null -> mutableCustomPackages.addAll(normalizePackages(savedCustom))
            isUnifiedMode -> mutableCustomPackages.addAll(normalizePackages(baseConfig.customPackages))
            argCustom != null -> mutableCustomPackages.addAll(normalizePackages(argCustom))
        }

        mutableExcludedPackages.clear()
        val savedExcluded = savedInstanceState?.getStringArrayList(STATE_EXCLUDED_PACKAGES)
        val argExcluded = arguments?.getStringArrayList(ARG_EXCLUDED_PACKAGES)
        when {
            savedExcluded != null -> mutableExcludedPackages.addAll(normalizePackages(savedExcluded))
            argExcluded != null -> mutableExcludedPackages.addAll(normalizePackages(argExcluded))
            else -> mutableExcludedPackages.addAll(normalizePackages(baseConfig.excludedPackages))
        }

        activeFilter = savedInstanceState?.getString(STATE_ACTIVE_FILTER)
            ?.let { raw -> PreviewFilter.entries.firstOrNull { it.name == raw } }
            ?: PreviewFilter.ALL
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) {
            outState.putStringArrayList(STATE_CUSTOM_PACKAGES, ArrayList(mutableCustomPackages))
            outState.putStringArrayList(STATE_EXCLUDED_PACKAGES, ArrayList(mutableExcludedPackages))
            outState.putString(STATE_ACTIVE_FILTER, activeFilter.name)
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    private fun setupFilterChips() {
        binding.chipGroupPreviewFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilter = when (checkedIds.firstOrNull()) {
                R.id.chipFilterInstalled -> PreviewFilter.INSTALLED
                R.id.chipFilterExcluded -> PreviewFilter.EXCLUDED
                else -> PreviewFilter.ALL
            }
            applyFilter(binding.etPreviewSearch.text?.toString().orEmpty())
        }
    }

    private fun syncFilterChipSelection() {
        val targetId = when (activeFilter) {
            PreviewFilter.ALL -> R.id.chipFilterAll
            PreviewFilter.INSTALLED -> R.id.chipFilterInstalled
            PreviewFilter.EXCLUDED -> R.id.chipFilterExcluded
        }
        if (binding.chipGroupPreviewFilter.checkedChipId != targetId) {
            binding.chipGroupPreviewFilter.check(targetId)
        }
    }

    private fun rebuildRows() {
        val built = FreezeAppsPreviewRowBuilder.build(
            context = requireContext(),
            isUnifiedMode = isUnifiedMode,
            isRemoteMode = isRemoteMode,
            categoryId = categoryId,
            baseConfig = baseConfig,
            customPackages = mutableCustomPackages,
            excludedPackages = mutableExcludedPackages,
            installedSet = installedSet,
            displayNameOverrides = displayNameOverrides
        )
        allRows = built.rows
        binding.tvPreviewTitle.text = built.title
        binding.tvPreviewSubtitle.text = built.subtitle
        binding.tvPreviewSubtitle.isVisible = built.subtitle.isNotBlank()
        binding.cardSmartDetectorsSummary.isVisible = built.smartLabels.isNotEmpty()
        binding.tvSmartDetectorsSummary.text = built.smartLabels.joinToString(" • ")

        val activeCount = allRows.count { !it.isExcluded }
        val installedCount = allRows.count { it.isInstalled && !it.isExcluded }
        val excludedCount = allRows.count { it.isExcluded }

        binding.chipFilterAll.text = getString(R.string.freeze_filter_all, activeCount)
        binding.chipFilterInstalled.text = getString(R.string.freeze_filter_installed, installedCount)
        binding.chipFilterExcluded.text = getString(R.string.freeze_filter_excluded, excludedCount)
        binding.chipFilterExcluded.isVisible = excludedCount > 0
        if (excludedCount == 0 && activeFilter == PreviewFilter.EXCLUDED) {
            activeFilter = PreviewFilter.ALL
            binding.chipFilterAll.isChecked = true
        }
    }

    private fun handleExcludeOrRemove(row: FreezePreviewRow) {
        val wasCustom = row.isCustom || row.packageName in mutableCustomPackages
        if (wasCustom) {
            mutableCustomPackages.remove(row.packageName)
        }
        if (row.isCustom) {
            HisnFeedback.show(
                binding.root,
                getString(R.string.freeze_removed_custom_toast, row.displayName),
                HisnFeedback.Severity.INFO,
                anchorView = binding.btnClosePreview
            )
        } else {
            mutableExcludedPackages.add(row.packageName)
            HisnFeedback.show(
                binding.root,
                getString(R.string.freeze_excluded_app_toast, row.displayName),
                HisnFeedback.Severity.SUCCESS,
                anchorView = binding.btnClosePreview
            )
        }
        emitMutationResult(includeCustomPackages = isUnifiedMode || wasCustom)
        rebuildRows()
        applyFilter(binding.etPreviewSearch.text?.toString().orEmpty())
    }

    private fun handleRestore(row: FreezePreviewRow) {
        mutableExcludedPackages.remove(row.packageName)
        HisnFeedback.show(
            binding.root,
            getString(R.string.freeze_restored_app_toast, row.displayName),
            HisnFeedback.Severity.SUCCESS,
            anchorView = binding.btnClosePreview
        )
        emitMutationResult(includeCustomPackages = isUnifiedMode)
        rebuildRows()
        applyFilter(binding.etPreviewSearch.text?.toString().orEmpty())
    }

    private fun emitMutationResult(includeCustomPackages: Boolean) {
        setFragmentResult(
            REQUEST_KEY_MUTATIONS,
            Bundle().apply {
                if (includeCustomPackages) {
                    putStringArrayList(RESULT_CUSTOM_PACKAGES, ArrayList(mutableCustomPackages))
                }
                putStringArrayList(RESULT_EXCLUDED_PACKAGES, ArrayList(mutableExcludedPackages))
            }
        )
    }

    private fun normalizePackages(items: Iterable<String>): List<String> =
        items.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }

    private fun parseDisplayNamePairs(pairs: List<String>): Map<String, String> {
        val result = HashMap<String, String>(pairs.size)
        for (raw in pairs) {
            val sep = raw.lastIndexOf('|')
            if (sep <= 0 || sep >= raw.lastIndex) continue
            val label = raw.substring(0, sep).trim()
            val pkg = raw.substring(sep + 1).trim().lowercase(Locale.ROOT)
            if (pkg.isNotEmpty() && label.isNotEmpty()) {
                result[pkg] = label
            }
        }
        return result
    }

    private fun applyFilter(rawQuery: String) {
        val query = FreezeCatalogSearchHelper.normalizeSearchText(rawQuery)
        val byChip = when (activeFilter) {
            PreviewFilter.ALL -> allRows.filter { !it.isExcluded }
            PreviewFilter.INSTALLED -> allRows.filter { it.isInstalled && !it.isExcluded }
            PreviewFilter.EXCLUDED -> allRows.filter { it.isExcluded }
        }
        val filtered = if (query.isEmpty()) {
            byChip
        } else {
            byChip.filter { row ->
                FreezeCatalogSearchHelper.normalizeSearchText(row.searchTerms).contains(query)
            }
        }
        binding.tvPreviewAppsHeader.isVisible = filtered.isNotEmpty()
        binding.tvPreviewAppsHeader.text = when (activeFilter) {
            PreviewFilter.EXCLUDED -> getString(R.string.freeze_filter_excluded, filtered.size)
            PreviewFilter.INSTALLED -> getString(R.string.freeze_filter_installed, filtered.size)
            PreviewFilter.ALL -> getString(R.string.freeze_unified_section_apps, filtered.size)
        }
        adapter.submitList(filtered)
        binding.tvPreviewEmpty.isVisible = filtered.isEmpty()
        binding.rvPreviewApps.isVisible = filtered.isNotEmpty()
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        _binding?.rvPreviewApps?.adapter = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "FreezeAppsPreviewBottomSheet"
        const val REQUEST_KEY_MUTATIONS = "req_freeze_apps_preview_mutations"
        const val RESULT_CUSTOM_PACKAGES = "result_custom_packages"
        const val RESULT_EXCLUDED_PACKAGES = "result_excluded_packages"

        private const val ARG_MODE = "arg_mode"
        private const val MODE_CATEGORY = "category"
        private const val MODE_UNIFIED = "unified"
        private const val ARG_CATEGORY_ID = "arg_category_id"
        private const val ARG_CONFIG_JSON = "arg_config_json"
        private const val ARG_CUSTOM_PACKAGES = "arg_custom_packages"
        private const val ARG_INSTALLED_PACKAGES = "arg_installed_packages"
        private const val ARG_EXCLUDED_PACKAGES = "arg_excluded_packages"
        private const val ARG_DISPLAY_NAME_PAIRS = "arg_display_name_pairs"
        private const val ARG_IS_REMOTE = "arg_is_remote"
        private const val STATE_CUSTOM_PACKAGES = "state_custom_packages"
        private const val STATE_EXCLUDED_PACKAGES = "state_excluded_packages"
        private const val STATE_ACTIVE_FILTER = "state_active_filter"

        fun newCategoryInstance(
            categoryId: String,
            installedPackages: ArrayList<String>,
            isRemote: Boolean = false,
            excludedPackages: ArrayList<String> = arrayListOf(),
            customPackages: ArrayList<String> = arrayListOf()
        ): FreezeAppsPreviewBottomSheet = FreezeAppsPreviewBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_MODE, MODE_CATEGORY)
                putString(ARG_CATEGORY_ID, categoryId)
                putStringArrayList(ARG_INSTALLED_PACKAGES, installedPackages)
                putStringArrayList(ARG_EXCLUDED_PACKAGES, excludedPackages)
                putStringArrayList(ARG_CUSTOM_PACKAGES, customPackages)
                putBoolean(ARG_IS_REMOTE, isRemote)
            }
        }

        fun newUnifiedInstance(
            config: NewInstallFreezeConfig,
            installedPackages: ArrayList<String>,
            displayNamePairs: ArrayList<String>,
            isRemote: Boolean = false,
            excludedPackages: ArrayList<String> = ArrayList(config.excludedPackages)
        ): FreezeAppsPreviewBottomSheet = FreezeAppsPreviewBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_MODE, MODE_UNIFIED)
                putString(ARG_CONFIG_JSON, config.normalized().toJson().toString())
                putStringArrayList(ARG_INSTALLED_PACKAGES, installedPackages)
                putStringArrayList(ARG_EXCLUDED_PACKAGES, excludedPackages)
                putStringArrayList(ARG_DISPLAY_NAME_PAIRS, displayNamePairs)
                putBoolean(ARG_IS_REMOTE, isRemote)
            }
        }
    }
}
