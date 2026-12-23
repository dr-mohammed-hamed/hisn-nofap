package com.drmohammed.antiporn.provisioning.service

internal data class PortPromptSnapshot(
    val pairingPort: Int,
    val connectPort: Int,
    val shouldPrompt: Boolean,
    val unsubmittedPortCaptureCount: Int = 0,
    val clearedStickyOutcome: Boolean = false
)

internal data class ServiceLostSnapshot(
    val pairingPort: Int,
    val connectPort: Int,
    val shouldCancelPrompt: Boolean,
    val shouldBroadcast: Boolean
)

internal data class ClearStickySnapshot(
    val cleared: Boolean,
    val shouldRefreshPrompt: Boolean,
    val pairingPort: Int,
    val connectPort: Int
)

/**
 * Thread-safe state holder for mDNS pairing/connect port discovery, heads-up prompt
 * deduplication, active promotion guards, and sticky outcome lifecycle.
 */
internal class AdbPairingPromptState {

    private val lock = Any()

    @Volatile
    var capturedPairingPort: Int = 0
        private set

    @Volatile
    var capturedConnectPort: Int = 0
        private set

    @Volatile
    var lastPromptedPairingPort: Int = 0
        private set

    @Volatile
    var isPromoting: Boolean = false
        private set

    @Volatile
    var isShowingStickyOutcome: Boolean = false
        private set

    @Volatile
    var stickyOutcomePairingPort: Int? = null
        private set

    private var unsubmittedPortCaptureCount: Int = 0

    fun currentPorts(): Pair<Int, Int> = synchronized(lock) {
        capturedPairingPort to capturedConnectPort
    }

    fun currentUnsubmittedCaptureCount(): Int = synchronized(lock) {
        unsubmittedPortCaptureCount
    }

    fun currentPortSnapshot(isExternalPromotionActive: Boolean = false): PortPromptSnapshot = synchronized(lock) {
        buildPortPromptSnapshotLocked(isExternalPromotionActive)
    }

    fun onPairingPortDiscovered(port: Int, isExternalPromotionActive: Boolean = false): PortPromptSnapshot = synchronized(lock) {
        if (port <= 0) {
            return@synchronized PortPromptSnapshot(
                pairingPort = capturedPairingPort,
                connectPort = capturedConnectPort,
                shouldPrompt = false,
                unsubmittedPortCaptureCount = unsubmittedPortCaptureCount
            )
        }
        capturedPairingPort = port
        // A different ephemeral pairing port means the user opened a fresh pairing dialog,
        // so an earlier failure/blocking-users sticky notice must no longer suppress prompts.
        val clearedSticky = if (isShowingStickyOutcome && port != stickyOutcomePairingPort) {
            isShowingStickyOutcome = false
            stickyOutcomePairingPort = null
            true
        } else {
            false
        }
        buildPortPromptSnapshotLocked(isExternalPromotionActive, clearedStickyOutcome = clearedSticky)
    }

    fun onConnectPortDiscovered(port: Int, isExternalPromotionActive: Boolean = false): PortPromptSnapshot = synchronized(lock) {
        if (port <= 0) {
            return@synchronized PortPromptSnapshot(
                pairingPort = capturedPairingPort,
                connectPort = capturedConnectPort,
                shouldPrompt = false,
                unsubmittedPortCaptureCount = unsubmittedPortCaptureCount
            )
        }
        capturedConnectPort = port
        buildPortPromptSnapshotLocked(isExternalPromotionActive)
    }

    fun refreshPromptPorts(isExternalPromotionActive: Boolean): Pair<Int, Int>? = synchronized(lock) {
        if (capturedPairingPort > 0 && !isPromoting && !isShowingStickyOutcome && !isExternalPromotionActive) {
            capturedPairingPort to capturedConnectPort
        } else {
            null
        }
    }

    fun onPairingServiceLost(isExternalPromotionActive: Boolean = false): ServiceLostSnapshot = synchronized(lock) {
        // N05: Always clear the dead ephemeral pairing port even while a promotion is active
        // so a failed pairing attempt can never leave a stale dead port behind.
        capturedPairingPort = 0
        lastPromptedPairingPort = 0
        if (isPromoting || isExternalPromotionActive) {
            return@synchronized ServiceLostSnapshot(
                pairingPort = 0,
                connectPort = capturedConnectPort,
                shouldCancelPrompt = false,
                shouldBroadcast = true
            )
        }
        ServiceLostSnapshot(
            pairingPort = 0,
            connectPort = capturedConnectPort,
            shouldCancelPrompt = !isShowingStickyOutcome,
            shouldBroadcast = true
        )
    }

    fun onConnectServiceLost(isExternalPromotionActive: Boolean = false): ServiceLostSnapshot = synchronized(lock) {
        capturedConnectPort = 0
        ServiceLostSnapshot(
            pairingPort = capturedPairingPort,
            connectPort = 0,
            shouldCancelPrompt = false,
            shouldBroadcast = true
        )
    }

    fun tryBeginPromotion(isExternalPromotionActive: Boolean = false): Boolean = synchronized(lock) {
        if (isPromoting || isExternalPromotionActive) {
            return@synchronized false
        }
        isPromoting = true
        isShowingStickyOutcome = false
        stickyOutcomePairingPort = null
        unsubmittedPortCaptureCount = 0
        true
    }

    fun markPromotionSuccess() = synchronized(lock) {
        isPromoting = false
        isShowingStickyOutcome = false
        stickyOutcomePairingPort = null
        unsubmittedPortCaptureCount = 0
    }

    fun markStickyOutcome(pairingPort: Int?) = synchronized(lock) {
        isPromoting = false
        isShowingStickyOutcome = true
        stickyOutcomePairingPort = pairingPort?.takeIf { it > 0 } ?: capturedPairingPort.takeIf { it > 0 }
    }

    fun markRecoverableFailure() = synchronized(lock) {
        isPromoting = false
        isShowingStickyOutcome = false
        stickyOutcomePairingPort = null
    }

    fun cancelPromotionWithoutStickyOutcome() = synchronized(lock) {
        isPromoting = false
    }

    fun clearStickyOutcome(
        isExternalPromotionActive: Boolean = false,
        refreshPrompt: Boolean = true
    ): ClearStickySnapshot = synchronized(lock) {
        // N20: Always clear sticky flags synchronously so a concurrent promotion lock acquisition
        // cannot strand stale sticky state; only skip cancelling/re-prompting while active.
        isShowingStickyOutcome = false
        stickyOutcomePairingPort = null
        if (isPromoting || isExternalPromotionActive) {
            lastPromptedPairingPort = 0
            return@synchronized ClearStickySnapshot(
                cleared = false,
                shouldRefreshPrompt = false,
                pairingPort = capturedPairingPort,
                connectPort = capturedConnectPort
            )
        }
        val shouldRefresh = refreshPrompt && capturedPairingPort > 0
        lastPromptedPairingPort = if (shouldRefresh) capturedPairingPort else 0
        ClearStickySnapshot(
            cleared = true,
            shouldRefreshPrompt = shouldRefresh,
            pairingPort = capturedPairingPort,
            connectPort = capturedConnectPort
        )
    }

    fun resetUnsubmittedCaptureCount() = synchronized(lock) {
        unsubmittedPortCaptureCount = 0
    }

    fun clearLastPromptedPairingPort(pairingPort: Int) = synchronized(lock) {
        if (pairingPort <= 0 || lastPromptedPairingPort == pairingPort) {
            lastPromptedPairingPort = 0
        }
    }

    fun reset() = synchronized(lock) {
        capturedPairingPort = 0
        capturedConnectPort = 0
        lastPromptedPairingPort = 0
        isPromoting = false
        isShowingStickyOutcome = false
        stickyOutcomePairingPort = null
        unsubmittedPortCaptureCount = 0
    }

    private fun buildPortPromptSnapshotLocked(
        isExternalPromotionActive: Boolean = false,
        clearedStickyOutcome: Boolean = false
    ): PortPromptSnapshot {
        val shouldPrompt = capturedPairingPort > 0 &&
            capturedPairingPort != lastPromptedPairingPort &&
            !isPromoting &&
            !isExternalPromotionActive &&
            !isShowingStickyOutcome
        if (shouldPrompt) {
            lastPromptedPairingPort = capturedPairingPort
            unsubmittedPortCaptureCount++
        }
        return PortPromptSnapshot(
            pairingPort = capturedPairingPort,
            connectPort = capturedConnectPort,
            shouldPrompt = shouldPrompt,
            unsubmittedPortCaptureCount = unsubmittedPortCaptureCount,
            clearedStickyOutcome = clearedStickyOutcome
        )
    }
}
