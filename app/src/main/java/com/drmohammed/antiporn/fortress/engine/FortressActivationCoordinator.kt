package com.drmohammed.antiporn.fortress.engine

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.kiosk.HisnKioskController
import com.drmohammed.antiporn.core.kiosk.KioskConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Result of [FortressActivationCoordinator.activateOrEscalateFortress].
 */
sealed class FortressActivationResult {
    data class Started(val profile: FortressProfile, val endElapsedMs: Long) : FortressActivationResult()
    data class Escalated(val profile: FortressProfile, val endElapsedMs: Long) : FortressActivationResult()
    data class AlreadyActiveOrStricter(val activeSession: ActiveFortressSession) : FortressActivationResult()
    object TargetNotFound : FortressActivationResult()
    object DeviceOwnerRequired : FortressActivationResult()
    object Failed : FortressActivationResult()
}

/**
 * Shared coordinator serializing all Fortress start, extend, and escalation mutations
 * under [fortressMutationMutex] and keeping Curfew alarms/enforcement in sync.
 */
object FortressActivationCoordinator {

    val fortressMutationMutex = Mutex()

    @VisibleForTesting
    @Volatile
    internal var isDeviceOwnerOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var afterMutationSyncOverride: ((Context) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var isCurfewActiveOverride: ((Context) -> Boolean)? = null

    private fun checkDeviceOwner(context: Context): Boolean =
        isDeviceOwnerOverride?.invoke(context) ?: ProtectionEngine.isDeviceOwner(context)

    private fun checkCurfewActive(context: Context): Boolean =
        isCurfewActiveOverride?.invoke(context) ?: CurfewEnforcer.isEffectiveCurfewActive(context)

    private fun syncAfterMutation(context: Context) {
        afterMutationSyncOverride?.let {
            it(context)
            return
        }
        CurfewScheduler.scheduleFortressEndAlarm(context, FortressSessionController.getEndWall(context))
        CurfewScheduler.scheduleNextAlarms(context)
        CurfewEnforcer.syncBlockState(context)
    }

    /**
     * Starts [profile] if Device Owner is active, Night Curfew is not active, and no other Fortress is running.
     */
    suspend fun startFortress(context: Context, profile: FortressProfile): Boolean {
        val appContext = context.applicationContext ?: context
        return fortressMutationMutex.withLock {
            if (!checkDeviceOwner(appContext) ||
                checkCurfewActive(appContext) ||
                FortressSessionController.isFortressActive(appContext)
            ) {
                return@withLock false
            }
            val endElapsed = FortressSessionController.startFortress(appContext, profile)
            if (endElapsed <= 0L) {
                return@withLock false
            }
            syncAfterMutation(appContext)
            reconcileKioskForActiveSession(appContext, profile)
            true
        }
    }

    /**
     * Extends the currently active Fortress session by its own configured duration.
     */
    suspend fun extendActiveFortress(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return fortressMutationMutex.withLock {
            if (!checkDeviceOwner(appContext) || !FortressSessionController.isFortressActive(appContext)) {
                return@withLock false
            }
            val endElapsed = FortressSessionController.extendActiveFortress(appContext)
            if (endElapsed <= 0L) {
                return@withLock false
            }
            syncAfterMutation(appContext)
            true
        }
    }

    /**
     * Extends the currently active Night Curfew window under [fortressMutationMutex]
     * to serialize against Fortress activation/escalation.
     */
    suspend fun extendActiveCurfew(
        context: Context,
        minutes: Int = com.drmohammed.antiporn.curfew.CurfewExtensionStore.DEFAULT_EXTEND_MINUTES
    ): Boolean {
        val appContext = context.applicationContext ?: context
        return fortressMutationMutex.withLock {
            if (!checkDeviceOwner(appContext) || FortressSessionController.isFortressActive(appContext)) {
                return@withLock false
            }
            CurfewEnforcer.extendActiveCurfew(appContext, minutes)
        }
    }

    /**
     * Activates [targetFortressId] from [policy], or atomically escalates if an active Fortress
     * is strictly less strict than the target (`isEmergency > isInternetCutEnabled > fewer allowedPackages > longer remainingMs`).
     */
    suspend fun activateOrEscalateFortress(
        context: Context,
        targetFortressId: String,
        policy: DevicePolicyBundle
    ): FortressActivationResult {
        val appContext = context.applicationContext ?: context
        return fortressMutationMutex.withLock {
            if (!checkDeviceOwner(appContext)) {
                return@withLock FortressActivationResult.DeviceOwnerRequired
            }

            val targetProfile = policy.fortressesConfig.findById(targetFortressId)
                ?: return@withLock FortressActivationResult.TargetNotFound

            val activeSession = FortressSessionController.getActiveSession(appContext)
            if (activeSession == null) {
                if (checkCurfewActive(appContext)) {
                    return@withLock FortressActivationResult.Failed
                }
                val endElapsed = FortressSessionController.startFortress(appContext, targetProfile)
                if (endElapsed <= 0L) {
                    return@withLock FortressActivationResult.Failed
                }
                syncAfterMutation(appContext)
                reconcileKioskForActiveSession(appContext, targetProfile)
                return@withLock FortressActivationResult.Started(targetProfile, endElapsed)
            }

            val activeProfile = policy.fortressesConfig.findById(activeSession.fortressId)
            if (isTargetStrictlyStricter(targetProfile, activeSession, activeProfile)) {
                val endElapsed = FortressSessionController.escalateToStricterFortress(appContext, targetProfile)
                if (endElapsed <= 0L) {
                    return@withLock FortressActivationResult.Failed
                }
                syncAfterMutation(appContext)
                reconcileKioskForActiveSession(appContext, targetProfile)
                return@withLock FortressActivationResult.Escalated(targetProfile, endElapsed)
            }

            FortressActivationResult.AlreadyActiveOrStricter(activeSession)
        }
    }

    internal fun isTargetStrictlyStricter(
        target: FortressProfile,
        activeSession: ActiveFortressSession,
        activeProfile: FortressProfile?
    ): Boolean {
        val normTarget = target.normalized()
        val normActive = activeProfile?.normalized()

        if (normTarget.isEmergency != activeSession.isEmergency) {
            return normTarget.isEmergency
        }

        val activeMode = normActive?.appMode ?: FortressAppMode.ALLOW_LIST
        if (normTarget.appMode != activeMode) {
            return normTarget.appMode == FortressAppMode.ALLOW_LIST
        }

        val activeInternetCut = normActive?.isInternetCutEnabled ?: activeSession.isEmergency
        if (normTarget.isInternetCutEnabled != activeInternetCut) {
            return normTarget.isInternetCutEnabled
        }

        if (normTarget.appMode == FortressAppMode.ALLOW_LIST) {
            val activeAllowedCount = normActive?.allowedPackages?.size ?: Int.MAX_VALUE
            if (normTarget.allowedPackages.size != activeAllowedCount) {
                return normTarget.allowedPackages.size < activeAllowedCount
            }
        } else {
            val activeBlocked = normActive?.blockedPackages ?: emptySet()
            if (!normTarget.blockedPackages.containsAll(activeBlocked)) {
                return false
            }
            if (normTarget.blockedPackages.size != activeBlocked.size) {
                return true
            }
        }

        if (normTarget.isKioskModeEnabled != activeSession.isKioskModeEnabled) {
            return normTarget.isKioskModeEnabled
        }

        if (normTarget.isStrictNoEarlyUnlock != activeSession.isStrictNoEarlyUnlock) {
            return normTarget.isStrictNoEarlyUnlock
        }

        val targetDurationMs = normTarget.durationMinutes.toLong() * 60_000L
        return targetDurationMs > activeSession.remainingMs
    }

    private fun reconcileKioskForActiveSession(appContext: Context, profile: FortressProfile): Boolean {
        val normalized = profile.normalized()
        val session = FortressSessionController.getActiveSession(appContext) ?: return false
        if (!session.isKioskModeEnabled) {
            HisnKioskController.exitKiosk(
                context = appContext,
                reason = "fortress_switched_non_kiosk",
                ownerTagFilter = KioskConfig.OWNER_FORTRESS,
                clearIfOrphaned = true
            )
            return true
        }
        val entered = HisnKioskController.enterKiosk(
            context = appContext,
            config = KioskConfig(
                ownerTag = KioskConfig.OWNER_FORTRESS,
                sessionId = session.fortressId,
                title = session.resolveDisplayName(appContext),
                allowedPackages = normalized.allowedPackages,
                allowEmergencyDialer = true,
                canEarlyExit = !session.isStrictNoEarlyUnlock,
                endElapsedMs = session.endElapsedMs,
                endWallMs = session.endWallMs
            )
        )
        if (!entered) {
            timber.log.Timber.tag("AntiPorn_FortressCoord")
                .w("Failed entering Kiosk mode for active Fortress session %s", session.fortressId)
        }
        return entered
    }
}
