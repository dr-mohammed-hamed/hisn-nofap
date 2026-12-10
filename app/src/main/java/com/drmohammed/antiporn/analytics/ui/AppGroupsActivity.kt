package com.drmohammed.antiporn.analytics.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityAppGroupsBinding
import com.drmohammed.antiporn.databinding.ItemAppGroupBinding
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

class AppGroupsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppGroupsBinding
    private val viewModel: AppGroupsViewModel by viewModel()
    private lateinit var adapter: AppGroupsAdapter
    private var lastSyncedBlockMessage: String? = null
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!isLocalAccessPermitted()) {
            Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        binding = ActivityAppGroupsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val root = binding.layoutRootAppGroups
        val baseL = root.paddingLeft
        val baseT = root.paddingTop
        val baseR = root.paddingRight
        val baseB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(baseL + sys.left, baseT + sys.top, baseR + sys.right, baseB + sys.bottom)
            insets
        }

        binding.toolbarAppGroups.setNavigationOnClickListener { finish() }
        adapter = AppGroupsAdapter(
            onToggle = { id, enabled -> viewModel.toggleGroupEnabled(id, enabled) },
            onEdit = { item ->
                if (isFinishing || isDestroyed) return@AppGroupsAdapter
                activeDialog?.dismiss()
                activeDialog = AppGroupEditorDialogHelper.showEditor(
                    this,
                    viewModel.uiState.value.installedApps,
                    item.group
                ) { viewModel.upsertGroup(it) }
            },
            onDelete = { item ->
                if (isFinishing || isDestroyed) return@AppGroupsAdapter
                activeDialog?.dismiss()
                activeDialog = MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.app_groups_delete_confirm_title)
                    .setMessage(getString(R.string.app_groups_delete_confirm_msg, item.group.name))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.app_groups_delete_desc) { _, _ ->
                        viewModel.deleteGroup(item.group.id)
                    }
                    .show()
            }
        )
        binding.rvAppGroups.layoutManager = LinearLayoutManager(this)
        binding.rvAppGroups.adapter = adapter

        binding.btnSaveCustomMessage.setOnClickListener {
            viewModel.saveCustomBlockMessage(binding.etCustomBlockMessage.text?.toString().orEmpty())
        }

        binding.fabNewAppGroup.setOnClickListener {
            if (isFinishing || isDestroyed) return@setOnClickListener
            activeDialog?.dismiss()
            activeDialog = AppGroupEditorDialogHelper.showEditor(
                this,
                viewModel.uiState.value.installedApps,
                null
            ) { viewModel.upsertGroup(it) }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        if (!state.isLoading && state.customBlockMessage != lastSyncedBlockMessage && !binding.etCustomBlockMessage.hasFocus()) {
                            lastSyncedBlockMessage = state.customBlockMessage
                            binding.etCustomBlockMessage.setText(state.customBlockMessage)
                        }
                        binding.btnSaveCustomMessage.isEnabled = !state.isSaving
                        binding.tvAppGroupsEmpty.visibility = if (!state.isLoading && state.groups.isEmpty()) View.VISIBLE else View.GONE
                        adapter.submitList(state.groups)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is AppGroupsEvent.CustomMessageSaveResult -> {
                                val res = if (event.saved) R.string.custom_block_message_saved else R.string.self_control_section_locked_by_guardian
                                Toast.makeText(this@AppGroupsActivity, res, Toast.LENGTH_SHORT).show()
                            }
                            AppGroupsEvent.MutationFailed -> {
                                Toast.makeText(this@AppGroupsActivity, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isLocalAccessPermitted()) {
            Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        viewModel.refresh()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun isLocalAccessPermitted(): Boolean =
        SelfControlAccessGateRegistry.getActiveGate().canAccess(this) &&
            SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.APP_MANAGER)
}

private class AppGroupsAdapter(
    private val onToggle: (String, Boolean) -> Unit,
    private val onEdit: (AppGroupDisplayItem) -> Unit,
    private val onDelete: (AppGroupDisplayItem) -> Unit
) : RecyclerView.Adapter<AppGroupsAdapter.GroupHolder>() {

    private var items: List<AppGroupDisplayItem> = emptyList()

    fun submitList(newItems: List<AppGroupDisplayItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupHolder {
        val binding = ItemAppGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return GroupHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: GroupHolder, position: Int) {
        val item = items[position]
        val b = holder.binding
        val ctx = b.root.context
        val g = item.group
        b.tvGroupName.text = g.name
        b.tvGroupMeta.text = ctx.getString(R.string.app_groups_meta_format, g.packages.size, g.dailyLimitMinutes)
        b.tvGroupMembers.text = item.memberLabels.joinToString(" • ")

        val usedMins = (item.todayUsedMillis / 60_000L).toInt()
        val pct = ((usedMins.toFloat() / g.dailyLimitMinutes.toFloat()) * 100f).toInt().coerceIn(0, 100)
        b.progressGroupUsage.setProgressCompat(pct, true)
        b.tvGroupUsageLabel.text = ctx.getString(R.string.app_groups_usage_progress, usedMins, g.dailyLimitMinutes)

        b.switchGroupEnabled.setOnCheckedChangeListener(null)
        b.switchGroupEnabled.isChecked = g.isEnabled
        b.switchGroupEnabled.setOnCheckedChangeListener { _, checked -> onToggle(g.id, checked) }
        b.btnEditGroup.setOnClickListener { onEdit(item) }
        b.btnDeleteGroup.setOnClickListener { onDelete(item) }
    }

    class GroupHolder(val binding: ItemAppGroupBinding) : RecyclerView.ViewHolder(binding.root)
}
