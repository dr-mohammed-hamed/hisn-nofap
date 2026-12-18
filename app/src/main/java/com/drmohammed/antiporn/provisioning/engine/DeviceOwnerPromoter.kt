package com.drmohammed.antiporn.provisioning.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.AdminReceiver
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.FileKeyProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.io.File

/**
 * OEM-specific ADB permission toggle required before Device Owner promotion can proceed.
 */
enum class OemPermissionType { XIAOMI_SECURITY_SETTINGS, REALME_OPPO_PERMISSION_MONITORING }

enum class PromotionFailureReason { OTHER, CONNECT_PORT_TIMEOUT }

/**
 * Result sealed class for the Device Owner promotion workflow.
 */
sealed class PromotionResult {
    data object Success : PromotionResult()
    data class SecondaryUsersBlocking(val users: List<BlockingSecondaryUser>) : PromotionResult()
    data class OemPermissionRequired(val oemType: OemPermissionType, val message: String) : PromotionResult()
    data class AccountsBlocking(val accountLabels: List<String>, val accountTypes: List<String>, val message: String) : PromotionResult()
    data class Failure(
        val message: String,
        val cause: Throwable? = null,
        val reason: PromotionFailureReason = PromotionFailureReason.OTHER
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
    private const val ADB_KEY_FILENAME = "antiporn_adb.key"
    private const val PROMOTION_TIMEOUT_MS = 65_000L
    private const val PROMOTION_TIMEOUT_API30_MS = 90_000L
    private const val MAX_DNS_HOST_LENGTH = 253
    private val DNS_LABEL_REGEX = Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$")
    private val promotionMutex = Mutex()

    @VisibleForTesting
    internal fun promotionTimeoutMs(sdkInt: Int = Build.VERSION.SDK_INT): Long =
        if (sdkInt == Build.VERSION_CODES.R) PROMOTION_TIMEOUT_API30_MS else PROMOTION_TIMEOUT_MS

    val isPromotionActive: Boolean
        get() = promotionMutex.isLocked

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
        pairingCode: String
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(appContext, timeoutMs, true, "pairAndPromote", "PAIR_AND_PROMOTE_EXCEPTION", ownsRecovery = true) { startTime ->
            ConnectRecoveryStore.clear(appContext)
            val keyProvider = FileKeyProvider(File(appContext.filesDir, ADB_KEY_FILENAME))
            BlackBoxRecorder.recordPairing(appContext, "PAIR_TLS_START", isSuccess = true)
            pairWithHostFallback(pairingPort, pairingCode.trim(), keyProvider)

            val pairDuration = SystemClock.elapsedRealtime() - startTime
            Timber.tag(TAG).i("Pairing handshake successful in ${pairDuration}ms! Waiting 500ms for adbd key persistence...")
            BlackBoxRecorder.recordPairing(appContext, "PAIR_TLS_SUCCESS", isSuccess = true, executionTimeMs = pairDuration)
            delay(500)

            val adminComponent = ComponentName(appContext, AdminReceiver::class.java).flattenToShortString()
            val remainingBudgetProvider: () -> Long = { (startTime + timeoutMs) - SystemClock.elapsedRealtime() }
            val finalResult = connectWithRetry(appContext, connectPort, keyProvider, trackRecovery = true) { client, reconnectProvider ->
                AdbPromotionExecutor.executeZeroAccountPromotion(
                    appContext, client, adminComponent, 0, reconnectProvider, remainingBudgetProvider
                )
            }
            recordPromotionOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - startTime, afterCleanup = false)
            finalResult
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
        pairingCode: String
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(
            appContext,
            timeoutMs,
            checkDangerAck = false,
            operationName = "pairAndUpgradeSilentPermissions",
            exceptionEventName = "SILENT_UPGRADE_PAIR_EXCEPTION",
            ownsRecovery = true
        ) { startTime ->
            ConnectRecoveryStore.clear(appContext)
            val filesDir = appContext.filesDir ?: return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                localizedString(appContext, R.string.provisioning_error_unknown) ?: "Storage unavailable."
            )
            val keyProvider = FileKeyProvider(File(filesDir, ADB_KEY_FILENAME))
            BlackBoxRecorder.recordPairing(appContext, "SILENT_UPGRADE_PAIR_TLS_START", isSuccess = true)
            pairWithHostFallback(pairingPort, pairingCode.trim(), keyProvider)

            val pairDuration = SystemClock.elapsedRealtime() - startTime
            Timber.tag(TAG).i("Silent upgrade pairing handshake succeeded in ${pairDuration}ms")
            BlackBoxRecorder.recordPairing(appContext, "SILENT_UPGRADE_PAIR_TLS_SUCCESS", isSuccess = true, executionTimeMs = pairDuration)
            delay(500)

            val finalResult = connectWithRetry(
                appContext,
                connectPort,
                keyProvider,
                trackRecovery = true,
                flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
            ) { client, reconnectProvider ->
                AdbSilentUpgradeExecutor.executeSilentPermissionUpgrade(appContext, client, reconnectProvider)
            }
            recordSilentUpgradeOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - startTime)
            finalResult
        }
    }

    /**
     * Connects over an already-paired Wireless ADB session and grants only the
     * non-destructive silent activation permissions.
     */
    suspend fun upgradeSilentPermissionsIfAlreadyPaired(
        context: Context,
        connectPort: Int,
        resumeAttempt: Int? = null
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(
            appContext,
            timeoutMs,
            checkDangerAck = false,
            operationName = "upgradeSilentPermissionsIfAlreadyPaired",
            exceptionEventName = "SILENT_UPGRADE_CONNECT_EXCEPTION",
            ownsRecovery = true
        ) { startTime ->
            val filesDir = appContext.filesDir ?: return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                localizedString(appContext, R.string.provisioning_error_unknown) ?: "Storage unavailable."
            )
            val keyFile = File(filesDir, ADB_KEY_FILENAME)
            if (!keyFile.exists()) {
                return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                    localizedString(appContext, R.string.provisioning_error_not_paired) ?: "Device has not been paired yet."
                )
            }
            val keyProvider = FileKeyProvider(keyFile)
            val finalResult = connectWithRetry(
                appContext,
                connectPort,
                keyProvider,
                trackRecovery = resumeAttempt != null,
                startAttempt = resumeAttempt ?: 1,
                flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
            ) { client, reconnectProvider ->
                AdbSilentUpgradeExecutor.executeSilentPermissionUpgrade(appContext, client, reconnectProvider)
            }
            recordSilentUpgradeOutcome(appContext, finalResult, SystemClock.elapsedRealtime() - startTime)
            finalResult
        }
    }

    @VisibleForTesting
    internal fun isTransportConnectFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is java.net.ConnectException ||
                cur is java.net.NoRouteToHostException ||
                cur is java.net.UnknownHostException ||
                cur is java.net.SocketTimeoutException
            ) return true
            cur = cur.cause
        }
        return false
    }

    @VisibleForTesting
    internal fun pairingCandidateHosts(
        pairingHost: String? = AdbMdnsDiscovery.lastDiscoveredPairingHost,
        legacyHost: String? = AdbMdnsDiscovery.lastDiscoveredHost
    ): List<String> = listOfNotNull(
        LOCALHOST,
        pairingHost?.trim()?.takeIf { it.isNotBlank() && it != LOCALHOST },
        legacyHost?.trim()?.takeIf { it.isNotBlank() && it != LOCALHOST }
    ).distinct()

    @VisibleForTesting
    internal fun connectCandidateHosts(
        connectHost: String? = AdbMdnsDiscovery.lastDiscoveredConnectHost,
        legacyHost: String? = AdbMdnsDiscovery.lastDiscoveredHost
    ): List<String> = listOfNotNull(
        LOCALHOST,
        connectHost?.trim()?.takeIf { it.isNotBlank() && it != LOCALHOST },
        legacyHost?.trim()?.takeIf { it.isNotBlank() && it != LOCALHOST }
    ).distinct()

    @VisibleForTesting
    internal suspend fun pairWithHostFallback(
        pairingPort: Int,
        pairingCode: String,
        pairExecutor: suspend (String, Int, String) -> Unit
    ) {
        require(pairingPort in 1..65535) { "Invalid pairingPort: $pairingPort" }
        val candidateHosts = pairingCandidateHosts()
        var lastError: Exception? = null
        for (host in candidateHosts) {
            try {
                Timber.tag(TAG).i("Starting SPAKE2 pairing")
                pairExecutor(host, pairingPort, pairingCode)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Timber.tag(TAG).w("SPAKE2 pairing failed: ${e.javaClass.simpleName}")
                if (!isTransportConnectFailure(e)) throw e
            }
        }
        throw (lastError ?: IllegalStateException("Failed to pair over TLS"))
    }

    private suspend fun pairWithHostFallback(
        pairingPort: Int,
        pairingCode: String,
        keyProvider: FileKeyProvider
    ) = pairWithHostFallback(pairingPort, pairingCode) { host, port, code ->
        AdbClient.pairTls(host, port, code, keyProvider)
    }

    suspend fun promoteIfAlreadyPaired(context: Context, connectPort: Int, resumeAttempt: Int? = null): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(appContext, timeoutMs, true, "promoteIfAlreadyPaired", "PAIR_AND_PROMOTE_EXCEPTION", ownsRecovery = true) { startTime ->
            val keyFile = File(appContext.filesDir, ADB_KEY_FILENAME)
            if (!keyFile.exists()) {
                return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                    localizedString(appContext, R.string.provisioning_error_not_paired) ?: "Device has not been paired yet."
                )
            }
            val keyProvider = FileKeyProvider(keyFile)
            val adminComponent = ComponentName(appContext, AdminReceiver::class.java).flattenToShortString()
            val remainingBudgetProvider: () -> Long = { (startTime + timeoutMs) - SystemClock.elapsedRealtime() }
            val finalResult = connectWithRetry(appContext, connectPort, keyProvider, trackRecovery = resumeAttempt != null, startAttempt = resumeAttempt ?: 1) { client, reconnectProvider ->
                AdbPromotionExecutor.executeZeroAccountPromotion(
                    appContext, client, adminComponent, 0, reconnectProvider, remainingBudgetProvider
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
        explicitUserConsentConfirmed: Boolean
    ): PromotionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        if (!explicitUserConsentConfirmed || approvedUserIds.isEmpty() || approvedUserIds.any { it <= 0 }) {
            val err = localizedString(appContext, R.string.provisioning_error_consent_required)
                ?: "Explicit user consent for valid secondary user IDs is required."
            return@withContext PromotionResult.Failure(err)
        }
        val timeoutMs = promotionTimeoutMs()
        runWithPromotionLockAndTimeout(appContext, timeoutMs, false, "removeSecondaryUsersAndPromote", "REMOVE_USERS_AND_PROMOTE_EXCEPTION") { startTime ->
            val keyFile = File(appContext.filesDir, ADB_KEY_FILENAME)
            if (!keyFile.exists()) {
                return@runWithPromotionLockAndTimeout PromotionResult.Failure(
                    localizedString(appContext, R.string.provisioning_error_adb_not_paired) ?: "Wireless pairing session expired."
                )
            }
            val keyProvider = FileKeyProvider(keyFile)
            val adminComponent = ComponentName(appContext, AdminReceiver::class.java).flattenToShortString()
            val finalResult = connectWithRetry(appContext, connectPort, keyProvider) { client, reconnectProvider ->
                val outcome = AdbSecondaryUserInspector.removeApprovedUsers(appContext, client, approvedUserIds)
                if (outcome.failedIds.isNotEmpty()) {
                    return@connectWithRetry PromotionResult.Failure(
                        localizedString(appContext, R.string.provisioning_error_remove_secondary_user_failed, outcome.failedIds.joinToString(", "))
                            ?: "Could not remove user/profile (${outcome.failedIds.joinToString(", ")})"
                    )
                }
                if (outcome.remainingUsers.isNotEmpty()) return@connectWithRetry PromotionResult.SecondaryUsersBlocking(outcome.remainingUsers)
                delay(1200L)
                val remainingBudgetProvider: () -> Long = { (startTime + timeoutMs) - SystemClock.elapsedRealtime() }
                AdbPromotionExecutor.executeZeroAccountPromotion(
                    appContext, client, adminComponent, 0, reconnectProvider, remainingBudgetProvider
                )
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
        if (!promotionMutex.tryLock()) {
            return@withContext HealingOutcome.Failed(
                localizedString(appContext, R.string.provisioning_error_already_in_progress) ?: "Promotion already in progress."
            )
        }
        try {
            val initialLedger = ProvisioningFreezeRecoveryStore.getPendingLedger(appContext)
                ?: return@withContext HealingOutcome.NothingToHeal
            val keyFile = File(appContext.filesDir, ADB_KEY_FILENAME)
            if (!keyFile.exists()) return@withContext HealingOutcome.NotPaired

            withTimeout(25_000L) {
                val port = resolveConnectPort(appContext, connectPort)
                if (port <= 0) {
                    return@withTimeout HealingOutcome.Failed(
                        localizedString(appContext, R.string.provisioning_error_heal_failed)
                            ?: "Could not connect over Wireless ADB to heal stranded packages."
                    )
                }
                val freshClient = openFreshAdbClient(port, FileKeyProvider(keyFile))
                    ?: return@withTimeout HealingOutcome.Failed(
                        localizedString(appContext, R.string.provisioning_error_heal_failed)
                            ?: "Could not connect over Wireless ADB to heal stranded packages."
                    )
                val healed = freshClient.use { client -> AdbPackageFreezeManager.healStrandedPackagesViaAdb(appContext, client) }
                val ledgerAfter = ProvisioningFreezeRecoveryStore.getPendingLedger(appContext)
                if (ledgerAfter == null) {
                    AdbShellValidation.cancelFreezeRecoveryNotification(appContext)
                    if (healed > 0) HealingOutcome.Healed(healed) else HealingOutcome.NothingToHeal
                } else {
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
        } catch (te: TimeoutCancellationException) {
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
            promotionMutex.unlock()
        }
    }

    private suspend fun runWithPromotionLockAndTimeout(
        appContext: Context,
        timeoutMs: Long,
        checkDangerAck: Boolean,
        operationName: String,
        exceptionEventName: String,
        ownsRecovery: Boolean = false,
        block: suspend (startTime: Long) -> PromotionResult
    ): PromotionResult {
        if (!promotionMutex.tryLock()) {
            return PromotionResult.Failure(
                localizedString(appContext, R.string.provisioning_error_already_in_progress) ?: "Promotion already in progress."
            )
        }
        return try {
            val result = runLockedPromotion(appContext, timeoutMs, checkDangerAck, operationName, exceptionEventName, block)
            if (ownsRecovery) {
                if (result is PromotionResult.Failure && result.reason == PromotionFailureReason.CONNECT_PORT_TIMEOUT) {
                    ConnectRecoveryStore.markManualRequired(appContext)
                } else {
                    ConnectRecoveryStore.clear(appContext)
                }
            }
            result
        } finally {
            promotionMutex.unlock()
        }
    }

    private suspend fun runLockedPromotion(
        appContext: Context, timeoutMs: Long, checkDangerAck: Boolean,
        operationName: String, exceptionEventName: String,
        block: suspend (Long) -> PromotionResult
    ): PromotionResult {
        val startTime = SystemClock.elapsedRealtime()
        return try {
            if (checkDangerAck && OemProvisioningHelper.requiresPreActivationDangerAck(appContext) && !ProvisioningAckStore.hasValidAck(appContext)) {
                val err = appContext.getString(R.string.provisioning_error_ack_required)
                Timber.tag(TAG).e("Promotion blocked by defense-in-depth: Danger acknowledgment required but missing or expired")
                BlackBoxRecorder.recordPairing(appContext, "PROMOTION_BLOCKED_NO_ACK", isSuccess = false, error = err)
                return PromotionResult.Failure(err)
            }
            withTimeout(timeoutMs) { block(startTime) }
        } catch (te: TimeoutCancellationException) {
            val totalDuration = SystemClock.elapsedRealtime() - startTime
            val timeoutSeconds = (timeoutMs / 1000L).toInt()
            val errorMsg = localizedString(appContext, R.string.provisioning_error_timeout_seconds, timeoutSeconds)
                ?: "Promotion timed out after $timeoutSeconds seconds"
            Timber.tag(TAG).e(te, "%s", errorMsg)
            BlackBoxRecorder.recordPairing(appContext, "PROMOTION_TIMEOUT", isSuccess = false, executionTimeMs = totalDuration, error = errorMsg)
            PromotionResult.Failure(errorMsg, te)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Timber.tag(TAG).e(t, "Failed during $operationName")
            val fallback = localizedString(appContext, R.string.provisioning_error_unknown) ?: "Unknown error"
            val errorMsg = "${t.javaClass.simpleName}: ${t.message ?: fallback}"
            BlackBoxRecorder.recordPairing(appContext, exceptionEventName, isSuccess = false, error = errorMsg)
            PromotionResult.Failure(errorMsg, t)
        }
    }

    private suspend fun resolveConnectPort(
        appContext: Context,
        connectPort: Int,
        trackRecovery: Boolean = false,
        startAttempt: Int = 1,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ): Int {
        return ConnectPortDiscoveryCoordinator.resolve(
            explicitPort = connectPort,
            currentPort = { AdbPairingNotificationService.capturedConnectPort },
            refresh = {
                AdbPairingNotificationService.refreshMdns(
                    appContext,
                    forConnectPort = true,
                    flowMode = flowMode,
                    allowServiceStart = false
                )
            },
            now = { SystemClock.elapsedRealtime() },
            wait = { delay(it) },
            onAttempt = { attempt ->
                if (trackRecovery) {
                    ConnectRecoveryStore.markAttempt(appContext, attempt)
                    AdbPairingNotificationService.reportConnectDiscoveryAttempt(attempt)
                    BlackBoxRecorder.recordPairing(appContext, "CONNECT_DISCOVERY_ATTEMPT", isSuccess = true, details = "attempt=$attempt")
                    appContext.sendBroadcast(Intent(ACTION_CONNECT_DISCOVERY_ATTEMPT).setPackage(appContext.packageName).putExtra(EXTRA_CONNECT_DISCOVERY_ATTEMPT, attempt))
                }
            },
            startAttempt = startAttempt
        )
    }

    private suspend fun openFreshAdbClient(fallbackPort: Int, keyProvider: FileKeyProvider): AdbClient? {
        val port = fallbackPort.takeIf { it in 1..65535 }
            ?: AdbPairingNotificationService.capturedConnectPort.takeIf { it in 1..65535 }
            ?: return null
        val hosts = connectCandidateHosts()
        for (host in hosts) {
            try {
                return AdbClient.connectTls(host, port, keyProvider)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w("TLS reconnect failed: ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    private suspend fun connectWithRetry(
        appContext: Context,
        connectPort: Int,
        keyProvider: FileKeyProvider,
        trackRecovery: Boolean = false,
        startAttempt: Int = 1,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        block: suspend (AdbClient, suspend () -> AdbClient?) -> PromotionResult
    ): PromotionResult {
        val hasExplicitPort = connectPort in 1..65535
        var effectiveConnectPort = resolveConnectPort(appContext, connectPort, trackRecovery, startAttempt, flowMode)
        if (effectiveConnectPort <= 0) {
            val timeoutErr = localizedString(appContext, R.string.provisioning_error_connect_port_timeout)
                ?: "Connect port discovery timed out after successful pairing"
            Timber.tag(TAG).e(timeoutErr)
            BlackBoxRecorder.recordPairing(appContext, "CONNECT_PORT_TIMEOUT", isSuccess = false, error = timeoutErr)
            return PromotionResult.Failure(timeoutErr, reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT)
        }
        Timber.tag(TAG).i("Connecting to discovered ADB service")
        var lastException: Exception? = null
        var connectedClient: AdbClient? = null
        var connectedPort = effectiveConnectPort
        var isRetry = false

        val localAddresses = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }.mapNotNull { it.hostAddress?.substringBefore('%') }.toSet()
        }.getOrDefault(emptySet())
        val targetHosts = connectCandidateHosts().filter { it == LOCALHOST || it.substringBefore('%') in localAddresses }
        val additionalPorts = if (hasExplicitPort) emptyList() else
            AdbPairingNotificationService.discoveredConnectCandidates()
                .filter { (_, host) -> host?.substringBefore('%') in localAddresses }
                .map { it.first }.filter { it in 1..65535 && it != effectiveConnectPort }.distinct()
        val endpoints = targetHosts.map { it to effectiveConnectPort } + additionalPorts.map { LOCALHOST to it }
        hostLoop@ for ((host, candidatePort) in endpoints) {
            effectiveConnectPort = candidatePort
            for (attempt in 1..2) {
                if (isRetry && !hasExplicitPort && candidatePort !in additionalPorts) {
                    effectiveConnectPort = AdbPairingNotificationService.capturedConnectPort.takeIf { it in 1..65535 }
                        ?: effectiveConnectPort
                }
                try {
                    Timber.tag(TAG).i("Connecting to ADB service (attempt $attempt)")
                    connectedClient = AdbClient.connectTls(host, effectiveConnectPort, keyProvider)
                    connectedPort = effectiveConnectPort
                    break@hostLoop
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastException = e
                    isRetry = true
                    Timber.tag(TAG).w("Connect attempt $attempt failed: ${e.javaClass.simpleName}")
                    if (attempt < 2) delay(500)
                }
            }
        }
        val client = connectedClient ?: throw (lastException ?: IllegalStateException("Failed to connect over TLS"))
        val reconnectProvider: suspend () -> AdbClient? = { openFreshAdbClient(connectedPort, keyProvider) }
        return client.use { block(it, reconnectProvider) }
    }

    private fun recordPromotionOutcome(appContext: Context, result: PromotionResult, durationMs: Long, afterCleanup: Boolean) {
        when (result) {
            is PromotionResult.Success -> {
                ProvisioningAckStore.clearAck(appContext)
                BlackBoxRecorder.recordPairing(appContext, if (afterCleanup) "PROMOTION_SUCCESS_AFTER_USER_CLEANUP" else "PROMOTION_SUCCESS", isSuccess = true, executionTimeMs = durationMs)
            }
            is PromotionResult.SecondaryUsersBlocking -> BlackBoxRecorder.recordPairing(
                appContext, "PROMOTION_PAUSED_SECONDARY_USERS", isSuccess = false, executionTimeMs = durationMs,
                details = "count=${result.users.size}, ids=${result.users.joinToString(",") { it.userId.toString() }}"
            )
            is PromotionResult.OemPermissionRequired -> BlackBoxRecorder.recordPairing(
                appContext, "PROMOTION_OEM_PERMISSION_REQUIRED", isSuccess = false, executionTimeMs = durationMs,
                details = "oemType=${result.oemType.name}", error = result.message
            )
            is PromotionResult.AccountsBlocking -> BlackBoxRecorder.recordPairing(
                appContext, "PROMOTION_PAUSED_ACCOUNTS_BLOCKING", isSuccess = false, executionTimeMs = durationMs,
                details = "count=${result.accountTypes.size}, types=${result.accountTypes.joinToString(",")}"
            )
            is PromotionResult.Failure -> BlackBoxRecorder.recordPairing(
                appContext, if (afterCleanup) "PROMOTION_FAILURE_AFTER_USER_CLEANUP" else "PROMOTION_FAILURE",
                isSuccess = false, executionTimeMs = durationMs, error = result.message
            )
        }
    }

    private fun recordSilentUpgradeOutcome(appContext: Context, result: PromotionResult, durationMs: Long) {
        when (result) {
            is PromotionResult.Success -> BlackBoxRecorder.recordPairing(
                appContext, "SILENT_UPGRADE_ADB_SUCCESS", isSuccess = true, executionTimeMs = durationMs
            )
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

    suspend fun executeZeroAccountPromotion(
        context: Context,
        client: AdbClient,
        adminComponent: String,
        userId: Int = 0,
        reconnectProvider: (suspend () -> AdbClient?)? = null,
        remainingBudgetMsProvider: () -> Long = { Long.MAX_VALUE }
    ): PromotionResult = AdbPromotionExecutor.executeZeroAccountPromotion(
        context, client, adminComponent, userId, reconnectProvider, remainingBudgetMsProvider
    )
}
