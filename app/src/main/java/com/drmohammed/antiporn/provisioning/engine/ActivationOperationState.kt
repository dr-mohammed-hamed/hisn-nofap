package com.drmohammed.antiporn.provisioning.engine

/**
 * Identifies the component that initiated and owns the active Wireless ADB operation.
 */
enum class ActivationOperationOwner {
    NONE,
    WIZARD_UI,
    SILENT_UPGRADE_UI,
    NOTIFICATION_SERVICE,
    FREEZE_RECOVERY,
    UNKNOWN
}

/**
 * Classifies the high-level activation or recovery operation executed under the single process lock.
 */
enum class ActivationOperationKind {
    NONE,
    PAIR_AND_PROMOTE,
    PROMOTE_EXISTING_KEY,
    REMOVE_USERS_AND_PROMOTE,
    PAIR_AND_SILENT_UPGRADE,
    SILENT_UPGRADE_EXISTING_KEY,
    HEAL_STRANDED_PACKAGES
}

/**
 * Lifecycle stages of a Wireless ADB operation.
 *
 * Stages up to [CONNECTING] are safely cancellable from a foreground owner.
 * Once [MUTATING_SYSTEM] is entered atomically, cancellation is no longer offered so
 * post-promotion verification and freeze/setup recovery can finish safely.
 */
enum class ActivationOperationStage {
    IDLE,
    PREPARING,
    PAIRING,
    CONNECT_DISCOVERY,
    CONNECTING,
    MUTATING_SYSTEM,
    VERIFYING,
    RECOVERING,
    COMPLETED,
    CANCELLED,
    FAILED;

    fun isActive(): Boolean = when (this) {
        PREPARING,
        PAIRING,
        CONNECT_DISCOVERY,
        CONNECTING,
        MUTATING_SYSTEM,
        VERIFYING,
        RECOVERING -> true
        IDLE,
        COMPLETED,
        CANCELLED,
        FAILED -> false
    }

    fun isCancellableStage(): Boolean = when (this) {
        PREPARING,
        PAIRING,
        CONNECT_DISCOVERY,
        CONNECTING -> true
        IDLE,
        MUTATING_SYSTEM,
        VERIFYING,
        RECOVERING,
        COMPLETED,
        CANCELLED,
        FAILED -> false
    }

    fun isSystemMutationOrBeyond(): Boolean = when (this) {
        MUTATING_SYSTEM,
        VERIFYING,
        RECOVERING -> true
        IDLE,
        PREPARING,
        PAIRING,
        CONNECT_DISCOVERY,
        CONNECTING,
        COMPLETED,
        CANCELLED,
        FAILED -> false
    }
}

/**
 * Non-sensitive reason explaining why an action cannot proceed immediately.
 */
enum class ActivationBlockReason {
    NONE,
    OPERATION_BUSY,
    CRITICAL_FREEZE_RECOVERY,
    DISCOVERY_DENIED,
    DISCOVERY_UNAVAILABLE,
    ACK_REQUIRED,
    NOT_PAIRED,
    WRONG_PAIRING_CODE,
    KEY_STORAGE_FAILED,
    CONNECT_PORT_REQUIRED
}

/**
 * Unified next-step decision derived from [PromotionFailureReason] across both UIs and notifications.
 * Eliminates fragile localized-string comparisons when routing failures and lock rejections.
 */
enum class ActivationNextStep {
    WAIT_ACTIVE_OPERATION,
    RETRY_PAIRING_SAME_PORT,
    REQUIRE_NEW_PAIRING,
    ENTER_CONNECT_PORT,
    REQUIRE_DANGER_ACK,
    COMPLETE_FREEZE_RECOVERY,
    SHOW_GENERIC_FAILURE
}

/**
 * Distinguishes an explicit user-approved cancellation from an unintentional scope interruption
 * (such as screen/service teardown) so recovery markers are only cleared on explicit cancel.
 */
enum class ActivationCancellationKind {
    NONE,
    EXPLICIT_USER_CANCEL,
    SCOPE_INTERRUPTED
}

/**
 * Result of requesting cancellation of the active Wireless ADB operation.
 */
sealed class CancelRequestResult {
    data object NoActiveOperation : CancelRequestResult()
    data class StaleOperationId(val activeOperationId: Long) : CancelRequestResult()
    data class PastCancellationPoint(val activeOperationId: Long, val stage: ActivationOperationStage) : CancelRequestResult()
    data class Cancelled(val operationId: Long) : CancelRequestResult()
}

/**
 * Single read-only source of truth for Wireless ADB operation state across both UIs and
 * the pairing notification service.
 *
 * Strictly non-sensitive: NEVER contains pairing codes, private keys, certificates, IP addresses,
 * port numbers, or account identifiers.
 */
data class ActivationOperationState(
    val operationId: Long = 0L,
    val flowMode: WirelessAdbFlowMode? = null,
    val owner: ActivationOperationOwner = ActivationOperationOwner.NONE,
    val kind: ActivationOperationKind = ActivationOperationKind.NONE,
    val stage: ActivationOperationStage = ActivationOperationStage.IDLE,
    val pairingDiscoveryStopReason: DiscoveryStopReason = DiscoveryStopReason.NONE,
    val connectDiscoveryStopReason: DiscoveryStopReason = DiscoveryStopReason.NONE,
    val blockReason: ActivationBlockReason = ActivationBlockReason.NONE,
    val isCancellable: Boolean = false,
    val cancellationRequested: Boolean = false,
    val lastOutcomeReason: PromotionFailureReason? = null,
    val lastDiscoveryResolutionReason: ConnectDiscoveryResolutionReason? = null
) {
    val isActive: Boolean
        get() = stage.isActive()
}

/**
 * Single unified failure-to-next-step router shared by `ProvisioningWizardViewModel`,
 * `SilentActivationUpgradeViewModel`, `AdbPairingOutcomeDispatcher`, and `DeviceOwnerPromoter`.
 */
object ActivationFailureRouter {

    fun isBusyFailure(result: PromotionResult): Boolean =
        result is PromotionResult.Failure && result.reason == PromotionFailureReason.BUSY

    fun shouldPreserveConnectRecovery(reason: PromotionFailureReason): Boolean =
        reason == PromotionFailureReason.CONNECT_PORT_TIMEOUT ||
            reason == PromotionFailureReason.ACK_REQUIRED ||
            reason == PromotionFailureReason.BUSY

    fun resolveNextStep(
        reason: PromotionFailureReason,
        hasPendingFreezeRecovery: Boolean = false
    ): ActivationNextStep {
        if (reason == PromotionFailureReason.BUSY) {
            return ActivationNextStep.WAIT_ACTIVE_OPERATION
        }
        if (hasPendingFreezeRecovery) {
            return ActivationNextStep.COMPLETE_FREEZE_RECOVERY
        }
        return when (reason) {
            PromotionFailureReason.BUSY -> ActivationNextStep.WAIT_ACTIVE_OPERATION
            PromotionFailureReason.WRONG_PAIRING_CODE -> ActivationNextStep.RETRY_PAIRING_SAME_PORT
            PromotionFailureReason.NOT_PAIRED,
            PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED -> ActivationNextStep.REQUIRE_NEW_PAIRING
            PromotionFailureReason.CONNECT_PORT_TIMEOUT -> ActivationNextStep.ENTER_CONNECT_PORT
            PromotionFailureReason.ACK_REQUIRED -> ActivationNextStep.REQUIRE_DANGER_ACK
            PromotionFailureReason.OTHER -> ActivationNextStep.SHOW_GENERIC_FAILURE
        }
    }

    fun toBlockReason(
        reason: PromotionFailureReason,
        discoveryResolutionReason: ConnectDiscoveryResolutionReason? = null
    ): ActivationBlockReason = when (reason) {
        PromotionFailureReason.BUSY -> ActivationBlockReason.OPERATION_BUSY
        PromotionFailureReason.ACK_REQUIRED -> ActivationBlockReason.ACK_REQUIRED
        PromotionFailureReason.NOT_PAIRED -> ActivationBlockReason.NOT_PAIRED
        PromotionFailureReason.WRONG_PAIRING_CODE -> ActivationBlockReason.WRONG_PAIRING_CODE
        PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED -> ActivationBlockReason.KEY_STORAGE_FAILED
        PromotionFailureReason.CONNECT_PORT_TIMEOUT -> when (discoveryResolutionReason) {
            ConnectDiscoveryResolutionReason.PERMISSION_DENIED -> ActivationBlockReason.DISCOVERY_DENIED
            ConnectDiscoveryResolutionReason.INVALID_CONFIGURATION,
            ConnectDiscoveryResolutionReason.DISCOVERY_UNAVAILABLE -> ActivationBlockReason.DISCOVERY_UNAVAILABLE
            else -> ActivationBlockReason.CONNECT_PORT_REQUIRED
        }
        PromotionFailureReason.OTHER -> ActivationBlockReason.NONE
    }
}
