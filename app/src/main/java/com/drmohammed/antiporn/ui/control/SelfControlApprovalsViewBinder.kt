package com.drmohammed.antiporn.ui.control

import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.ApprovalDecisionResult
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Display model for a pending app installation request in Self-Control mode.
 * [packageName] is retained internally for policy/DPM operations and never displayed raw.
 */
data class PendingApprovalItem(
    val packageName: String,
    val appName: String,
    val appIcon: Drawable? = null,
    val requestedAt: Long = 0L,
    val isFallbackHidden: Boolean = false
)

/**
 * View binder responsible for rendering pending application installation requests
 * and handling approve/reject (with confirm + undo) actions for self-control mode.
 */
class SelfControlApprovalsViewBinder(
    private val activity: AppCompatActivity,
    private val layoutPendingApps: LinearLayout,
    private val tvNoPendingApps: TextView,
    private val cardPendingApps: View?,
    private val onReloadRequested: () -> Unit,
    private val lifecycleOwner: LifecycleOwner = activity,
    private val selfControlGuard: SelfControlGuard,
    private val fragmentManager: FragmentManager = activity.supportFragmentManager,
    private val viewModel: SelfControlViewModel? = null
) {
    private var lastApproveClickElapsedMs = 0L
    private var pendingApproveKey: String? = null
    private var rejectConfirmDialog: androidx.appcompat.app.AlertDialog? = null
    private val buttonsByPackage = mutableMapOf<String, Pair<MaterialButton, MaterialButton>>()

    fun dismissDialogs() {
        rejectConfirmDialog?.dismiss()
        rejectConfirmDialog = null
    }

    private fun feedbackAnchor(): View =
        layoutPendingApps.rootView?.findViewById<View>(R.id.layoutRootSelfControl)
            ?: activity.findViewById(android.R.id.content)
            ?: layoutPendingApps

    fun updateInFlightPackages(inFlightPackages: Set<String>) {
        buttonsByPackage.forEach { (pkg, pair) ->
            val enabled = pkg !in inFlightPackages
            pair.first.isEnabled = enabled
            pair.second.isEnabled = enabled
        }
    }

    fun exportPendingState(outState: Bundle) {
        val key = pendingApproveKey ?: return
        outState.putString(KEY_PENDING_APPROVE_KEY, key)
        selfControlGuard.exportPendingFlow(key)?.let {
            outState.putBundle(KEY_PENDING_APPROVE_BUNDLE, it)
        }
    }

    fun restorePendingListener(savedInstanceState: Bundle?) {
        val key = savedInstanceState?.getString(KEY_PENDING_APPROVE_KEY) ?: return
        pendingApproveKey = key
        selfControlGuard.reattachPendingUnlock(
            activity = activity,
            fragmentManager = fragmentManager,
            lifecycleOwner = lifecycleOwner,
            requestKey = key,
            savedPendingBundle = savedInstanceState.getBundle(KEY_PENDING_APPROVE_BUNDLE)
        ) { result ->
            pendingApproveKey = null
            val targetPkg = result.payload
            if (result.granted && !targetPkg.isNullOrBlank()) {
                selfControlGuard.revokeVerifiedAccess()
                executeApprovalResolution(
                    packageName = targetPkg,
                    isApproved = true,
                    approveBtn = null,
                    rejectBtn = null
                )
            }
        }
    }

    fun renderPendingApprovals(items: List<PendingApprovalItem>) {
        layoutPendingApps.removeAllViews()
        buttonsByPackage.clear()
        val deferredPackages = viewModel?.uiState?.value?.pendingRejectedPackages.orEmpty()
        val visibleItems = items.filter { it.packageName !in deferredPackages }
        if (visibleItems.isEmpty()) {
            tvNoPendingApps.visibility = View.VISIBLE
            cardPendingApps?.visibility = View.GONE
            return
        }
        val density = activity.resources.displayMetrics.density
        val inFlightPackages = viewModel?.uiState?.value?.inFlightApprovalPackages.orEmpty()
        cardPendingApps?.visibility = View.VISIBLE
        tvNoPendingApps.visibility = View.GONE

        for (item in visibleItems) {
            val pkg = item.packageName
            val displayName = item.appName
            val card = MaterialCardView(activity).apply {
                radius = density * 12
                cardElevation = 0f
                setCardBackgroundColor(
                    MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorSurfaceContainerHigh
                    )
                )
                strokeWidth = (1 * density).toInt()
                strokeColor = MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOutlineVariant
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
            }

            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (12 * density).toInt()
                setPaddingRelative(pad, pad, pad, pad)
            }

            // Header row: App Icon + Name & relative timestamp/status (no raw packageName)
            val headerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val iconSize = (40 * density).toInt()
            val iconView = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = displayName
                if (item.appIcon != null) {
                    setImageDrawable(item.appIcon)
                } else {
                    setImageResource(R.drawable.ic_apps)
                    imageTintList = android.content.res.ColorStateList.valueOf(
                        MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
                    )
                }
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
            }
            headerRow.addView(iconView)

            val metaColumn = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = (12 * density).toInt()
                }
            }

            val titleView = TextView(activity).apply {
                text = displayName
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_TitleSmall)
                setTextColor(
                    MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
                )
            }
            metaColumn.addView(titleView)

            val statusSubtitle = buildStatusSubtitle(item)
            if (statusSubtitle.isNotEmpty()) {
                val metaView = TextView(activity).apply {
                    text = statusSubtitle
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Caption)
                    setTextColor(
                        MaterialColors.getColor(
                            this,
                            com.google.android.material.R.attr.colorOnSurfaceVariant
                        )
                    )
                }
                metaColumn.addView(metaView)
            }

            headerRow.addView(metaColumn)
            container.addView(headerRow)

            if (com.drmohammed.antiporn.core.policy.AppPolicyRegistry.isHighRisk(pkg)) {
                val riskBadge = TextView(activity).apply {
                    text = activity.getString(R.string.badge_high_risk)
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Overline)
                    setTextColor(
                        MaterialColors.getColor(this, R.attr.colorDanger)
                    )
                    setBackgroundResource(R.drawable.bg_badge_high_risk)
                    val hPad = (8 * density).toInt()
                    val vPad = (3 * density).toInt()
                    setPaddingRelative(hPad, vPad, hPad, vPad)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (6 * density).toInt()
                    }
                }
                container.addView(riskBadge)
            }

            val stackButtons = activity.resources.configuration.fontScale >= 1.5f &&
                activity.resources.configuration.screenWidthDp < 360
            val btnRow = LinearLayout(activity).apply {
                orientation = if (stackButtons) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                setPaddingRelative(0, (8 * density).toInt(), 0, 0)
            }
            lateinit var approveBtn: MaterialButton
            lateinit var rejectBtn: MaterialButton
            approveBtn = MaterialButton(
                activity,
                null,
                com.google.android.material.R.attr.materialButtonTonalStyle
            ).apply {
                text = activity.getString(R.string.btn_approve_app)
                TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_LabelSmall)
                minHeight = (48 * density).toInt()
                cornerRadius = (12 * density).toInt()
                layoutParams = if (stackButtons) {
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                } else {
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (8 * density).toInt() }
                }
                setOnClickListener {
                    resolveApproval(
                        item = item,
                        isApproved = true,
                        approveBtn = approveBtn,
                        rejectBtn = rejectBtn
                    )
                }
            }
            btnRow.addView(approveBtn)

            rejectBtn = MaterialButton(
                activity,
                null,
                androidx.appcompat.R.attr.borderlessButtonStyle
            ).apply {
                text = activity.getString(R.string.btn_reject_app)
                TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_LabelSmall)
                minHeight = (48 * density).toInt()
                if (stackButtons) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (6 * density).toInt() }
                }
                setTextColor(MaterialColors.getColor(this, R.attr.colorCaution))
                setOnClickListener {
                    confirmAndReject(item = item)
                }
            }
            btnRow.addView(rejectBtn)

            val isPkgInFlight = pkg in inFlightPackages
            approveBtn.isEnabled = !isPkgInFlight
            rejectBtn.isEnabled = !isPkgInFlight
            buttonsByPackage[pkg] = approveBtn to rejectBtn
            container.addView(btnRow)
            card.addView(container)
            layoutPendingApps.addView(card)
        }
    }

    private fun buildStatusSubtitle(item: PendingApprovalItem): String {
        val statusText = activity.getString(R.string.app_badge_pending_approval)
        val timeText = if (item.requestedAt > 0L) {
            DateUtils.getRelativeTimeSpanString(
                item.requestedAt,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS
            ).toString()
        } else {
            ""
        }
        return when {
            statusText.isNotBlank() && timeText.isNotBlank() -> "$statusText • $timeText"
            timeText.isNotBlank() -> timeText
            else -> statusText
        }
    }

    private fun confirmAndReject(item: PendingApprovalItem) {
        if (activity.isFinishing || activity.isDestroyed ||
            !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
            rejectConfirmDialog?.isShowing == true
        ) {
            return
        }
        val policy = try {
            com.drmohammed.antiporn.data.repository.PolicyRepository
                .getInstance(activity.applicationContext)
                .getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed retrieving local policy in confirmAndReject")
            null
        }
        val isSupervised = policy?.isSupervised == true || !policy?.guardianUid.isNullOrBlank()
        if (isSupervised && !policy.selfControlNewAppsAllowed) {
            HisnFeedback.show(
                feedbackAnchor(),
                R.string.self_control_section_locked_by_guardian,
                HisnFeedback.Severity.WARNING
            )
            return
        }

        rejectConfirmDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.self_control_approval_reject_confirm_title)
            .setMessage(activity.getString(R.string.self_control_approval_reject_confirm_msg, item.appName))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.btn_reject_app) { _, _ ->
                deferRejectWithUndo(item)
            }
            .setOnDismissListener { rejectConfirmDialog = null }
            .show()
    }

    private fun deferRejectWithUndo(item: PendingApprovalItem) {
        val vm = viewModel
        if (vm == null) {
            executeApprovalResolution(
                packageName = item.packageName,
                isApproved = false,
                approveBtn = null,
                rejectBtn = null
            )
            return
        }
        vm.deferAppRejection(item.packageName)
        onReloadRequested()

        val message = activity.getString(R.string.self_control_approval_rejected_feedback, item.appName)
        val shown = HisnFeedback.show(
            anchorContainer = feedbackAnchor(),
            message = message,
            severity = HisnFeedback.Severity.INFO,
            actionText = activity.getString(R.string.action_undo),
            onDismissed = { event ->
                if (event != Snackbar.Callback.DISMISS_EVENT_ACTION) {
                    commitDeferredReject(vm, item.packageName)
                }
            },
            onAction = {
                vm.undoAppRejection(item.packageName)
                onReloadRequested()
            }
        )
        if (!shown) {
            commitDeferredReject(vm, item.packageName)
        }
    }

    private fun commitDeferredReject(vm: SelfControlViewModel, packageName: String) {
        val binderRef = java.lang.ref.WeakReference(this)
        vm.commitDeferredRejection(packageName) { ok ->
            val binder = binderRef.get() ?: return@commitDeferredRejection
            if (!ok &&
                !binder.activity.isFinishing &&
                !binder.activity.isDestroyed &&
                binder.lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
            ) {
                HisnFeedback.show(
                    binder.feedbackAnchor(),
                    R.string.toast_self_policy_save_failed,
                    HisnFeedback.Severity.ERROR
                )
                binder.onReloadRequested()
            }
        }
    }

    private fun resolveApproval(
        item: PendingApprovalItem,
        isApproved: Boolean,
        approveBtn: MaterialButton?,
        rejectBtn: MaterialButton?
    ) {
        val policy = try {
            com.drmohammed.antiporn.data.repository.PolicyRepository
                .getInstance(activity.applicationContext)
                .getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed retrieving local policy in resolveApproval")
            null
        }

        val isSupervised = policy?.isSupervised == true || !policy?.guardianUid.isNullOrBlank()
        if (isSupervised && !policy.selfControlNewAppsAllowed) {
            HisnFeedback.show(
                feedbackAnchor(),
                R.string.self_control_section_locked_by_guardian,
                HisnFeedback.Severity.WARNING
            )
            return
        }

        if (isApproved) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastApproveClickElapsedMs < CLICK_DEBOUNCE_MS) return
            lastApproveClickElapsedMs = now
            val reqKey = "${REQUEST_KEY_APPROVE_APP}_${item.packageName}"
            pendingApproveKey = reqKey
            selfControlGuard.requireUnlockForTarget(
                activity = activity,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = reqKey,
                targetId = LockTargetIds.APP_NEW_INSTALLS,
                section = SelfControlSection.NEW_APPS,
                payload = item.packageName
            ) { result ->
                if (!result.granted) {
                    pendingApproveKey = null
                    return@requireUnlockForTarget
                }
                pendingApproveKey = null
                selfControlGuard.revokeVerifiedAccess()
                executeApprovalResolution(
                    packageName = item.packageName,
                    isApproved = true,
                    approveBtn = approveBtn,
                    rejectBtn = rejectBtn
                )
            }
            return
        }
        deferRejectWithUndo(item)
    }

    private fun executeApprovalResolution(
        packageName: String,
        isApproved: Boolean,
        approveBtn: MaterialButton?,
        rejectBtn: MaterialButton?
    ) {
        if (viewModel?.uiState?.value?.inFlightApprovalPackages?.contains(packageName) == true) return
        approveBtn?.isEnabled = false
        rejectBtn?.isEnabled = false
        viewModel?.setApprovalPackageInFlight(packageName, true)
        lifecycleOwner.lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO + NonCancellable) {
                    try {
                        val repo = ApprovalRepository.getInstance(activity.applicationContext)
                        if (isApproved) {
                            repo.unsuspendAndApprove(packageName, "SELF") to true
                        } else {
                            null to repo.recordRejection(packageName, "SELF", syncToCloud = true)
                        }
                    } finally {
                        viewModel?.setApprovalPackageInFlight(packageName, false)
                    }
                }
                if (activity.isFinishing || activity.isDestroyed ||
                    !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
                ) {
                    return@launch
                }
                val result = outcome.first
                val rejectedOk = outcome.second
                viewModel?.loadPendingApprovals()
                when (result) {
                    null -> {
                        if (!rejectedOk) {
                            HisnFeedback.show(
                                feedbackAnchor(),
                                R.string.toast_self_policy_save_failed,
                                HisnFeedback.Severity.ERROR
                            )
                        }
                        onReloadRequested()
                    }
                    ApprovalDecisionResult.APPROVED,
                    ApprovalDecisionResult.APPROVED_CURFEW_DEFERRED -> {
                        onReloadRequested()
                    }
                    ApprovalDecisionResult.BLOCKED_REJECTED -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        HisnFeedback.show(
                            feedbackAnchor(),
                            R.string.toast_quick_unsuspend_rejected,
                            HisnFeedback.Severity.WARNING
                        )
                        onReloadRequested()
                    }
                    ApprovalDecisionResult.BLOCKED_BLACKLISTED -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        HisnFeedback.show(
                            feedbackAnchor(),
                            R.string.toast_quick_unsuspend_blacklisted,
                            HisnFeedback.Severity.WARNING
                        )
                        onReloadRequested()
                    }
                    ApprovalDecisionResult.BLOCKED_SELF_CONTROL_FORBIDDEN -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        HisnFeedback.show(
                            feedbackAnchor(),
                            R.string.toast_quick_unsuspend_forbidden,
                            HisnFeedback.Severity.WARNING
                        )
                    }
                    ApprovalDecisionResult.FAILED_NOT_DEVICE_OWNER,
                    ApprovalDecisionResult.FAILED_DPM_ERROR -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        HisnFeedback.show(
                            feedbackAnchor(),
                            R.string.toast_self_policy_save_failed,
                            HisnFeedback.Severity.ERROR
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag(TAG).e(
                    e,
                    "Failed resolving approval for package %s (isApproved=%s)",
                    packageName,
                    isApproved
                )
                if (!activity.isFinishing && !activity.isDestroyed &&
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
                ) {
                    approveBtn?.isEnabled = true
                    rejectBtn?.isEnabled = true
                    HisnFeedback.show(
                        feedbackAnchor(),
                        R.string.toast_self_policy_save_failed,
                        HisnFeedback.Severity.ERROR
                    )
                }
            }
        }
    }

    companion object {
        private const val TAG = "SelfControlApprovals"
        private const val REQUEST_KEY_APPROVE_APP = "qr_scanner_approve_app"
        private const val KEY_PENDING_APPROVE_KEY = "pending_approve_guard_key"
        private const val KEY_PENDING_APPROVE_BUNDLE = "pending_approve_guard_bundle"
        private const val CLICK_DEBOUNCE_MS = 500L
    }
}
