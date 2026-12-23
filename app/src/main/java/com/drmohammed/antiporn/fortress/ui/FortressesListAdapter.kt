package com.drmohammed.antiporn.fortress.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemFortressAddGhostBinding
import com.drmohammed.antiporn.databinding.ItemFortressCardBinding
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView

/**
 * RecyclerView adapter rendering Emergency Fortress first, sorted custom Fortresses,
 * and a ghost "Add custom fortress" skeleton card directly below the last item.
 */
internal class FortressesListAdapter(
    private val isLocalMode: Boolean,
    private val isActiveChecker: (FortressProfile) -> Boolean,
    private val onEditClicked: (FortressProfile) -> Unit,
    private val onAddCustomClicked: () -> Unit,
    private val onBindLockPill: ((HisnLockPillView, FortressProfile) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<FortressProfile>()
    private val boundHolders = java.util.Collections.newSetFromMap(java.util.WeakHashMap<FortressViewHolder, Boolean>())
    private var attachedRecyclerView: RecyclerView? = null
    private var isAddEnabled: Boolean = true

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedRecyclerView === recyclerView) {
            attachedRecyclerView = null
        }
        super.onDetachedFromRecyclerView(recyclerView)
    }

    fun submitList(newItems: List<FortressProfile>) {
        val oldItems = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldItems[oldPos].id == newItems[newPos].id

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldItems[oldPos] == newItems[newPos]
        })
        items.clear()
        items.addAll(newItems)
        diff.dispatchUpdatesTo(this)
    }

    fun setAddEnabled(enabled: Boolean) {
        if (isAddEnabled == enabled) return
        isAddEnabled = enabled
        val ghostIndex = items.size
        val rv = attachedRecyclerView
        if (rv != null && rv.isComputingLayout) {
            rv.post {
                if (attachedRecyclerView === rv && !rv.isComputingLayout) {
                    notifyItemChanged(items.size)
                }
            }
        } else {
            notifyItemChanged(ghostIndex)
        }
    }

    fun refreshActiveStates() {
        if (items.isEmpty()) return
        val rv = attachedRecyclerView
        if (rv != null && rv.isComputingLayout) {
            rv.post {
                if (items.isNotEmpty() && attachedRecyclerView === rv && !rv.isComputingLayout) {
                    notifyItemRangeChanged(0, items.size)
                }
            }
        } else {
            notifyItemRangeChanged(0, items.size)
        }
    }

    override fun getItemViewType(position: Int): Int =
        if (position < items.size) VIEW_TYPE_FORTRESS else VIEW_TYPE_ADD_GHOST

    override fun getItemCount(): Int = items.size + 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_FORTRESS) {
            FortressViewHolder(ItemFortressCardBinding.inflate(inflater, parent, false))
        } else {
            AddGhostViewHolder(ItemFortressAddGhostBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is FortressViewHolder -> {
                boundHolders.add(holder)
                bindFortress(holder, items[position])
            }
            is AddGhostViewHolder -> bindGhost(holder)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is FortressViewHolder) {
            boundHolders.remove(holder)
            FortressAppIconsStripHelper.cancelLoads(holder.iconViews)
        }
        super.onViewRecycled(holder)
    }

    fun cancelAllIconLoads() {
        boundHolders.forEach { FortressAppIconsStripHelper.cancelLoads(it.iconViews) }
        boundHolders.clear()
    }

    private fun bindFortress(holder: FortressViewHolder, profile: FortressProfile) {
        val b = holder.binding
        val ctx = b.root.context
        val isActive = isActiveChecker(profile)

        b.tvFortressName.text = profile.resolveDisplayName(ctx)
        b.tvFortressDuration.text = ctx.getString(
            R.string.fortress_duration_minutes_format,
            profile.durationMinutes
        )
        b.tvBadgeEmergency.isVisible = profile.isEmergency
        b.tvBadgeKiosk.isVisible = profile.isKioskModeEnabled
        b.tvBadgeStrict.isVisible = profile.isStrictNoEarlyUnlock
        b.tvBadgeActive.isVisible = isActive

        val isBlockList = !profile.isEmergency && profile.appMode == FortressAppMode.BLOCK_LIST
        if (isBlockList) {
            b.tvBadgeInternet.text = ctx.getString(R.string.fortress_badge_internet_on)
            b.tvFortressAllowedApps.text = ctx.getString(
                R.string.fortress_blocked_apps_summary_format,
                profile.blockedPackages.size
            )
            FortressAppIconsStripHelper.renderStack(
                container = b.layoutFortressAppIcons,
                packages = profile.blockedPackages,
                vpnBypassPackages = emptySet(),
                isLocalMode = isLocalMode,
                maxVisible = 5,
                trackedViews = holder.iconViews
            )
        } else {
            val allowedCount = profile.allowedPackages.size
            val netCount = profile.vpnBypassPackages.count { profile.allowedPackages.contains(it) }
            b.tvBadgeInternet.text = when {
                profile.isEmergency || (profile.isInternetCutEnabled && netCount == 0) ->
                    ctx.getString(R.string.fortress_badge_internet_off)
                profile.isInternetCutEnabled && netCount > 0 ->
                    ctx.getString(R.string.fortress_badge_internet_partial, netCount)
                else -> ctx.getString(R.string.fortress_badge_internet_on)
            }
            b.tvFortressAllowedApps.text = when {
                allowedCount == 0 -> ctx.getString(R.string.fortress_allowed_apps_summary_none)
                !profile.isEmergency && profile.isInternetCutEnabled && netCount > 0 ->
                    ctx.getString(R.string.fortress_allowed_apps_summary_with_net, allowedCount, netCount)
                else -> ctx.getString(R.string.fortress_allowed_apps_summary_run_only, allowedCount)
            }
            FortressAppIconsStripHelper.renderStack(
                container = b.layoutFortressAppIcons,
                packages = profile.allowedPackages,
                vpnBypassPackages = if (profile.isEmergency) emptySet() else profile.vpnBypassPackages,
                isLocalMode = isLocalMode,
                maxVisible = 5,
                trackedViews = holder.iconViews
            )
        }

        val lockBinder = onBindLockPill
        if (lockBinder != null) {
            b.pillLockFortress.isVisible = true
            lockBinder(b.pillLockFortress, profile)
        } else {
            b.pillLockFortress.isVisible = false
        }

        b.cardFortressItem.alpha = if (isActive) 0.72f else 1.0f
        b.cardFortressItem.setOnClickListener { onEditClicked(profile) }
    }

    private fun bindGhost(holder: AddGhostViewHolder) {
        holder.binding.cardFortressAddGhost.isEnabled = isAddEnabled
        holder.binding.cardFortressAddGhost.alpha = if (isAddEnabled) 1.0f else 0.45f
        holder.binding.cardFortressAddGhost.setOnClickListener {
            if (isAddEnabled) onAddCustomClicked()
        }
    }

    class FortressViewHolder(
        val binding: ItemFortressCardBinding,
        val iconViews: MutableList<ImageView> = mutableListOf()
    ) : RecyclerView.ViewHolder(binding.root)

    class AddGhostViewHolder(
        val binding: ItemFortressAddGhostBinding
    ) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val VIEW_TYPE_FORTRESS = 0
        private const val VIEW_TYPE_ADD_GHOST = 1
    }
}
