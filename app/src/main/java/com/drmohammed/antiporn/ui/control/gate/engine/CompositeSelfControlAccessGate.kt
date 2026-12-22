package com.drmohammed.antiporn.ui.control.gate.engine

import android.app.Activity
import android.content.Context
import android.widget.Toast
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGate
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds

class CompositeSelfControlAccessGate(
    private val lockStore: SelfControlLockStore
) : SelfControlAccessGate {

    override val gateId: String = "composite_multi_lock"
    override val displayNameResId: Int = R.string.gate_composite_title

    override fun canAccess(context: Context): Boolean {
        lockStore.clearExpiredTimeLockIfElapsed()
        return SelfControlAccessGateRegistry.isSelfControlPermitted(context) &&
            (!lockStore.hasAnyActiveLock() || lockStore.hasVerifiedAccessWindow())
    }

    fun canAccessSection(context: Context, section: SelfControlSection): Boolean {
        lockStore.clearExpiredTimeLockIfElapsed()
        if (!SelfControlAccessGateRegistry.isSectionPermitted(context, section)) {
            return false
        }
        val pageTarget = LockTargetIds.pageTargetForSection(section)
        val currentPolicy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context).getCurrentPolicy()
        }.getOrNull()
        val isLocked = if (pageTarget != null && lockStore.isV3Authoritative()) {
            lockStore.isTargetEffectivelyLocked(pageTarget, currentPolicy)
        } else {
            lockStore.hasAnyActiveLock() || (pageTarget != null && lockStore.getEffectiveGuardianMode(pageTarget, currentPolicy) != null)
        }
        return !isLocked || lockStore.hasVerifiedAccessWindow(section)
    }

    override fun requestAccess(activity: Activity, onGranted: () -> Unit) {
        if (canAccess(activity)) {
            onGranted.invoke()
        } else {
            val msgRes = if (!SelfControlAccessGateRegistry.isSelfControlPermitted(activity)) {
                R.string.gate_access_denied_by_guardian
            } else {
                R.string.gate_access_denied
            }
            Toast.makeText(activity, msgRes, Toast.LENGTH_SHORT).show()
        }
    }
}
