package com.drmohammed.antiporn.ui.accountability

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.BottomSheetNewInstallFreezeBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import timber.log.Timber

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
    private var awaitingPlayStoreReturn = false
    var pendingClipboardPackage: String? = null
        private set

    fun setupSpecificAppsInput(installedArgs: List<String>) {
        val binding = bindingProvider() ?: return
        val ctx = contextProvider() ?: return
        val suggestions = LinkedHashMap<String, String>()
        for (entry in NewInstallFreezeCatalog.SEARCHABLE_CATALOG) {
            val pkg = entry.packageName.lowercase()
            displayNameByPackage[pkg] = entry.displayName
            suggestions["${entry.displayName} ($pkg)"] = pkg
        }
        installedPackageSet.clear()
        for (raw in installedArgs) {
            val sep = raw.lastIndexOf('|')
            if (sep <= 0 || sep >= raw.lastIndex) continue
            val label = raw.substring(0, sep).trim()
            val pkg = raw.substring(sep + 1).trim().lowercase()
            if (pkg.isEmpty()) continue
            installedPackageSet.add(pkg)
            displayNameByPackage.putIfAbsent(pkg, label.ifEmpty { pkg })
            suggestions.putIfAbsent("$label ($pkg)", pkg)
        }
        binding.actvAddApp.setAdapter(
            ArrayAdapter(ctx, android.R.layout.simple_dropdown_item_1line, suggestions.keys.toList())
        )
        binding.actvAddApp.doAfterTextChanged { binding.tilAddApp.error = null }
        binding.actvAddApp.setOnItemClickListener { parent, _, position, _ ->
            val picked = parent.getItemAtPosition(position)?.toString() ?: return@setOnItemClickListener
            val pkg = suggestions[picked] ?: extractPackageFromSuggestion(picked) ?: return@setOnItemClickListener
            onAddPackage(pkg, false)
            binding.actvAddApp.setText("")
        }
        binding.actvAddApp.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitCustomAppInput()
                true
            } else {
                false
            }
        }
        binding.btnAddCustomApp.setOnClickListener { submitCustomAppInput() }
    }

    fun setupPlayStoreActions() {
        val binding = bindingProvider() ?: return
        binding.btnPastePlayLink.setOnClickListener {
            val text = readClipboardText()
            val pkg = NewInstallFreezeCatalog.parsePlayStoreUrl(text)
                ?: NewInstallFreezeCatalog.parsePackageInput(text)
            if (pkg == null) {
                HisnFeedback.show(
                    binding.root,
                    R.string.freeze_clipboard_no_play_link,
                    HisnFeedback.Severity.WARNING,
                    anchorView = binding.cardFreezeFooter
                )
                return@setOnClickListener
            }
            onAddPackage(pkg, true)
        }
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
        val pkg = extractPackageFromSuggestion(raw)
            ?: NewInstallFreezeCatalog.parsePlayStoreUrl(raw)
            ?: NewInstallFreezeCatalog.parsePackageInput(raw)
        if (pkg == null) {
            binding.tilAddApp.error = ctx.getString(R.string.freeze_invalid_package_error)
        } else {
            binding.tilAddApp.error = null
            onAddPackage(pkg, false)
            binding.actvAddApp.setText("")
        }
    }

    private fun extractPackageFromSuggestion(raw: String): String? {
        val openIdx = raw.lastIndexOf('(')
        val closeIdx = raw.lastIndexOf(')')
        return if (openIdx in 0 until closeIdx) {
            NewInstallFreezeCatalog.parsePackageInput(raw.substring(openIdx + 1, closeIdx))
        } else {
            null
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
