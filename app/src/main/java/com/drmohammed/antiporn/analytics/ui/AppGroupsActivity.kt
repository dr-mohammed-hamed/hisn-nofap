package com.drmohammed.antiporn.analytics.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.AppTimerGroup
import com.drmohammed.antiporn.databinding.ActivityAppGroupsBinding
import com.drmohammed.antiporn.databinding.ItemAppGroupBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

class AppGroupsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppGroupsBinding
    private val viewModel: AppGroupsViewModel by viewModel()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var adapter: AppGroupsAdapter
    private var lastSyncedBlockMessage: String? = null
    private var isSyncingCooldownChips = false
    private var activeDialog: AlertDialog? = null
    private var pendingCooldownMinutes: Int? = null
    private var pendingToggleGroupId: String? = null
    private var pendingDeleteGroupId: String? = null
    private var pendingEditGroup: AppTimerGroup? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!ensureLocalAccessPermitted()) {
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

        optionLockHelper = SelfControlOptionLockHelper(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard
        )
        optionLockHelper.observeLockStoreUpdates()
        com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
            context = this,
            binding = binding.bannerLockStatus,
            lockStore = lockStore,
            lifecycleOwner = this
        ).bindProvider {
            val dynamicGroupIds = lockStore.getAllLockedTargetIds()
                .filter { it.startsWith("opt:app_group:") }
            listOf(
                LockTargetIds.PAGE_APP_GROUPS,
                LockTargetIds.APP_SESSION_COOLDOWN
            ) + dynamicGroupIds
        }
        pendingCooldownMinutes = savedInstanceState?.getInt(KEY_PENDING_COOLDOWN_MINUTES, -1)?.takeIf { it > 0 }
        pendingToggleGroupId = savedInstanceState?.getString(KEY_PENDING_TOGGLE_GROUP_ID)
        pendingDeleteGroupId = savedInstanceState?.getString(KEY_PENDING_DELETE_GROUP_ID)
        pendingEditGroup = restorePendingEditGroup(savedInstanceState)
        optionLockHelper.registerSingleStrengthenHandler("req_app_group_strengthen_cooldown") {
            pendingCooldownMinutes?.let { mins ->
                pendingCooldownMinutes = null
                viewModel.setSessionCooldownMinutes(mins)
            }
        }
        optionLockHelper.registerSingleStrengthenDeniedHandler("req_app_group_strengthen_cooldown") {
            pendingCooldownMinutes = null
            syncCooldownChipSelection(viewModel.uiState.value.sessionCooldownMinutes)
        }
        pendingToggleGroupId?.let { groupId ->
            optionLockHelper.registerSingleStrengthenHandler("req_app_group_strengthen_toggle_$groupId") {
                pendingToggleGroupId = null
                viewModel.toggleGroupEnabled(groupId, true)
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler("req_app_group_strengthen_toggle_$groupId") {
                pendingToggleGroupId = null
                adapter.notifyDataSetChanged()
            }
        }
        pendingEditGroup?.let { draft ->
            val key = "req_app_group_strengthen_edit_${draft.id}"
            optionLockHelper.registerSingleStrengthenHandler(key) {
                pendingEditGroup = null
                viewModel.upsertGroup(draft)
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler(key) {
                pendingEditGroup = null
            }
        }
        optionLockHelper.registerSaveChainHandler(
            REQ_UNLOCK_SESSION_COOLDOWN,
            SelfControlSection.APP_GROUPS
        ) {
            pendingCooldownMinutes?.let { mins ->
                pendingCooldownMinutes = null
                viewModel.setSessionCooldownMinutes(mins)
            }
        }
        optionLockHelper.registerSaveChainDeniedHandler(REQ_UNLOCK_SESSION_COOLDOWN) {
            pendingCooldownMinutes = null
            syncCooldownChipSelection(viewModel.uiState.value.sessionCooldownMinutes)
        }
        pendingToggleGroupId?.let { groupId ->
            optionLockHelper.registerSaveChainHandler(
                "req_app_group_toggle_$groupId",
                SelfControlSection.APP_GROUPS
            ) {
                pendingToggleGroupId = null
                viewModel.toggleGroupEnabled(groupId, false)
            }
            optionLockHelper.registerSaveChainDeniedHandler("req_app_group_toggle_$groupId") {
                pendingToggleGroupId = null
                adapter.notifyDataSetChanged()
            }
        }
        pendingEditGroup?.let { draft ->
            val editKey = "req_app_group_edit_${draft.id}"
            optionLockHelper.registerSaveChainHandler(editKey, SelfControlSection.APP_GROUPS) {
                pendingEditGroup = null
                viewModel.upsertGroup(draft)
            }
            optionLockHelper.registerSaveChainDeniedHandler(editKey) {
                pendingEditGroup = null
            }
        }
        pendingDeleteGroupId?.let { groupId ->
            optionLockHelper.registerSaveChainHandler(
                "req_app_group_delete_$groupId",
                SelfControlSection.APP_GROUPS
            ) {
                pendingDeleteGroupId = null
                viewModel.uiState.value.groups
                    .firstOrNull { it.group.id == groupId }
                    ?.let { showDeleteGroupConfirmDialog(it) }
            }
            optionLockHelper.registerSaveChainDeniedHandler("req_app_group_delete_$groupId") {
                pendingDeleteGroupId = null
            }
        }
        optionLockHelper.reattachPendingUnlocks(savedInstanceState)

        binding.toolbarAppGroups.setNavigationOnClickListener { finish() }
        optionLockHelper.bindToolbarPageLock(
            toolbar = binding.toolbarAppGroups,
            pageTargetId = LockTargetIds.PAGE_APP_GROUPS,
            pageTitle = getString(R.string.lock_target_page_app_groups),
            section = SelfControlSection.APP_GROUPS
        )
        binding.pillLockAppSessionCooldown.isVisible = true
        optionLockHelper.attachTargetLockPill(
            pill = binding.pillLockAppSessionCooldown,
            targetId = LockTargetIds.APP_SESSION_COOLDOWN,
            title = LockTargetLabelResolver.resolveTargetLabel(this, LockTargetIds.APP_SESSION_COOLDOWN),
            section = SelfControlSection.APP_GROUPS,
            isCompactIconOnly = true,
            hideWhenUnlocked = false
        )

        adapter = AppGroupsAdapter(
            onBindLockPill = { pill, group ->
                val targetId = LockTargetIds.appGroup(group.id)
                pill.isVisible = true
                optionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = targetId,
                    title = group.name.ifBlank { LockTargetLabelResolver.resolveTargetLabel(this, targetId) },
                    section = SelfControlSection.APP_GROUPS,
                    isCompactIconOnly = true,
                    hideWhenUnlocked = false
                )
            },
            onToggle = { id, enabled ->
                if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                    adapter.notifyDataSetChanged()
                    return@AppGroupsAdapter
                }
                if (enabled) {
                    val targetId = LockTargetIds.appGroup(id)
                    val currentPolicy = runCatching {
                        com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(this).getCurrentPolicy()
                    }.getOrNull()
                    if (!lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)) {
                        viewModel.toggleGroupEnabled(id, true)
                    } else {
                        pendingToggleGroupId = id
                        optionLockHelper.interceptStrengtheningAction(
                            targetId = targetId,
                            section = SelfControlSection.APP_GROUPS,
                            requestKey = "req_app_group_strengthen_toggle_$id",
                            onDenied = {
                                pendingToggleGroupId = null
                                adapter.notifyDataSetChanged()
                            }
                        ) {
                            pendingToggleGroupId = null
                            viewModel.toggleGroupEnabled(id, true)
                        }
                    }
                } else {
                    val targetId = LockTargetIds.appGroup(id)
                    val currentPolicy = runCatching {
                        com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(this).getCurrentPolicy()
                    }.getOrNull()
                    val lockedTargets = linkedSetOf(targetId, LockTargetIds.APP_UNFREEZE_GLOBAL)
                        .filter { lockStore.isTargetEffectivelyLocked(it, currentPolicy) }
                        .toSet()
                    if (lockedTargets.isEmpty()) {
                        viewModel.toggleGroupEnabled(id, false)
                    } else {
                        adapter.notifyDataSetChanged()
                        pendingToggleGroupId = id
                        optionLockHelper.interceptSaveWithWeakeningDiff(
                            weakenedTargetIds = lockedTargets,
                            section = SelfControlSection.APP_GROUPS,
                            requestKey = "req_app_group_toggle_$id",
                            onDenied = {
                                pendingToggleGroupId = null
                                adapter.notifyDataSetChanged()
                            }
                        ) {
                            pendingToggleGroupId = null
                            viewModel.toggleGroupEnabled(id, false)
                        }
                    }
                }
            },
            onEdit = { item ->
                if (isFinishing || isDestroyed) return@AppGroupsAdapter
                if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                    return@AppGroupsAdapter
                }
                val apps = viewModel.uiState.value.installedApps
                if (apps.isEmpty()) {
                    HisnFeedback.show(
                        anchorContainer = binding.layoutRootAppGroups,
                        messageRes = R.string.analytics_excluded_apps_loading,
                        severity = HisnFeedback.Severity.INFO,
                        anchorView = binding.fabNewAppGroup
                    )
                    return@AppGroupsAdapter
                }
                activeDialog?.dismiss()
                activeDialog = AppGroupEditorDialogHelper.showEditor(
                    this,
                    apps,
                    item.group
                ) { updated ->
                    val weakened = isAppGroupWeakened(item.group, updated)
                    val strengthened = !weakened && isAppGroupWeakened(updated, item.group)
                    val targetId = LockTargetIds.appGroup(item.group.id)
                    val currentPolicy = runCatching {
                        com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(this).getCurrentPolicy()
                    }.getOrNull()
                    val lockedWeakTargets = if (weakened) {
                        linkedSetOf(targetId, LockTargetIds.APP_UNFREEZE_GLOBAL)
                            .filter { lockStore.isTargetEffectivelyLocked(it, currentPolicy) }
                            .toSet()
                    } else {
                        emptySet()
                    }
                    if (lockedWeakTargets.isNotEmpty()) {
                        pendingEditGroup = updated
                        optionLockHelper.interceptSaveWithWeakeningDiff(
                            weakenedTargetIds = lockedWeakTargets,
                            section = SelfControlSection.APP_GROUPS,
                            requestKey = "req_app_group_edit_${item.group.id}",
                            onDenied = { pendingEditGroup = null }
                        ) {
                            pendingEditGroup = null
                            viewModel.upsertGroup(updated)
                        }
                    } else if (strengthened && lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)) {
                        pendingEditGroup = updated
                        optionLockHelper.interceptStrengtheningAction(
                            targetId = targetId,
                            section = SelfControlSection.APP_GROUPS,
                            requestKey = "req_app_group_strengthen_edit_${item.group.id}",
                            onDenied = { pendingEditGroup = null }
                        ) {
                            pendingEditGroup = null
                            viewModel.upsertGroup(updated)
                        }
                    } else {
                        viewModel.upsertGroup(updated)
                    }
                }
            },
            onDelete = { item ->
                if (isFinishing || isDestroyed) return@AppGroupsAdapter
                if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                    return@AppGroupsAdapter
                }
                val targetId = LockTargetIds.appGroup(item.group.id)
                val currentPolicy = runCatching {
                    com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(this).getCurrentPolicy()
                }.getOrNull()
                val lockedDeleteTargets = linkedSetOf(targetId, LockTargetIds.APP_UNFREEZE_GLOBAL)
                    .filter { lockStore.isTargetEffectivelyLocked(it, currentPolicy) }
                    .toSet()
                if (lockedDeleteTargets.isNotEmpty()) {
                    pendingDeleteGroupId = item.group.id
                    optionLockHelper.interceptSaveWithWeakeningDiff(
                        weakenedTargetIds = lockedDeleteTargets,
                        section = SelfControlSection.APP_GROUPS,
                        requestKey = "req_app_group_delete_${item.group.id}",
                        onDenied = { pendingDeleteGroupId = null }
                    ) {
                        pendingDeleteGroupId = null
                        showDeleteGroupConfirmDialog(item)
                    }
                } else {
                    showDeleteGroupConfirmDialog(item)
                }
            }
        )
        binding.rvAppGroups.layoutManager = LinearLayoutManager(this)
        binding.rvAppGroups.adapter = adapter

        binding.btnSaveCustomMessage.setOnClickListener {
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            viewModel.saveCustomBlockMessage(binding.etCustomBlockMessage.text?.toString().orEmpty())
        }

        binding.chipGroupSessionCooldown.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isSyncingCooldownChips) return@setOnCheckedStateChangeListener
            val mins = when (checkedIds.firstOrNull()) {
                R.id.chipCooldown5m -> 5
                R.id.chipCooldown10m -> 10
                R.id.chipCooldown15m -> 15
                R.id.chipCooldown30m -> 30
                else -> return@setOnCheckedStateChangeListener
            }
            val currentMins = viewModel.uiState.value.sessionCooldownMinutes
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                syncCooldownChipSelection(currentMins)
                return@setOnCheckedStateChangeListener
            }
            val currentPolicy = runCatching {
                com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(this).getCurrentPolicy()
            }.getOrNull()
            val lockedCooldownTargets = if (mins < currentMins) {
                linkedSetOf(LockTargetIds.APP_SESSION_COOLDOWN, LockTargetIds.APP_UNFREEZE_GLOBAL)
                    .filter { lockStore.isTargetEffectivelyLocked(it, currentPolicy) }
                    .toSet()
            } else {
                emptySet()
            }
            if (lockedCooldownTargets.isNotEmpty()) {
                syncCooldownChipSelection(currentMins)
                pendingCooldownMinutes = mins
                optionLockHelper.interceptSaveWithWeakeningDiff(
                    weakenedTargetIds = lockedCooldownTargets,
                    section = SelfControlSection.APP_GROUPS,
                    requestKey = REQ_UNLOCK_SESSION_COOLDOWN,
                    onDenied = {
                        pendingCooldownMinutes = null
                        syncCooldownChipSelection(currentMins)
                    }
                ) {
                    pendingCooldownMinutes = null
                    viewModel.setSessionCooldownMinutes(mins)
                }
            } else if (mins > currentMins &&
                lockStore.isTargetEffectivelyLocked(LockTargetIds.APP_SESSION_COOLDOWN, currentPolicy)
            ) {
                pendingCooldownMinutes = mins
                optionLockHelper.interceptStrengtheningAction(
                    targetId = LockTargetIds.APP_SESSION_COOLDOWN,
                    section = SelfControlSection.APP_GROUPS,
                    requestKey = "req_app_group_strengthen_cooldown",
                    onDenied = {
                        pendingCooldownMinutes = null
                        syncCooldownChipSelection(currentMins)
                    }
                ) {
                    pendingCooldownMinutes = null
                    viewModel.setSessionCooldownMinutes(mins)
                }
            } else {
                viewModel.setSessionCooldownMinutes(mins)
            }
        }

        binding.fabNewAppGroup.setOnClickListener {
            if (isFinishing || isDestroyed) return@setOnClickListener
            if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            val apps = viewModel.uiState.value.installedApps
            if (apps.isEmpty()) {
                HisnFeedback.show(
                    anchorContainer = binding.layoutRootAppGroups,
                    messageRes = R.string.analytics_excluded_apps_loading,
                    severity = HisnFeedback.Severity.INFO,
                    anchorView = binding.fabNewAppGroup
                )
                return@setOnClickListener
            }
            activeDialog?.dismiss()
            activeDialog = AppGroupEditorDialogHelper.showEditor(
                this,
                apps,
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
                        binding.chipCooldown5m.isEnabled = !state.isSaving
                        binding.chipCooldown10m.isEnabled = !state.isSaving
                        binding.chipCooldown15m.isEnabled = !state.isSaving
                        binding.chipCooldown30m.isEnabled = !state.isSaving
                        if (!state.isLoading && !state.isSaving) {
                            syncCooldownChipSelection(state.sessionCooldownMinutes)
                        }
                        binding.tvAppGroupsEmpty.visibility = if (!state.isLoading && state.groups.isEmpty()) View.VISIBLE else View.GONE
                        adapter.submitList(state.groups)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is AppGroupsEvent.CustomMessageSaveResult -> {
                                val res = if (event.saved) R.string.custom_block_message_saved else R.string.self_control_section_locked_by_guardian
                                val severity = if (event.saved) HisnFeedback.Severity.SUCCESS else HisnFeedback.Severity.ERROR
                                HisnFeedback.show(
                                    anchorContainer = binding.layoutRootAppGroups,
                                    messageRes = res,
                                    severity = severity,
                                    anchorView = binding.fabNewAppGroup
                                )
                            }
                            AppGroupsEvent.MutationFailed -> {
                                HisnFeedback.show(
                                    anchorContainer = binding.layoutRootAppGroups,
                                    messageRes = R.string.self_control_section_locked_by_guardian,
                                    severity = HisnFeedback.Severity.ERROR,
                                    anchorView = binding.fabNewAppGroup
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingCooldownMinutes?.let { outState.putInt(KEY_PENDING_COOLDOWN_MINUTES, it) }
        pendingToggleGroupId?.let { outState.putString(KEY_PENDING_TOGGLE_GROUP_ID, it) }
        pendingDeleteGroupId?.let { outState.putString(KEY_PENDING_DELETE_GROUP_ID, it) }
        pendingEditGroup?.let { draft ->
            outState.putString(KEY_PENDING_EDIT_GROUP_ID, draft.id)
            outState.putString(KEY_PENDING_EDIT_GROUP_NAME, draft.name)
            outState.putStringArrayList(KEY_PENDING_EDIT_GROUP_PKGS, ArrayList(draft.packages))
            outState.putInt(KEY_PENDING_EDIT_GROUP_LIMIT, draft.dailyLimitMinutes)
            outState.putBoolean(KEY_PENDING_EDIT_GROUP_ENABLED, draft.isEnabled)
        }
        if (::optionLockHelper.isInitialized) {
            optionLockHelper.exportPendingUnlocks(outState)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!ensureLocalAccessPermitted()) {
            finish()
            return
        }
        if (::optionLockHelper.isInitialized) {
            optionLockHelper.refreshAllAttachedPills()
        }
        viewModel.refresh()
    }

    private fun syncCooldownChipSelection(cooldownMinutes: Int) {
        val targetChipId = when (cooldownMinutes) {
            5 -> R.id.chipCooldown5m
            10 -> R.id.chipCooldown10m
            15 -> R.id.chipCooldown15m
            30 -> R.id.chipCooldown30m
            else -> View.NO_ID
        }
        if (targetChipId == View.NO_ID) {
            if (binding.chipGroupSessionCooldown.checkedChipId != View.NO_ID) {
                isSyncingCooldownChips = true
                binding.chipGroupSessionCooldown.clearCheck()
                isSyncingCooldownChips = false
            }
        } else if (binding.chipGroupSessionCooldown.checkedChipId != targetChipId) {
            isSyncingCooldownChips = true
            binding.chipGroupSessionCooldown.check(targetChipId)
            isSyncingCooldownChips = false
        }
    }

    private fun isAppGroupWeakened(initial: AppTimerGroup, draft: AppTimerGroup): Boolean {
        if (initial.isEnabled && !draft.isEnabled) return true
        if (draft.dailyLimitMinutes > initial.dailyLimitMinutes) return true
        if (initial.packages.any { it !in draft.packages }) return true
        return false
    }

    private fun showDeleteGroupConfirmDialog(item: AppGroupDisplayItem) {
        if (isFinishing || isDestroyed) return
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

    private fun restorePendingEditGroup(savedInstanceState: Bundle?): AppTimerGroup? {
        val id = savedInstanceState?.getString(KEY_PENDING_EDIT_GROUP_ID) ?: return null
        val name = savedInstanceState.getString(KEY_PENDING_EDIT_GROUP_NAME) ?: return null
        val pkgs = savedInstanceState.getStringArrayList(KEY_PENDING_EDIT_GROUP_PKGS)?.toSet() ?: return null
        val limit = savedInstanceState.getInt(KEY_PENDING_EDIT_GROUP_LIMIT, 0)
        val enabled = savedInstanceState.getBoolean(KEY_PENDING_EDIT_GROUP_ENABLED, true)
        return AppTimerGroup(id, name, pkgs, limit, enabled).normalized()
    }

    companion object {
        private const val REQ_UNLOCK_SESSION_COOLDOWN = "req_app_groups_unlock_cooldown"
        private const val KEY_PENDING_COOLDOWN_MINUTES = "key_app_groups_pending_cooldown"
        private const val KEY_PENDING_TOGGLE_GROUP_ID = "key_app_groups_pending_toggle_id"
        private const val KEY_PENDING_DELETE_GROUP_ID = "key_app_groups_pending_delete_id"
        private const val KEY_PENDING_EDIT_GROUP_ID = "key_app_groups_pending_edit_id"
        private const val KEY_PENDING_EDIT_GROUP_NAME = "key_app_groups_pending_edit_name"
        private const val KEY_PENDING_EDIT_GROUP_PKGS = "key_app_groups_pending_edit_pkgs"
        private const val KEY_PENDING_EDIT_GROUP_LIMIT = "key_app_groups_pending_edit_limit"
        private const val KEY_PENDING_EDIT_GROUP_ENABLED = "key_app_groups_pending_edit_enabled"
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun ensureLocalAccessPermitted(): Boolean {
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.APP_GROUPS)
        if (result != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            return false
        }
        return true
    }
}

private class AppGroupsAdapter(
    private val onBindLockPill: (HisnLockPillView, AppTimerGroup) -> Unit,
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
        onBindLockPill(b.pillLockAppGroup, g)
        b.btnEditGroup.setOnClickListener { onEdit(item) }
        b.btnDeleteGroup.setOnClickListener { onDelete(item) }
    }

    class GroupHolder(val binding: ItemAppGroupBinding) : RecyclerView.ViewHolder(binding.root)
}
