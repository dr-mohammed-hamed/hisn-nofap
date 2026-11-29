package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.util.AccessibilityInputHelper
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.engine.FortressActivationCoordinator
import com.drmohammed.antiporn.fortress.engine.FortressActivationResult
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Executes the configured Word Shield reaction when a blocked word is detected.
 *
 * Privacy invariants:
 * - Never receives, stores, logs, or transmits the typed text or matched word.
 * - Never triggers guardian alerts.
 * - Never freezes `com.drmohammed.antiporn` or immune system/launcher/IME packages.
 */
object WordShieldReactionExecutor {

    private const val TAG = "AntiPorn_WordShieldExec"
    internal const val FALLBACK_FREEZE_MINUTES = 5

    private val executorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @VisibleForTesting
    @Volatile
    internal var clearInputOverride: ((AccessibilityService, AccessibilityEvent?) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var globalHomeActionOverride: ((AccessibilityService) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var freezeLeaseAcquirerOverride: ((Context, String, String, Int) -> FreezeLeaseStore.FreezeLease?)? = null

    @VisibleForTesting
    @Volatile
    internal var freezeNotificationOverride: ((Context, String, Int) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var fortressActivatorOverride: (suspend (Context, String, DevicePolicyBundle) -> FortressActivationResult)? = null

    @VisibleForTesting
    @Volatile
    internal var blackBoxRecorderOverride: ((Context, String, Boolean, String?) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var ioDispatcherOverride: CoroutineDispatcher? = null

    /**
     * Executes the reaction specified in [config] for [packageName].
     * Returns the launched async [Job] when [WordShieldReaction.APPLY_FORTRESS] runs, or `null`
     * for synchronous reactions.
     */
    fun executeReaction(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        packageName: String,
        config: WordShieldConfig,
        policy: DevicePolicyBundle
    ): Job? {
        val appContext = service.applicationContext ?: service
        if (packageName.isBlank() || packageName == appContext.packageName) {
            return null
        }

        val appName = resolveAppName(appContext, packageName)

        return when (config.reaction) {
            WordShieldReaction.ERASE_ONLY -> {
                clearInput(service, event)
                recordEvent(appContext, "REACTION_ERASE_ONLY", true, "pkg=$packageName")
                null
            }

            WordShieldReaction.EXIT_ONLY -> {
                clearInput(service, event)
                goHome(service)
                recordEvent(appContext, "REACTION_EXIT_ONLY", true, "pkg=$packageName")
                null
            }

            WordShieldReaction.EXIT_AND_FREEZE -> {
                clearInput(service, event)
                goHome(service)
                val duration = config.freezeDurationMinutes.coerceIn(
                    WordShieldConfig.MIN_FREEZE_MINUTES,
                    WordShieldConfig.MAX_FREEZE_MINUTES
                )
                val lease = acquireFreeze(appContext, packageName, appName, duration)
                if (lease != null) {
                    postFreezeNotification(appContext, appName, duration)
                }
                recordEvent(
                    appContext,
                    "REACTION_EXIT_AND_FREEZE",
                    true,
                    "pkg=$packageName, mins=$duration, frozen=${lease != null}"
                )
                null
            }

            WordShieldReaction.APPLY_FORTRESS -> {
                clearInput(service, event)
                goHome(service)
                val targetId = config.targetFortressId?.takeIf { it.isNotBlank() }
                    ?: FortressProfile.EMERGENCY_FORTRESS_ID
                val dispatcher = ioDispatcherOverride ?: Dispatchers.IO
                executorScope.launch(dispatcher) {
                    executeApplyFortress(appContext, packageName, appName, targetId, policy)
                }
            }
        }
    }

    private suspend fun executeApplyFortress(
        appContext: Context,
        packageName: String,
        appName: String,
        targetId: String,
        policy: DevicePolicyBundle
    ) {
        try {
            if (ProtectionTransitionGuard.isTeardownInProgress) return
            val activator = fortressActivatorOverride
            val result = if (activator != null) {
                activator(appContext, targetId, policy)
            } else {
                FortressActivationCoordinator.activateOrEscalateFortress(appContext, targetId, policy)
            }
            when (result) {
                is FortressActivationResult.Started -> {
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATED",
                        true,
                        "pkg=$packageName, fortress=${result.profile.id}"
                    )
                }

                is FortressActivationResult.Escalated -> {
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATED",
                        true,
                        "pkg=$packageName, escalatedTo=${result.profile.id}"
                    )
                }

                FortressActivationResult.TargetNotFound -> {
                    Timber.tag(TAG).w("Target fortress missing for Word Shield; falling back to 5m freeze (pkg=%s)", packageName)
                    val lease = acquireFreeze(appContext, packageName, appName, FALLBACK_FREEZE_MINUTES)
                    if (lease != null) {
                        postFreezeNotification(appContext, appName, FALLBACK_FREEZE_MINUTES)
                    }
                    recordEvent(
                        appContext,
                        "FORTRESS_NOT_FOUND_FALLBACK_FREEZE",
                        true,
                        "pkg=$packageName, frozen=${lease != null}"
                    )
                }

                is FortressActivationResult.AlreadyActiveOrStricter -> {
                    val lease = acquireFreeze(appContext, packageName, appName, FALLBACK_FREEZE_MINUTES)
                    if (lease != null) {
                        postFreezeNotification(appContext, appName, FALLBACK_FREEZE_MINUTES)
                    }
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVE_FALLBACK_FREEZE",
                        true,
                        "pkg=$packageName, active=${result.activeSession.fortressId}, frozen=${lease != null}"
                    )
                }

                FortressActivationResult.DeviceOwnerRequired,
                FortressActivationResult.Failed -> {
                    Timber.tag(TAG).w("Fortress activation failed (%s) for pkg=%s", result::class.simpleName, packageName)
                    recordEvent(
                        appContext,
                        "FORTRESS_ACTIVATION_FAILED",
                        false,
                        "pkg=$packageName, reason=${result::class.simpleName}"
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Unexpected error in APPLY_FORTRESS reaction for pkg=%s", packageName)
            recordEvent(appContext, "FORTRESS_ACTIVATION_ERROR", false, "pkg=$packageName")
        }
    }

    private fun clearInput(service: AccessibilityService, event: AccessibilityEvent?): Boolean {
        clearInputOverride?.let { return it(service, event) }
        return AccessibilityInputHelper.clearFocusedInputOrHideKeyboard(service, event)
    }

    private fun goHome(service: AccessibilityService): Boolean {
        globalHomeActionOverride?.let { return it(service) }
        return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    private fun acquireFreeze(
        appContext: Context,
        packageName: String,
        appName: String,
        durationMinutes: Int
    ): FreezeLeaseStore.FreezeLease? {
        freezeLeaseAcquirerOverride?.let { return it(appContext, packageName, appName, durationMinutes) }
        return AppFreezeLeaseManager.acquireFreezeLease(
            context = appContext,
            ownerShieldId = FreezeLeaseStore.SHIELD_WORD_SHIELD,
            packageName = packageName,
            appName = appName,
            durationMinutes = durationMinutes
        )
    }

    private fun postFreezeNotification(appContext: Context, appName: String, durationMinutes: Int) {
        freezeNotificationOverride?.let {
            it(appContext, appName, durationMinutes)
            return
        }
        WordShieldNotificationHelper.postFreezeStartedNotification(appContext, appName, durationMinutes)
    }

    private fun recordEvent(context: Context, action: String, isSuccess: Boolean, details: String?) {
        blackBoxRecorderOverride?.let {
            it(context, action, isSuccess, details)
            return
        }
        BlackBoxRecorder.recordWordShield(context, action, isSuccess = isSuccess, details = details)
    }

    private fun resolveAppName(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            packageName
        }
    }

    @VisibleForTesting
    internal fun resetOverridesForTesting() {
        clearInputOverride = null
        globalHomeActionOverride = null
        freezeLeaseAcquirerOverride = null
        freezeNotificationOverride = null
        fortressActivatorOverride = null
        blackBoxRecorderOverride = null
        ioDispatcherOverride = null
    }
}
