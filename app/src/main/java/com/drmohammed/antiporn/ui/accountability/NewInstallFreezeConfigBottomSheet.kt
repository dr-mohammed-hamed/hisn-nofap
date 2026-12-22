package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.setFragmentResult
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.BottomSheetNewInstallFreezeBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import org.json.JSONObject
import timber.log.Timber

class NewInstallFreezeConfigBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetNewInstallFreezeBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private val selectedCategories = LinkedHashSet<String>()
    private val customPackages = LinkedHashSet<String>()
    private val displayNameByPackage = HashMap<String, String>()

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

        val initialConfig = parseInitialConfig(savedInstanceState)
        selectedCategories.clear()
        selectedCategories.addAll(initialConfig.frozenCategories)
        customPackages.clear()
        customPackages.addAll(initialConfig.customPackages)

        setupModeSelector(initialConfig.mode)
        setupCategoryChips()
        setupSmartSwitches(initialConfig)
        setupSpecificAppsInput()
        renderCustomPackageChips()

        binding.btnCancelFreezeConfig.setOnClickListener { dismiss() }
        binding.btnApplyFreezeConfig.setOnClickListener { applySelection() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val viewBinding = _binding ?: return
        val draft = NewInstallFreezeConfig(
            mode = currentSelectedMode(viewBinding),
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

    private fun setupModeSelector(initialMode: NewInstallFreezeMode) {
        val initialRadioId = when (initialMode) {
            NewInstallFreezeMode.OFF -> R.id.rbModeOff
            NewInstallFreezeMode.ALL -> R.id.rbModeAll
            NewInstallFreezeMode.CUSTOM -> R.id.rbModeCustom
        }
        binding.rgFreezeMode.check(initialRadioId)
        binding.containerCustomRules.isVisible = (initialMode == NewInstallFreezeMode.CUSTOM)

        binding.rgFreezeMode.setOnCheckedChangeListener { _, checkedId ->
            binding.containerCustomRules.isVisible = (checkedId == R.id.rbModeCustom)
        }
    }

    private fun setupCategoryChips() {
        val chipGroup = binding.chipGroupCategories
        chipGroup.removeAllViews()
        for (spec in NewInstallFreezeCatalog.CATEGORIES) {
            val chip = Chip(
                requireContext(),
                null,
                com.google.android.material.R.attr.chipStyle
            ).apply {
                text = getString(spec.titleRes)
                contentDescription = "${getString(spec.titleRes)}. ${getString(spec.subtitleRes)}"
                isCheckable = true
                isCheckedIconVisible = true
                isChecked = spec.id in selectedCategories
                setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) {
                        selectedCategories.add(spec.id)
                    } else {
                        selectedCategories.remove(spec.id)
                    }
                }
            }
            chipGroup.addView(chip)
        }
    }

    private fun setupSmartSwitches(initialConfig: NewInstallFreezeConfig) {
        binding.switchUnmanagedBrowsers.isChecked = initialConfig.freezeUnmanagedBrowsers
        binding.switchVpnApps.isChecked = initialConfig.freezeVpnApps
    }

    private fun setupSpecificAppsInput() {
        val suggestions = LinkedHashMap<String, String>()
        for (entry in NewInstallFreezeCatalog.SEARCHABLE_CATALOG) {
            val pkg = entry.packageName.lowercase()
            displayNameByPackage[pkg] = entry.displayName
            suggestions["${entry.displayName} ($pkg)"] = pkg
        }
        val installedArg = arguments?.getStringArrayList(ARG_INSTALLED_APPS).orEmpty()
        for (raw in installedArg) {
            val sep = raw.lastIndexOf('|')
            if (sep <= 0 || sep >= raw.lastIndex) continue
            val label = raw.substring(0, sep).trim()
            val pkg = raw.substring(sep + 1).trim().lowercase()
            if (pkg.isEmpty()) continue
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
        val pkg = extractPackageFromSuggestion(raw) ?: NewInstallFreezeCatalog.parsePackageInput(raw)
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

    private fun addCustomPackage(pkg: String) {
        val normalized = pkg.trim().lowercase()
        if (normalized.isEmpty()) return
        customPackages.add(normalized)
        renderCustomPackageChips()
    }

    private fun renderCustomPackageChips() {
        val group = binding.chipGroupCustomPackages
        group.removeAllViews()
        for (pkg in customPackages.sorted()) {
            val label = displayNameByPackage[pkg]
            val chipText = if (!label.isNullOrBlank() && !label.equals(pkg, ignoreCase = true)) {
                "$label ($pkg)"
            } else {
                pkg
            }
            val chip = Chip(
                requireContext(),
                null,
                com.google.android.material.R.attr.chipStandaloneStyle
            ).apply {
                text = chipText
                isCloseIconVisible = true
                setOnCloseIconClickListener {
                    customPackages.remove(pkg)
                    renderCustomPackageChips()
                }
            }
            group.addView(chip)
        }
    }

    private fun currentSelectedMode(viewBinding: BottomSheetNewInstallFreezeBinding): NewInstallFreezeMode =
        when (viewBinding.rgFreezeMode.checkedRadioButtonId) {
            R.id.rbModeAll -> NewInstallFreezeMode.ALL
            R.id.rbModeCustom -> NewInstallFreezeMode.CUSTOM
            else -> NewInstallFreezeMode.OFF
        }

    private fun applySelection() {
        val mode = currentSelectedMode(binding)
        val draft = NewInstallFreezeConfig(
            mode = mode,
            frozenCategories = selectedCategories.toSet(),
            freezeUnmanagedBrowsers = binding.switchUnmanagedBrowsers.isChecked,
            freezeVpnApps = binding.switchVpnApps.isChecked,
            customPackages = customPackages.toSet()
        ).normalized()

        if (mode == NewInstallFreezeMode.CUSTOM && !draft.hasAnyCustomRule()) {
            Toast.makeText(requireContext(), R.string.freeze_custom_empty_warning, Toast.LENGTH_SHORT).show()
            return
        }

        setFragmentResult(
            REQUEST_KEY,
            Bundle().apply { putString(RESULT_CONFIG_JSON, draft.toJson().toString()) }
        )
        dismiss()
    }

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
        private const val STATE_DRAFT_CONFIG_JSON = "state_draft_config_json"

        fun newInstance(
            initialConfig: NewInstallFreezeConfig,
            installedApps: ArrayList<String> = arrayListOf()
        ): NewInstallFreezeConfigBottomSheet = NewInstallFreezeConfigBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_CONFIG_JSON, initialConfig.normalized().toJson().toString())
                putStringArrayList(ARG_INSTALLED_APPS, installedApps)
            }
        }
    }
}
