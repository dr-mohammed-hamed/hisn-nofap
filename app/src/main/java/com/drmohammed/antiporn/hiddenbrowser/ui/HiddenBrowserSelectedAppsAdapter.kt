package com.drmohammed.antiporn.hiddenbrowser.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.text.BidiFormatter
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemHiddenBrowserSelectedAppBinding
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.google.android.material.dialog.MaterialAlertDialogBuilder

data class SelectedHiddenBrowserAppItem(
    val packageName: String,
    val appName: String,
    val blockMode: HiddenBrowserBlockMode,
    val isLocalMode: Boolean,
    val isControlsEnabled: Boolean
)

/**
 * RecyclerView adapter displaying selected apps and their per-app Hidden Browser blocking mode.
 */
class HiddenBrowserSelectedAppsAdapter(
    private val onModeChanged: (packageName: String, mode: HiddenBrowserBlockMode) -> Unit,
    private val onRemoveApp: (packageName: String) -> Unit
) : ListAdapter<SelectedHiddenBrowserAppItem, HiddenBrowserSelectedAppsAdapter.ViewHolder>(DiffCallback) {

    private var lastDetailsClickTime = 0L

    inner class ViewHolder(
        private val binding: ItemHiddenBrowserSelectedAppBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var isBinding = false

        fun bind(item: SelectedHiddenBrowserAppItem) {
            isBinding = true
            try {
                val isPackageFallback = item.appName == item.packageName
                binding.tvAppName.text = item.appName
                binding.tvAppName.textDirection = if (isPackageFallback) {
                    View.TEXT_DIRECTION_LTR
                } else {
                    View.TEXT_DIRECTION_LOCALE
                }
                binding.tvAppName.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                binding.tvPackageName.text = item.packageName
                binding.tvPackageName.isVisible = !isPackageFallback
                binding.layoutAppHeaderRow.setOnClickListener {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastDetailsClickTime < 500L) return@setOnClickListener
                    lastDetailsClickTime = now
                    showAppDetailsDialog(binding.root, item)
                }
                AppIconResolver.loadIcon(
                    imageView = binding.ivAppIcon,
                    packageName = item.packageName,
                    appName = item.appName,
                    isLocalMode = item.isLocalMode
                )

                val targetButtonId = when (item.blockMode) {
                    HiddenBrowserBlockMode.BOTH -> R.id.btnModeBoth
                    HiddenBrowserBlockMode.WEBVIEW_ONLY -> R.id.btnModeWebView
                    HiddenBrowserBlockMode.CUSTOM_TABS_ONLY -> R.id.btnModeCustomTabs
                }
                binding.toggleBlockMode.clearOnButtonCheckedListeners()
                if (binding.toggleBlockMode.checkedButtonId != targetButtonId) {
                    binding.toggleBlockMode.check(targetButtonId)
                }

                val enabled = item.isControlsEnabled
                binding.btnRemoveApp.isEnabled = enabled
                binding.btnRemoveApp.alpha = if (enabled) 1.0f else 0.45f
                binding.toggleBlockMode.isEnabled = enabled
                binding.btnModeBoth.isEnabled = enabled
                binding.btnModeWebView.isEnabled = enabled
                binding.btnModeCustomTabs.isEnabled = enabled

                binding.btnRemoveApp.setOnClickListener {
                    if (item.isControlsEnabled) onRemoveApp(item.packageName)
                }

                binding.toggleBlockMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
                    if (isBinding || !isChecked || !item.isControlsEnabled) return@addOnButtonCheckedListener
                    val mode = when (checkedId) {
                        R.id.btnModeWebView -> HiddenBrowserBlockMode.WEBVIEW_ONLY
                        R.id.btnModeCustomTabs -> HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
                        else -> HiddenBrowserBlockMode.BOTH
                    }
                    onModeChanged(item.packageName, mode)
                }
            } finally {
                isBinding = false
            }
        }
    }

    private fun showAppDetailsDialog(anchor: View, item: SelectedHiddenBrowserAppItem) {
        val ctx = anchor.context
        val activity = generateSequence(ctx) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull()
        if (activity != null && (activity.isFinishing || activity.isDestroyed)) return
        val safePkg = BidiFormatter.getInstance(false).unicodeWrap(item.packageName)
        val message = buildString {
            append(ctx.getString(R.string.hidden_browser_package_label))
            append('\n')
            append(safePkg)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(item.appName.ifBlank { ctx.getString(R.string.hidden_browser_app_details_title) })
            .setMessage(message)
            .setPositiveButton(R.string.hidden_browser_copy_package_btn) { _, _ ->
                val feedbackAnchor = activity?.findViewById<View>(android.R.id.content) ?: anchor
                val copied = runCatching {
                    val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        ?: return@runCatching false
                    clipboard.setPrimaryClip(ClipData.newPlainText(item.packageName, item.packageName))
                    true
                }.getOrDefault(false)
                if (copied) {
                    HisnFeedback.show(feedbackAnchor, R.string.hidden_browser_package_copied, HisnFeedback.Severity.SUCCESS)
                }
            }
            .setNegativeButton(R.string.dialog_btn_cancel, null)
            .show()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemHiddenBrowserSelectedAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private object DiffCallback : DiffUtil.ItemCallback<SelectedHiddenBrowserAppItem>() {
        override fun areItemsTheSame(
            oldItem: SelectedHiddenBrowserAppItem,
            newItem: SelectedHiddenBrowserAppItem
        ): Boolean = oldItem.packageName == newItem.packageName

        override fun areContentsTheSame(
            oldItem: SelectedHiddenBrowserAppItem,
            newItem: SelectedHiddenBrowserAppItem
        ): Boolean = oldItem == newItem
    }
}
