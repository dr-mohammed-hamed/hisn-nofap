package com.drmohammed.antiporn.ui.control.curfew

import android.content.DialogInterface
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetCurfewAppPickerBinding
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.isCompactViewportForIme
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Ù†Ø§ÙØ°Ø© Ø³ÙÙ„ÙŠØ© Ù…Ù†Ø¨Ø«Ù‚Ø© Ù…Ø¨Ø³Ø·Ø© Ù„Ø§Ø®ØªÙŠØ§Ø± Ø§Ù„ØªØ·Ø¨ÙŠÙ‚Ø§Øª Ø§Ù„Ù…Ø³ØªØ«Ù†Ø§Ø© Ø£Ø«Ù†Ø§Ø¡ Ø§Ù„Ø­Ø¸Ø± Ø§Ù„Ù„ÙŠÙ„ÙŠ.
 * ØªØªÙŠØ­ ØªØ­Ø¯ÙŠØ¯: Â«ØªØ´ØºÙŠÙ„Â» (ÙØªØ­ Ø§Ù„ØªØ·Ø¨ÙŠÙ‚) ÙˆÂ«Ù†ØªÂ» (Ø§ØªØµØ§Ù„ Ø§Ù„Ø¥Ù†ØªØ±Ù†Øª Ø£Ø«Ù†Ø§Ø¡ Ø¹Ø²Ù„ Ø§Ù„Ø­Ø¸Ø±).
 */
class CurfewAppPickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetCurfewAppPickerBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    data class CurfewAppItem(
        val packageName: String,
        val appName: String,
        var isRunAllowed: Boolean,
        var isNetAllowed: Boolean
    )

    private val allApps = mutableListOf<CurfewAppItem>()
    private val filteredApps = mutableListOf<CurfewAppItem>()
    private lateinit var adapter: CurfewAppPickerAdapter
    private var isAppsLoaded = false
    private var savedRunPackages: Set<String>? = null
    private var savedNetPackages: Set<String>? = null
    private var initialRunPackages: Set<String>? = null
    private var initialNetPackages: Set<String>? = null
    private var hiddenInitialRunPackages: Set<String> = emptySet()
    private var hiddenInitialVpnBypass: Set<String> = emptySet()
    private var savedSearchQuery: String = ""
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            if (savedInstanceState.getBoolean(KEY_STATE_LOADED, false)) {
                savedRunPackages = savedInstanceState.getStringArrayList(KEY_SAVED_RUN)?.toSet() ?: emptySet()
                savedNetPackages = savedInstanceState.getStringArrayList(KEY_SAVED_NET)?.toSet() ?: emptySet()
                initialRunPackages = savedInstanceState.getStringArrayList(KEY_BASELINE_RUN)?.toSet()
                initialNetPackages = savedInstanceState.getStringArrayList(KEY_BASELINE_NET)?.toSet()
            }
            savedSearchQuery = savedInstanceState.getString(KEY_SEARCH_QUERY, "")
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetCurfewAppPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        configureLandscapeFriendlySheet(enableImeResize = true)
        val compactForIme = isCompactViewportForIme()
        applyBottomSheetInsets(view, includeIme = true) { imeVisible ->
            if (_binding != null && compactForIme) {
                binding.btnConfirmSelection.isVisible = !imeVisible
            }
        }

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { hasSelectionChanges() },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        val isRemote = arguments?.getBoolean(ARG_IS_REMOTE) ?: false
        val pickerMode = FortressAppMode.fromWire(arguments?.getString(ARG_PICKER_MODE))
        val isBlockMode = pickerMode == FortressAppMode.BLOCK_LIST
        val allowNetSelection = !isBlockMode && (arguments?.getBoolean(ARG_ALLOW_NET_SELECTION, true) ?: true)
        val pickerContext = arguments?.getString(ARG_PICKER_CONTEXT)
        val headerStrings = resolvePickerHeaderStrings(
            pickerContext = pickerContext,
            isBlockMode = isBlockMode,
            allowNetSelection = allowNetSelection
        )

        _binding?.tvPickerTitle?.setText(headerStrings.titleRes)
        _binding?.tvPickerDesc?.setText(headerStrings.descRes)

        adapter = CurfewAppPickerAdapter(
            isLocalMode = !isRemote,
            allowNetSelection = allowNetSelection,
            isBlockMode = isBlockMode,
            onFlagsChanged = { item, runAllowed, netAllowed ->
                item.isRunAllowed = runAllowed
                item.isNetAllowed = netAllowed
                updateConfirmButton()
                dismissGuard?.syncState()
            }
        )
        adapter.submitItems(filteredApps)

        binding.rvApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvApps.adapter = adapter

        if (savedInstanceState != null && savedSearchQuery.isNotEmpty()) {
            binding.etSearchApp.setText(savedSearchQuery)
        }

        binding.etSearchApp.doAfterTextChanged { text ->
            val query = text?.toString().orEmpty()
            savedSearchQuery = query
            filterApps(query)
        }

        isAppsLoaded = false
        binding.btnConfirmSelection.isEnabled = false
        binding.btnConfirmSelection.alpha = 0.5f

        binding.btnConfirmSelection.setOnClickListener {
            confirmSelection()
        }

        loadApps()
    }

    private fun loadApps() {
        val appContext = context?.applicationContext ?: return
        val isRemote = arguments?.getBoolean(ARG_IS_REMOTE) ?: false
        val wardId = arguments?.getString(ARG_WARD_ID).orEmpty()
        val isBlockMode = FortressAppMode.fromWire(arguments?.getString(ARG_PICKER_MODE)) == FortressAppMode.BLOCK_LIST
        val initialWhitelist = savedRunPackages ?: if (isBlockMode) {
            arguments?.getStringArrayList(ARG_INITIAL_BLOCKLIST)?.toSet() ?: emptySet()
        } else {
            arguments?.getStringArrayList(ARG_INITIAL_WHITELIST)?.toSet() ?: emptySet()
        }
        val initialVpnBypass = if (isBlockMode) {
            emptySet()
        } else {
            savedNetPackages ?: (arguments?.getStringArrayList(ARG_INITIAL_VPN_BYPASS)?.toSet() ?: emptySet())
        }
        val customBlacklist = arguments?.getStringArrayList(ARG_BLACKLIST)?.toSet() ?: emptySet()

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (isRemote && wardId.isBlank()) {
                    Timber.tag(TAG).w("Refusing remote curfew app load: blank wardId")
                    withContext(Dispatchers.Main) {
                        if (isAdded) dismissAllowingStateLoss()
                    }
                    return@launch
                }

                val result = if (!isRemote) {
                    CurfewPickerDataHelper.loadLocalApps(
                        appContext = appContext,
                        initialWhitelist = initialWhitelist,
                        initialVpnBypass = initialVpnBypass,
                        customBlacklist = customBlacklist,
                        isBlockMode = isBlockMode
                    )
                } else {
                    CurfewPickerDataHelper.loadRemoteApps(
                        appContext = appContext,
                        wardId = wardId,
                        initialWhitelist = initialWhitelist,
                        initialVpnBypass = initialVpnBypass,
                        customBlacklist = customBlacklist,
                        isBlockMode = isBlockMode
                    )
                }

                withContext(Dispatchers.Main) {
                    if (_binding != null) {
                        allApps.clear()
                        allApps.addAll(result.visibleItems)
                        hiddenInitialRunPackages = result.hiddenRunPackages
                        hiddenInitialVpnBypass = result.hiddenNetPackages
                        if (initialRunPackages == null) {
                            initialRunPackages = currentRunSelection()
                        }
                        if (initialNetPackages == null) {
                            initialNetPackages = currentNetSelection()
                        }
                        isAppsLoaded = true
                        binding.btnConfirmSelection.isEnabled = true
                        binding.btnConfirmSelection.alpha = 1.0f
                        filterApps(binding.etSearchApp.text?.toString().orEmpty())
                        updateConfirmButton()
                        dismissGuard?.syncState()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed loading curfew apps")
                withContext(Dispatchers.Main) {
                    if (isAdded) dismissAllowingStateLoss()
                }
            }
        }
    }

    private fun filterApps(query: String) {
        filteredApps.clear()
        if (query.isBlank()) {
            filteredApps.addAll(allApps)
        } else {
            val q = query.trim().lowercase()
            filteredApps.addAll(allApps.filter {
                it.appName.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            })
        }
        adapter.submitItems(filteredApps.toList())
    }

    private fun updateConfirmButton() {
        val b = _binding ?: return
        val isBlockMode = FortressAppMode.fromWire(arguments?.getString(ARG_PICKER_MODE)) == FortressAppMode.BLOCK_LIST
        val allowNetSelection = !isBlockMode && (arguments?.getBoolean(ARG_ALLOW_NET_SELECTION, true) ?: true)
        if (isAppsLoaded) {
            val counts = CurfewSelectionCounts.fromItems(
                items = allApps,
                allowNetSelection = allowNetSelection,
                isBlockMode = isBlockMode,
                hiddenSelectedRunPackages = hiddenInitialRunPackages,
                hiddenSelectedNetPackages = hiddenInitialVpnBypass
            )
            b.tvPickerSummary.isVisible = true
            b.tvPickerSummary.text = when {
                isBlockMode -> getString(
                    R.string.curfew_picker_summary_block_mode,
                    counts.blocked,
                    counts.openNoNet
                )
                allowNetSelection -> getString(
                    R.string.curfew_picker_summary_3state,
                    counts.openWithNet,
                    counts.openNoNet,
                    counts.blocked
                )
                else -> getString(
                    R.string.curfew_picker_summary_allow_no_net,
                    counts.openNoNet,
                    counts.blocked
                )
            }
        } else {
            b.tvPickerSummary.isVisible = false
        }
        val count = (allApps.filter { it.isRunAllowed }.map { it.packageName }.toSet() + hiddenInitialRunPackages).size
        if (count > 0) {
            b.btnConfirmSelection.text = if (isBlockMode) {
                getString(R.string.curfew_picker_btn_confirm_block_count, count)
            } else {
                getString(R.string.curfew_picker_btn_confirm_count, count)
            }
        } else {
            b.btnConfirmSelection.text = getString(R.string.curfew_picker_btn_confirm)
        }
    }

    private fun confirmSelection() {
        if (!isAppsLoaded) return
        binding.btnConfirmSelection.isEnabled = false
        val pickerMode = FortressAppMode.fromWire(arguments?.getString(ARG_PICKER_MODE))
        val isBlockMode = pickerMode == FortressAppMode.BLOCK_LIST
        val allowNetSelection = !isBlockMode && (arguments?.getBoolean(ARG_ALLOW_NET_SELECTION, true) ?: true)
        val selected = allApps.filter { it.isRunAllowed }.map { it.packageName }.toSet() + hiddenInitialRunPackages
        val newVpnBypass = if (allowNetSelection) {
            allApps.filter { it.isRunAllowed && it.isNetAllowed }.map { it.packageName }.toSet() + hiddenInitialVpnBypass
        } else {
            emptySet()
        }

        val resultBundle = Bundle().apply {
            putString(RESULT_PICKER_MODE, pickerMode.wireValue)
            if (isBlockMode) {
                putStringArrayList(RESULT_BLOCKLIST, ArrayList(selected))
            } else {
                putStringArrayList(RESULT_WHITELIST, ArrayList(selected))
                putStringArrayList(RESULT_VPN_BYPASS, ArrayList(newVpnBypass))
            }
        }
        parentFragmentManager.setFragmentResult(REQUEST_KEY, resultBundle)
        dismissGuard?.markCompletedAndDismiss()
    }

    private fun currentRunSelection(): Set<String> =
        allApps.filter { it.isRunAllowed }.map { it.packageName }.toSet() + hiddenInitialRunPackages

    private fun currentNetSelection(): Set<String> {
        val isBlockMode = FortressAppMode.fromWire(arguments?.getString(ARG_PICKER_MODE)) == FortressAppMode.BLOCK_LIST
        val allowNetSelection = !isBlockMode && (arguments?.getBoolean(ARG_ALLOW_NET_SELECTION, true) ?: true)
        return if (allowNetSelection) {
            allApps.filter { it.isRunAllowed && it.isNetAllowed }.map { it.packageName }.toSet() + hiddenInitialVpnBypass
        } else {
            emptySet()
        }
    }

    private fun hasSelectionChanges(): Boolean {
        if (!isAppsLoaded) return false
        val baseRun = initialRunPackages ?: return false
        val baseNet = initialNetPackages ?: return false
        return currentRunSelection() != baseRun || currentNetSelection() != baseNet
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (isAppsLoaded) {
            outState.putBoolean(KEY_STATE_LOADED, true)
            outState.putStringArrayList(KEY_SAVED_RUN, ArrayList(currentRunSelection()))
            outState.putStringArrayList(KEY_SAVED_NET, ArrayList(currentNetSelection()))
            initialRunPackages?.let { outState.putStringArrayList(KEY_BASELINE_RUN, ArrayList(it)) }
            initialNetPackages?.let { outState.putStringArrayList(KEY_BASELINE_NET, ArrayList(it)) }
        } else if (savedRunPackages != null) {
            outState.putBoolean(KEY_STATE_LOADED, true)
            outState.putStringArrayList(KEY_SAVED_RUN, ArrayList(savedRunPackages.orEmpty()))
            outState.putStringArrayList(KEY_SAVED_NET, ArrayList(savedNetPackages.orEmpty()))
            initialRunPackages?.let { outState.putStringArrayList(KEY_BASELINE_RUN, ArrayList(it)) }
            initialNetPackages?.let { outState.putStringArrayList(KEY_BASELINE_NET, ArrayList(it)) }
        }
        val query = _binding?.etSearchApp?.text?.toString() ?: savedSearchQuery
        outState.putString(KEY_SEARCH_QUERY, query)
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

    companion object {
        const val TAG = "CurfewAppPicker"
        const val REQUEST_KEY = "curfew_app_picker_request"
        const val RESULT_WHITELIST = "result_curfew_whitelist"
        const val RESULT_VPN_BYPASS = "result_curfew_vpn_bypass"
        const val RESULT_BLOCKLIST = "result_curfew_blocklist"
        const val RESULT_PICKER_MODE = "result_curfew_picker_mode"

        private const val ARG_IS_REMOTE = "arg_is_remote"
        private const val ARG_WARD_ID = "arg_ward_id"
        private const val ARG_INITIAL_WHITELIST = "arg_initial_whitelist"
        private const val ARG_INITIAL_VPN_BYPASS = "arg_initial_vpn_bypass"
        private const val ARG_BLACKLIST = "arg_blacklist"
        private const val KEY_SEARCH_QUERY = "key_search_query"
        private const val ARG_ALLOW_NET_SELECTION = "arg_allow_net_selection"
        private const val ARG_PICKER_MODE = "arg_picker_mode"
        private const val ARG_INITIAL_BLOCKLIST = "arg_initial_blocklist"
        private const val ARG_PICKER_CONTEXT = "arg_picker_context"

        const val CONTEXT_CURFEW = "curfew"
        const val CONTEXT_FORTRESS = "fortress"

        internal data class PickerHeaderStrings(
            @StringRes val titleRes: Int,
            @StringRes val descRes: Int
        )

        internal fun resolvePickerHeaderStrings(
            pickerContext: String?,
            isBlockMode: Boolean,
            allowNetSelection: Boolean
        ): PickerHeaderStrings {
            return if (pickerContext == CONTEXT_FORTRESS) {
                PickerHeaderStrings(
                    titleRes = if (isBlockMode) {
                        R.string.fortress_picker_title_blocklist
                    } else {
                        R.string.fortress_picker_title_allowlist
                    },
                    descRes = when {
                        isBlockMode -> R.string.fortress_picker_desc_blocklist
                        allowNetSelection -> R.string.fortress_picker_desc_allowlist
                        else -> R.string.fortress_picker_desc_run_only
                    }
                )
            } else {
                PickerHeaderStrings(
                    titleRes = if (isBlockMode) {
                        R.string.curfew_picker_title_blocklist
                    } else {
                        R.string.curfew_picker_title
                    },
                    descRes = when {
                        isBlockMode -> R.string.curfew_picker_desc_blocklist
                        allowNetSelection -> R.string.curfew_picker_desc
                        else -> R.string.curfew_picker_desc_run_only
                    }
                )
            }
        }

        private const val KEY_STATE_LOADED = "state_apps_loaded"
        private const val KEY_SAVED_RUN = "state_saved_run_packages"
        private const val KEY_SAVED_NET = "state_saved_net_packages"
        private const val KEY_BASELINE_RUN = "state_baseline_run_packages"
        private const val KEY_BASELINE_NET = "state_baseline_net_packages"

        fun newInstance(
            isRemote: Boolean,
            wardId: String,
            initialWhitelist: Set<String>,
            initialVpnBypass: Set<String>,
            blacklist: Set<String>,
            allowNetSelection: Boolean = true,
            pickerMode: FortressAppMode = FortressAppMode.ALLOW_LIST,
            initialBlocklist: Set<String> = emptySet(),
            pickerContext: String = CONTEXT_CURFEW
        ): CurfewAppPickerBottomSheet {
            return CurfewAppPickerBottomSheet().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_IS_REMOTE, isRemote)
                    putString(ARG_WARD_ID, wardId)
                    putStringArrayList(ARG_INITIAL_WHITELIST, ArrayList(initialWhitelist))
                    putStringArrayList(ARG_INITIAL_VPN_BYPASS, ArrayList(initialVpnBypass))
                    putStringArrayList(ARG_BLACKLIST, ArrayList(blacklist))
                    putBoolean(ARG_ALLOW_NET_SELECTION, allowNetSelection)
                    putString(ARG_PICKER_MODE, pickerMode.wireValue)
                    putStringArrayList(ARG_INITIAL_BLOCKLIST, ArrayList(initialBlocklist))
                    putString(ARG_PICKER_CONTEXT, pickerContext)
                }
            }
        }
    }
}
