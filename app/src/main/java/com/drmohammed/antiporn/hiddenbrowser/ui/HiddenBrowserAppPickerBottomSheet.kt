package com.drmohammed.antiporn.hiddenbrowser.ui

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.databinding.BottomSheetHiddenBrowserAppPickerBinding
import com.drmohammed.antiporn.databinding.ItemHiddenBrowserPickerHeaderBinding
import com.drmohammed.antiporn.databinding.ItemWaqfaAppPickerBinding
import com.drmohammed.antiporn.hiddenbrowser.registry.HiddenBrowserAppCatalog
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.isCompactViewportForIme
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

/**
 * Bottom sheet app picker for Hidden Browser Shield with Recommended & Other sections
 * and hybrid WebView app confirmation warning.
 */
class HiddenBrowserAppPickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetHiddenBrowserAppPickerBinding? = null
    private val binding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")
    private var warningDialog: androidx.appcompat.app.AlertDialog? = null

    private data class AppItem(
        val packageName: String,
        val appName: String,
        val isRecommended: Boolean,
        var isSelected: Boolean
    )

    private sealed class PickerRow {
        data class Header(val titleRes: Int) : PickerRow()
        data class App(val item: AppItem) : PickerRow()
    }

    private val allApps = mutableListOf<AppItem>()
    private val visibleRows = mutableListOf<PickerRow>()
    private lateinit var adapter: PickerAdapter
    private var currentSavedSelections: Set<String>? = null
    private var initialSelectedPackages: Set<String>? = null
    private var isAppsLoaded = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getStringArrayList(KEY_CURRENT_SELECTIONS)?.let {
            currentSavedSelections = it.toSet()
        }
        savedInstanceState?.getStringArrayList(KEY_BASELINE_SELECTIONS)?.let {
            initialSelectedPackages = it.toSet()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (isAppsLoaded) {
            val selected = allApps.filter { it.isSelected }.map { it.packageName }
            outState.putStringArrayList(KEY_CURRENT_SELECTIONS, ArrayList(selected))
        } else {
            currentSavedSelections?.let {
                outState.putStringArrayList(KEY_CURRENT_SELECTIONS, ArrayList(it))
            }
        }
        initialSelectedPackages?.let {
            outState.putStringArrayList(KEY_BASELINE_SELECTIONS, ArrayList(it))
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetHiddenBrowserAppPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        val compactForIme = isCompactViewportForIme()
        applyBottomSheetInsets(view, includeIme = true) { imeVisible ->
            if (_binding != null && compactForIme) {
                binding.btnConfirmSelection.isVisible = !imeVisible
                binding.btnSelectRecommended.isVisible = !imeVisible && hasUnselectedRecommended()
            }
        }

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { hasSelectionChanges() },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        val isRemote = arguments?.getBoolean(ARG_IS_REMOTE) ?: false
        adapter = PickerAdapter(visibleRows, isLocalMode = !isRemote) { item ->
            handleAppClicked(item)
        }
        binding.rvApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvApps.adapter = adapter
        binding.etSearchApp.doAfterTextChanged { filterApps(it?.toString().orEmpty()) }
        binding.btnSelectRecommended.setOnClickListener {
            var changed = false
            allApps.forEach { item ->
                if (item.isRecommended &&
                    !item.isSelected &&
                    !HiddenBrowserAppCatalog.isHybridWarningApp(item.packageName)
                ) {
                    item.isSelected = true
                    changed = true
                }
            }
            if (changed) {
                visibleRows.forEachIndexed { index, row ->
                    if (row is PickerRow.App && row.item.isRecommended && row.item.isSelected) {
                        adapter.notifyItemChanged(index, PAYLOAD_CHECKBOX)
                    }
                }
                updateConfirmButton()
                updateRecommendedButton()
                dismissGuard?.syncState()
            }
        }
        binding.btnConfirmSelection.isEnabled = false
        binding.btnConfirmSelection.setOnClickListener {
            binding.btnConfirmSelection.isEnabled = false
            val selected = allApps.filter { it.isSelected }.map { it.packageName }
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply {
                    putStringArrayList(RESULT_SELECTED_PACKAGES, ArrayList(selected))
                }
            )
            dismissGuard?.markCompletedAndDismiss()
        }

        loadApps()
    }

    private fun handleAppClicked(item: AppItem) {
        if (!item.isSelected && HiddenBrowserAppCatalog.isHybridWarningApp(item.packageName)) {
            if (warningDialog?.isShowing == true) return
            warningDialog = MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.hidden_browser_hybrid_warn_title)
                .setMessage(getString(R.string.hidden_browser_hybrid_warn_msg, item.appName))
                .setPositiveButton(R.string.hidden_browser_hybrid_warn_confirm) { _, _ ->
                    toggleAppSelection(item, true)
                }
                .setNegativeButton(R.string.dialog_btn_cancel, null)
                .setOnDismissListener { warningDialog = null }
                .show()
            return
        }
        toggleAppSelection(item, !item.isSelected)
    }

    private fun toggleAppSelection(item: AppItem, selected: Boolean) {
        item.isSelected = selected
        val rowIndex = visibleRows.indexOfFirst { it is PickerRow.App && it.item.packageName == item.packageName }
        if (rowIndex != -1) adapter.notifyItemChanged(rowIndex, PAYLOAD_CHECKBOX)
        updateConfirmButton()
        updateRecommendedButton()
        dismissGuard?.syncState()
    }

    private fun loadApps() {
        val appContext = context?.applicationContext ?: return
        val isRemote = arguments?.getBoolean(ARG_IS_REMOTE) ?: false
        val wardId = arguments?.getString(ARG_WARD_ID).orEmpty()
        val initialSelected = currentSavedSelections
            ?: arguments?.getStringArrayList(ARG_INITIAL_SELECTED)?.toSet()
            ?: emptySet()

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (isRemote && wardId.isBlank()) {
                    Timber.tag(TAG).w("Refusing remote HiddenBrowser app load: blank wardId")
                    withContext(Dispatchers.Main) {
                        if (isAdded) dismissAllowingStateLoss()
                    }
                    return@launch
                }
                val loaded = if (isRemote) {
                    loadRemoteApps(appContext, wardId, initialSelected)
                } else {
                    loadLocalApps(appContext, initialSelected)
                } ?: run {
                    Timber.tag(TAG).w("Remote inventory unavailable for ward (%s); aborting picker", wardId)
                    withContext(Dispatchers.Main) {
                        if (isAdded) dismissAllowingStateLoss()
                    }
                    return@launch
                }
                loaded.sortWith(
                    compareByDescending<AppItem> { it.isSelected }
                        .thenBy { it.appName.lowercase(Locale.ROOT) }
                )
                withContext(Dispatchers.Main) {
                    if (_binding != null) {
                        isAppsLoaded = true
                        allApps.clear()
                        allApps.addAll(loaded)
                        if (initialSelectedPackages == null) {
                            initialSelectedPackages = allApps.filter { it.isSelected }.map { it.packageName }.toSet()
                        }
                        filterApps(binding.etSearchApp.text?.toString().orEmpty())
                        binding.btnConfirmSelection.isEnabled = true
                        updateConfirmButton()
                        updateRecommendedButton()
                        dismissGuard?.syncState()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed loading HiddenBrowser apps")
                withContext(Dispatchers.Main) {
                    if (isAdded) dismissAllowingStateLoss()
                }
            }
        }
    }

    private fun loadLocalApps(appContext: Context, initialSelected: Set<String>): MutableList<AppItem> {
        val list = mutableListOf<AppItem>()
        val seen = mutableSetOf<String>()
        val pm = appContext.packageManager
        val installedBrowsers = InstalledBrowsersCache.getInstalledBrowsers(appContext)
        val intent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        for (info in pm.queryIntentActivities(intent, 0)) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            if (HiddenBrowserAppCatalog.isExcludedPackage(appContext, pkg, isRemote = false, installedBrowsers)) {
                continue
            }
            val label = info.loadLabel(pm).toString().takeIf { it.isNotBlank() } ?: pkg
            list.add(
                AppItem(
                    packageName = pkg,
                    appName = label,
                    isRecommended = HiddenBrowserAppCatalog.isRecommendedPackage(pkg),
                    isSelected = pkg in initialSelected
                )
            )
        }
        return list
    }

    private suspend fun loadRemoteApps(
        appContext: Context,
        wardId: String,
        initialSelected: Set<String>
    ): MutableList<AppItem>? {
        val list = mutableListOf<AppItem>()
        val seen = mutableSetOf<String>()
        val firestore = FirebaseFirestore.getInstance()
        val doc: DocumentSnapshot? = try {
            firestore.collection("inventories").document(wardId).get().await()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Network fetch failed for ward inventory (%s), trying cache", wardId)
            try {
                firestore.collection("inventories").document(wardId).get(Source.CACHE).await()
            } catch (cacheEx: Exception) {
                if (cacheEx is CancellationException) throw cacheEx
                Timber.tag(TAG).w(cacheEx, "Cache fetch failed for ward inventory (%s)", wardId)
                null
            }
        }
        if (doc == null) return null
        val rawApps = (doc.get("apps") as? List<*>) ?: emptyList<Any?>()
        val parsedApps = rawApps.mapNotNull { raw ->
            @Suppress("UNCHECKED_CAST")
            (raw as? Map<String, Any?>)?.let { InstalledAppDto.fromMap(it) }
        }.filter { it.packageName.isNotBlank() }
        val detectedBrowsers = WordShieldScopeResolver.detectBrowsersFromInventory(parsedApps)
        for (app in parsedApps) {
            val pkg = app.packageName
            if (!seen.add(pkg)) continue
            if (HiddenBrowserAppCatalog.isExcludedPackage(appContext, pkg, isRemote = true, detectedBrowsers)) {
                continue
            }
            list.add(
                AppItem(
                    packageName = pkg,
                    appName = app.appName.ifBlank { pkg },
                    isRecommended = HiddenBrowserAppCatalog.isRecommendedPackage(pkg),
                    isSelected = pkg in initialSelected
                )
            )
        }
        return list
    }

    private fun filterApps(query: String) {
        val q = query.trim().lowercase(Locale.ROOT)
        val matching = if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter {
                it.appName.lowercase(Locale.ROOT).contains(q) ||
                    it.packageName.lowercase(Locale.ROOT).contains(q)
            }
        }
        val recommended = matching.filter { it.isRecommended }
        val others = matching.filterNot { it.isRecommended }
        visibleRows.clear()
        if (recommended.isNotEmpty()) {
            visibleRows.add(PickerRow.Header(R.string.hidden_browser_picker_section_recommended))
            recommended.forEach { visibleRows.add(PickerRow.App(it)) }
        }
        if (others.isNotEmpty()) {
            visibleRows.add(PickerRow.Header(R.string.hidden_browser_picker_section_other))
            others.forEach { visibleRows.add(PickerRow.App(it)) }
        }
        val isEmpty = visibleRows.isEmpty()
        binding.tvEmptySearch.isVisible = isEmpty
        binding.rvApps.isVisible = !isEmpty
        adapter.notifyDataSetChanged()
    }

    private fun updateConfirmButton() {
        binding.btnConfirmSelection.text = getString(
            R.string.hidden_browser_picker_confirm_count,
            allApps.count { it.isSelected }
        )
    }

    private fun hasUnselectedRecommended(): Boolean =
        allApps.any {
            it.isRecommended &&
                !it.isSelected &&
                !HiddenBrowserAppCatalog.isHybridWarningApp(it.packageName)
        }

    private fun updateRecommendedButton() {
        val unselectedRecommended = allApps.count {
            it.isRecommended &&
                !it.isSelected &&
                !HiddenBrowserAppCatalog.isHybridWarningApp(it.packageName)
        }
        binding.btnSelectRecommended.isVisible = unselectedRecommended > 0
        if (unselectedRecommended > 0) {
            binding.btnSelectRecommended.text = getString(
                R.string.hidden_browser_picker_select_recommended,
                unselectedRecommended
            )
        }
    }

    private fun hasSelectionChanges(): Boolean {
        if (!isAppsLoaded) return false
        val baseline = initialSelectedPackages ?: return false
        return allApps.filter { it.isSelected }.map { it.packageName }.toSet() != baseline
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        warningDialog?.dismiss()
        warningDialog = null
        super.onDestroyView()
        _binding = null
    }

    private class PickerAdapter(
        private val rows: List<PickerRow>,
        private val isLocalMode: Boolean,
        private val onAppClick: (AppItem) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        inner class HeaderViewHolder(private val binding: ItemHiddenBrowserPickerHeaderBinding) :
            RecyclerView.ViewHolder(binding.root) {
            fun bind(row: PickerRow.Header) = binding.tvSectionHeader.setText(row.titleRes)
        }

        inner class AppViewHolder(private val binding: ItemWaqfaAppPickerBinding) :
            RecyclerView.ViewHolder(binding.root) {
            fun bind(item: AppItem) {
                binding.tvAppName.text = item.appName
                binding.tvPackageName.text = item.packageName
                binding.cbSelected.setOnCheckedChangeListener(null)
                binding.cbSelected.isChecked = item.isSelected
                AppIconResolver.loadIcon(binding.ivAppIcon, item.packageName, item.appName, isLocalMode)
                binding.root.setOnClickListener { onAppClick(item) }
                binding.cbSelected.setOnClickListener { onAppClick(item) }
            }
            fun bindCheckboxOnly(isSelected: Boolean) {
                binding.cbSelected.setOnCheckedChangeListener(null)
                binding.cbSelected.isChecked = isSelected
            }
        }

        override fun getItemViewType(position: Int): Int =
            if (rows[position] is PickerRow.Header) VIEW_TYPE_HEADER else VIEW_TYPE_APP

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_TYPE_HEADER) {
                HeaderViewHolder(ItemHiddenBrowserPickerHeaderBinding.inflate(inflater, parent, false))
            } else {
                AppViewHolder(ItemWaqfaAppPickerBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is PickerRow.Header -> (holder as HeaderViewHolder).bind(row)
                is PickerRow.App -> (holder as AppViewHolder).bind(row.item)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.contains(PAYLOAD_CHECKBOX) && holder is AppViewHolder) {
                (rows[position] as? PickerRow.App)?.let { holder.bindCheckboxOnly(it.item.isSelected) }
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun getItemCount(): Int = rows.size
    }

    companion object {
        const val TAG = "HiddenBrowserAppPicker"
        const val REQUEST_KEY = "req_hidden_browser_app_picker"
        const val RESULT_SELECTED_PACKAGES = "result_selected_packages"

        private const val ARG_IS_REMOTE = "arg_is_remote"
        private const val ARG_WARD_ID = "arg_ward_id"
        private const val ARG_INITIAL_SELECTED = "arg_initial_selected"
        private const val KEY_CURRENT_SELECTIONS = "key_current_selections"
        private const val KEY_BASELINE_SELECTIONS = "key_baseline_selections"
        private const val PAYLOAD_CHECKBOX = "payload_checkbox"
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_APP = 1

        fun newInstance(
            isRemote: Boolean,
            wardId: String,
            initialSelectedPackages: Set<String>
        ): HiddenBrowserAppPickerBottomSheet = HiddenBrowserAppPickerBottomSheet().apply {
            arguments = Bundle().apply {
                putBoolean(ARG_IS_REMOTE, isRemote)
                putString(ARG_WARD_ID, wardId)
                putStringArrayList(ARG_INITIAL_SELECTED, ArrayList(initialSelectedPackages))
            }
        }
    }
}
