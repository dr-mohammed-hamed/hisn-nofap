package com.drmohammed.antiporn.ui.control

import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.ApprovalDecisionResult
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * View binder responsible for rendering pending application installation requests
 * and handling approve/reject actions for self-control mode.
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
    private val buttonsByPackage = mutableMapOf<String, Pair<MaterialButton, MaterialButton>>()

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
                executeApprovalResolution(targetPkg, isApproved = true, approveBtn = null, rejectBtn = null)
            }
        }
    }
    fun renderPendingApprovals(items: List<Pair<String, String>>) {
        layoutPendingApps.removeAllViews()
        buttonsByPackage.clear()
        if (items.isEmpty()) {
            tvNoPendingApps.visibility = View.VISIBLE
            cardPendingApps?.visibility = View.GONE
            return
        }
        val inFlightPackages = viewModel?.uiState?.value?.inFlightApprovalPackages.orEmpty()
        cardPendingApps?.visibility = View.VISIBLE
        tvNoPendingApps.visibility = View.GONE
        for ((pkg, name) in items) {
            val card = MaterialCardView(activity).apply {
                radius = resources.displayMetrics.density * 10
                cardElevation = resources.displayMetrics.density * 1
                setCardBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh))
                strokeWidth = (1 * resources.displayMetrics.density).toInt()
                strokeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * resources.displayMetrics.density).toInt()
                }
            }
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            val titleView = TextView(activity).apply {
                text = name
                textSize = 14f
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
                setTypeface(ResourcesCompat.getFont(activity, R.font.tajawal), Typeface.BOLD)
            }
            container.addView(titleView)
            val pkgView = TextView(activity).apply {
                text = pkg
                textSize = 11f
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            container.addView(pkgView)

            if (com.drmohammed.antiporn.core.policy.AppPolicyRegistry.isHighRisk(pkg)) {
                val riskBadge = TextView(activity).apply {
                    text = activity.getString(R.string.badge_high_risk)
                    textSize = 11f
                    setTypeface(ResourcesCompat.getFont(activity, R.font.tajawal), Typeface.BOLD)
                    setTextColor(activity.getColor(R.color.status_red))
                    setBackgroundResource(R.drawable.bg_badge_high_risk)
                    val hPad = (8 * resources.displayMetrics.density).toInt()
                    val vPad = (3 * resources.displayMetrics.density).toInt()
                    setPadding(hPad, vPad, hPad, vPad)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (4 * resources.displayMetrics.density).toInt()
                    }
                }
                container.addView(riskBadge)
            }
            val density = activity.resources.displayMetrics.density
            val stackButtons = activity.resources.configuration.fontScale >= 1.5f &&
                activity.resources.configuration.screenWidthDp < 360
            val btnRow = LinearLayout(activity).apply {
                orientation = if (stackButtons) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                setPadding(0, (8 * density).toInt(), 0, 0)
            }
            lateinit var approveBtn: MaterialButton
            lateinit var rejectBtn: MaterialButton
            approveBtn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                text = activity.getString(R.string.btn_approve_app)
                textSize = 12f
                minHeight = (48 * density).toInt()
                cornerRadius = (8 * density).toInt()
                if (stackButtons) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                setOnClickListener {
                    resolveApproval(pkg, isApproved = true, approveBtn = approveBtn, rejectBtn = rejectBtn)
                }
            }
            btnRow.addView(approveBtn)
            rejectBtn = MaterialButton(activity, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = activity.getString(R.string.btn_reject_app)
                textSize = 12f
                minHeight = (48 * density).toInt()
                if (stackButtons) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (6 * density).toInt() }
                }
                setTextColor(activity.getColor(R.color.status_orange))
                setOnClickListener {
                    resolveApproval(pkg, isApproved = false, approveBtn = approveBtn, rejectBtn = rejectBtn)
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

    private fun resolveApproval(
        pkg: String,
        isApproved: Boolean,
        approveBtn: MaterialButton?,
        rejectBtn: MaterialButton?
    ) {
        val policy = try {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(activity.applicationContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed retrieving local policy in resolveApproval")
            null
        }

        val isSupervised = policy?.isSupervised == true || !policy?.guardianUid.isNullOrBlank()
        if (isSupervised && !policy.selfControlNewAppsAllowed) {
            Toast.makeText(activity, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }

        if (isApproved) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastApproveClickElapsedMs < CLICK_DEBOUNCE_MS) return
            lastApproveClickElapsedMs = now
            val reqKey = "${REQUEST_KEY_APPROVE_APP}_$pkg"
            pendingApproveKey = reqKey
            selfControlGuard.requireUnlockForTarget(
                activity = activity,
                fragmentManager = fragmentManager,
                lifecycleOwner = lifecycleOwner,
                requestKey = reqKey,
                targetId = LockTargetIds.APP_NEW_INSTALLS,
                section = SelfControlSection.NEW_APPS,
                payload = pkg
            ) { result ->
                if (!result.granted) {
                    pendingApproveKey = null
                    return@requireUnlockForTarget
                }
                pendingApproveKey = null
                selfControlGuard.revokeVerifiedAccess()
                executeApprovalResolution(pkg, isApproved = true, approveBtn = approveBtn, rejectBtn = rejectBtn)
            }
            return
        }
        executeApprovalResolution(pkg, isApproved, approveBtn, rejectBtn)
    }

    private fun executeApprovalResolution(
        pkg: String,
        isApproved: Boolean,
        approveBtn: MaterialButton?,
        rejectBtn: MaterialButton?
    ) {
        if (viewModel?.uiState?.value?.inFlightApprovalPackages?.contains(pkg) == true) return
        approveBtn?.isEnabled = false
        rejectBtn?.isEnabled = false
        viewModel?.setApprovalPackageInFlight(pkg, true)
        lifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO + NonCancellable) {
                    try {
                        val repo = ApprovalRepository.getInstance(activity.applicationContext)
                        if (isApproved) {
                            repo.unsuspendAndApprove(pkg, "SELF")
                        } else {
                            repo.recordRejection(pkg, "SELF")
                            null
                        }
                    } finally {
                        viewModel?.setApprovalPackageInFlight(pkg, false)
                    }
                }
                if (activity.isFinishing || activity.isDestroyed ||
                    !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
                ) {
                    return@launch
                }
                when (result) {
                    null,
                    ApprovalDecisionResult.APPROVED,
                    ApprovalDecisionResult.APPROVED_CURFEW_DEFERRED -> {
                        onReloadRequested()
                    }
                    ApprovalDecisionResult.BLOCKED_REJECTED -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        Toast.makeText(activity, R.string.toast_quick_unsuspend_rejected, Toast.LENGTH_LONG).show()
                        onReloadRequested()
                    }
                    ApprovalDecisionResult.BLOCKED_BLACKLISTED -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        Toast.makeText(activity, R.string.toast_quick_unsuspend_blacklisted, Toast.LENGTH_LONG).show()
                        onReloadRequested()
                    }
                    ApprovalDecisionResult.BLOCKED_SELF_CONTROL_FORBIDDEN -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        Toast.makeText(activity, R.string.toast_quick_unsuspend_forbidden, Toast.LENGTH_LONG).show()
                    }
                    ApprovalDecisionResult.FAILED_NOT_DEVICE_OWNER,
                    ApprovalDecisionResult.FAILED_DPM_ERROR -> {
                        approveBtn?.isEnabled = true
                        rejectBtn?.isEnabled = true
                        Toast.makeText(activity, R.string.toast_self_policy_save_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed resolving approval for package %s (isApproved=%s)", pkg, isApproved)
                if (!activity.isFinishing && !activity.isDestroyed &&
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
                ) {
                    approveBtn?.isEnabled = true
                    rejectBtn?.isEnabled = true
                    Toast.makeText(activity, R.string.toast_self_policy_save_failed, Toast.LENGTH_SHORT).show()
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
