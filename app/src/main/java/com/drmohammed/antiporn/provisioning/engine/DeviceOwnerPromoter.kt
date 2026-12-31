package com.drmohammed.antiporn.provisioning.engine

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.AdminReceiver
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import io.github.rhythmcache.adb.FileKeyProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.io.File
import java.net.SocketTimeoutException

/**
 * OEM-specific ADB permission toggle required before Device Owner promotion can proceed.
 */
enum class OemPermissionType {
    XIAOMI_SECURITY_SETTINGS,
    REALME_OPPO_PERMISSION_MONITORING,
    SAMSUNG_AUTO_BLOCKER
}

enum class PromotionFailureReason {
    OTHER,
    BUSY,
    CONNECT_PORT_TIMEOUT,
    ACK_REQUIRED,
    NOT_PAIRED,
    WRONG_PAIRING_CODE,
    PAIRING_KEY_STORAGE_FAILED
}

/**
 * Result sealed class for the Device Owner promotion workflow.
 */
sealed class PromotionResult {
    data object Success : PromotionResult()
    data class PartialSuccess(
        val missingWriteSecureSettings: Boolean = false,
        val missingUsageStats: Boolean = false,
        val privateDnsFailed: Boolean = false,
        val adbWifiStillEnabled: Boolean = false,
        val message: String = ""
    ) : PromotionResult()
    data class SecondaryUsersBlocking(val users: List<BlockingSecondaryUser>) : PromotionResult()
    data class OemPermissionRequired(val oemType: OemPermissionType, val message: String) : PromotionResult()
    data class AccountsBlocking(val accountLabels: List<String>, val accountTypes: List<String>, val message: String) : PromotionResult()
    data class Failure(
        val message: String,
        val cause: Throwable? = null,
        val reason: PromotionFailureReason = PromotionFailureReason.OTHER,
        val discoveryResolutionReason: ConnectDiscoveryResolutionReason? = null,
        val allowKeyInvalidation: Boolean = false
    ) : PromotionResult()
}

/**
 * Outcome of attempting ADB-based recovery for packages left disabled by a previous freeze.
 */
sealed class HealingOutcome {
    data class Healed(val healedCount: Int) : HealingOutcome()
    data object NothingToHeal : HealingOutcome()
    data object NotPaired : HealingOutcome()
    data class Failed(val message: String) : HealingOutcome()
}

/**
 * Coordinates on-device Device Owner promotion via local wireless ADB,
 * handling mutual exclusion, TLS pairing/connection retries, and explicit-consent user cleanup.
 */
object DeviceOwnerPromoter {

    const val ACTION_CONNECT_DISCOVERY_ATTEMPT = "com.drmohammed.antiporn.CONNECT_DISCOVERY_ATTEMPT"
    const val EXTRA_CONNECT_DISCOVERY_ATTEMPT = "connect_discovery_attempt"

    private const val TAG = "AntiPorn_Promoter"
    private const val LOCALHOST = "127.0.0.1"
    private const val ADB_KEY_FILENAME = AdbPairingKeyStore.ADB_KEY_FILENAME
    private const val PAIRING_TIMEOUT_MS = 60_000L
    private const val PAIR_PER_HOST_TIMEOUT_MS = 20_000L
    private const val PROMOTION_TIMEOUT_MS = 65_000L
    private const val PROMOTION_TIMEOUT_API30_MS = 90_000L
    private const val HEAL_TIMEOUT_MS = 25_000L
    private const val HEAL_PROBE_RESERVE_MS = 3_500L
    private const val MIN_CONNECT_CANDIDATE_BUDGET_MS = 2_000L
    internal const val MIN_PROMOTION_CONNECT_RESERVE_MS = 8_000L
    private const val LOOPBACK_CONNECT_TIMEOUT_MS = 2_500L
    private const val MAX_DNS_HOST_LENGTH = 253
    private val DNS_LABEL_REGEX = Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$")
    private val promotionConnected = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pairingSucceededInRun = java.util.concurrent.atomic.AtomicBoolean(false)
    private val keyResumableInRun = java.util.concurrent.atomic.AtomicBoolean(false)
    private val hasPairingContext = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var activeOperationHandle: ActivationOperationCoordinator.OperationHandle? = null

    private val coordinator: ActivationOperationCoordinator
        get() = ActivationOperationCoordinator.defaultInstance()

    @VisibleForTesting
    internal fun promotionTimeoutMs(sdkInt: Int = Build.VERSION.SDK_INT): Long =
        if (sdkInt == Build.VERSION_CODES.R) PROMOTION_TIMEOUT_API30_MS else PROMOTION_TIMEOUT_MS

    val isPromotionActive: Boolean
        get() = coordinator.isOperationActive

    private fun enterSystemMutationOrCancel(stageLabel: String) {
        val handle = activeOperationHandle
        if (handle != null && !handle.tryEnterSystemMutation()) {
            throw CancellationException("Activation cancelled before entering $stageLabel")
        }
    }

    internal fun hasVerifiedPairingKey(context: Context): Boolean =
        AdbPairingKeyStore.hasVerifiedPairingKey(context)

    internal fun isResumableSavedKey(context: Context): Boolean =
        AdbPairingKeyStore.isResumableSavedKey(context)

    internal fun deleteAdbPairingKey(appContext: Context, forceEvenIfPendingLedger: Boolean = false) =
        AdbPairingKeyStore.deleteAdbPairingKey(appContext, forceEvenIfPendingLedger)

    internal fun handleNotPairedKeyCleanup(appContext: Context, justPairedInCurrentRun: Boolean) {
        if (justPairedInCurrentRun) return
        if (ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext) is LedgerReadResult.Empty) {
            AdbPairingKeyStore.deleteAdbPairingKey(appContext, forceEvenIfPendingLedger = false)
        } else {
            AdbPairingKeyStore.markPairingKeyUnverified(appContext)
        }
    }

    internal fun sanitizeDnsHostForAdb(rawHost: String?): String {
        val candidate = rawHost?.trim().orEmpty()
        if (candidate.isBlank() || candidate.length > MAX_DNS_HOST_LENGTH || !candidate.contains('.') ||
            candidate.contains("..") || candidate.startsWith('.') || candidate.endsWith('.')
        ) {
            return DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST
        }
        val labels = candidate.split('.')
        return if (labels.size >= 2 && labels.all { DNS_LABEL_REGEX.matches(it) }) candidate
        else DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST
    }

    private fun localizedString(context: Context, resId: Int, vararg args: Any): String? = runCatching {
        if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    suspend fun pairAndPromote(
        context: Context,
        pairingPort: Int,
        connectPort: Int,
        pairingCode: String,
        owner: ActivationOperationOwner = ActivationOperationOwner.UNKNOWN
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(
            appContext = appContext,
            timeoutMs = timeoutMs,
            checkDangerAck = true,
            operationName = "pairAndPromote",
            exceptionEventName = "PAIR_AND_PROMOTE_EXCEPTION",
            ownsRecovery = true,
            applyOuterTimeout = false,
            allowDoTimeoutSuccessRecovery = true,
            requiresPairingPhase = true,
            owner = owner,
            kind = ActivationOperationKind.PAIR_AND_PROMOTE
        ) { startTime ->
            ConnectRecoveryStore.clear(appContext, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
            val filesDir = appContext.filesDir ?: return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                localizedString(appContext, R.string.provisioning_error_unknown) ?: "Storage unavailable."
            )
            val keyProvider = FileKeyProvider(File(filesDir, ADB_KEY_FILENAME))
            activeOperationHandle?.transitionStage(ActivationOperationStage.PAIRING)
            runPairAndConnectFlow(
                appContext = appContext,
                pairingPort = pairingPort,
                pairingCode = pairingCode,
                keyStore = AdbPairingGateway.productionKeyStore(appContext),
                caller = AdbPairingGateway.productionCaller(keyProvider),
                events = PairingPhaseEvents(
                    startEvent = "PAIR_TLS_START",
                    successEvent = "PAIR_TLS_SUCCESS"
                ),
                eventSink = AdbPairingGateway.productionEventSink(appContext),
                startTimeMs = startTime,
                timeoutMs = timeoutMs,
                allowDoTimeoutSuccessRecovery = true,
                livePrivateKeyBytesProvider = { readLivePrivateKeyBytesSafely(keyProvider) }
            ) { keyResumable ->
                Timber.tag(TAG).i("Pairing handshake successful! Waiting 500ms for adbd key persistence...")
                activeOperationHandle?.transitionStage(ActivationOperationStage.CONNECT_DISCOVERY)
                val promotionStartTime = SystemClock.elapsedRealtime()
                try {
                    withTimeout(timeoutMs) {
                        delay(500)
                        val adminComponent = ComponentName(appContext, AdminReceiver::class.java).flattenToShortString()
                        val remainingBudgetProvider: () -> Long = { (promotionStartTime + timeoutMs) - SystemClock.elapsedRealtime() }
                        val finalResult = connectWithRetry(
                            appContext,
                            connectPort,
                            keyProvider,
                            trackRecovery = keyResumable,
                            excludedPairingPort = pairingPort,
                            remainingBudgetProvider = remainingBudgetProvider,
                            justPairedInCurrentRun = true,
                            keyVerifiedForRetry = keyResumable
                        ) { client, reconnectProvider, recoveryReconnectProvider ->
                            enterSystemMutationOrCancel("executeZeroAccountPromotion")
                            AdbPromotionExecutor.executeZeroAccountPromotion(
                                appContext, client, adminComponent, 0, reconnectProvider, remainingBudgetProvider, recoveryReconnectProvider
                            )
                        }
                        recordPromotionOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - promotionStartTime, afterCleanup = false)
                        finalResult
                    }
                } catch (te: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    activeOperationHandle?.transitionStage(ActivationOperationStage.RECOVERING)
                    val resolved = resolveTimeoutRecoveryOutcome(
                        appContext = appContext,
                        te = te,
                        totalDurationMs = SystemClock.elapsedRealtime() - promotionStartTime,
                        timeoutMs = timeoutMs,
                        allowDoTimeoutSuccessRecovery = true
                    )
                    tagPreConnectTimeoutIfResumable(resolved, keyResumable = keyResumable, ownsRecovery = true)
                }
            }
        }
    }

    /**
     * Pairs over Wireless ADB and grants only the non-destructive silent activation
     * permissions (`WRITE_SECURE_SETTINGS` and AppOps) without touching accounts,
     * secondary users, package freezing, or `dpm set-device-owner`.
     */
    suspend fun pairAndUpgradeSilentPermissions(
        context: Context,
        pairingPort: Int,
        connectPort: Int,
        pairingCode: String,
        owner: ActivationOperationOwner = ActivationOperationOwner.UNKNOWN
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(
            appContext = appContext,
            timeoutMs = timeoutMs,
            checkDangerAck = false,
            operationName = "pairAndUpgradeSilentPermissions",
            exceptionEventName = "SILENT_UPGRADE_PAIR_EXCEPTION",
            ownsRecovery = true,
            applyOuterTimeout = false,
            allowDoTimeoutSuccessRecovery = false,
            requiresPairingPhase = true,
            flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            owner = owner,
            kind = ActivationOperationKind.PAIR_AND_SILENT_UPGRADE
        ) { startTime ->
            AdbSilentUpgradeExecutor.verifyPreconditions(appContext)?.let { return@runWithPromotionLockAndTimeout it }
            ConnectRecoveryStore.clear(appContext, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
            val filesDir = appContext.filesDir ?: return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                localizedString(appContext, R.string.provisioning_error_unknown) ?: "Storage unavailable."
            )
            val keyProvider = FileKeyProvider(File(filesDir, ADB_KEY_FILENAME))
            activeOperationHandle?.transitionStage(ActivationOperationStage.PAIRING)
            runPairAndConnectFlow(
                appContext = appContext,
                pairingPort = pairingPort,
                pairingCode = pairingCode,
                keyStore = AdbPairingGateway.productionKeyStore(appContext),
                caller = AdbPairingGateway.productionCaller(keyProvider),
                events = PairingPhaseEvents(
                    startEvent = "SILENT_UPGRADE_PAIR_TLS_START",
                    successEvent = "SILENT_UPGRADE_PAIR_TLS_SUCCESS"
                ),
                eventSink = AdbPairingGateway.productionEventSink(appContext),
                startTimeMs = startTime,
                timeoutMs = timeoutMs,
                allowDoTimeoutSuccessRecovery = false,
                livePrivateKeyBytesProvider = { readLivePrivateKeyBytesSafely(keyProvider) }
            ) { keyResumable ->
                Timber.tag(TAG).i("Silent upgrade pairing handshake succeeded")
                activeOperationHandle?.transitionStage(ActivationOperationStage.CONNECT_DISCOVERY)
                val promotionStartTime = SystemClock.elapsedRealtime()
                try {
                    withTimeout(timeoutMs) {
                        delay(500)
                        val remainingBudgetProvider: () -> Long = { (promotionStartTime + timeoutMs) - SystemClock.elapsedRealtime() }
                        val finalResult = connectWithRetry(
                            appContext,
                            connectPort,
                            keyProvider,
                            trackRecovery = keyResumable,
                            flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                            excludedPairingPort = pairingPort,
                            remainingBudgetProvider = remainingBudgetProvider,
                            justPairedInCurrentRun = true,
                            keyVerifiedForRetry = keyResumable
                        ) { client, reconnectProvider, _ ->
                            enterSystemMutationOrCancel("executeSilentPermissionUpgrade")
                            AdbSilentUpgradeExecutor.executeSilentPermissionUpgrade(appContext, client, reconnectProvider)
                        }
                        recordSilentUpgradeOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - promotionStartTime)
                        finalResult
                    }
                } catch (te: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    activeOperationHandle?.transitionStage(ActivationOperationStage.RECOVERING)
                    val resolved = resolveTimeoutRecoveryOutcome(
                        appContext = appContext,
                        te = te,
                        totalDurationMs = SystemClock.elapsedRealtime() - promotionStartTime,
                        timeoutMs = timeoutMs,
                        allowDoTimeoutSuccessRecovery = false
                    )
                    tagPreConnectTimeoutIfResumable(resolved, keyResumable = keyResumable, ownsRecovery = true)
                }
            }
        }
    }

    /**
     * Connects over an already-paired Wireless ADB session and grants only the
     * non-destructive silent activation permissions.
     */
    private suspend fun readLivePrivateKeyBytesSafely(keyProvider: FileKeyProvider): ByteArray? =
        try {
            keyProvider.getKeyPair().private.encoded
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }

    @VisibleForTesting
    internal suspend fun runPairAndConnectFlow(
        appContext: Context,
        pairingPort: Int,
        pairingCode: String,
        keyStore: PairingKeyStorePort,
        caller: PairingTransportCaller,
        events: PairingPhaseEvents,
        eventSink: PairingEventSink,
        startTimeMs: Long,
        timeoutMs: Long,
        allowDoTimeoutSuccessRecovery: Boolean,
        nowMs: () -> Long = { SystemClock.elapsedRealtime() },
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
        livePrivateKeyBytesProvider: suspend () -> ByteArray? = { null },
        connectPhase: suspend (keyResumable: Boolean) -> PromotionResult
    ): PromotionResult {
        val pairOutcome = AdbPairingGateway.executePairingPhase(
            pairingPort = pairingPort,
            pairingCode = pairingCode,
            keyStore = keyStore,
            caller = caller,
            events = events,
            eventSink = eventSink,
            startTimeMs = startTimeMs,
            nowMs = nowMs,
            pairingTimeoutMs = PAIRING_TIMEOUT_MS,
            localAddressesProvider = localAddressesProvider,
            livePrivateKeyBytesProvider = livePrivateKeyBytesProvider,
            onPairingSucceeded = { resumable ->
                pairingSucceededInRun.set(true)
                keyResumableInRun.set(resumable)
                hasPairingContext.set(resumable)
            }
        )
        return when (pairOutcome) {
            is PairingPhaseOutcome.Paired -> connectPhase(pairOutcome.keyResumable)
            is PairingPhaseOutcome.TimedOut -> resolveTimeoutRecoveryOutcome(
                appContext = appContext,
                te = pairOutcome.timeoutException,
                totalDurationMs = pairOutcome.pairDurationMs,
                timeoutMs = PAIRING_TIMEOUT_MS,
                allowDoTimeoutSuccessRecovery = false
            )
            is PairingPhaseOutcome.StorageUnavailable -> PromotionResult.Failure(
                localizedString(appContext, R.string.provisioning_error_pairing_key_storage_failed)
                    ?: "Could not save the pairing key on this device.",
                reason = PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED
            )
            is PairingPhaseOutcome.WrongPairingCode -> {
                val err = localizedString(appContext, R.string.provisioning_error_wrong_pairing_code)
                    ?: "Wrong pairing code. Check the 6-digit code and try again."
                PromotionResult.Failure(
                    message = err,
                    cause = pairOutcome.cause,
                    reason = PromotionFailureReason.WRONG_PAIRING_CODE
                )
            }
        }
    }

    suspend fun upgradeSilentPermissionsIfAlreadyPaired(
        context: Context,
        connectPort: Int,
        resumeAttempt: Int? = null,
        owner: ActivationOperationOwner = ActivationOperationOwner.UNKNOWN
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(
            appContext = appContext,
            timeoutMs = timeoutMs,
            checkDangerAck = false,
            operationName = "upgradeSilentPermissionsIfAlreadyPaired",
            exceptionEventName = "SILENT_UPGRADE_CONNECT_EXCEPTION",
            ownsRecovery = true,
            flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            owner = owner,
            kind = ActivationOperationKind.SILENT_UPGRADE_EXISTING_KEY
        ) { startTime ->
            AdbSilentUpgradeExecutor.verifyPreconditions(appContext)?.let { return@runWithPromotionLockAndTimeout it }
            val keyFile = AdbPairingKeyStore.keyFile(appContext)
            if (keyFile == null || !isResumableSavedKey(appContext)) {
                return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                    message = localizedString(appContext, R.string.provisioning_error_not_paired) ?: "Device has not been paired yet.",
                    reason = PromotionFailureReason.NOT_PAIRED,
                    allowKeyInvalidation = false
                )
            }
            activeOperationHandle?.transitionStage(ActivationOperationStage.CONNECT_DISCOVERY)
            val keyProvider = FileKeyProvider(keyFile)
            val remainingBudgetProvider: () -> Long = { (startTime + timeoutMs) - SystemClock.elapsedRealtime() }
            val finalResult = connectWithRetry(
                appContext,
                connectPort,
                keyProvider,
                trackRecovery = resumeAttempt != null,
                startAttempt = resumeAttempt ?: 1,
                flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                remainingBudgetProvider = remainingBudgetProvider
            ) { client, reconnectProvider, _ ->
                enterSystemMutationOrCancel("executeSilentPermissionUpgrade")
                AdbSilentUpgradeExecutor.executeSilentPermissionUpgrade(appContext, client, reconnectProvider)
            }
            recordSilentUpgradeOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - startTime)
            finalResult
        }
    }

    @VisibleForTesting
    internal fun isNotPairedException(t: Throwable): Boolean =
        AdbConnectSessionController.isNotPairedException(t)

    @VisibleForTesting
    internal fun isRecoverableWrongPairingCode(t: Throwable): Boolean =
        AdbConnectSessionController.isRecoverableWrongPairingCode(t)

    @VisibleForTesting
    internal fun isTransportConnectFailure(t: Throwable): Boolean =
        AdbConnectSessionController.isTransportConnectFailure(t)

    @VisibleForTesting
    internal fun classifyConnectFailure(
        appContext: Context,
        lastException: Throwable?,
        usedLoopbackFallbackOnly: Boolean,
        preserveRecoveryOnTransientError: Boolean,
        justPairedInCurrentRun: Boolean = false,
        keyVerifiedForRetry: Boolean = justPairedInCurrentRun,
        hasExplicitPort: Boolean = false,
        discoveryResolutionReason: ConnectDiscoveryResolutionReason? = null
    ): PromotionResult.Failure? = AdbConnectSessionController.classifyConnectFailure(
        appContext = appContext,
        lastException = lastException,
        usedLoopbackFallbackOnly = usedLoopbackFallbackOnly,
        preserveRecoveryOnTransientError = preserveRecoveryOnTransientError,
        justPairedInCurrentRun = justPairedInCurrentRun,
        keyVerifiedForRetry = keyVerifiedForRetry,
        hasExplicitPort = hasExplicitPort,
        discoveryResolutionReason = discoveryResolutionReason
    )

    @VisibleForTesting
    internal fun pairingCandidateHosts(
        pairingHost: String? = AdbMdnsDiscovery.lastDiscoveredPairingHost,
        legacyHost: String? = AdbMdnsDiscovery.lastDiscoveredHost,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses
    ): List<String> = AdbConnectSessionController.pairingCandidateHosts(
        pairingHost = pairingHost,
        legacyHost = legacyHost,
        localAddressesProvider = localAddressesProvider
    )

    @VisibleForTesting
    internal fun connectCandidateHosts(
        connectHost: String? = AdbMdnsDiscovery.lastDiscoveredConnectHost,
        legacyHost: String? = AdbMdnsDiscovery.lastDiscoveredHost,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses
    ): List<String> = AdbConnectSessionController.connectCandidateHosts(
        connectHost = connectHost,
        legacyHost = legacyHost,
        localAddressesProvider = localAddressesProvider
    )

    @VisibleForTesting
    internal suspend fun pairWithHostFallback(
        pairingPort: Int,
        pairingCode: String,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
        pairExecutor: PairingTransportCaller
    ): PairingHandshakeProof = AdbPairingGateway.pairWithHostFallback(
        pairingPort = pairingPort,
        pairingCode = pairingCode,
        localAddressesProvider = localAddressesProvider,
        perHostTimeoutMs = PAIR_PER_HOST_TIMEOUT_MS,
        caller = pairExecutor
    )

    suspend fun promoteIfAlreadyPaired(
        context: Context,
        connectPort: Int,
        resumeAttempt: Int? = null,
        owner: ActivationOperationOwner = ActivationOperationOwner.UNKNOWN
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(
            appContext = appContext,
            timeoutMs = timeoutMs,
            checkDangerAck = true,
            operationName = "promoteIfAlreadyPaired",
            exceptionEventName = "PAIR_AND_PROMOTE_EXCEPTION",
            ownsRecovery = true,
            allowDoTimeoutSuccessRecovery = true,
            owner = owner,
            kind = ActivationOperationKind.PROMOTE_EXISTING_KEY
        ) { startTime ->
            val keyFile = AdbPairingKeyStore.keyFile(appContext)
            if (keyFile == null || !isResumableSavedKey(appContext)) {
                return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                    message = localizedString(appContext, R.string.provisioning_error_not_paired) ?: "Device has not been paired yet.",
                    reason = PromotionFailureReason.NOT_PAIRED,
                    allowKeyInvalidation = false
                )
            }
            activeOperationHandle?.transitionStage(ActivationOperationStage.CONNECT_DISCOVERY)
            val keyProvider = FileKeyProvider(keyFile)
            val adminComponent = ComponentName(appContext, AdminReceiver::class.java).flattenToShortString()
            val remainingBudgetProvider: () -> Long = { (startTime + timeoutMs) - SystemClock.elapsedRealtime() }
            val finalResult = connectWithRetry(
                appContext,
                connectPort,
                keyProvider,
                trackRecovery = resumeAttempt != null,
                startAttempt = resumeAttempt ?: 1,
                remainingBudgetProvider = remainingBudgetProvider
            ) { client, reconnectProvider, recoveryReconnectProvider ->
                enterSystemMutationOrCancel("executeZeroAccountPromotion")
                AdbPromotionExecutor.executeZeroAccountPromotion(
                    appContext, client, adminComponent, 0, reconnectProvider, remainingBudgetProvider, recoveryReconnectProvider
                )
            }
            recordPromotionOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - startTime, afterCleanup = false)
            finalResult
        }
    }

    /**
     * Removes ONLY the secondary OS users explicitly approved by the user after inspecting
     * the live user/package list, then immediately completes Device Owner promotion over
     * the already-paired Wireless ADB connection.
     */
    suspend fun removeSecondaryUsersAndPromote(
        context: Context,
        connectPort: Int,
        approvedUserIds: Set<Int>,
        explicitUserConsentConfirmed: Boolean,
        expectedSnapshots: Map<Int, UserRemovalTargetSnapshot> = emptyMap(),
        owner: ActivationOperationOwner = ActivationOperationOwner.UNKNOWN
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        if (!explicitUserConsentConfirmed || approvedUserIds.isEmpty() || approvedUserIds.any { it <= 0 }) {
            val err = localizedString(appContext, R.string.provisioning_error_consent_required)
                ?: "Explicit user consent for valid secondary user IDs is required."
            return@withContext PromotionResult.Failure(err)
        }
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(
            appContext = appContext,
            timeoutMs = timeoutMs,
            checkDangerAck = false,
            operationName = "removeSecondaryUsersAndPromote",
            exceptionEventName = "REMOVE_USERS_AND_PROMOTE_EXCEPTION",
            allowDoTimeoutSuccessRecovery = true,
            owner = owner,
            kind = ActivationOperationKind.REMOVE_USERS_AND_PROMOTE
        ) { startTime ->
            val keyFile = AdbPairingKeyStore.keyFile(appContext)
            if (keyFile == null || !isResumableSavedKey(appContext)) {
                return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                    message = localizedString(appContext, R.string.provisioning_error_adb_not_paired) ?: "Wireless pairing session expired.",
                    reason = PromotionFailureReason.NOT_PAIRED,
                    allowKeyInvalidation = false
                )
            }
            activeOperationHandle?.transitionStage(ActivationOperationStage.CONNECT_DISCOVERY)
            val keyProvider = FileKeyProvider(keyFile)
            val adminComponent = ComponentName(appContext, AdminReceiver::class.java).flattenToShortString()
            val remainingBudgetProvider: () -> Long = { (startTime + timeoutMs) - SystemClock.elapsedRealtime() }
            val finalResult = connectWithRetry(
                appContext,
                connectPort,
                keyProvider,
                remainingBudgetProvider = remainingBudgetProvider
            ) { client, reconnectProvider, recoveryReconnectProvider ->
                enterSystemMutationOrCancel("removeApprovedUsers")
                val pollBudgetMs = (remainingBudgetProvider() - MIN_PROMOTION_CONNECT_RESERVE_MS)
                    .coerceIn(0L, AdbSecondaryUserInspector.TOTAL_REMOVAL_POLL_TIMEOUT_MS)
                val outcome = AdbSecondaryUserInspector.removeApprovedUsers(
                    context = appContext,
                    client = client,
                    approvedUserIds = approvedUserIds,
                    expectedSnapshots = expectedSnapshots,
                    pollTimeoutMs = pollBudgetMs
                )
                val unfinishedIds = outcome.itemStatuses.filterValues { it != UserRemovalItemStatus.REMOVED }.keys.toList()
                if (outcome.failedIds.isNotEmpty() || unfinishedIds.isNotEmpty()) {
                    val remainingLabel = (outcome.failedIds + unfinishedIds).distinct().joinToString(", ")
                    val errorMsg = if (outcome.removedIds.isNotEmpty()) {
                        val removedLabel = outcome.removedIds.joinToString(", ")
                        localizedString(appContext, R.string.provisioning_error_remove_secondary_user_partial, removedLabel, remainingLabel)
                            ?: "Removed ($removedLabel), but could not finish ($remainingLabel)"
                    } else {
                        localizedString(appContext, R.string.provisioning_error_remove_secondary_user_failed, remainingLabel)
                            ?: "Could not remove user/profile ($remainingLabel)"
                    }
                    return@connectWithRetry PromotionResult.Failure(errorMsg)
                }
                if (outcome.remainingUsers.isNotEmpty()) return@connectWithRetry PromotionResult.SecondaryUsersBlocking(outcome.remainingUsers)
                if (outcome.remainingInspectionFailed) {
                    val err = localizedString(appContext, R.string.provisioning_error_unknown)
                        ?: "Could not verify remaining secondary users after removal."
                    return@connectWithRetry PromotionResult.Failure(err)
                }
                delay(1200L)
                val promotionOutcome = AdbPromotionExecutor.executeZeroAccountPromotion(
                    appContext, client, adminComponent, 0, reconnectProvider, remainingBudgetProvider, recoveryReconnectProvider
                )
                if (promotionOutcome is PromotionResult.Failure && outcome.removedIds.isNotEmpty()) {
                    val removedLabel = outcome.removedIds.joinToString(", ")
                    val combinedMsg = localizedString(
                        appContext,
                        R.string.provisioning_error_remove_succeeded_promotion_failed,
                        removedLabel,
                        promotionOutcome.message
                    ) ?: "Removed ($removedLabel), but activation failed afterward: ${promotionOutcome.message}"
                    PromotionResult.Failure(
                        combinedMsg,
                        promotionOutcome.cause,
                        promotionOutcome.reason,
                        promotionOutcome.discoveryResolutionReason,
                        promotionOutcome.allowKeyInvalidation
                    )
                } else {
                    promotionOutcome
                }
            }
            if (finalResult is PromotionResult.Failure &&
                finalResult.reason == PromotionFailureReason.NOT_PAIRED &&
                finalResult.allowKeyInvalidation
            ) {
                handleNotPairedKeyCleanup(appContext, justPairedInCurrentRun = false)
            }
            recordPromotionOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - startTime, afterCleanup = true)
            finalResult
        }
    }

    /**
     * Connects over the saved pairing key and heals any packages stranded in a disabled state
     * from an interrupted freeze-based promotion.
     */
    suspend fun healStrandedPackagesViaAdb(context: Context, connectPort: Int): HealingOutcome = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val runResult = coordinator.runExclusive(
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            owner = ActivationOperationOwner.FREEZE_RECOVERY,
            kind = ActivationOperationKind.HEAL_STRANDED_PACKAGES,
            outcomeClassifier = ActivationOperationCoordinator::classifyHealingOutcome
        ) { handle ->
            activeOperationHandle = handle
            try {
                val initialLedger = when (val initialRead = ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext)) {
                    is LedgerReadResult.Empty -> return@runExclusive HealingOutcome.NothingToHeal
                    is LedgerReadResult.Loaded -> initialRead.ledger
                    is LedgerReadResult.Corrupt -> {
                        Timber.tag(TAG).e(initialRead.error, "Refusing to heal or clear corrupt freeze recovery ledger")
                        return@runExclusive HealingOutcome.Failed(
                            localizedString(appContext, R.string.provisioning_error_freeze_ledger_corrupt)
                                ?: localizedString(appContext, R.string.provisioning_error_heal_failed)
                                ?: "Freeze recovery ledger is unreadable."
                        )
                    }
                }
                // Intentionally check raw key existence for freeze-recovery healing (last-resort pass under pending ledger).
                val keyFile = File(appContext.filesDir, ADB_KEY_FILENAME)
                if (!keyFile.exists()) return@runExclusive HealingOutcome.NotPaired

                handle.transitionStage(ActivationOperationStage.CONNECT_DISCOVERY)
                val healStart = SystemClock.elapsedRealtime()
                val remainingBudgetProvider: () -> Long = { (healStart + HEAL_TIMEOUT_MS) - SystemClock.elapsedRealtime() }
                withTimeout(HEAL_TIMEOUT_MS) {
                    var probedLoopbackPorts: Set<Int> = emptySet()
                    val resolution = resolveConnectPort(
                        appContext = appContext,
                        connectPort = connectPort,
                        remainingBudgetProvider = remainingBudgetProvider,
                        probeReserveBudgetMs = HEAL_PROBE_RESERVE_MS,
                        onLoopbackCandidates = { probedLoopbackPorts = it.toSet() }
                    )
                    val candidatePorts = (listOf(resolution.primaryPort) + resolution.fallbackPorts)
                        .filter { it in 1..65535 }
                        .distinct()
                    if (candidatePorts.isEmpty()) {
                        return@withTimeout HealingOutcome.Failed(
                            localizedString(appContext, R.string.provisioning_error_heal_failed)
                                ?: "Could not connect over Wireless ADB to heal stranded packages."
                        )
                    }
                    handle.transitionStage(ActivationOperationStage.CONNECTING)
                    val keyProvider = FileKeyProvider(keyFile)
                    var freshClient: OwnedAdbSession? = null
                    for ((index, candidatePort) in candidatePorts.withIndex()) {
                        val remainingBudgetMs = remainingBudgetProvider()
                        if (index > 0 && remainingBudgetMs <= MIN_CONNECT_CANDIDATE_BUDGET_MS) break
                        val hostsOverride = if (candidatePort in probedLoopbackPorts) listOf(LOCALHOST) else null
                        val connectTimeoutMs = if (hostsOverride != null) {
                            computeLoopbackCandidateTimeoutMs(
                                candidateIndex = index,
                                remainingBudgetMs = remainingBudgetMs,
                                reserveBudgetMs = MIN_CONNECT_CANDIDATE_BUDGET_MS
                            ) ?: break
                        } else {
                            remainingBudgetMs.coerceAtMost(AdbConnectSessionController.DEFAULT_TLS_CONNECT_TIMEOUT_MS)
                                .takeIf { it > 0L } ?: break
                        }
                        freshClient = openFreshAdbClient(
                            appContext = appContext,
                            fallbackPort = candidatePort,
                            keyProvider = keyProvider,
                            hostsOverride = hostsOverride,
                            connectTimeoutMs = connectTimeoutMs,
                            remainingBudgetProvider = remainingBudgetProvider
                        )
                        if (freshClient != null) break
                    }
                    val activeClient = freshClient
                        ?: return@withTimeout HealingOutcome.Failed(
                            localizedString(appContext, R.string.provisioning_error_heal_failed)
                                ?: "Could not connect over Wireless ADB to heal stranded packages."
                        )
                    if (!handle.tryEnterSystemMutation()) {
                        activeClient.close()
                        throw CancellationException("Freeze recovery healing cancelled before system mutation")
                    }
                    val healed = activeClient.use { client -> AdbPackageFreezeManager.healStrandedPackagesViaAdb(appContext, client) }
                    handle.transitionStage(ActivationOperationStage.VERIFYING)
                    when (val afterRead = ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext)) {
                        is LedgerReadResult.Empty -> {
                            AdbShellValidation.cancelFreezeRecoveryNotification(appContext)
                            if (SafeDpmGateway.isDeviceOwner(appContext)) {
                                deleteAdbPairingKey(appContext, forceEvenIfPendingLedger = false)
                            }
                            if (healed > 0) HealingOutcome.Healed(healed) else HealingOutcome.NothingToHeal
                        }
                        is LedgerReadResult.Corrupt -> {
                            Timber.tag(TAG).e(afterRead.error, "Freeze recovery ledger unreadable after heal pass")
                            HealingOutcome.Failed(
                                localizedString(appContext, R.string.provisioning_error_freeze_ledger_corrupt)
                                    ?: localizedString(appContext, R.string.provisioning_error_heal_failed)
                                    ?: "Freeze recovery ledger is unreadable."
                            )
                        }
                        is LedgerReadResult.Loaded -> {
                            val remaining = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(appContext)
                            when {
                                remaining.isEmpty() -> {
                                    AdbShellValidation.cancelFreezeRecoveryNotification(appContext)
                                    val inferredHealed = if (healed > 0) healed else initialLedger.packages.size
                                    if (inferredHealed > 0) HealingOutcome.Healed(inferredHealed) else HealingOutcome.NothingToHeal
                                }
                                else -> HealingOutcome.Failed(
                                    localizedString(appContext, R.string.provisioning_error_heal_failed)
                                        ?: "Could not re-enable all stranded packages."
                                )
                            }
                        }
                    }
                }
            } catch (te: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Timber.tag(TAG).w(te, "Timed out healing stranded packages via ADB")
                HealingOutcome.Failed(
                    localizedString(appContext, R.string.provisioning_error_heal_failed)
                        ?: "Could not re-enable stranded apps via Wireless ADB."
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.tag(TAG).e(t, "Failed healing stranded packages via ADB")
                HealingOutcome.Failed(
                    localizedString(appContext, R.string.provisioning_error_heal_failed)
                        ?: "Could not re-enable stranded apps via Wireless ADB."
                )
            } finally {
                if (activeOperationHandle?.operationId == handle.operationId) {
                    activeOperationHandle = null
                }
            }
        }
        when (runResult) {
            is ActivationOperationCoordinator.ExclusiveRunResult.Completed -> runResult.value
            is ActivationOperationCoordinator.ExclusiveRunResult.RejectedBusy -> HealingOutcome.Failed(
                localizedString(appContext, R.string.provisioning_error_already_in_progress) ?: "Promotion already in progress."
            )
        }
    }

    @VisibleForTesting
    internal suspend fun runWithPromotionLockAndTimeout(
        appContext: Context,
        timeoutMs: Long,
        checkDangerAck: Boolean,
        operationName: String,
        exceptionEventName: String,
        ownsRecovery: Boolean = false,
        applyOuterTimeout: Boolean = true,
        allowDoTimeoutSuccessRecovery: Boolean = false,
        requiresPairingPhase: Boolean = false,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        nowMs: () -> Long = { SystemClock.elapsedRealtime() },
        owner: ActivationOperationOwner = ActivationOperationOwner.UNKNOWN,
        kind: ActivationOperationKind = ActivationOperationKind.NONE,
        operationCoordinator: ActivationOperationCoordinator = coordinator,
        block: suspend (startTime: Long) -> PromotionResult
    ): PromotionResult {
        val opStartMs = nowMs()
        var opIdForTelemetry = 0L
        var pendingOutcomePayload: Triple<Boolean, Long, String>? = null
        val runResult = try {
            operationCoordinator.runExclusive(
                flowMode = flowMode,
                owner = owner,
                kind = kind,
                outcomeClassifier = ActivationOperationCoordinator::classifyPromotionResult,
                onBeforeUnlock = { value, cancellationKind ->
                    val stageSnapshot = operationCoordinator.state.value.stage
                    val durationMs = (nowMs() - opStartMs).coerceAtLeast(0L)
                    val (outcomeTag, reasonTag, isSuccessOutcome) = when {
                        cancellationKind != ActivationCancellationKind.NONE ->
                            Triple("CANCELLED", cancellationKind.name, false)
                        value is PromotionResult.Success ->
                            Triple("VERIFIED_SUCCESS", "NONE", true)
                        value is PromotionResult.PartialSuccess ->
                            Triple("PARTIAL_SUCCESS", "PARTIAL", true)
                        value is PromotionResult.Failure && value.reason == PromotionFailureReason.CONNECT_PORT_TIMEOUT ->
                            Triple("AWAITING_INPUT", value.reason.name, false)
                        value is PromotionResult.Failure && value.reason == PromotionFailureReason.ACK_REQUIRED ->
                            Triple("AWAITING_INPUT", value.reason.name, false)
                        value is PromotionResult.Failure ->
                            Triple("FAILED", value.reason.name, false)
                        value is PromotionResult.SecondaryUsersBlocking ->
                            Triple("AWAITING_INPUT", "SECONDARY_USERS_BLOCKING", false)
                        value is PromotionResult.OemPermissionRequired ->
                            Triple("AWAITING_INPUT", value.oemType.name, false)
                        value is PromotionResult.AccountsBlocking ->
                            Triple("AWAITING_INPUT", "ACCOUNTS_BLOCKING", false)
                        else -> Triple("FAILED", "UNKNOWN", false)
                    }
                    if (ownsRecovery) {
                        when (cancellationKind) {
                            ActivationCancellationKind.EXPLICIT_USER_CANCEL -> {
                                // Clear transient auto-resume markers only on explicit user cancel;
                                // preserve MANUAL_REQUIRED and any verified saved key.
                                ConnectRecoveryStore.clearPendingAttemptOnly(appContext, flowMode)
                            }
                            ActivationCancellationKind.SCOPE_INTERRUPTED -> {
                                // Unintentional UI/service scope interruption: preserve valid recovery markers
                                // (FIRST_PENDING, SECOND_PENDING, MANUAL_REQUIRED) for safe resumption.
                            }
                            ActivationCancellationKind.NONE -> if (value != null) {
                                val resumableForRecovery = if (requiresPairingPhase) keyResumableInRun.get() else true
                                val timedOutBeforeConnect = value is PromotionResult.Failure &&
                                    value.cause is TimeoutCancellationException &&
                                    hasPairingContext.get() &&
                                    resumableForRecovery &&
                                    !promotionConnected.get()
                                val justPairedInCurrentRun = requiresPairingPhase && pairingSucceededInRun.get()
                                updateConnectRecoveryAfterPromotion(
                                    appContext = appContext,
                                    result = value,
                                    flowMode = flowMode,
                                    timedOutBeforeConnect = timedOutBeforeConnect,
                                    justPairedInCurrentRun = justPairedInCurrentRun,
                                    keyResumable = resumableForRecovery
                                )
                            }
                        }
                    }
                    pendingOutcomePayload = Triple(
                        isSuccessOutcome,
                        durationMs,
                        "schema=v2, opId=$opIdForTelemetry, flow=${flowMode.name}, owner=${owner.name}, kind=${kind.name}, stage=${stageSnapshot.name}, outcome=$outcomeTag, reason=$reasonTag, durationMs=$durationMs, lockReleased=true"
                    )
                    promotionConnected.set(false)
                    pairingSucceededInRun.set(false)
                    keyResumableInRun.set(false)
                    hasPairingContext.set(false)
                }
            ) { handle ->
                opIdForTelemetry = handle.operationId
                activeOperationHandle = handle
                promotionConnected.set(false)
                pairingSucceededInRun.set(false)
                keyResumableInRun.set(!requiresPairingPhase)
                hasPairingContext.set(!requiresPairingPhase)
                try {
                    runLockedPromotion(
                        appContext = appContext,
                        timeoutMs = timeoutMs,
                        checkDangerAck = checkDangerAck,
                        operationName = operationName,
                        exceptionEventName = exceptionEventName,
                        ownsRecovery = ownsRecovery,
                        applyOuterTimeout = applyOuterTimeout,
                        allowDoTimeoutSuccessRecovery = allowDoTimeoutSuccessRecovery,
                        nowMs = nowMs,
                        block = block
                    )
                } finally {
                    if (activeOperationHandle?.operationId == handle.operationId) {
                        activeOperationHandle = null
                    }
                }
            }
        } finally {
            // Recorded only after runExclusive exits, so operationMutex.unlock() has already executed
            // for opIdForTelemetry while preserving lock/recovery ordering untouched.
            pendingOutcomePayload?.let { (isSuccessOutcome, durationMs, details) ->
                BlackBoxRecorder.recordPairing(
                    context = appContext,
                    action = "ACTIVATION_ATTEMPT_OUTCOME",
                    isSuccess = isSuccessOutcome,
                    executionTimeMs = durationMs,
                    details = details
                )
            }
        }
        return when (runResult) {
            is ActivationOperationCoordinator.ExclusiveRunResult.Completed -> runResult.value
            is ActivationOperationCoordinator.ExclusiveRunResult.RejectedBusy -> PromotionResult.Failure(
                message = localizedString(appContext, R.string.provisioning_error_already_in_progress)
                    ?: "Promotion already in progress.",
                reason = PromotionFailureReason.BUSY
            )
        }
    }

    @VisibleForTesting
    internal fun updateConnectRecoveryAfterPromotion(
        appContext: Context,
        result: PromotionResult,
        flowMode: WirelessAdbFlowMode,
        timedOutBeforeConnect: Boolean,
        justPairedInCurrentRun: Boolean = false,
        keyResumable: Boolean = true
    ) {
        when {
            result is PromotionResult.Failure &&
                (result.reason == PromotionFailureReason.ACK_REQUIRED || result.reason == PromotionFailureReason.BUSY) -> {
                // Preserve pending connect recovery when user needs danger ack or another owner holds the lock.
            }
            result is PromotionResult.Failure && result.reason == PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED -> {
                ConnectRecoveryStore.clear(appContext, flowMode)
            }
            result is PromotionResult.Failure && result.reason == PromotionFailureReason.NOT_PAIRED -> {
                if (result.allowKeyInvalidation) {
                    handleNotPairedKeyCleanup(appContext, justPairedInCurrentRun)
                }
                ConnectRecoveryStore.clear(appContext, flowMode)
            }
            !keyResumable -> {
                ConnectRecoveryStore.clear(appContext, flowMode)
            }
            result is PromotionResult.Failure && (result.reason == PromotionFailureReason.CONNECT_PORT_TIMEOUT || timedOutBeforeConnect) -> {
                ConnectRecoveryStore.markManualRequired(appContext, flowMode)
            }
            else -> {
                ConnectRecoveryStore.clear(appContext, flowMode)
            }
        }
    }

    @VisibleForTesting
    internal suspend fun resolveTimeoutRecoveryOutcome(
        appContext: Context,
        te: Throwable,
        totalDurationMs: Long,
        timeoutMs: Long,
        allowDoTimeoutSuccessRecovery: Boolean,
        setupStateRepair: (Context) -> Unit = { SetupStateRecoveryGuard.repairIfStuck(it) },
        isDeviceOwnerChecker: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        pendingLedgerProvider: (Context) -> FreezeRecoveryLedger? = { ProvisioningFreezeRecoveryStore.getPendingLedgerOrThrow(it) },
        finalizeLocalActivation: (suspend (Context) -> Unit)? = null
    ): PromotionResult = DeviceOwnerTimeoutRecovery.resolve(
        appContext = appContext,
        te = te,
        totalDurationMs = totalDurationMs,
        timeoutMs = timeoutMs,
        allowDoTimeoutSuccessRecovery = allowDoTimeoutSuccessRecovery,
        setupStateRepair = setupStateRepair,
        isDeviceOwnerChecker = isDeviceOwnerChecker,
        pendingLedgerProvider = pendingLedgerProvider,
        finalizeLocalActivation = finalizeLocalActivation
    )

    private fun tagPreConnectTimeoutIfResumable(
        result: PromotionResult,
        keyResumable: Boolean,
        ownsRecovery: Boolean
    ): PromotionResult =
        if (ownsRecovery &&
            result is PromotionResult.Failure &&
            result.reason == PromotionFailureReason.OTHER &&
            (result.cause is TimeoutCancellationException || result.cause is SocketTimeoutException) &&
            hasPairingContext.get() &&
            keyResumable &&
            !promotionConnected.get()
        ) {
            result.copy(reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT)
        } else {
            result
        }

    private suspend fun runLockedPromotion(
        appContext: Context,
        timeoutMs: Long,
        checkDangerAck: Boolean,
        operationName: String,
        exceptionEventName: String,
        ownsRecovery: Boolean = false,
        applyOuterTimeout: Boolean = true,
        allowDoTimeoutSuccessRecovery: Boolean = false,
        nowMs: () -> Long = { SystemClock.elapsedRealtime() },
        block: suspend (Long) -> PromotionResult
    ): PromotionResult {
        val startTime = nowMs()
        return try {
            if (checkDangerAck && OemProvisioningHelper.requiresPreActivationDangerAck(appContext) && !ProvisioningAckStore.hasValidAck(appContext)) {
                val err = appContext.getString(R.string.provisioning_error_ack_required)
                Timber.tag(TAG).e("Promotion blocked by defense-in-depth: Danger acknowledgment required but missing or expired")
                BlackBoxRecorder.recordPairing(appContext, "PROMOTION_BLOCKED_NO_ACK", isSuccess = false, error = err)
                return PromotionResult.Failure(err, reason = PromotionFailureReason.ACK_REQUIRED)
            }
            if (applyOuterTimeout) withTimeout(timeoutMs) { block(startTime) } else block(startTime)
        } catch (te: TimeoutCancellationException) {
            // Distinguish parent cancellation/timeout from our local promotion timeout.
            currentCoroutineContext().ensureActive()
            activeOperationHandle?.transitionStage(ActivationOperationStage.RECOVERING)
            val totalDuration = nowMs() - startTime
            val resolved = resolveTimeoutRecoveryOutcome(
                appContext = appContext,
                te = te,
                totalDurationMs = totalDuration,
                timeoutMs = timeoutMs,
                allowDoTimeoutSuccessRecovery = allowDoTimeoutSuccessRecovery
            )
            tagPreConnectTimeoutIfResumable(
                result = resolved,
                keyResumable = keyResumableInRun.get(),
                ownsRecovery = ownsRecovery
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Timber.tag(TAG).e("Failed during $operationName: ${AdbPairingGateway.sanitizeFailureEventError(t)}")
            val safeErrorClass = AdbPairingGateway.sanitizeFailureEventError(t)
            val fallback = localizedString(appContext, R.string.provisioning_error_unknown) ?: "Unknown error"
            BlackBoxRecorder.recordPairing(appContext, exceptionEventName, isSuccess = false, error = safeErrorClass)
            PromotionResult.Failure(fallback, t)
        }
    }

    private suspend fun resolveConnectPort(
        appContext: Context,
        connectPort: Int,
        trackRecovery: Boolean = false,
        startAttempt: Int = 1,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        excludedPairingPort: Int = 0,
        remainingBudgetProvider: () -> Long = { Long.MAX_VALUE },
        probeReserveBudgetMs: Long = AdbLoopbackPortProber.MIN_RESERVE_FOR_DPM_MS,
        onLoopbackCandidates: (List<Int>) -> Unit = {}
    ): DiscoveryResolution = AdbConnectSessionController.resolveConnectPort(
        appContext = appContext,
        connectPort = connectPort,
        trackRecovery = trackRecovery,
        startAttempt = startAttempt,
        flowMode = flowMode,
        excludedPairingPort = excludedPairingPort,
        remainingBudgetProvider = remainingBudgetProvider,
        probeReserveBudgetMs = probeReserveBudgetMs,
        onLoopbackCandidates = onLoopbackCandidates
    )

    private suspend fun openFreshAdbClient(
        appContext: Context,
        fallbackPort: Int,
        keyProvider: FileKeyProvider,
        hostsOverride: List<String>? = null,
        connectTimeoutMs: Long? = null,
        remainingBudgetProvider: (() -> Long)? = null
    ): OwnedAdbSession? = AdbConnectSessionController.openFreshAdbClient(
        appContext = appContext,
        fallbackPort = fallbackPort,
        keyProvider = keyProvider,
        hostsOverride = hostsOverride,
        connectTimeoutMs = connectTimeoutMs,
        remainingBudgetProvider = remainingBudgetProvider
    )

    @VisibleForTesting
    internal fun shouldTreatConnectFailureAsPortTimeout(
        hasExplicitPort: Boolean,
        primaryPort: Int,
        probedLoopbackPorts: Set<Int>,
        additionalMdnsPorts: List<Int>
    ): Boolean = AdbConnectSessionController.shouldTreatConnectFailureAsPortTimeout(
        hasExplicitPort = hasExplicitPort,
        primaryPort = primaryPort,
        probedLoopbackPorts = probedLoopbackPorts,
        additionalMdnsPorts = additionalMdnsPorts
    )

    @VisibleForTesting
    internal fun computeLoopbackCandidateTimeoutMs(
        candidateIndex: Int,
        remainingBudgetMs: Long,
        reserveBudgetMs: Long,
        maxTimeoutMs: Long = LOOPBACK_CONNECT_TIMEOUT_MS
    ): Long? = AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(
        candidateIndex = candidateIndex,
        remainingBudgetMs = remainingBudgetMs,
        reserveBudgetMs = reserveBudgetMs,
        maxTimeoutMs = maxTimeoutMs
    )

    private suspend fun connectWithRetry(
        appContext: Context,
        connectPort: Int,
        keyProvider: FileKeyProvider,
        trackRecovery: Boolean = false,
        startAttempt: Int = 1,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        excludedPairingPort: Int = 0,
        remainingBudgetProvider: () -> Long = { Long.MAX_VALUE },
        candidateReserveBudgetMs: Long = MIN_PROMOTION_CONNECT_RESERVE_MS,
        justPairedInCurrentRun: Boolean = false,
        keyVerifiedForRetry: Boolean = justPairedInCurrentRun,
        block: suspend (OwnedAdbSession, suspend () -> OwnedAdbSession?, suspend () -> OwnedAdbSession?) -> PromotionResult
    ): PromotionResult = AdbConnectSessionController.connectWithRetry(
        appContext = appContext,
        connectPort = connectPort,
        keyProvider = keyProvider,
        trackRecovery = trackRecovery,
        startAttempt = startAttempt,
        flowMode = flowMode,
        excludedPairingPort = excludedPairingPort,
        remainingBudgetProvider = remainingBudgetProvider,
        candidateReserveBudgetMs = candidateReserveBudgetMs,
        preserveRecoveryOnTransientError = hasPairingContext.get(),
        justPairedInCurrentRun = justPairedInCurrentRun,
        keyVerifiedForRetry = keyVerifiedForRetry,
        onConnected = {
            promotionConnected.set(true)
            activeOperationHandle?.transitionStage(ActivationOperationStage.CONNECTING)
        },
        block = block
    )

    private fun recordPromotionOutcome(appContext: Context, result: PromotionResult, durationMs: Long, afterCleanup: Boolean) =
        DeviceOwnerTimeoutRecovery.recordPromotionOutcome(appContext, result, durationMs, afterCleanup)

    private fun recordSilentUpgradeOutcome(appContext: Context, result: PromotionResult, durationMs: Long) =
        DeviceOwnerTimeoutRecovery.recordSilentUpgradeOutcome(appContext, result, durationMs)

    internal suspend fun executeZeroAccountPromotion(
        context: Context,
        client: OwnedAdbSession,
        adminComponent: String,
        userId: Int = 0,
        reconnectProvider: (suspend () -> OwnedAdbSession?)? = null,
        remainingBudgetMsProvider: () -> Long = { Long.MAX_VALUE },
        recoveryReconnectProvider: (suspend () -> OwnedAdbSession?)? = reconnectProvider
    ): PromotionResult = AdbPromotionExecutor.executeZeroAccountPromotion(
        context, client, adminComponent, userId, reconnectProvider, remainingBudgetMsProvider, recoveryReconnectProvider
    )
}
