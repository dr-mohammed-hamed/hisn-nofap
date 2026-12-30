package com.drmohammed.antiporn.ui.control.web

import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetWebsiteRulesBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnFeedback.Severity
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.isCompactViewportForIme
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import java.util.UUID

/**
 * Minimal, group-aware BottomSheet for managing blocked websites, allowed exceptions,
 * or Allow-Only ("Block All Except...") rules.
 */
class WebsiteRulesBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetWebsiteRulesBinding? = null
    private val binding: BottomSheetWebsiteRulesBinding
        get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")

    private val groupStore: WebsiteGroupMetadataStore by inject()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper

    private val blockedUrls = linkedSetOf<String>()
    private val allowedUrls = linkedSetOf<String>()
    private val customGroups = mutableListOf<CustomWebsiteGroup>()
    private val expandedGroupIds = linkedSetOf<String>()
    private var initialBlockedUrls: Set<String> = emptySet()
    private var initialAllowedUrls: Set<String> = emptySet()
    private var initialCustomGroups: Set<CustomWebsiteGroup> = emptySet()
    private var dismissGuard: HisnSheetDismissGuard? = null

    private var isWhitelistMode: Boolean = false
    private var isViewingExceptions: Boolean = false
    private var isRemote: Boolean = false
    private var sessionWeakeningAuthorized: Boolean = false
    private var searchQuery: String = ""
    private var isProgrammaticChipUpdate: Boolean = false

    private val isEditingAllowed: Boolean get() = isWhitelistMode || isViewingExceptions
    private lateinit var adapter: WebsiteRulesAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        BottomSheetWebsiteRulesBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        configureLandscapeFriendlySheet(enableImeResize = true)
        val compactForIme = isCompactViewportForIme()
        applyBottomSheetInsets(view, includeIme = true) { imeVisible ->
            if (_binding != null && compactForIme) {
                binding.btnDoneWebsites.isVisible = !imeVisible
                binding.layoutQuickAddPresets.isVisible = !imeVisible && !isEditingAllowed
            }
        }

        restoreState(savedInstanceState)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { hasUnsavedChanges() },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        optionLockHelper = SelfControlOptionLockHelper(
            activity = requireActivity(),
            fragmentManager = childFragmentManager,
            lifecycleOwner = viewLifecycleOwner,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard
        )
        if (!isRemote) {
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }

        adapter = WebsiteRulesAdapter(::handleToggleGroup, ::handleDeleteGroup, ::handleDeleteDomain)
        binding.rvWebsites.layoutManager = LinearLayoutManager(requireContext())
        binding.rvWebsites.adapter = adapter

        if (searchQuery.isNotEmpty()) {
            binding.etWebsiteOmnibar.setText(searchQuery)
        }

        setupListeners()
        setupCreateGroupResultListener()
        loadCustomGroups()
        refreshUi()
    }

    private fun loadCustomGroups() {
        if (isRemote) return
        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = groupStore.loadGroups()
            val pruned = WebsiteGroupMetadataStore.pruneAgainstActiveDomains(loaded, blockedUrls, allowedUrls)
            val inFlight = customGroups.toList()
            val loadedIds = pruned.map { it.id }.toSet()
            initialCustomGroups = pruned.toSet()
            customGroups.clear()
            customGroups.addAll(pruned)
            customGroups.addAll(inFlight.filter { it.id !in loadedIds })
            if (_binding != null) refreshUi()
        }
    }

    private fun persistCustomGroups() {
        if (isRemote) return
        val snapshot = customGroups.toList()
        lifecycleScope.launch(NonCancellable) {
            groupStore.saveGroups(snapshot)
        }
    }

    private fun restoreState(savedInstanceState: Bundle?) {
        val src = savedInstanceState ?: arguments
        initialBlockedUrls = arguments?.getStringArrayList(KEY_BLOCKED_URLS).orEmpty().toSet()
        initialAllowedUrls = arguments?.getStringArrayList(KEY_ALLOWED_URLS).orEmpty().toSet()
        blockedUrls.clear()
        allowedUrls.clear()
        expandedGroupIds.clear()
        blockedUrls.addAll(src?.getStringArrayList(KEY_BLOCKED_URLS).orEmpty())
        allowedUrls.addAll(src?.getStringArrayList(KEY_ALLOWED_URLS).orEmpty())
        expandedGroupIds.addAll(savedInstanceState?.getStringArrayList(KEY_EXPANDED_GROUPS).orEmpty())
        isWhitelistMode = src?.getBoolean(KEY_IS_WHITELIST_MODE, false) ?: false
        val initialAllowed = arguments?.getBoolean(KEY_INITIAL_TAB_ALLOWED, false) ?: false
        isViewingExceptions = !isWhitelistMode &&
            (savedInstanceState?.getBoolean(KEY_IS_VIEWING_EXCEPTIONS, false) ?: initialAllowed)
        isRemote = src?.getBoolean(KEY_IS_REMOTE, false) ?: false
        sessionWeakeningAuthorized = savedInstanceState?.getBoolean(KEY_SESSION_WEAKENING_AUTHORIZED, false) ?: false
        searchQuery = savedInstanceState?.getString(KEY_SEARCH_QUERY).orEmpty()
    }

    private fun hasUnsavedChanges(): Boolean {
        return blockedUrls != initialBlockedUrls ||
            allowedUrls != initialAllowedUrls ||
            customGroups.toSet() != initialCustomGroups
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && !isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
        }
        outState.putStringArrayList(KEY_BLOCKED_URLS, ArrayList(blockedUrls))
        outState.putStringArrayList(KEY_ALLOWED_URLS, ArrayList(allowedUrls))
        outState.putStringArrayList(KEY_EXPANDED_GROUPS, ArrayList(expandedGroupIds))
        outState.putBoolean(KEY_IS_WHITELIST_MODE, isWhitelistMode)
        outState.putBoolean(KEY_IS_VIEWING_EXCEPTIONS, isViewingExceptions)
        outState.putBoolean(KEY_IS_REMOTE, isRemote)
        outState.putBoolean(KEY_SESSION_WEAKENING_AUTHORIZED, sessionWeakeningAuthorized)
        outState.putString(KEY_SEARCH_QUERY, searchQuery)
    }

    private fun setupListeners() {
        binding.btnBackFromExceptions.setOnClickListener {
            HisnHaptics.toggle(it)
            isViewingExceptions = false
            refreshUi()
        }

        binding.etWebsiteOmnibar.doAfterTextChanged { editable ->
            searchQuery = editable?.toString().orEmpty()
            binding.tilWebsiteOmnibar.error = null
            updateOmnibarActionButton()
            refreshList()
            dismissGuard?.syncState()
        }

        binding.etWebsiteOmnibar.setOnEditorActionListener { _, actionId, _ ->
            (actionId == EditorInfo.IME_ACTION_DONE).also { if (it) handleOmnibarAdd() }
        }

        binding.btnOmnibarAction.setOnClickListener {
            if (searchQuery.isBlank()) {
                handlePasteAndAddFromClipboard()
            } else {
                handleOmnibarAdd()
            }
        }

        binding.btnClearWebsiteSearch.setOnClickListener {
            binding.etWebsiteOmnibar.setText("")
        }

        presetChips().forEach { (chip, preset) -> bindPresetChip(chip, preset) }

        binding.btnWebsiteRulesMore.setOnClickListener { anchor ->
            HisnHaptics.toggle(anchor)
            showOverflowMenu(anchor)
        }

        binding.btnDoneWebsites.setOnClickListener {
            HisnHaptics.confirm(it)
            persistCustomGroups()
            val result = Bundle().apply {
                putStringArrayList(RESULT_BLOCKED_URLS, ArrayList(blockedUrls))
                putStringArrayList(RESULT_ALLOWED_URLS, ArrayList(allowedUrls))
                putBoolean(RESULT_WEAKENING_AUTHORIZED, sessionWeakeningAuthorized)
            }
            parentFragmentManager.setFragmentResult(REQUEST_KEY, result)
            dismissGuard?.markCompletedAndDismiss()
        }
    }

    private fun presetChips(): List<Pair<Chip, WebsitePresetRegistry.WebsitePreset>> = listOf(
        binding.chipQuickUnprotectedSearch to WebsitePresetRegistry.UNPROTECTED_SEARCH_ENGINES,
        binding.chipQuickTelegram to WebsitePresetRegistry.TELEGRAM_WEB,
        binding.chipQuickXTwitter to WebsitePresetRegistry.X_TWITTER,
        binding.chipQuickFacebook to WebsitePresetRegistry.FACEBOOK,
        binding.chipQuickInstagram to WebsitePresetRegistry.INSTAGRAM,
        binding.chipQuickReddit to WebsitePresetRegistry.REDDIT,
        binding.chipQuickTiktok to WebsitePresetRegistry.TIKTOK
    )

    private fun setupCreateGroupResultListener() {
        childFragmentManager.setFragmentResultListener(
            CreateWebsiteGroupDialogFragment.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val name = bundle.getString(CreateWebsiteGroupDialogFragment.RESULT_GROUP_NAME)?.trim().orEmpty()
            val domains = bundle.getStringArrayList(CreateWebsiteGroupDialogFragment.RESULT_DOMAINS).orEmpty()
            val isAllowed = bundle.getBoolean(CreateWebsiteGroupDialogFragment.RESULT_IS_ALLOWED, false)
            if (name.isBlank() || domains.isEmpty()) return@setFragmentResultListener

            val applyCreateGroup = {
                val targetSet = if (isAllowed) allowedUrls else blockedUrls
                val oppositeSet = if (isAllowed) blockedUrls else allowedUrls
                targetSet.addAll(domains)
                oppositeSet.removeAll(domains.toSet())

                val newGroup = CustomWebsiteGroup(UUID.randomUUID().toString(), name, domains.toSet(), isAllowed)
                customGroups.add(newGroup)
                expandedGroupIds.add(newGroup.id)
                refreshUi()
                val addedMsg = getString(R.string.website_rules_group_added, name, domains.size)
                HisnFeedback.show(binding.root, addedMsg, Severity.SUCCESS, anchorView = binding.btnDoneWebsites)
                Unit
            }
            if (isAllowed) {
                runSiteRulesWeakeningAction(REQ_UNLOCK_ADD_ALLOWED_GROUP, applyCreateGroup)
            } else {
                applyCreateGroup()
            }
        }
    }

    private fun bindPresetChip(chip: Chip, preset: WebsitePresetRegistry.WebsitePreset) {
        chip.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticChipUpdate) return@setOnCheckedChangeListener
            if (isChecked) {
                HisnHaptics.toggle(chip)
                blockedUrls.addAll(preset.domains)
                allowedUrls.removeAll(preset.domains)
                refreshUi()
            } else {
                val currentPolicy = runCatching {
                    com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(requireContext()).getCurrentPolicy()
                }.getOrNull()
                if (!isRemote && !sessionWeakeningAuthorized &&
                    lockStore.isTargetEffectivelyLocked(LockTargetIds.WEB_SITE_RULES, currentPolicy)
                ) {
                    isProgrammaticChipUpdate = true
                    chip.isChecked = true
                    isProgrammaticChipUpdate = false
                }
                runSiteRulesWeakeningAction(REQ_UNLOCK_REMOVE_PRESET) {
                    HisnHaptics.toggle(chip)
                    blockedUrls.removeAll(preset.allRecognizedDomains)
                    if (_binding != null) refreshUi()
                }
            }
        }
    }

    private fun updateOmnibarActionButton() {
        if (searchQuery.isBlank()) {
            binding.btnOmnibarAction.setText(R.string.website_rules_btn_paste)
            binding.btnOmnibarAction.setIconResource(R.drawable.ic_copy)
        } else {
            binding.btnOmnibarAction.setText(R.string.website_rules_btn_add_inline)
            binding.btnOmnibarAction.setIconResource(R.drawable.ic_add_circle)
        }
    }

    private fun showOverflowMenu(anchor: View) {
        val menu = PopupMenu(requireContext(), anchor)
        menu.menu.add(0, MENU_ID_CREATE_GROUP, 0, R.string.website_rules_btn_add_group)
        if (!isWhitelistMode && !isViewingExceptions) {
            val exceptionsLabel = if (allowedUrls.isNotEmpty()) {
                getString(R.string.website_rules_btn_exceptions, allowedUrls.size)
            } else {
                getString(R.string.website_rules_btn_allow_exception)
            }
            menu.menu.add(0, MENU_ID_OPEN_EXCEPTIONS, 1, exceptionsLabel)
        }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_ID_CREATE_GROUP -> {
                    childFragmentManager.showSafely(CreateWebsiteGroupDialogFragment.TAG) {
                        CreateWebsiteGroupDialogFragment.newInstance(isAllowed = isEditingAllowed)
                    }
                    true
                }
                MENU_ID_OPEN_EXCEPTIONS -> {
                    isViewingExceptions = true
                    refreshUi()
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    private fun handlePasteAndAddFromClipboard() {
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(requireContext())
            ?.toString()
            ?.trim()
            .orEmpty()
        if (clipText.isEmpty()) {
            HisnFeedback.show(binding.root, R.string.website_rules_clipboard_empty, Severity.INFO, anchorView = binding.btnDoneWebsites)
            return
        }
        val tokens = WebsiteRulesListBuilder.tokenizeInput(clipText)
        val (valid, _) = WebsiteRulesListBuilder.sanitizeTokens(tokens, isEditingAllowed)
        if (valid.isEmpty()) {
            HisnFeedback.show(binding.root, R.string.website_rules_clipboard_no_url, Severity.WARNING, anchorView = binding.btnDoneWebsites)
            HisnHaptics.reject(binding.root)
            return
        }
        addSanitizedDomains(valid = valid, invalid = emptyList(), fromClipboard = true)
    }

    private fun handleOmnibarAdd() {
        val raw = binding.etWebsiteOmnibar.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return

        val tokens = WebsiteRulesListBuilder.tokenizeInput(raw)
        val (valid, invalid) = WebsiteRulesListBuilder.sanitizeTokens(tokens, isEditingAllowed)
        if (valid.isEmpty()) {
            binding.tilWebsiteOmnibar.error = getString(R.string.browser_filter_error_invalid_url)
            HisnHaptics.reject(binding.root)
            return
        }
        addSanitizedDomains(valid = valid, invalid = invalid)
    }

    private fun addSanitizedDomains(valid: List<String>, invalid: List<String>, fromClipboard: Boolean = false) {
        val targetSet = if (isEditingAllowed) allowedUrls else blockedUrls
        val oppositeSet = if (isEditingAllowed) blockedUrls else allowedUrls
        val newlyAdded = valid.filter { !targetSet.contains(it) }
        if (newlyAdded.isEmpty()) {
            if (fromClipboard) {
                HisnFeedback.show(binding.root, R.string.browser_filter_error_duplicate_url, Severity.INFO, anchorView = binding.btnDoneWebsites)
            } else {
                binding.tilWebsiteOmnibar.error = getString(R.string.browser_filter_error_duplicate_url)
            }
            HisnHaptics.reject(binding.root)
            return
        }

        val applyAdd = applyAdd@{
            targetSet.addAll(newlyAdded)
            oppositeSet.removeAll(newlyAdded.toSet())
            if (_binding == null) return@applyAdd
            if (invalid.isNotEmpty()) {
                val remainingInvalid = invalid.joinToString(" ")
                binding.etWebsiteOmnibar.setText(remainingInvalid)
                binding.etWebsiteOmnibar.setSelection(remainingInvalid.length)
                searchQuery = remainingInvalid
                binding.tilWebsiteOmnibar.error = getString(R.string.browser_filter_error_invalid_url)
            } else {
                binding.etWebsiteOmnibar.setText("")
                searchQuery = ""
            }
            refreshUi()

            val msg = if (newlyAdded.size == 1) {
                getString(R.string.website_rules_added_single, newlyAdded.first())
            } else {
                getString(R.string.website_rules_multi_added, newlyAdded.size)
            }
            HisnFeedback.show(binding.root, msg, Severity.SUCCESS, anchorView = binding.btnDoneWebsites)
            Unit
        }
        if (isEditingAllowed) {
            runSiteRulesWeakeningAction(REQ_UNLOCK_ADD_ALLOWED, applyAdd)
        } else {
            applyAdd()
        }
    }

    private fun handleToggleGroup(groupId: String) {
        HisnHaptics.toggle(binding.rvWebsites)
        if (!expandedGroupIds.add(groupId)) expandedGroupIds.remove(groupId)
        refreshList()
    }

    private fun showUndoFeedback(message: String, onUndo: () -> Unit) {
        HisnFeedback.show(binding.root, message, Severity.INFO, getString(R.string.browser_filter_undo), binding.btnDoneWebsites) {
            if (_binding == null) return@show
            onUndo()
            refreshUi()
        }
    }

    private fun runSiteRulesWeakeningAction(requestKey: String, action: () -> Unit) {
        val currentPolicy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(requireContext()).getCurrentPolicy()
        }.getOrNull()
        if (isRemote || sessionWeakeningAuthorized ||
            !lockStore.isTargetEffectivelyLocked(LockTargetIds.WEB_SITE_RULES, currentPolicy)
        ) {
            action()
            return
        }
        optionLockHelper.interceptWeakeningAction(
            targetId = LockTargetIds.WEB_SITE_RULES,
            section = SelfControlSection.WEB_FILTER,
            requestKey = requestKey
        ) {
            sessionWeakeningAuthorized = true
            if (_binding != null && isAdded) {
                action()
            }
        }
    }

    private fun handleDeleteGroup(header: WebsiteListRow.GroupHeader) {
        val targetSet = if (header.isAllowed) allowedUrls else blockedUrls
        val removedDomains = header.memberDomains.toList()
        if (!header.isBuiltIn && customGroups.none { it.id == header.groupId }) return
        if (header.isBuiltIn && removedDomains.none { targetSet.contains(it) }) return

        val performDelete = {
            targetSet.removeAll(removedDomains.toSet())
            val removedGroup = if (!header.isBuiltIn) {
                customGroups.indexOfFirst { it.id == header.groupId }.takeIf { it >= 0 }?.let { customGroups.removeAt(it) }
            } else null
            refreshUi()

            val title = header.customTitle ?: header.builtInTitleRes?.let { getString(it) } ?: header.groupId
            showUndoFeedback(getString(R.string.website_rules_group_deleted, title)) {
                targetSet.addAll(removedDomains)
                if (removedGroup != null) {
                    customGroups.add(removedGroup)
                }
            }
        }
        if (!header.isAllowed) {
            runSiteRulesWeakeningAction(REQ_UNLOCK_DELETE_GROUP, performDelete)
        } else {
            performDelete()
        }
    }

    private fun handleDeleteDomain(domain: String, isAllowed: Boolean, groupId: String?) {
        val targetSet = if (isAllowed) allowedUrls else blockedUrls
        if (!targetSet.contains(domain)) return
        val performDelete = {
            if (targetSet.remove(domain)) {
                val previousGroup = groupId?.let { id ->
                    customGroups.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { idx ->
                        val orig = customGroups[idx]
                        val remaining = orig.domains - domain
                        if (remaining.isEmpty()) customGroups.removeAt(idx) else customGroups[idx] = orig.copy(domains = remaining)
                        orig
                    }
                }
                refreshUi()

                showUndoFeedback(getString(R.string.website_rules_deleted_with_undo, domain)) {
                    targetSet.add(domain)
                    if (previousGroup != null) {
                        val idx = customGroups.indexOfFirst { it.id == previousGroup.id }
                        if (idx >= 0) customGroups[idx] = previousGroup else customGroups.add(previousGroup)
                    }
                }
            }
        }
        if (!isAllowed) {
            runSiteRulesWeakeningAction(REQ_UNLOCK_DELETE_DOMAIN, performDelete)
        } else {
            performDelete()
        }
    }

    private fun refreshUi() {
        val activeSet = if (isEditingAllowed) allowedUrls else blockedUrls
        binding.btnBackFromExceptions.isVisible = isViewingExceptions
        binding.tvExceptionsSubtitle.isVisible = isViewingExceptions
        binding.cardAllowOnlyWarning.isVisible = isWhitelistMode
        binding.layoutQuickAddPresets.isVisible = !isEditingAllowed

        val titleRes = when {
            isWhitelistMode -> R.string.website_rules_title_allow_only
            isViewingExceptions -> R.string.website_rules_title_exceptions
            else -> R.string.website_rules_title
        }
        binding.tvSheetTitle.text = if (activeSet.isEmpty()) {
            getString(titleRes)
        } else {
            getString(R.string.website_rules_title_with_count, getString(titleRes), activeSet.size)
        }
        updateOmnibarActionButton()

        isProgrammaticChipUpdate = true
        presetChips().forEach { (chip, preset) -> chip.isChecked = preset.isActiveIn(blockedUrls) }
        isProgrammaticChipUpdate = false

        refreshList()
        dismissGuard?.syncState()
    }

    private fun refreshList() {
        val activeSet = if (isEditingAllowed) allowedUrls else blockedUrls
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = activeSet, isAllowed = isEditingAllowed, customGroups = customGroups,
            expandedGroupIds = expandedGroupIds, searchQuery = searchQuery, presetTitleResolver = { getString(it) }
        )
        adapter.submitList(rows)
        val isEmpty = rows.isEmpty()
        binding.layoutEmptyWebsites.isVisible = isEmpty
        binding.rvWebsites.isVisible = !isEmpty
        if (isEmpty) {
            if (searchQuery.isNotBlank() && activeSet.isNotEmpty()) {
                binding.tvEmptyWebsites.setText(R.string.website_rules_empty_search)
                binding.btnClearWebsiteSearch.isVisible = true
            } else {
                binding.tvEmptyWebsites.setText(
                    if (isEditingAllowed) R.string.empty_allowed_urls else R.string.empty_blocked_urls
                )
                binding.btnClearWebsiteSearch.isVisible = false
            }
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "WebsiteRulesBottomSheet"
        const val REQUEST_KEY = "website_rules_request"
        const val RESULT_BLOCKED_URLS = "result_blocked_urls"
        const val RESULT_ALLOWED_URLS = "result_allowed_urls"
        const val RESULT_WEAKENING_AUTHORIZED = "result_weakening_authorized"

        private const val MENU_ID_CREATE_GROUP = 1
        private const val MENU_ID_OPEN_EXCEPTIONS = 2

        private const val REQ_UNLOCK_DELETE_DOMAIN = "req_wf_rules_unlock_del_domain"
        private const val REQ_UNLOCK_DELETE_GROUP = "req_wf_rules_unlock_del_group"
        private const val REQ_UNLOCK_REMOVE_PRESET = "req_wf_rules_unlock_rm_preset"
        private const val REQ_UNLOCK_ADD_ALLOWED = "req_wf_rules_unlock_add_allowed"
        private const val REQ_UNLOCK_ADD_ALLOWED_GROUP = "req_wf_rules_unlock_add_allowed_grp"

        private const val KEY_BLOCKED_URLS = "key_blocked_urls"
        private const val KEY_ALLOWED_URLS = "key_allowed_urls"
        private const val KEY_INITIAL_TAB_ALLOWED = "key_initial_tab_allowed"
        private const val KEY_IS_WHITELIST_MODE = "key_is_whitelist_mode"
        private const val KEY_IS_REMOTE = "key_is_remote"
        private const val KEY_SESSION_WEAKENING_AUTHORIZED = "key_session_weakening_authorized"
        private const val KEY_EXPANDED_GROUPS = "key_expanded_groups"
        private const val KEY_IS_VIEWING_EXCEPTIONS = "key_is_viewing_exceptions"
        private const val KEY_SEARCH_QUERY = "key_search_query"

        fun newInstance(
            blockedUrls: Set<String>,
            allowedUrls: Set<String>,
            initialTabIsAllowed: Boolean = false,
            isWhitelistMode: Boolean = initialTabIsAllowed,
            isRemote: Boolean = false
        ): WebsiteRulesBottomSheet = WebsiteRulesBottomSheet().apply {
            arguments = Bundle().apply {
                putStringArrayList(KEY_BLOCKED_URLS, ArrayList(blockedUrls))
                putStringArrayList(KEY_ALLOWED_URLS, ArrayList(allowedUrls))
                putBoolean(KEY_INITIAL_TAB_ALLOWED, initialTabIsAllowed)
                putBoolean(KEY_IS_WHITELIST_MODE, isWhitelistMode)
                putBoolean(KEY_IS_REMOTE, isRemote)
            }
        }
    }
}
