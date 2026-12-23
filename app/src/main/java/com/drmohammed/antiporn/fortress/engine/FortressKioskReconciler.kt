package com.drmohammed.antiporn.fortress.engine

import android.content.Context
import com.drmohammed.antiporn.core.kiosk.HisnKioskController
import com.drmohammed.antiporn.core.kiosk.KioskConfig
import com.drmohammed.antiporn.core.kiosk.KioskLockTaskGateway
import com.drmohammed.antiporn.data.repository.PolicyRepository
import timber.log.Timber

/**
 * Reconciles Fortress-owned Kiosk (LockTask) state after boot, OTA update,
 * trusted-time drift correction, or periodic watchdog audits.
 */
object FortressKioskReconciler {

    private const val TAG = "AntiPorn_FortressKiosk"

    fun reconcile(context: Context, relaunchHost: Boolean) {
        val appContext = context.applicationContext ?: context
        try {
            val session = FortressSessionController.getActiveSession(appContext)
            if (session == null || session.remainingMs <= 0L) {
                HisnKioskController.exitKiosk(
                    context = appContext,
                    reason = "fortress_inactive_reconcile",
                    ownerTagFilter = KioskConfig.OWNER_FORTRESS,
                    clearIfOrphaned = true
                )
                return
            }

            if (!session.isKioskModeEnabled) {
                HisnKioskController.exitKiosk(
                    context = appContext,
                    reason = "fortress_non_kiosk_reconcile",
                    ownerTagFilter = KioskConfig.OWNER_FORTRESS,
                    clearIfOrphaned = true
                )
                return
            }

            val existing = HisnKioskController.getActiveConfig(appContext)
            val profile = runCatching {
                PolicyRepository.getInstance(appContext)
                    .getCurrentPolicy()
                    .fortressesConfig
                    .findById(session.fortressId)
                    ?.normalized()
            }.onFailure { error ->
                Timber.tag(TAG).w(error, "Failed reading policy profile during Kiosk reconcile")
            }.getOrNull()

            val allowedPackages = profile?.allowedPackages
                ?: existing?.takeIf {
                    it.ownerTag == KioskConfig.OWNER_FORTRESS && it.sessionId == session.fortressId
                }?.allowedPackages
                ?: emptySet()

            val desiredConfig = KioskConfig(
                ownerTag = KioskConfig.OWNER_FORTRESS,
                sessionId = session.fortressId,
                title = session.resolveDisplayName(appContext),
                allowedPackages = allowedPackages,
                allowEmergencyDialer = true,
                canEarlyExit = !session.isStrictNoEarlyUnlock,
                endElapsedMs = session.endElapsedMs,
                endWallMs = session.endWallMs
            )

            if (relaunchHost || existing == null || existing.ownerTag != KioskConfig.OWNER_FORTRESS ||
                existing.sessionId != session.fortressId
            ) {
                val entered = HisnKioskController.enterKiosk(appContext, desiredConfig)
                if (!entered) {
                    Timber.tag(TAG).w("Kiosk reconcile could not launch host for %s", session.fortressId)
                }
            } else {
                HisnKioskController.updateActiveTiming(
                    context = appContext,
                    ownerTag = KioskConfig.OWNER_FORTRESS,
                    sessionId = session.fortressId,
                    endElapsedMs = session.endElapsedMs,
                    endWallMs = session.endWallMs
                )
                KioskLockTaskGateway.applyLockTaskPolicy(appContext, desiredConfig)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "FortressKioskReconciler failed")
        }
    }
}
