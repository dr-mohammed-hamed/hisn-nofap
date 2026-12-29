package com.drmohammed.antiporn.pageshield.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemPageShieldAppBinding
import com.drmohammed.antiporn.databinding.ItemPageShieldPageBinding
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.pageshield.registry.ProtectedAppDefinition
import com.drmohammed.antiporn.ui.accountability.AppIconResolver

class PageShieldAppsAdapter(
    private val onToggleExpand: (packageName: String) -> Unit,
    private val onPageToggled: (packageName: String, pageId: String, isChecked: Boolean) -> Unit,
    private val onReactionChanged: (packageName: String, reaction: PageShieldReaction) -> Unit,
    private val onFreezeDurationInputChanged: (packageName: String, rawText: String) -> Boolean,
    private val isLocalMode: Boolean = true,
    private val onFreezeDurationPresetSelected: (packageName: String, minutes: Int) -> Unit = { _, _ -> }
) : RecyclerView.Adapter<PageShieldAppsAdapter.AppViewHolder>() {

    private var apps: List<ProtectedAppDefinition> = emptyList()
    private var expandedPackages: Set<String> = emptySet()
    private var invalidFreezeDurationInputs: Map<String, String> = emptyMap()
    private var installedPackages: Set<String>? = null
    private var config: PageShieldConfig = PageShieldConfig()
    private var attachedRecyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (attachedRecyclerView === recyclerView) attachedRecyclerView = null
    }

    fun submitData(
        newApps: List<ProtectedAppDefinition>,
        newExpanded: Set<String>,
        newConfig: PageShieldConfig,
        newInvalidFreezeDurationInputs: Map<String, String> = emptyMap(),
        newInstalledPackages: Set<String>? = null
    ) {
        val oldApps = this.apps
        val oldExpanded = this.expandedPackages
        val oldConfig = this.config
        val oldInvalidInputs = this.invalidFreezeDurationInputs
        val oldInstalled = this.installedPackages

        this.apps = newApps
        this.expandedPackages = newExpanded
        this.config = newConfig
        this.invalidFreezeDurationInputs = newInvalidFreezeDurationInputs
        this.installedPackages = newInstalledPackages

        if (oldApps != newApps) {
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldApps.size
                override fun getNewListSize(): Int = newApps.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldApps[oldItemPosition].packageName == newApps[newItemPosition].packageName

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    val pkg = newApps[newItemPosition].packageName
                    val installedSame = (oldInstalled == null) == (newInstalledPackages == null) &&
                        (oldInstalled == null || (pkg in oldInstalled) == (pkg in (newInstalledPackages ?: emptySet())))
                    return installedSame &&
                        (pkg in oldExpanded) == (pkg in newExpanded) &&
                        oldConfig.appPolicies[pkg] == newConfig.appPolicies[pkg] &&
                        oldInvalidInputs[pkg] == newInvalidFreezeDurationInputs[pkg]
                }
            })
            diff.dispatchUpdatesTo(this)
            return
        }

        // Granular updates per app
        for (i in newApps.indices) {
            val pkg = newApps[i].packageName
            val expandChanged = (pkg in oldExpanded) != (pkg in newExpanded)
            val installedChanged = (oldInstalled == null) != (newInstalledPackages == null) ||
                (oldInstalled != null && newInstalledPackages != null && (pkg in oldInstalled) != (pkg in newInstalledPackages))
            val oldPolicy = oldConfig.appPolicies[pkg]
            val newPolicy = newConfig.appPolicies[pkg]

            val policyChanged = if (oldPolicy != null && newPolicy != null &&
                oldPolicy.enabledPageIds == newPolicy.enabledPageIds &&
                oldPolicy.reaction == newPolicy.reaction &&
                oldPolicy.freezeDurationMinutes != newPolicy.freezeDurationMinutes
            ) {
                // If only freezeDurationMinutes changed, avoid rebinding view holder to prevent typing collisions
                false
            } else {
                oldPolicy != newPolicy
            }

            val holder = attachedRecyclerView?.findViewHolderForAdapterPosition(i) as? AppViewHolder
            val isEditingFreezeInput = holder?.binding?.etFreezeDuration?.isFocused == true
            val invalidInputChanged = !isEditingFreezeInput && (oldInvalidInputs[pkg] != newInvalidFreezeDurationInputs[pkg])

            if (expandChanged || installedChanged || policyChanged || invalidInputChanged) {
                notifyItemChanged(i)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemPageShieldAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AppViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(apps[position])
    }

    override fun onViewRecycled(holder: AppViewHolder) {
        super.onViewRecycled(holder)
        AppIconResolver.cancelLoad(holder.binding.ivAppIcon)
        holder.clearListeners()
    }

    override fun getItemCount(): Int = apps.size

    inner class AppViewHolder(
        val binding: ItemPageShieldAppBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var freezeDurationWatcher: android.text.TextWatcher? = null
        private var isBinding = false

        fun clearListeners() {
            freezeDurationWatcher?.let { binding.etFreezeDuration.removeTextChangedListener(it) }
            freezeDurationWatcher = null
            binding.rgReaction.setOnCheckedChangeListener(null)
            binding.chipGroupFreezePresets.setOnCheckedStateChangeListener(null)
            binding.layoutAppHeader.setOnClickListener(null)
        }

        fun bind(appDef: ProtectedAppDefinition) {
            isBinding = true
            try {
                bindInternal(appDef)
            } finally {
                isBinding = false
            }
        }

        private fun bindInternal(appDef: ProtectedAppDefinition) {
            val context = itemView.context
            val packageName = appDef.packageName
            val policy = config.appPolicies[packageName] ?: AppPageShieldPolicy(packageName = packageName)
            val isExpanded = expandedPackages.contains(packageName)

            // 1. Icon & Names via Smart Hybrid AppIconResolver
            AppIconResolver.loadIcon(
                imageView = binding.ivAppIcon,
                packageName = packageName,
                appName = context.getString(appDef.appNameResId),
                isLocalMode = isLocalMode
            )
            binding.tvAppName.setText(appDef.appNameResId)

            val enabledCount = policy.enabledPageIds.size
            val totalCount = appDef.pages.size
            val baseSubtitle = if (enabledCount > 0) {
                context.getString(R.string.page_shield_app_pages_count, enabledCount, totalCount)
            } else {
                context.getString(R.string.page_shield_app_pages_none)
            }
            val currentInstalled = installedPackages
            val isUninstalled = isLocalMode && currentInstalled != null && packageName !in currentInstalled
            binding.tvAppSubtitle.text = if (isUninstalled) {
                context.getString(
                    R.string.page_shield_app_subtitle_not_installed,
                    baseSubtitle,
                    context.getString(R.string.page_shield_app_not_installed_suffix)
                )
            } else {
                baseSubtitle
            }
            binding.ivAppIcon.alpha = if (isUninstalled) 0.5f else 1.0f

            // 2. Expand/Collapse State
            binding.layoutAppDetails.isVisible = isExpanded
            binding.ivExpandChevron.rotation = if (isExpanded) 180f else 0f
            binding.layoutAppHeader.setOnClickListener {
                onToggleExpand(packageName)
            }

            // 3. Dynamic Pages Container
            binding.layoutPagesContainer.removeAllViews()
            val inflater = LayoutInflater.from(context)
            for (pageDef in appDef.pages) {
                val pageBinding = ItemPageShieldPageBinding.inflate(inflater, binding.layoutPagesContainer, false)
                pageBinding.cbPage.setText(pageDef.titleResId)
                pageBinding.tvPageDescription.setText(pageDef.descriptionResId)

                val isChecked = policy.enabledPageIds.contains(pageDef.pageId)
                pageBinding.cbPage.isChecked = isChecked
                pageBinding.cbPage.setOnCheckedChangeListener { _, checked ->
                    if (!isBinding) {
                        onPageToggled(packageName, pageDef.pageId, checked)
                    }
                }
                binding.layoutPagesContainer.addView(pageBinding.root)
            }

            // 4. Reaction RadioGroup
            binding.rgReaction.setOnCheckedChangeListener(null)
            when (policy.reaction) {
                PageShieldReaction.EXIT_ONLY -> {
                    binding.rgReaction.check(R.id.rbExitOnly)
                    binding.layoutFreezeDuration.isVisible = false
                }
                PageShieldReaction.EXIT_AND_FREEZE -> {
                    binding.rgReaction.check(R.id.rbExitAndFreeze)
                    binding.layoutFreezeDuration.isVisible = true
                }
            }
            binding.rgReaction.setOnCheckedChangeListener { _, checkedId ->
                if (isBinding) return@setOnCheckedChangeListener
                when (checkedId) {
                    R.id.rbExitOnly -> {
                        binding.layoutFreezeDuration.isVisible = false
                        onReactionChanged(packageName, PageShieldReaction.EXIT_ONLY)
                    }
                    R.id.rbExitAndFreeze -> {
                        binding.layoutFreezeDuration.isVisible = true
                        onReactionChanged(packageName, PageShieldReaction.EXIT_AND_FREEZE)
                    }
                }
            }

            // 5. Freeze Duration Input with TextWatcher lifecycle safety
            freezeDurationWatcher?.let { binding.etFreezeDuration.removeTextChangedListener(it) }
            freezeDurationWatcher = null

            val invalidRaw = if (policy.reaction == PageShieldReaction.EXIT_AND_FREEZE) {
                invalidFreezeDurationInputs[packageName]
            } else {
                null
            }
            val desiredText = invalidRaw ?: policy.freezeDurationMinutes.toString()
            if (!binding.etFreezeDuration.isFocused &&
                binding.etFreezeDuration.text?.toString() != desiredText
            ) {
                binding.etFreezeDuration.setText(desiredText)
            }
            binding.etFreezeDuration.error = if (invalidRaw != null) {
                context.getString(R.string.page_shield_freeze_range_error)
            } else {
                null
            }

            freezeDurationWatcher = binding.etFreezeDuration.doAfterTextChanged { text ->
                if (isBinding) return@doAfterTextChanged
                val raw = text?.toString().orEmpty()
                val valid = onFreezeDurationInputChanged(packageName, raw)
                binding.etFreezeDuration.error = if (valid) {
                    null
                } else {
                    context.getString(R.string.page_shield_freeze_range_error)
                }
                val parsed = raw.trim().toIntOrNull()
                val matchingChip = presetMinutesToChipId(parsed)
                isBinding = true
                try {
                    if (matchingChip != null) {
                        binding.chipGroupFreezePresets.check(matchingChip)
                    } else {
                        binding.chipGroupFreezePresets.clearCheck()
                    }
                } finally {
                    isBinding = false
                }
            }

            // 6. Quick Freeze Duration Preset Chips (5 / 15 / 30 / 60 min)
            binding.chipGroupFreezePresets.setOnCheckedStateChangeListener(null)
            val checkedChipId = if (invalidRaw == null) presetMinutesToChipId(policy.freezeDurationMinutes) else null
            if (checkedChipId != null) {
                binding.chipGroupFreezePresets.check(checkedChipId)
            } else {
                binding.chipGroupFreezePresets.clearCheck()
            }
            binding.chipGroupFreezePresets.setOnCheckedStateChangeListener { _, checkedIds ->
                if (isBinding) return@setOnCheckedStateChangeListener
                val minutes = chipIdToPresetMinutes(checkedIds.firstOrNull())
                if (minutes == null) {
                    val parsed = binding.etFreezeDuration.text?.toString()?.trim()?.toIntOrNull()
                    val recheckId = presetMinutesToChipId(parsed)
                    if (recheckId != null) {
                        isBinding = true
                        try {
                            binding.chipGroupFreezePresets.check(recheckId)
                        } finally {
                            isBinding = false
                        }
                    }
                    return@setOnCheckedStateChangeListener
                }
                onFreezeDurationPresetSelected(packageName, minutes)
                val targetText = minutes.toString()
                if (binding.etFreezeDuration.text?.toString() != targetText) {
                    isBinding = true
                    try {
                        binding.etFreezeDuration.setText(targetText)
                        binding.etFreezeDuration.error = null
                    } finally {
                        isBinding = false
                    }
                }
            }
        }

        private fun presetMinutesToChipId(minutes: Int?): Int? = when (minutes) {
            5 -> R.id.chipFreeze5m
            15 -> R.id.chipFreeze15m
            30 -> R.id.chipFreeze30m
            60 -> R.id.chipFreeze60m
            else -> null
        }

        private fun chipIdToPresetMinutes(chipId: Int?): Int? = when (chipId) {
            R.id.chipFreeze5m -> 5
            R.id.chipFreeze15m -> 15
            R.id.chipFreeze30m -> 30
            R.id.chipFreeze60m -> 60
            else -> null
        }
    }
}
