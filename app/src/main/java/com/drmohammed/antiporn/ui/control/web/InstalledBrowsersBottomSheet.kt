package com.drmohammed.antiporn.ui.control.web

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier
import com.drmohammed.antiporn.databinding.BottomSheetInstalledBrowsersBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

class InstalledBrowsersBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetInstalledBrowsersBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private var currentConfig: UnmanagedBrowserGuardConfig = UnmanagedBrowserGuardConfig()
    private var draftDefaultReaction: UnmanagedBrowserReaction = UnmanagedBrowserReaction.EXIT_HOME
    private val perBrowserDraft = LinkedHashMap<String, UnmanagedBrowserReaction>()
    private var isApplying = false
    private lateinit var adapter: InstalledBrowsersAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val b = BottomSheetInstalledBrowsersBinding.inflate(inflater, container, false)
        _binding = b
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val isRemote = arguments?.getBoolean(ARG_IS_REMOTE, false) ?: false
        val rawConfigJson = savedInstanceState?.getString(STATE_DRAFT_CONFIG_JSON)
            ?: arguments?.getString(ARG_CONFIG_JSON)
        currentConfig = runCatching {
            if (!rawConfigJson.isNullOrBlank()) {
                UnmanagedBrowserGuardConfig.fromJson(JSONObject(rawConfigJson))
            } else {
                UnmanagedBrowserGuardConfig()
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed parsing UnmanagedBrowserGuardConfig in bottom sheet")
        }.getOrDefault(UnmanagedBrowserGuardConfig())
        draftDefaultReaction = currentConfig.defaultReaction
        perBrowserDraft.clear()
        perBrowserDraft.putAll(currentConfig.perBrowserReactions)

        bindDefaultReactionGroup()

        adapter = InstalledBrowsersAdapter(
            reactionProvider = { pkg, fallback -> perBrowserDraft[pkg] ?: fallback },
            onReactionSelected = { pkg, reaction -> perBrowserDraft[pkg] = reaction }
        )
        binding.rvInstalledBrowsers.layoutManager = LinearLayoutManager(requireContext())
        binding.rvInstalledBrowsers.adapter = adapter

        if (isRemote) {
            binding.pbLoadingBrowsers.isVisible = false
            binding.rvInstalledBrowsers.isVisible = false
            binding.tvEmptyBrowsers.isVisible = false
        } else {
            loadLocalBrowsers()
        }

        binding.btnApplyInstalledBrowsers.setOnClickListener {
            if (isApplying || !isAdded || isStateSaved) return@setOnClickListener
            isApplying = true
            binding.btnApplyInstalledBrowsers.isEnabled = false
            val updated = currentConfig.copy(
                defaultReaction = draftDefaultReaction,
                perBrowserReactions = LinkedHashMap(perBrowserDraft)
            ).normalized()
            setFragmentResult(
                REQUEST_KEY,
                Bundle().apply { putString(RESULT_CONFIG_JSON, updated.toJson().toString()) }
            )
            dismissAllowingStateLoss()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val draftConfig = currentConfig.copy(
            defaultReaction = draftDefaultReaction,
            perBrowserReactions = LinkedHashMap(perBrowserDraft)
        ).normalized()
        outState.putString(STATE_DRAFT_CONFIG_JSON, draftConfig.toJson().toString())
    }

    private fun bindDefaultReactionGroup() {
        binding.rgDefaultReaction.setOnCheckedChangeListener(null)
        val selectedId = when (draftDefaultReaction) {
            UnmanagedBrowserReaction.EXIT_HOME -> R.id.rbDefaultExitHome
            UnmanagedBrowserReaction.BACK_THEN_HOME -> R.id.rbDefaultBackThenHome
            UnmanagedBrowserReaction.SUSPEND_BROWSER -> R.id.rbDefaultSuspend
            UnmanagedBrowserReaction.ALLOW_UNRESTRICTED -> -1
        }
        if (selectedId != -1) {
            binding.rgDefaultReaction.check(selectedId)
        } else {
            binding.rgDefaultReaction.clearCheck()
        }
        binding.rgDefaultReaction.setOnCheckedChangeListener { _, checkedId ->
            draftDefaultReaction = when (checkedId) {
                R.id.rbDefaultBackThenHome -> UnmanagedBrowserReaction.BACK_THEN_HOME
                R.id.rbDefaultSuspend -> UnmanagedBrowserReaction.SUSPEND_BROWSER
                R.id.rbDefaultExitHome -> UnmanagedBrowserReaction.EXIT_HOME
                else -> return@setOnCheckedChangeListener
            }
        }
    }

    private fun loadLocalBrowsers() {
        binding.pbLoadingBrowsers.isVisible = true
        binding.rvInstalledBrowsers.isVisible = false
        binding.tvEmptyBrowsers.isVisible = false
        val appContext = requireContext().applicationContext
        val defaultReaction = draftDefaultReaction
        val draftSnapshot = LinkedHashMap(perBrowserDraft)
        viewLifecycleOwner.lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                val pm = appContext.packageManager
                BrowserComplianceClassifier.discoverAll(appContext, includeManifestCheck = false)
                    .map { discovered ->
                        val appInfo = runCatching { pm.getApplicationInfo(discovered.packageName, 0) }
                            .onFailure { Timber.tag(TAG).d(it, "Failed reading app info for %s", discovered.packageName) }
                            .getOrNull()
                        val label = appInfo?.let {
                            runCatching { pm.getApplicationLabel(it).toString() }.getOrNull()
                        }?.takeIf { it.isNotBlank() } ?: discovered.packageName
                        val icon = appInfo?.let {
                            runCatching { pm.getApplicationIcon(it) }.getOrNull()
                        }
                        InstalledBrowserItem(
                            packageName = discovered.packageName,
                            label = label,
                            icon = icon,
                            tier = discovered.tier,
                            reaction = draftSnapshot[discovered.packageName] ?: defaultReaction
                        )
                    }
            }
            if (_binding == null) return@launch
            binding.pbLoadingBrowsers.isVisible = false
            binding.tvEmptyBrowsers.isVisible = items.isEmpty()
            binding.rvInstalledBrowsers.isVisible = items.isNotEmpty()
            adapter.submitList(items)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "InstalledBrowsersBottomSheet"
        const val REQUEST_KEY = "installed_browsers_guard_result"
        const val RESULT_CONFIG_JSON = "result_config_json"
        private const val ARG_IS_REMOTE = "arg_is_remote"
        private const val ARG_CONFIG_JSON = "arg_config_json"
        private const val STATE_DRAFT_CONFIG_JSON = "state_draft_config_json"

        fun newInstance(
            isRemote: Boolean,
            config: UnmanagedBrowserGuardConfig
        ): InstalledBrowsersBottomSheet {
            return InstalledBrowsersBottomSheet().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_IS_REMOTE, isRemote)
                    putString(ARG_CONFIG_JSON, config.toJson().toString())
                }
            }
        }
    }
}
