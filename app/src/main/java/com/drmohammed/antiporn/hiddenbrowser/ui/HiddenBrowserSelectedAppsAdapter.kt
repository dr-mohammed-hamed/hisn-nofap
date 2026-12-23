package com.drmohammed.antiporn.hiddenbrowser.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemHiddenBrowserSelectedAppBinding
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.ui.accountability.AppIconResolver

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

    inner class ViewHolder(
        private val binding: ItemHiddenBrowserSelectedAppBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var isBinding = false

        fun bind(item: SelectedHiddenBrowserAppItem) {
            isBinding = true
            try {
                binding.tvAppName.text = item.appName
                binding.tvPackageName.isVisible = false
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

                binding.toggleBlockMode.clearOnButtonCheckedListeners()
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
