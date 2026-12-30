package com.drmohammed.antiporn.wordshield.ui

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.databinding.BottomSheetWaqfaAppPickerBinding
import com.drmohammed.antiporn.databinding.ItemWaqfaAppPickerBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.isCompactViewportForIme
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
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

class WordShieldAppPickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetWaqfaAppPickerBinding? = null
    private val binding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    data class AppItem(
        val packageName: String,
        val appName: String,
        var isSelected: Boolean
    )

    private val allApps = mutableListOf<AppItem>()
    private val filteredApps = mutableListOf<AppItem>()
    private lateinit var adapter: AppPickerAdapter
    private var currentSavedSelections: Set<String>? = null
    private var initialSelectedPackages: Set<String>? = null
    private var isAppsLoaded = false
    private var resolvedRemoteBrowsers: Set<String>? = null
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
        _binding = BottomSheetWaqfaAppPickerBinding.inflate(inflater, container, false)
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

        val isExclusionMode = arguments?.getBoolean(ARG_IS_EXCLUSION_MODE, false) ?: false
        binding.tvPickerTitle?.setText(
            if (isExclusionMode) R.string.word_shield_picker_exclude_title else R.string.word_shield_picker_title
        )
        binding.tvPickerDesc?.setText(
            if (isExclusionMode) R.string.word_shield_picker_exclude_desc else R.string.word_shield_picker_desc
        )

        val isRemote = arguments?.getBoolean(ARG_IS_REMOTE) ?: false
        adapter = AppPickerAdapter(filteredApps, isLocalMode = !isRemote) { item ->
            item.isSelected = !item.isSelected
            val index = filteredApps.indexOf(item)
            if (index != -1) adapter.notifyItemChanged(index, PAYLOAD_CHECKBOX)
            updateConfirmButton()
            dismissGuard?.syncState()
        }

        binding.rvApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvApps.adapter = adapter
        binding.etSearchApp.doAfterTextChanged { filterApps(it?.toString().orEmpty()) }
        binding.btnConfirmSelection.isEnabled = false
        binding.btnConfirmSelection.setOnClickListener {
            binding.btnConfirmSelection.isEnabled = false
            val selected = allApps.filter { it.isSelected }.map { it.packageName }
            val visible = allApps.map { it.packageName }
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply {
                    putBoolean(RESULT_IS_EXCLUSION_MODE, isExclusionMode)
                    putStringArrayList(RESULT_TARGETS, ArrayList(selected))
                    putStringArrayList(RESULT_VISIBLE_PACKAGES, ArrayList(visible))
                    resolvedRemoteBrowsers?.let { browsers ->
                        putStringArrayList(RESULT_RESOLVED_BROWSERS, ArrayList(browsers))
                    }
                }
            )
            dismissGuard?.markCompletedAndDismiss()
        }

        loadApps()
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
                    Timber.tag(TAG).w("Refusing remote WordShield app load: blank wardId")
                    withContext(Dispatchers.Main) {
                        if (isAdded) dismissAllowingStateLoss()
                    }
                    return@launch
                }
                val (list, loadedBrowsers) = if (isRemote) {
                    loadRemoteApps(appContext, wardId, initialSelected)
                } else {
                    loadLocalApps(appContext, initialSelected) to null
                } ?: run {
                    Timber.tag(TAG).w("Remote inventory unavailable for ward (%s); aborting picker", wardId)
                    withContext(Dispatchers.Main) {
                        if (isAdded) dismissAllowingStateLoss()
                    }
                    return@launch
                }
                list.sortWith(
                    compareByDescending<AppItem> { it.isSelected }
                        .thenBy { it.appName.lowercase(Locale.ROOT) }
                )
                withContext(Dispatchers.Main) {
                    if (_binding != null) {
                        isAppsLoaded = true
                        resolvedRemoteBrowsers = loadedBrowsers
                        allApps.clear()
                        allApps.addAll(list)
                        if (initialSelectedPackages == null) {
                            initialSelectedPackages = allApps.filter { it.isSelected }.map { it.packageName }.toSet()
                        }
                        filterApps(binding.etSearchApp.text?.toString().orEmpty())
                        binding.btnConfirmSelection.isEnabled = true
                        updateConfirmButton()
                        dismissGuard?.syncState()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed loading WordShield apps")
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
        val intent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        for (info in pm.queryIntentActivities(intent, 0)) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!seen.add(pkg) || isExcludedPackage(appContext, pkg, isRemote = false)) continue
            val label = info.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
            list.add(AppItem(pkg, label, pkg in initialSelected))
        }
        return list
    }

    private suspend fun loadRemoteApps(
        appContext: Context,
        wardId: String,
        initialSelected: Set<String>
    ): Pair<MutableList<AppItem>, Set<String>?>? {
        if (wardId.isBlank()) return null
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
        val isExclusionMode = arguments?.getBoolean(ARG_IS_EXCLUSION_MODE, false) ?: false
        val hasScopeConfigArgs = arguments?.containsKey(ARG_TARGET_PACKAGES) == true &&
            arguments?.containsKey(ARG_EXCLUDED_PACKAGES) == true
        val effectiveSelected = currentSavedSelections ?: if (isExclusionMode) {
            arguments?.getStringArrayList(ARG_EXCLUDED_PACKAGES)?.toSet().orEmpty()
        } else if (hasScopeConfigArgs) {
            val targets = arguments?.getStringArrayList(ARG_TARGET_PACKAGES)?.toSet().orEmpty()
            val excluded = arguments?.getStringArrayList(ARG_EXCLUDED_PACKAGES)?.toSet().orEmpty()
            val remoteDefaults = WordShieldScopeResolver.getRemoteDefaultSmartPackages(detectedBrowsers)
            (remoteDefaults + targets) - excluded
        } else {
            initialSelected + detectedBrowsers
        }

        parsedApps.forEach { app ->
            val pkg = app.packageName
            if (seen.add(pkg) && !isExcludedPackage(appContext, pkg, isRemote = true)) {
                list.add(AppItem(pkg, app.appName.ifBlank { pkg }, pkg in effectiveSelected))
            }
        }
        return list to detectedBrowsers
    }

    private fun isExcludedPackage(appContext: Context, pkg: String, isRemote: Boolean): Boolean {
        if (pkg.isBlank() || pkg == appContext.packageName) return true
        if (pkg == "com.android.systemui" || pkg == "android") return true
        if (BankingAppRegistry.isAllowed(pkg)) return true
        return !isRemote && LauncherPackageCache.isDefaultLauncher(appContext, pkg)
    }

    private fun filterApps(query: String) {
        val next = if (query.isBlank()) {
            allApps.toList()
        } else {
            val q = query.trim().lowercase(Locale.ROOT)
            allApps.filter {
                it.appName.lowercase(Locale.ROOT).contains(q) || it.packageName.lowercase(Locale.ROOT).contains(q)
            }
        }
        adapter.submitItems(next)
    }

    private fun updateConfirmButton() {
        val count = allApps.count { it.isSelected }
        binding.btnConfirmSelection.text = if (count > 0) {
            getString(R.string.waqfa_btn_confirm_selection_count, count)
        } else {
            getString(R.string.waqfa_btn_confirm_selection)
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
        super.onDestroyView()
        _binding = null
    }

    inner class AppPickerAdapter(
        private val items: MutableList<AppItem>,
        private val isLocalMode: Boolean,
        private val onItemClick: (AppItem) -> Unit
    ) : RecyclerView.Adapter<AppPickerAdapter.AppViewHolder>() {

        fun submitItems(newItems: List<AppItem>) {
            val oldItems = items.toList()
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldItems.size
                override fun getNewListSize(): Int = newItems.size
                override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                    oldItems[oldPos].packageName == newItems[newPos].packageName
                override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                    oldItems[oldPos] == newItems[newPos]
            })
            items.clear()
            items.addAll(newItems)
            diff.dispatchUpdatesTo(this)
        }

        inner class AppViewHolder(val itemBinding: ItemWaqfaAppPickerBinding) :
            RecyclerView.ViewHolder(itemBinding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder =
            AppViewHolder(ItemWaqfaAppPickerBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: AppViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.contains(PAYLOAD_CHECKBOX)) {
                holder.itemBinding.cbSelected.isChecked = items[position].isSelected
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
            val item = items[position]
            holder.itemBinding.tvAppName.text = item.appName
            holder.itemBinding.tvPackageName.text = item.packageName
            AppIconResolver.loadIcon(holder.itemBinding.ivAppIcon, item.packageName, item.appName, isLocalMode)
            holder.itemBinding.cbSelected.isChecked = item.isSelected
            holder.itemBinding.root.setOnClickListener { onItemClick(item) }
            holder.itemBinding.cbSelected.setOnClickListener { onItemClick(item) }
        }

        override fun onViewRecycled(holder: AppViewHolder) {
            super.onViewRecycled(holder)
            AppIconResolver.cancelLoad(holder.itemBinding.ivAppIcon)
        }

        override fun getItemCount(): Int = items.size
    }

    companion object {
        const val TAG = "WordShieldAppPicker"
        const val REQUEST_KEY = "word_shield_app_picker_request"
        const val RESULT_TARGETS = "result_word_shield_targets"
        const val RESULT_IS_EXCLUSION_MODE = "result_word_shield_is_exclusion_mode"
        const val RESULT_VISIBLE_PACKAGES = "result_word_shield_visible_packages"
        const val RESULT_RESOLVED_BROWSERS = "result_word_shield_resolved_browsers"

        private const val ARG_IS_REMOTE = "arg_is_remote"
        private const val ARG_WARD_ID = "arg_ward_id"
        private const val ARG_INITIAL_SELECTED = "arg_initial_selected"
        private const val ARG_TARGET_PACKAGES = "arg_target_packages"
        private const val ARG_EXCLUDED_PACKAGES = "arg_excluded_packages"
        private const val ARG_IS_EXCLUSION_MODE = "arg_is_exclusion_mode"
        private const val KEY_CURRENT_SELECTIONS = "key_current_selections"
        private const val KEY_BASELINE_SELECTIONS = "key_baseline_selections"
        private const val PAYLOAD_CHECKBOX = "payload_checkbox"

        fun newInstance(
            isRemote: Boolean,
            wardId: String,
            initialSelectedPackages: Set<String>,
            targetPackages: Set<String> = emptySet(),
            excludedPackages: Set<String> = emptySet(),
            isExclusionMode: Boolean = false
        ): WordShieldAppPickerBottomSheet = WordShieldAppPickerBottomSheet().apply {
            arguments = Bundle().apply {
                putBoolean(ARG_IS_REMOTE, isRemote)
                putString(ARG_WARD_ID, wardId)
                putStringArrayList(ARG_INITIAL_SELECTED, ArrayList(initialSelectedPackages))
                putStringArrayList(ARG_TARGET_PACKAGES, ArrayList(targetPackages))
                putStringArrayList(ARG_EXCLUDED_PACKAGES, ArrayList(excludedPackages))
                putBoolean(ARG_IS_EXCLUSION_MODE, isExclusionMode)
            }
        }
    }
}
