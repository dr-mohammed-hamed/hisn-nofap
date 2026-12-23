package com.drmohammed.antiporn.ui.accountability

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.policy.FreezeCategorySpec
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.BottomSheetNewInstallFreezeBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber

class NewInstallFreezeConfigBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetNewInstallFreezeBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private var selectedMode: NewInstallFreezeMode = NewInstallFreezeMode.OFF
    private var isRemoteMode: Boolean = false
    private val selectedCategories = LinkedHashSet<String>()
    private val customPackages = LinkedHashSet<String>()
    private val displayNameByPackage = HashMap<String, String>()
    private val installedPackageSet = HashSet<String>()
    private val fetchingMetadataPackages = HashSet<String>()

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

        val initialConfig = parseInitialConfig(savedInstanceState)
        selectedMode = initialConfig.mode
        selectedCategories.clear()
        selectedCategories.addAll(initialConfig.frozenCategories)
        customPackages.clear()
        customPackages.addAll(initialConfig.customPackages)

        setupSpecificAppsInput()
        setupSmartSwitches(initialConfig)
        setupModeCards()
        setupCategoryRows()
        setupPlayStoreActions()

        if (savedInstanceState == null) {
            val prefillPkg = arguments?.getString(ARG_PREFILL_PACKAGE)
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }
            if (prefillPkg != null) {
                if (selectedMode == NewInstallFreezeMode.OFF) {
                    selectedMode = NewInstallFreezeMode.CUSTOM
                }
                customPackages.add(prefillPkg)
                val label = displayNameByPackage[prefillPkg]
                    ?: PlayStoreAppMetadataFetcher.getCached(prefillPkg)?.appName
                    ?: prefillPkg
                binding.root.post {
                    if (!isAdded) return@post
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
        }

        renderModeSelection()
        renderCustomPackagesList()
        updateLiveBlockedSummary()

        binding.btnCancelFreezeConfig.setOnClickListener { dismiss() }
        binding.btnApplyFreezeConfig.setOnClickListener { applySelection() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val viewBinding = _binding ?: return
        val draft = NewInstallFreezeConfig(
            mode = selectedMode,
            frozenCategories = selectedCategories.toSet(),
            freezeUnmanagedBrowsers = viewBinding.switchUnmanagedBrowsers.isChecked,
            freezeVpnApps = viewBinding.switchVpnApps.isChecked,
            customPackages = customPackages.toSet()
        )
        outState.putString(STATE_DRAFT_CONFIG_JSON, draft.toJson().toString())
    }

    private fun parseInitialConfig(savedInstanceState: Bundle?): NewInstallFreezeConfig {
        val raw = savedInstanceState?.getString(STATE_DRAFT_CONFIG_JSON)
            ?: arguments?.getString(ARG_CONFIG_JSON)
            ?: return NewInstallFreezeConfig()
        return runCatching {
            NewInstallFreezeConfig.fromJson(JSONObject(raw))
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed parsing initial NewInstallFreezeConfig JSON")
        }.getOrDefault(NewInstallFreezeConfig())
    }

    private fun setupModeCards() {
        binding.cardModeOff.setOnClickListener {
            selectedMode = NewInstallFreezeMode.OFF
            renderModeSelection()
            updateLiveBlockedSummary()
        }
        binding.cardModeAll.setOnClickListener {
            selectedMode = NewInstallFreezeMode.ALL
            renderModeSelection()
            updateLiveBlockedSummary()
        }
        binding.cardModeCustom.setOnClickListener {
            selectedMode = NewInstallFreezeMode.CUSTOM
            renderModeSelection()
            updateLiveBlockedSummary()
        }
    }

    private fun renderModeSelection() {
        applyModeCardStyle(binding.cardModeOff, binding.ivCheckModeOff, selectedMode == NewInstallFreezeMode.OFF)
        applyModeCardStyle(binding.cardModeAll, binding.ivCheckModeAll, selectedMode == NewInstallFreezeMode.ALL)
        applyModeCardStyle(binding.cardModeCustom, binding.ivCheckModeCustom, selectedMode == NewInstallFreezeMode.CUSTOM)
        binding.containerCustomRules.isVisible = (selectedMode == NewInstallFreezeMode.CUSTOM)
    }

    private fun applyModeCardStyle(card: MaterialCardView, checkView: ImageView, selected: Boolean) {
        val strokeColorAttr = if (selected) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorOutlineVariant
        val bgColorAttr = if (selected) com.google.android.material.R.attr.colorPrimaryContainer else com.google.android.material.R.attr.colorSurfaceContainerLow
        card.strokeColor = resolveThemeColor(strokeColorAttr)
        card.strokeWidth = dpToPx(if (selected) 2 else 1)
        card.setCardBackgroundColor(resolveThemeColor(bgColorAttr))
        checkView.visibility = if (selected) View.VISIBLE else View.INVISIBLE
    }

    private fun setupSmartSwitches(initialConfig: NewInstallFreezeConfig) {
        binding.switchUnmanagedBrowsers.isChecked = initialConfig.freezeUnmanagedBrowsers
        binding.switchVpnApps.isChecked = initialConfig.freezeVpnApps

        binding.switchUnmanagedBrowsers.setOnCheckedChangeListener { _, _ ->
            updateLiveBlockedSummary()
        }
        binding.switchVpnApps.setOnCheckedChangeListener { _, _ ->
            setupCategoryRows()
            updateLiveBlockedSummary()
        }
    }

    private fun setupCategoryRows() {
        val container = binding.layoutCategoryList
        container.removeAllViews()
        val ctx = requireContext()
        val smartVpnEnabled = binding.switchVpnApps.isChecked

        for ((index, spec) in NewInstallFreezeCatalog.CATEGORIES.withIndex()) {
            val previewApps = NewInstallFreezeCatalog.getCategoryPreviewApps(spec.id)
            val isCoveredBySmartVpn = smartVpnEnabled && spec.id == NewInstallFreezeCatalog.CAT_VPN

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(8), 0, dpToPx(8))
            }

            val textColumn = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleTv = TextView(ctx).apply {
                text = getString(spec.titleRes)
                setTextAppearance(R.style.TextAppearance_Hisn_BodyMedium)
                setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurface))
                setTypeface(typeface, Typeface.BOLD)
            }

            val subtitleTv = TextView(ctx).apply {
                text = if (isCoveredBySmartVpn) {
                    getString(R.string.freeze_category_covered_by_smart_vpn)
                } else {
                    getString(spec.subtitleRes)
                }
                setTextAppearance(R.style.TextAppearance_Hisn_BodySmall)
                setTextColor(
                    resolveThemeColor(
                        if (isCoveredBySmartVpn) {
                            androidx.appcompat.R.attr.colorPrimary
                        } else {
                            com.google.android.material.R.attr.colorOnSurfaceVariant
                        }
                    )
                )
            }

            textColumn.addView(titleTv)
            textColumn.addView(subtitleTv)

            val previewBtn = MaterialButton(ctx, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.freeze_category_preview_btn, previewApps.size)
                isAllCaps = false
                setTextColor(resolveThemeColor(androidx.appcompat.R.attr.colorPrimary))
                minWidth = 0
                minimumWidth = 0
                setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
                setOnClickListener {
                    showCategoryPreviewDialog(spec)
                }
            }

            val subtitleText = if (isCoveredBySmartVpn) {
                getString(R.string.freeze_category_covered_by_smart_vpn)
            } else {
                getString(spec.subtitleRes)
            }
            val toggle = MaterialSwitch(ctx).apply {
                isChecked = spec.id in selectedCategories
                contentDescription = "${getString(spec.titleRes)}. $subtitleText"
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        selectedCategories.add(spec.id)
                    } else {
                        selectedCategories.remove(spec.id)
                    }
                    updateLiveBlockedSummary()
                }
            }

            row.addView(textColumn)
            row.addView(previewBtn)
            row.addView(toggle)
            container.addView(row)

            if (index < NewInstallFreezeCatalog.CATEGORIES.lastIndex) {
                val divider = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dpToPx(1)
                    )
                    setBackgroundColor(resolveThemeColor(com.google.android.material.R.attr.colorOutlineVariant))
                }
                container.addView(divider)
            }
        }
    }

    private fun showCategoryPreviewDialog(spec: FreezeCategorySpec) {
        val apps = NewInstallFreezeCatalog.getCategoryPreviewApps(spec.id)
        val lines = apps.map { entry ->
            if (!entry.displayName.equals(entry.packageName, ignoreCase = true)) {
                "${entry.displayName}\n${entry.packageName}"
            } else {
                entry.packageName
            }
        }.toTypedArray()

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.freeze_category_preview_title, getString(spec.titleRes)))
            .setItems(lines, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun setupPlayStoreActions() {
        binding.btnPastePlayLink.setOnClickListener {
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = clipboard?.primaryClip
            val text = if (clip != null && clip.itemCount > 0) {
                runCatching { clip.getItemAt(0)?.coerceToText(requireContext())?.toString().orEmpty() }
                    .getOrDefault("")
            } else {
                ""
            }
            val pkg = NewInstallFreezeCatalog.parsePlayStoreUrl(text)
                ?: NewInstallFreezeCatalog.parsePackageInput(text)
            if (pkg == null) {
                HisnFeedback.show(
                    anchorContainer = binding.root,
                    messageRes = R.string.freeze_clipboard_no_play_link,
                    severity = HisnFeedback.Severity.WARNING,
                    anchorView = binding.cardFreezeFooter
                )
                return@setOnClickListener
            }
            addCustomPackage(pkg, showToast = true)
        }

        binding.btnOpenPlayStore.setOnClickListener {
            HisnFeedback.show(
                anchorContainer = binding.root,
                messageRes = R.string.freeze_play_store_tip,
                severity = HisnFeedback.Severity.INFO,
                anchorView = binding.cardFreezeFooter
            )
            val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q="))
            val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps"))
            val launched = runCatching {
                startActivity(marketIntent)
                true
            }.getOrElse {
                runCatching {
                    startActivity(webIntent)
                    true
                }.getOrDefault(false)
            }
            if (!launched) {
                Timber.tag(TAG).w("Could not launch Google Play Store intent")
                HisnFeedback.show(
                    anchorContainer = binding.root,
                    messageRes = R.string.freeze_play_store_tip,
                    severity = HisnFeedback.Severity.WARNING,
                    anchorView = binding.cardFreezeFooter
                )
            }
        }
    }

    private fun setupSpecificAppsInput() {
        val suggestions = LinkedHashMap<String, String>()
        for (entry in NewInstallFreezeCatalog.SEARCHABLE_CATALOG) {
            val pkg = entry.packageName.lowercase()
            displayNameByPackage[pkg] = entry.displayName
            suggestions["${entry.displayName} ($pkg)"] = pkg
        }
        val installedArg = arguments?.getStringArrayList(ARG_INSTALLED_APPS).orEmpty()
        installedPackageSet.clear()
        for (raw in installedArg) {
            val sep = raw.lastIndexOf('|')
            if (sep <= 0 || sep >= raw.lastIndex) continue
            val label = raw.substring(0, sep).trim()
            val pkg = raw.substring(sep + 1).trim().lowercase()
            if (pkg.isEmpty()) continue
            installedPackageSet.add(pkg)
            displayNameByPackage.putIfAbsent(pkg, label.ifEmpty { pkg })
            suggestions.putIfAbsent("$label ($pkg)", pkg)
        }

        val adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_dropdown_item_1line,
            suggestions.keys.toList()
        )
        binding.actvAddApp.setAdapter(adapter)
        binding.actvAddApp.doAfterTextChanged {
            binding.tilAddApp.error = null
        }
        binding.actvAddApp.setOnItemClickListener { parent, _, position, _ ->
            val picked = parent.getItemAtPosition(position)?.toString() ?: return@setOnItemClickListener
            val pkg = suggestions[picked] ?: extractPackageFromSuggestion(picked)
            if (pkg != null) {
                addCustomPackage(pkg)
                binding.actvAddApp.setText("")
            }
        }
        binding.actvAddApp.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitCustomAppInput()
                true
            } else {
                false
            }
        }
        binding.btnAddCustomApp.setOnClickListener {
            submitCustomAppInput()
        }
    }

    private fun submitCustomAppInput() {
        val raw = binding.actvAddApp.text?.toString().orEmpty()
        val pkg = extractPackageFromSuggestion(raw)
            ?: NewInstallFreezeCatalog.parsePlayStoreUrl(raw)
            ?: NewInstallFreezeCatalog.parsePackageInput(raw)
        if (pkg == null) {
            binding.tilAddApp.error = getString(R.string.freeze_invalid_package_error)
        } else {
            binding.tilAddApp.error = null
            addCustomPackage(pkg)
            binding.actvAddApp.setText("")
        }
    }

    private fun extractPackageFromSuggestion(raw: String): String? {
        val openIdx = raw.lastIndexOf('(')
        val closeIdx = raw.lastIndexOf(')')
        if (openIdx in 0 until closeIdx) {
            val inside = raw.substring(openIdx + 1, closeIdx)
            return NewInstallFreezeCatalog.parsePackageInput(inside)
        }
        return null
    }

    private fun addCustomPackage(pkg: String, showToast: Boolean = false) {
        val normalized = pkg.trim().lowercase()
        if (normalized.isEmpty()) return
        customPackages.add(normalized)
        if (showToast) {
            val label = displayNameByPackage[normalized]
                ?: PlayStoreAppMetadataFetcher.getCached(normalized)?.appName
                ?: normalized
            HisnFeedback.show(
                anchorContainer = binding.root,
                message = getString(R.string.freeze_added_app_toast, label),
                severity = HisnFeedback.Severity.SUCCESS,
                anchorView = binding.cardFreezeFooter
            )
        }
        renderCustomPackagesList()
        updateLiveBlockedSummary()
    }

    private fun renderCustomPackagesList() {
        val container = binding.layoutCustomPackagesList
        container.removeAllViews()
        val ctx = requireContext()

        for (pkg in customPackages.sorted()) {
            val cachedMeta = PlayStoreAppMetadataFetcher.getCached(pkg)
            val displayName = cachedMeta?.appName
                ?: displayNameByPackage[pkg]
                ?: pkg

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(6), 0, dpToPx(6))
            }

            val iconView = ImageView(ctx).apply {
                val size = dpToPx(36)
                layoutParams = LinearLayout.LayoutParams(size, size)
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }

            when {
                pkg in installedPackageSet -> {
                    AppIconResolver.loadIcon(iconView, pkg, displayName, isLocalMode = true)
                }
                cachedMeta?.iconBitmap != null -> {
                    iconView.setImageBitmap(cachedMeta.iconBitmap)
                }
                else -> {
                    iconView.setImageResource(R.drawable.ic_shield_freeze)
                    iconView.setColorFilter(resolveThemeColor(androidx.appcompat.R.attr.colorPrimary))
                    fetchAndApplyPlayMetadata(pkg)
                }
            }

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dpToPx(10)
                    marginEnd = dpToPx(8)
                }
            }

            val nameTv = TextView(ctx).apply {
                text = displayName
                setTextAppearance(R.style.TextAppearance_Hisn_BodyMedium)
                setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurface))
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val pkgTv = TextView(ctx).apply {
                text = pkg
                setTextAppearance(R.style.TextAppearance_Hisn_LabelSmall)
                setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            textCol.addView(nameTv)
            textCol.addView(pkgTv)

            val removeBtn = ImageButton(ctx).apply {
                val size = dpToPx(36)
                layoutParams = LinearLayout.LayoutParams(size, size)
                setBackgroundResource(resolveSelectableItemBgRes())
                setImageResource(R.drawable.ic_close)
                setColorFilter(resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                contentDescription = getString(R.string.btn_cancel)
                setOnClickListener {
                    customPackages.remove(pkg)
                    renderCustomPackagesList()
                    updateLiveBlockedSummary()
                }
            }

            row.addView(iconView)
            row.addView(textCol)
            row.addView(removeBtn)
            container.addView(row)
        }
    }

    private fun fetchAndApplyPlayMetadata(pkg: String) {
        if (pkg in installedPackageSet) return
        if (PlayStoreAppMetadataFetcher.getCached(pkg) != null) return
        if (PlayStoreAppMetadataFetcher.isRecentlyFailed(pkg)) return
        if (!fetchingMetadataPackages.add(pkg)) return

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val metadata = PlayStoreAppMetadataFetcher.fetchMetadata(pkg)
                if (metadata != null &&
                    (metadata.appName != null || metadata.iconBitmap != null) &&
                    _binding != null &&
                    pkg in customPackages
                ) {
                    metadata.appName?.let { displayNameByPackage[pkg] = it }
                    renderCustomPackagesList()
                }
            } finally {
                fetchingMetadataPackages.remove(pkg)
            }
        }
    }

    private fun updateLiveBlockedSummary() {
        val summaryText = when (selectedMode) {
            NewInstallFreezeMode.OFF -> getString(R.string.freeze_live_summary_off)
            NewInstallFreezeMode.ALL -> getString(R.string.freeze_live_summary_all)
            NewInstallFreezeMode.CUSTOM -> {
                val parts = mutableListOf<String>()
                if (selectedCategories.isNotEmpty()) {
                    val uniqueAppsCount = selectedCategories
                        .flatMap { NewInstallFreezeCatalog.getCategoryPreviewApps(it) }
                        .map { it.packageName }
                        .toSet()
                        .size
                    parts += getString(
                        R.string.freeze_summary_part_categories,
                        selectedCategories.size,
                        uniqueAppsCount
                    )
                }
                if (binding.switchVpnApps.isChecked) {
                    parts += getString(R.string.freeze_summary_part_smart_vpn)
                }
                if (binding.switchUnmanagedBrowsers.isChecked) {
                    parts += getString(R.string.freeze_summary_part_smart_browsers)
                }
                if (customPackages.isNotEmpty()) {
                    parts += getString(R.string.freeze_summary_part_custom_apps, customPackages.size)
                }
                if (parts.isEmpty()) {
                    getString(R.string.freeze_live_summary_custom_empty)
                } else {
                    getString(R.string.freeze_live_summary_custom_prefix, parts.joinToString(" • "))
                }
            }
        }
        binding.tvLiveBlockedSummary.text = summaryText
    }

    private fun applySelection() {
        val draft = NewInstallFreezeConfig(
            mode = selectedMode,
            frozenCategories = selectedCategories.toSet(),
            freezeUnmanagedBrowsers = binding.switchUnmanagedBrowsers.isChecked,
            freezeVpnApps = binding.switchVpnApps.isChecked,
            customPackages = customPackages.toSet()
        ).normalized()

        if (selectedMode == NewInstallFreezeMode.CUSTOM && !draft.hasAnyCustomRule()) {
            HisnFeedback.show(
                anchorContainer = binding.root,
                messageRes = R.string.freeze_custom_empty_warning,
                severity = HisnFeedback.Severity.WARNING,
                anchorView = binding.cardFreezeFooter
            )
            return
        }

        setFragmentResult(
            REQUEST_KEY,
            Bundle().apply { putString(RESULT_CONFIG_JSON, draft.toJson().toString()) }
        )
        dismiss()
    }

    private fun resolveThemeColor(@AttrRes attrRes: Int): Int {
        val tv = TypedValue()
        requireContext().theme.resolveAttribute(attrRes, tv, true)
        return tv.data
    }

    private fun resolveSelectableItemBgRes(): Int {
        val tv = TypedValue()
        requireContext().theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        return tv.resourceId
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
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
                if (!prefillPackage.isNullOrBlank()) {
                    putString(ARG_PREFILL_PACKAGE, prefillPackage.trim().lowercase())
                }
            }
        }
    }
}
