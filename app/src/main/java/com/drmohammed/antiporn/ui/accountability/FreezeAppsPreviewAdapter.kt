package com.drmohammed.antiporn.ui.accountability

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.databinding.ItemFreezeAppRowBinding

data class FreezePreviewRow(
    val packageName: String,
    val displayName: String,
    val badgeText: String?,
    val isInstalled: Boolean,
    val isRemoteMode: Boolean = false
)

class FreezeAppsPreviewAdapter :
    ListAdapter<FreezePreviewRow, FreezeAppsPreviewAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemFreezeAppRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ViewHolder(
        private val binding: ItemFreezeAppRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: FreezePreviewRow) {
            binding.tvAppName.text = item.displayName
            binding.tvAppPackage.text = item.packageName
            binding.tvAppBadge.isVisible = !item.badgeText.isNullOrBlank()
            binding.tvAppBadge.text = item.badgeText
            binding.btnRemoveApp.isVisible = false
            AppIconResolver.loadIcon(
                imageView = binding.ivAppIcon,
                packageName = item.packageName,
                appName = item.displayName,
                isLocalMode = !item.isRemoteMode && item.isInstalled
            )
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<FreezePreviewRow>() {
            override fun areItemsTheSame(oldItem: FreezePreviewRow, newItem: FreezePreviewRow): Boolean =
                oldItem.packageName == newItem.packageName

            override fun areContentsTheSame(oldItem: FreezePreviewRow, newItem: FreezePreviewRow): Boolean =
                oldItem == newItem
        }
    }
}
