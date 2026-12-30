package com.drmohammed.antiporn.ui.accountability

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemFreezeAppRowBinding

data class FreezePreviewRow(
    val packageName: String,
    val displayName: String,
    val subtitleText: String,
    val badgeText: String?,
    val isInstalled: Boolean,
    val isCustom: Boolean = false,
    val isAlsoCustom: Boolean = false,
    val isExcluded: Boolean = false,
    val isRemoteMode: Boolean = false,
    val searchTerms: String = ""
)

class FreezeAppsPreviewAdapter(
    private val onExcludeOrRemoveClick: (FreezePreviewRow) -> Unit = {},
    private val onRestoreClick: (FreezePreviewRow) -> Unit = {}
) : ListAdapter<FreezePreviewRow, FreezeAppsPreviewAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemFreezeAppRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding, onExcludeOrRemoveClick, onRestoreClick)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: ViewHolder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    class ViewHolder(
        private val binding: ItemFreezeAppRowBinding,
        private val onExcludeOrRemoveClick: (FreezePreviewRow) -> Unit,
        private val onRestoreClick: (FreezePreviewRow) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: FreezePreviewRow) {
            val ctx = binding.root.context
            binding.tvAppName.text = item.displayName
            binding.tvAppPackage.text = item.subtitleText
            val isPackageLike = item.subtitleText == item.packageName
            binding.tvAppPackage.textDirection = if (isPackageLike) {
                View.TEXT_DIRECTION_LTR
            } else {
                View.TEXT_DIRECTION_FIRST_STRONG
            }

            binding.tvAppBadge.isVisible = !item.badgeText.isNullOrBlank()
            binding.tvAppBadge.text = item.badgeText

            if (item.isExcluded) {
                binding.btnRestoreApp.isVisible = true
                binding.btnRemoveApp.isVisible = false
                binding.root.alpha = 0.72f
                binding.btnRestoreApp.setOnClickListener { onRestoreClick(item) }
                binding.btnRemoveApp.setOnClickListener(null)
            } else {
                binding.btnRestoreApp.isVisible = false
                binding.btnRemoveApp.isVisible = true
                binding.root.alpha = 1.0f
                binding.btnRemoveApp.contentDescription = ctx.getString(
                    if (item.isCustom) R.string.freeze_remove_app_cd else R.string.freeze_exclude_app_cd
                )
                binding.btnRemoveApp.setOnClickListener { onExcludeOrRemoveClick(item) }
                binding.btnRestoreApp.setOnClickListener(null)
            }

            AppIconResolver.loadIcon(
                imageView = binding.ivAppIcon,
                packageName = item.packageName,
                appName = item.displayName,
                isLocalMode = !item.isRemoteMode && item.isInstalled
            )
        }

        fun recycle() {
            AppIconResolver.cancelLoad(binding.ivAppIcon)
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<FreezePreviewRow>() {
            override fun areItemsTheSame(oldItem: FreezePreviewRow, newItem: FreezePreviewRow): Boolean =
                oldItem.packageName == newItem.packageName && oldItem.isExcluded == newItem.isExcluded

            override fun areContentsTheSame(oldItem: FreezePreviewRow, newItem: FreezePreviewRow): Boolean =
                oldItem == newItem
        }
    }
}
