package com.drmohammed.antiporn.ui.control

import android.graphics.Typeface
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.ApprovalDecisionResult
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.ui.control.qr.QrScannerBottomSheet
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private val lifecycleOwner: LifecycleOwner = activity
) {
    init {
        activity.supportFragmentManager.setFragmentResultListener(REQUEST_KEY_APPROVE_APP, lifecycleOwner) { _, bundle ->
            val verified = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_VERIFIED, false)
            val bypass = bundle.getBoolean(QrScannerBottomSheet.RESULT_KEY_EMERGENCY_BYPASS, false)
            val targetPkg = bundle.getString(QrScannerBottomSheet.RESULT_KEY_PAYLOAD)
            if ((verified || bypass) && !targetPkg.isNullOrBlank()) {
                executeApprovalResolution(targetPkg, isApproved = true, approveBtn = null, rejectBtn = null)
            }
        }
    }
    fun renderPendingApprovals(items: List<Pair<String, String>>) {
        layoutPendingApps.removeAllViews()
        if (items.isEmpty()) {
            tvNoPendingApps.visibility = View.VISIBLE
            cardPendingApps?.visibility = View.GONE
            return
        }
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
            Log.w(TAG, "Failed retrieving local policy in resolveApproval", e)
            null
        }

        val isSupervised = policy?.isSupervised == true || !policy?.guardianUid.isNullOrBlank()
        if (isSupervised && policy?.selfControlNewAppsAllowed != true) {
            Toast.makeText(activity, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }

        if (isApproved) {
            val qrManager = SelfControlQrManager.getInstance(activity.applicationContext)
            if (qrManager.isQrLockEnabled()) {
                if (activity.supportFragmentManager.isStateSaved ||
                    activity.supportFragmentManager.findFragmentByTag(REQUEST_KEY_APPROVE_APP) != null
                ) {
                    return
                }
                QrScannerBottomSheet.newInstance(REQUEST_KEY_APPROVE_APP, payload = pkg)
                    .show(activity.supportFragmentManager, REQUEST_KEY_APPROVE_APP)
                return
            }
        }
        executeApprovalResolution(pkg, isApproved, approveBtn, rejectBtn)
    }

    private fun executeApprovalResolution(
        pkg: String,
        isApproved: Boolean,
        approveBtn: MaterialButton?,
        rejectBtn: MaterialButton?
    ) {
        approveBtn?.isEnabled = false
        rejectBtn?.isEnabled = false
        lifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO + NonCancellable) {
                    val repo = ApprovalRepository.getInstance(activity.applicationContext)
                    if (isApproved) {
                        repo.unsuspendAndApprove(pkg, "SELF")
                    } else {
                        repo.recordRejection(pkg, "SELF")
                        null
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
                Log.e(TAG, "Failed resolving approval for package $pkg (isApproved=$isApproved)", e)
                if (!activity.isFinishing && !activity.isDestroyed) {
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
    }
}
