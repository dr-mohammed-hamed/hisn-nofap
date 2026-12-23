package com.drmohammed.antiporn.ui.accountability

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Binds inline Page Shield switches, direct Waqfa toggle, and Advanced section
 * (Hidden Browser Shield, active summary count, package copy button) for [AppControlBottomSheet].
 */
internal class AppControlSheetInlineShieldsBinder(
    private val viewModel: RemoteAppManagerViewModel,
    private val onRuleWeakeningIntercept: (
        targetId: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) -> Unit = { _, _, _, allow -> allow() },
    private val onRuleStrengthened: (targetId: String) -> Unit = {},
    private val onResyncUi: () -> Unit = {},
    private val onInstantSaveResult: (LocalInstantSaveOutcome) -> Unit = {}
) {
    private var isSuppressingListeners: Boolean = false

    fun bindInlinePageShield(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState,
        onOpenPageShield: () -> Unit
    ) {
        val ctx = binding.root.context
        val appDef = PageShieldRegistry.findApp(overview.packageName)
        binding.cardSheetContentFilters.isVisible = (appDef != null && !overview.isFrozen247)
        if (appDef == null) return

        val pageAllowed = !state.isLocalMode ||
            SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.PAGE_SHIELD)
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val canEdit = isEditable && pageAllowed

        val container = binding.layoutInlinePageShieldSwitches
        if (container.tag != appDef.packageName) {
            container.removeAllViews()
            container.tag = appDef.packageName
            val dp = ctx.resources.displayMetrics.density
            appDef.pages.forEachIndexed { index, pageDef ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = (52 * dp).toInt()
                    setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
                }
                val textCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val titleView = TextView(ctx).apply {
                    setText(pageDef.titleResId)
                    setTextAppearance(R.style.TextAppearance_Hisn_BodyMedium)
                }
                val descView = TextView(ctx).apply {
                    setText(pageDef.descriptionResId)
                    setTextAppearance(R.style.TextAppearance_Hisn_Caption)
                    alpha = 0.78f
                }
                textCol.addView(titleView)
                textCol.addView(descView)

                val switchView = MaterialSwitch(ctx).apply {
                    tag = pageDef.pageId
                    contentDescription = ctx.getString(pageDef.titleResId)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = (8 * dp).toInt()
                    }
                }
                row.addView(textCol)
                row.addView(switchView)
                container.addView(row)
                if (index < appDef.pages.lastIndex) {
                    val divider = android.view.View(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            (1 * dp).toInt().coerceAtLeast(1)
                        )
                        alpha = 0.35f
                        setBackgroundColor(
                            MaterialColors.getColor(
                                titleView,
                                com.google.android.material.R.attr.colorOutlineVariant
                            )
                        )
                    }
                    container.addView(divider)
                }
            }
        }

        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i) as? LinearLayout ?: continue
            val switchView = row.getChildAt(1) as? MaterialSwitch ?: continue
            val pageId = switchView.tag as? String ?: continue
            switchView.setOnCheckedChangeListener(null)
            isSuppressingListeners = true
            switchView.isChecked = pageId in overview.enabledPageShieldIds
            switchView.isEnabled = canEdit
            switchView.alpha = if (canEdit) 1.0f else 0.45f
            isSuppressingListeners = false
            switchView.setOnCheckedChangeListener { button, isChecked ->
                if (isSuppressingListeners) return@setOnCheckedChangeListener
                HisnHaptics.toggle(button)
                if (!isChecked && state.isLocalMode) {
                    onRuleWeakeningIntercept(
                        LockTargetIds.PAGE_PAGE_SHIELD,
                        "req_sheet_ps_${overview.packageName}_$pageId",
                        onResyncUi
                    ) {
                        viewModel.commitLocalPageShieldPage(overview.packageName, pageId, false, onInstantSaveResult)
                    }
                } else {
                    if (isChecked) onRuleStrengthened(LockTargetIds.PAGE_PAGE_SHIELD)
                    if (state.isLocalMode) {
                        viewModel.commitLocalPageShieldPage(overview.packageName, pageId, isChecked, onInstantSaveResult)
                    } else {
                        viewModel.setPageShieldPage(overview.packageName, pageId, isChecked)
                    }
                }
            }
        }

        binding.btnSheetOpenPageShield.isEnabled = pageAllowed && (state.isLocalMode || !state.isPolicyLoadFailed)
        binding.btnSheetOpenPageShield.setOnClickListener { onOpenPageShield() }
    }

    fun bindWaqfaToggle(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState,
        onOpenWaqfa: () -> Unit
    ) {
        val ctx = binding.root.context
        val waqfaAllowed = !state.isLocalMode ||
            SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.WAQFA)
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val canToggle = isEditable && waqfaAllowed && !overview.isFrozen247

        binding.switchSheetWaqfa.setOnCheckedChangeListener(null)
        isSuppressingListeners = true
        binding.switchSheetWaqfa.isChecked = overview.isWaqfaTargeted
        binding.switchSheetWaqfa.isEnabled = canToggle
        binding.switchSheetWaqfa.alpha = if (canToggle) 1.0f else 0.45f
        isSuppressingListeners = false
        binding.switchSheetWaqfa.setOnCheckedChangeListener { button, isChecked ->
            if (isSuppressingListeners) return@setOnCheckedChangeListener
            HisnHaptics.toggle(button)
            if (!isChecked && state.isLocalMode) {
                onRuleWeakeningIntercept(
                    LockTargetIds.WAQFA_APPS,
                    "req_sheet_waqfa_${overview.packageName}",
                    onResyncUi
                ) {
                    viewModel.commitLocalWaqfaTarget(overview.packageName, false, onInstantSaveResult)
                }
            } else {
                if (isChecked) onRuleStrengthened(LockTargetIds.WAQFA_APPS)
                if (state.isLocalMode) {
                    viewModel.commitLocalWaqfaTarget(overview.packageName, isChecked, onInstantSaveResult)
                } else {
                    viewModel.setWaqfaTarget(overview.packageName, isChecked)
                }
            }
        }

        binding.btnSheetOpenWaqfa.isEnabled = waqfaAllowed && (state.isLocalMode || !state.isPolicyLoadFailed)
        binding.btnSheetOpenWaqfa.setOnClickListener { onOpenWaqfa() }
    }

    fun bindAdvancedSection(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val ctx = binding.root.context
        val hbAllowed = !state.isLocalMode ||
            SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.HIDDEN_BROWSER_SHIELD)
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val canToggleHb = isEditable && hbAllowed && !overview.isFrozen247

        binding.switchSheetHiddenBrowser.setOnCheckedChangeListener(null)
        isSuppressingListeners = true
        binding.switchSheetHiddenBrowser.isChecked = overview.isHiddenBrowserTargeted
        binding.switchSheetHiddenBrowser.isEnabled = canToggleHb
        binding.switchSheetHiddenBrowser.alpha = if (canToggleHb) 1.0f else 0.45f
        isSuppressingListeners = false
        binding.switchSheetHiddenBrowser.setOnCheckedChangeListener { button, isChecked ->
            if (isSuppressingListeners) return@setOnCheckedChangeListener
            HisnHaptics.toggle(button)
            if (!isChecked && state.isLocalMode) {
                onRuleWeakeningIntercept(
                    LockTargetIds.HB_APPS,
                    "req_sheet_hb_${overview.packageName}",
                    onResyncUi
                ) {
                    viewModel.commitLocalHiddenBrowserTarget(overview.packageName, false, onInstantSaveResult)
                }
            } else {
                if (isChecked) onRuleStrengthened(LockTargetIds.HB_APPS)
                if (state.isLocalMode) {
                    viewModel.commitLocalHiddenBrowserTarget(overview.packageName, isChecked, onInstantSaveResult)
                } else {
                    viewModel.setHiddenBrowserTarget(overview.packageName, isChecked)
                }
            }
        }

        val activeCount = (if (overview.isHiddenBrowserTargeted) 1 else 0) +
            (if (state.isScreenAiEnabledGlobally && overview.isAiScanConfigured) 1 else 0)
        binding.tvAdvancedSummary.isVisible = activeCount > 0
        if (activeCount > 0) {
            binding.tvAdvancedSummary.text = ctx.getString(R.string.app_sheet_advanced_active_count, activeCount)
        }

        binding.btnCopyPackageName.setOnClickListener {
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("package", overview.packageName))
                HisnFeedback.show(
                    anchorContainer = binding.root,
                    messageRes = R.string.app_sheet_package_copied,
                    severity = HisnFeedback.Severity.INFO,
                    anchorView = binding.cardSheetFooter
                )
            }
        }
    }
}
