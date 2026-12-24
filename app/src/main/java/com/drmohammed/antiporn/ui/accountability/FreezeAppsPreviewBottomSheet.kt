package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.policy.BlockedAppSource
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.BottomSheetFreezeAppsPreviewBinding
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.json.JSONObject
import timber.log.Timber

class FreezeAppsPreviewBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetFreezeAppsPreviewBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private val adapter = FreezeAppsPreviewAdapter()
    private var allRows: List<FreezePreviewRow> = emptyList()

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

        binding.rvPreviewApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvPreviewApps.adapter = adapter
        binding.btnClosePreview.setOnClickListener { dismiss() }

        val installedSet = arguments?.getStringArrayList(ARG_INSTALLED_PACKAGES)
            .orEmpty()
            .map { it.trim().lowercase() }
            .toSet()
        val isRemoteMode = arguments?.getBoolean(ARG_IS_REMOTE, false) ?: false

        val mode = arguments?.getString(ARG_MODE).orEmpty()
        if (mode == MODE_UNIFIED) {
            bindUnifiedMode(installedSet, isRemoteMode)
        } else {
            bindCategoryMode(installedSet, isRemoteMode)
        }

        binding.etPreviewSearch.doAfterTextChanged { editable ->
            applyFilter(editable?.toString().orEmpty())
        }

        applyFilter("")
    }

    private fun bindCategoryMode(installedSet: Set<String>, isRemoteMode: Boolean) {
        val categoryId = arguments?.getString(ARG_CATEGORY_ID).orEmpty()
        val spec = NewInstallFreezeCatalog.CATEGORIES.firstOrNull { it.id == categoryId }
        val categoryTitle = spec?.let { getString(it.titleRes) } ?: categoryId

        binding.tvPreviewTitle.text = getString(R.string.freeze_category_preview_title, categoryTitle)
        binding.tvPreviewSubtitle.text = spec?.let { getString(it.subtitleRes) }.orEmpty()
        binding.tvPreviewSubtitle.isVisible = binding.tvPreviewSubtitle.text.isNotBlank()
        binding.cardSmartDetectorsSummary.isVisible = false

        val installedBadge = getString(R.string.freeze_badge_installed)
        allRows = NewInstallFreezeCatalog.getCategoryPreviewApps(categoryId).map { entry ->
            val pkg = entry.packageName.lowercase()
            val isInstalled = pkg in installedSet
            FreezePreviewRow(
                packageName = pkg,
                displayName = entry.displayName,
                badgeText = if (isInstalled) installedBadge else null,
                isInstalled = isInstalled,
                isRemoteMode = isRemoteMode
            )
        }

        binding.tvPreviewAppsHeader.isVisible = allRows.isNotEmpty()
        binding.tvPreviewAppsHeader.text = getString(R.string.freeze_unified_section_apps, allRows.size)
    }

    private fun bindUnifiedMode(installedSet: Set<String>, isRemoteMode: Boolean) {
        binding.tvPreviewTitle.setText(R.string.freeze_unified_sheet_title)
        binding.tvPreviewSubtitle.setText(R.string.freeze_unified_sheet_subtitle)
        binding.tvPreviewSubtitle.isVisible = true

        val configRaw = arguments?.getString(ARG_CONFIG_JSON).orEmpty()
        val config = runCatching {
            NewInstallFreezeConfig.fromJson(JSONObject(configRaw))
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed parsing config JSON in preview sheet")
        }.getOrDefault(NewInstallFreezeConfig())

        val displayNameOverrides = parseDisplayNamePairs(
            arguments?.getStringArrayList(ARG_DISPLAY_NAME_PAIRS).orEmpty()
        )

        val resolution = NewInstallFreezeCatalog.resolveUnifiedBlockedApps(
            frozenCategories = config.frozenCategories,
            customPackages = config.customPackages,
            freezeVpnApps = config.freezeVpnApps,
            freezeUnmanagedBrowsers = config.freezeUnmanagedBrowsers,
            displayNameOverrides = displayNameOverrides
        )

        val smartLabels = buildList {
            if (resolution.freezeVpnApps) add(getString(R.string.freeze_smart_vpn_apps))
            if (resolution.freezeUnmanagedBrowsers) add(getString(R.string.freeze_smart_unmanaged_browsers))
        }
        binding.cardSmartDetectorsSummary.isVisible = smartLabels.isNotEmpty()
        binding.tvSmartDetectorsSummary.text = smartLabels.joinToString(" • ")

        val categoryTitleById = NewInstallFreezeCatalog.CATEGORIES.associate { spec ->
            spec.id to getString(spec.titleRes)
        }
        val installedBadge = getString(R.string.freeze_badge_installed)
        val customBadge = getString(R.string.freeze_badge_custom)

        allRows = resolution.apps.map { item ->
            val isInstalled = item.packageName in installedSet
            val badge = when {
                isInstalled -> installedBadge
                item.source == BlockedAppSource.CUSTOM -> customBadge
                else -> item.categoryIds.firstOrNull()?.let { categoryTitleById[it] }
            }
            FreezePreviewRow(
                packageName = item.packageName,
                displayName = item.displayName,
                badgeText = badge,
                isInstalled = isInstalled,
                isRemoteMode = isRemoteMode
            )
        }

        binding.tvPreviewAppsHeader.isVisible = allRows.isNotEmpty()
        binding.tvPreviewAppsHeader.text = getString(R.string.freeze_unified_section_apps, allRows.size)
    }

    private fun parseDisplayNamePairs(pairs: List<String>): Map<String, String> {
        val result = HashMap<String, String>(pairs.size)
        for (raw in pairs) {
            val sep = raw.lastIndexOf('|')
            if (sep <= 0 || sep >= raw.lastIndex) continue
            val label = raw.substring(0, sep).trim()
            val pkg = raw.substring(sep + 1).trim().lowercase()
            if (pkg.isNotEmpty() && label.isNotEmpty()) {
                result[pkg] = label
            }
        }
        return result
    }

    private fun applyFilter(rawQuery: String) {
        val query = rawQuery.trim().lowercase()
        val filtered = if (query.isEmpty()) {
            allRows
        } else {
            allRows.filter { row ->
                row.displayName.lowercase().contains(query) ||
                    row.packageName.contains(query) ||
                    row.badgeText?.lowercase()?.contains(query) == true
            }
        }
        adapter.submitList(filtered)
        binding.tvPreviewEmpty.isVisible = filtered.isEmpty()
        binding.rvPreviewApps.isVisible = filtered.isNotEmpty()
    }

    override fun onDestroyView() {
        _binding?.rvPreviewApps?.adapter = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "FreezeAppsPreviewBottomSheet"
        private const val ARG_MODE = "arg_mode"
        private const val MODE_CATEGORY = "category"
        private const val MODE_UNIFIED = "unified"
        private const val ARG_CATEGORY_ID = "arg_category_id"
        private const val ARG_CONFIG_JSON = "arg_config_json"
        private const val ARG_INSTALLED_PACKAGES = "arg_installed_packages"
        private const val ARG_DISPLAY_NAME_PAIRS = "arg_display_name_pairs"
        private const val ARG_IS_REMOTE = "arg_is_remote"

        fun newCategoryInstance(
            categoryId: String,
            installedPackages: ArrayList<String>,
            isRemote: Boolean = false
        ): FreezeAppsPreviewBottomSheet = FreezeAppsPreviewBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_MODE, MODE_CATEGORY)
                putString(ARG_CATEGORY_ID, categoryId)
                putStringArrayList(ARG_INSTALLED_PACKAGES, installedPackages)
                putBoolean(ARG_IS_REMOTE, isRemote)
            }
        }

        fun newUnifiedInstance(
            config: NewInstallFreezeConfig,
            installedPackages: ArrayList<String>,
            displayNamePairs: ArrayList<String>,
            isRemote: Boolean = false
        ): FreezeAppsPreviewBottomSheet = FreezeAppsPreviewBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_MODE, MODE_UNIFIED)
                putString(ARG_CONFIG_JSON, config.normalized().toJson().toString())
                putStringArrayList(ARG_INSTALLED_PACKAGES, installedPackages)
                putStringArrayList(ARG_DISPLAY_NAME_PAIRS, displayNamePairs)
                putBoolean(ARG_IS_REMOTE, isRemote)
            }
        }
    }
}
