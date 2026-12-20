package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.SystemAppsHealingManager
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Handles timeout recovery and local post-activation finalization for [DeviceOwnerPromoter].
 * Fails closed when the freeze recovery ledger cannot be read or still tracks disabled packages.
 */
internal object DeviceOwnerTimeoutRecovery {

    private const val TAG = "AntiPorn_Promoter"

    private fun localizedString(context: Context, resId: Int, vararg args: Any): String? = runCatching {
        if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    suspend fun resolve(
        appContext: Context,
        te: TimeoutCancellationException,
        totalDurationMs: Long,
        timeoutMs: Long,
        allowDoTimeoutSuccessRecovery: Boolean,
        setupStateRepair: (Context) -> Unit = { SetupStateRecoveryGuard.repairIfStuck(it) },
        isDeviceOwnerChecker: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        pendingLedgerProvider: (Context) -> FreezeRecoveryLedger? = { ProvisioningFreezeRecoveryStore.getPendingLedgerOrThrow(it) },
        finalizeLocalActivation: (suspend (Context) -> Unit)? = null
    ): PromotionResult = withContext(NonCancellable) {
        runCatching { setupStateRepair(appContext) }
            .onFailure { Timber.tag(TAG).w(it, "Non-fatal setupStateRepair error after timeout") }

        if (allowDoTimeoutSuccessRecovery && isDeviceOwnerChecker(appContext)) {
            val ledgerResult = runCatching { pendingLedgerProvider(appContext) }
            if (ledgerResult.isFailure) {
                val readErr = ledgerResult.exceptionOrNull()
                val pendingMsg = localizedString(appContext, R.string.provisioning_error_heal_failed)
                    ?: "Device Owner is active, but freeze recovery state could not be verified."
                Timber.tag(TAG).e(readErr, "Failed reading freeze recovery ledger after timeout; failing closed")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "PROMOTION_TIMEOUT_DO_LEDGER_READ_ERROR",
                    isSuccess = false,
                    executionTimeMs = totalDurationMs,
                    error = readErr?.message ?: pendingMsg
                )
                return@withContext PromotionResult.Failure(pendingMsg, te)
            }

            val pendingLedger = ledgerResult.getOrNull()
            if (pendingLedger == null) {
                Timber.tag(TAG).i("Confirmed Device Owner active after timeout with clean freeze ledger; finalizing locally")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "PROMOTION_SUCCESS_AFTER_TIMEOUT",
                    isSuccess = true,
                    executionTimeMs = totalDurationMs,
                    details = "Recovered confirmed Device Owner after timeout"
                )
                try {
                    if (finalizeLocalActivation != null) {
                        finalizeLocalActivation(appContext)
                    } else {
                        defaultFinalizeLocalActivation(appContext)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Non-fatal local finalization error after timeout recovery")
                }
                return@withContext PromotionResult.Success
            } else {
                val pendingMsg = localizedString(appContext, R.string.provisioning_error_heal_failed)
                    ?: "Device Owner is active, but frozen apps still need healing before activation can complete."
                Timber.tag(TAG).w("Device Owner active after timeout but freeze ledger is still pending (${pendingLedger.packages.size} packages)")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "PROMOTION_TIMEOUT_DO_WITH_PENDING_FREEZE",
                    isSuccess = false,
                    executionTimeMs = totalDurationMs,
                    details = "pendingPackages=${pendingLedger.packages.size}",
                    error = pendingMsg
                )
                return@withContext PromotionResult.Failure(pendingMsg, te)
            }
        }

        val timeoutSeconds = (timeoutMs / 1000L).toInt()
        val errorMsg = localizedString(appContext, R.string.provisioning_error_timeout_seconds, timeoutSeconds)
            ?: "Promotion timed out after $timeoutSeconds seconds"
        Timber.tag(TAG).e(te, "%s", errorMsg)
        BlackBoxRecorder.recordPairing(appContext, "PROMOTION_TIMEOUT", isSuccess = false, executionTimeMs = totalDurationMs, error = errorMsg)
        PromotionResult.Failure(errorMsg, te)
    }

    internal suspend fun defaultFinalizeLocalActivation(ctx: Context) {
        try {
            ProvisioningAckStore.clearAck(ctx)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-fatal clearAck error after timeout recovery")
        }
        try {
            DeviceOwnerPromoter.deleteAdbPairingKey(ctx, forceEvenIfPendingLedger = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-fatal deleteAdbPairingKey error after timeout recovery")
        }
        try {
            ProtectionEngine.applyAllSync(ctx)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-fatal applyAllSync error after timeout recovery")
        }
        try {
            ApprovalRepository.getInstance(ctx).recordDeviceOwnerEnabledTimestamp()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-fatal recordDeviceOwnerEnabledTimestamp error after timeout recovery")
        }
        try {
            PolicyRepository.getInstance(ctx).startFirestoreSync()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-fatal startFirestoreSync error after timeout recovery")
        }
        try {
            ApprovalRepository.getInstance(ctx).syncZeroTrustBaselineAndReconcileAsync()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-fatal syncZeroTrustBaselineAndReconcileAsync error after timeout recovery")
        }
        try {
            SystemAppsHealingManager.healPreInstalledStoresSafely(ctx, force = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-fatal healPreInstalledStoresSafely error after timeout recovery")
        }
    }

    internal fun recordPromotionOutcome(
        appContext: Context,
        result: PromotionResult,
        durationMs: Long,
        afterCleanup: Boolean,
        pairingLogger: (action: String, isSuccess: Boolean, executionTimeMs: Long, details: String?, error: String?) -> Unit = { action, isSuccess, execMs, details, error ->
            BlackBoxRecorder.recordPairing(appContext, action, isSuccess = isSuccess, executionTimeMs = execMs, details = details, error = error)
        }
    ) {
        when (result) {
            is PromotionResult.Success -> {
                ProvisioningAckStore.clearAck(appContext)
                DeviceOwnerPromoter.deleteAdbPairingKey(appContext, forceEvenIfPendingLedger = false)
                pairingLogger(if (afterCleanup) "PROMOTION_SUCCESS_AFTER_USER_CLEANUP" else "PROMOTION_SUCCESS", true, durationMs, null, null)
            }
            is PromotionResult.PartialSuccess -> {
                ProvisioningAckStore.clearAck(appContext)
                if (!result.missingWriteSecureSettings && !result.missingUsageStats) {
                    DeviceOwnerPromoter.deleteAdbPairingKey(appContext, forceEvenIfPendingLedger = false)
                }
                pairingLogger(
                    if (afterCleanup) "PROMOTION_PARTIAL_SUCCESS_AFTER_USER_CLEANUP" else "PROMOTION_PARTIAL_SUCCESS",
                    true,
                    durationMs,
                    "missingWss=${result.missingWriteSecureSettings}, missingUsage=${result.missingUsageStats}, dnsFailed=${result.privateDnsFailed}, adbWifiOn=${result.adbWifiStillEnabled}",
                    result.message
                )
            }
            is PromotionResult.SecondaryUsersBlocking -> pairingLogger(
                "PROMOTION_PAUSED_SECONDARY_USERS", false, durationMs,
                "count=${result.users.size}, ids=${result.users.joinToString(",") { it.userId.toString() }}", null
            )
            is PromotionResult.OemPermissionRequired -> pairingLogger(
                "PROMOTION_OEM_PERMISSION_REQUIRED", false, durationMs,
                "oemType=${result.oemType.name}", result.message
            )
            is PromotionResult.AccountsBlocking -> pairingLogger(
                "PROMOTION_PAUSED_ACCOUNTS_BLOCKING", false, durationMs,
                "count=${result.accountTypes.size}, typesCount=${result.accountTypes.size}", null
            )
            is PromotionResult.Failure -> pairingLogger(
                if (afterCleanup) "PROMOTION_FAILURE_AFTER_USER_CLEANUP" else "PROMOTION_FAILURE",
                false, durationMs, null, result.message
            )
        }
    }

    internal fun recordSilentUpgradeOutcome(appContext: Context, result: PromotionResult, durationMs: Long) {
        when (result) {
            is PromotionResult.Success -> {
                DeviceOwnerPromoter.deleteAdbPairingKey(appContext, forceEvenIfPendingLedger = false)
                BlackBoxRecorder.recordPairing(
                    appContext, "SILENT_UPGRADE_ADB_SUCCESS", isSuccess = true, executionTimeMs = durationMs
                )
            }
            is PromotionResult.PartialSuccess -> {
                BlackBoxRecorder.recordPairing(
                    appContext, "SILENT_UPGRADE_ADB_PARTIAL", isSuccess = true, executionTimeMs = durationMs, error = result.message
                )
            }
            is PromotionResult.OemPermissionRequired -> BlackBoxRecorder.recordPairing(
                appContext, "SILENT_UPGRADE_OEM_PERMISSION_REQUIRED", isSuccess = false, executionTimeMs = durationMs,
                details = "oemType=${result.oemType.name}", error = result.message
            )
            is PromotionResult.Failure -> BlackBoxRecorder.recordPairing(
                appContext, "SILENT_UPGRADE_ADB_FAILURE", isSuccess = false, executionTimeMs = durationMs, error = result.message
            )
            is PromotionResult.SecondaryUsersBlocking,
            is PromotionResult.AccountsBlocking -> BlackBoxRecorder.recordPairing(
                appContext, "SILENT_UPGRADE_UNEXPECTED_RESULT", isSuccess = false, executionTimeMs = durationMs
            )
        }
    }
}
