package com.drmohammed.antiporn.ui.accountability

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Filter
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.BottomSheetNewInstallFreezeBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import timber.log.Timber
import java.util.Locale

internal class NewInstallFreezePlayInputHelper(
    private val contextProvider: () -> Context?,
    private val bindingProvider: () -> BottomSheetNewInstallFreezeBinding?,
    private val displayNameByPackage: MutableMap<String, String>,
    private val installedPackageSet: MutableSet<String>,
    private val customPackages: Set<String>,
    private val resolveDisplayName: (String) -> String,
    private val onAddPackage: (pkg: String, showToast: Boolean) -> Unit,
    private val onRequestMetadata: (pkg: String) -> Unit,
    private val onStartPlayStore: (Intent) -> Unit
) {
    private data class SuggestionItem(val label: String, val packageName: String)

    private var awaitingPlayStoreReturn = false
    private var suppressUrlAutoAdd = false
    private val installedSuggestions = LinkedHashMap<String, String>()
    var pendingClipboardPackage: String? = null
        private set

    fun setupSpecificAppsInput(installedArgs: List<String>) {
        val binding = bindingProvider() ?: return
        val ctx = contextProvider() ?: return

        val isArabic = ctx.resources.configuration.locales.get(0)?.language?.startsWith("ar", ignoreCase = true) ?: true
        for (entry in NewInstallFreezeCatalog.effectiveSearchableCatalog()) {
            val pkg = entry.packageName.lowercase(Locale.ROOT)
            displayNameByPackage[pkg] = if (isArabic) {
                entry.nameAr?.takeIf { it.isNotBlank() } ?: entry.displayName
            } else {
                entry.displayName
            }
        }

        installedPackageSet.clear()
        installedSuggestions.clear()
        for (raw in installedArgs) {
            val sep = raw.lastIndexOf('|')
            if (sep <= 0 || sep >= raw.lastIndex) continue
            val label = raw.substring(0, sep).trim()
            val pkg = raw.substring(sep + 1).trim().lowercase(Locale.ROOT)
            if (pkg.isEmpty()) continue
            installedPackageSet.add(pkg)
            displayNameByPackage.putIfAbsent(pkg, label.ifEmpty { pkg })
            installedSuggestions[pkg] = label.ifEmpty { pkg }
        }
        val installedSuggestionsSnapshot = installedSuggestions.toList()

        val currentItems = ArrayList<SuggestionItem>()
        val adapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_dropdown_item_1line) {
            init {
                setNotifyOnChange(false)
            }

            override fun getFilter(): Filter = object : Filter() {
                override fun performFiltering(constraint: CharSequence?): FilterResults {
                    val query = constraint?.toString().orEmpty().trim()
                    val matched = buildSuggestions(query, installedSuggestionsSnapshot, isArabic)
                    return FilterResults().apply {
                        values = matched
                        count = matched.size
                    }
                }

                @Suppress("UNCHECKED_CAST")
                override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                    currentItems.clear()
                    val list = results?.values as? List<SuggestionItem> ?: emptyList()
                    currentItems.addAll(list)
                    clear()
                    addAll(list.map { it.label })
                    notifyDataSetChanged()
                }
            }
        }

        binding.tilAddApp.setEndIconOnClickListener {
            submitCustomAppInput()
        }

        binding.actvAddApp.setAdapter(adapter)
        binding.actvAddApp.doAfterTextChanged { editable ->
            binding.tilAddApp.error = null
            if (suppressUrlAutoAdd) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val pastedPkg = NewInstallFreezeCatalog.parsePlayStoreUrl(raw)
            if (pastedPkg != null) {
                suppressUrlAutoAdd = true
                binding.actvAddApp.setText("")
                suppressUrlAutoAdd = false
                onAddPackage(pastedPkg, true)
            }
        }
        binding.actvAddApp.setOnItemClickListener { _, _, position, _ ->
            val picked = currentItems.getOrNull(position) ?: return@setOnItemClickListener
            suppressUrlAutoAdd = true
            binding.actvAddApp.setText("")
            suppressUrlAutoAdd = false
            onAddPackage(picked.packageName, true)
        }
        binding.actvAddApp.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitCustomAppInput()
                true
            } else {
                false
            }
        }
    }

    private fun buildSuggestions(
        query: String,
        installedSnapshot: List<Pair<String, String>>,
        isArabic: Boolean
    ): List<SuggestionItem> {
        val out = LinkedHashMap<String, SuggestionItem>()
        for (entry in NewInstallFreezeCatalog.searchCatalog(query, limit = 12)) {
            val pkg = entry.packageName.lowercase(Locale.ROOT)
            val primary = if (isArabic) {
                entry.nameAr?.takeIf { it.isNotBlank() } ?: entry.displayName
            } else {
                entry.displayName
            }
            val secondary = if (primary != entry.displayName) entry.displayName else pkg
            out[pkg] = SuggestionItem(label = "$primary — $secondary", packageName = pkg)
        }
        val qLower = query.lowercase(Locale.ROOT)
        for ((pkg, label) in installedSnapshot) {
            if (pkg in out) continue
            if (qLower.isEmpty() || label.lowercase(Locale.ROOT).contains(qLower) || pkg.contains(qLower)) {
                out[pkg] = SuggestionItem(label = "$label — $pkg", packageName = pkg)
                if (out.size >= 16) break
            }
        }
        return out.values.toList()
    }

    fun setupPlayStoreActions() {
        val binding = bindingProvider() ?: return
        binding.btnOpenPlayStore.setOnClickListener {
            awaitingPlayStoreReturn = true
            HisnFeedback.show(
                binding.root,
                R.string.freeze_play_store_tip,
                HisnFeedback.Severity.INFO,
                anchorView = binding.cardFreezeFooter
            )
            val launched = runCatching {
                onStartPlayStore(Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=")))
                true
            }.getOrElse {
                runCatching {
                    onStartPlayStore(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps")))
                    true
                }.getOrDefault(false)
            }
            if (!launched) {
                awaitingPlayStoreReturn = false
                Timber.tag(NewInstallFreezeConfigBottomSheet.TAG).w("Could not launch Google Play Store intent")
            }
        }
        binding.btnClipboardAccept.setOnClickListener {
            pendingClipboardPackage?.let { onAddPackage(it, true) }
            hideClipboardSuggestion()
        }
        binding.btnClipboardDismiss.setOnClickListener { hideClipboardSuggestion() }
    }

    fun onHostResumed() {
        if (!awaitingPlayStoreReturn) return
        awaitingPlayStoreReturn = false
        detectClipboardPlayLink()
    }

    private fun detectClipboardPlayLink() {
        val binding = bindingProvider() ?: return
        val pkg = NewInstallFreezeCatalog.parsePlayStoreUrl(readClipboardText()) ?: return
        if (pkg in customPackages) return
        pendingClipboardPackage = pkg
        binding.tvClipboardAppLabel.text = resolveDisplayName(pkg)
        binding.cardClipboardSuggestion.isVisible = true
        onRequestMetadata(pkg)
    }

    private fun hideClipboardSuggestion() {
        pendingClipboardPackage = null
        bindingProvider()?.cardClipboardSuggestion?.isVisible = false
    }

    private fun submitCustomAppInput() {
        val binding = bindingProvider() ?: return
        val ctx = contextProvider() ?: return
        val raw = binding.actvAddApp.text?.toString().orEmpty()
        val pkg = NewInstallFreezeCatalog.parsePlayStoreUrl(raw)
            ?: NewInstallFreezeCatalog.parsePackageInput(raw)
        if (pkg == null) {
            binding.tilAddApp.error = ctx.getString(R.string.freeze_invalid_package_error)
        } else {
            binding.tilAddApp.error = null
            suppressUrlAutoAdd = true
            binding.actvAddApp.setText("")
            suppressUrlAutoAdd = false
            onAddPackage(pkg, true)
        }
    }

    private fun readClipboardText(): String {
        val ctx = contextProvider() ?: return ""
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = clipboard.primaryClip ?: return ""
        return if (clip.itemCount > 0) {
            runCatching { clip.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty() }.getOrDefault("")
        } else {
            ""
        }
    }
}
