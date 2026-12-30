package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Encapsulates temporary 15-minute pairing sessions, UID-change auto-refresh,
 * and countdown lifecycle for [AccountabilityViewModel].
 */
internal class AccountabilityPairingDelegate(
    private val appProvider: () -> Application,
    private val scope: CoroutineScope,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
    private val mainDispatcherProvider: () -> CoroutineDispatcher,
    private val accountabilityRepo: AccountabilityRepository,
    private val uiState: MutableStateFlow<AccountabilityUiState>,
    private val pairingCodeAutoRefreshedPending: MutableStateFlow<Boolean>,
    private val policyProvider: () -> (suspend () -> DevicePolicyBundle),
    private val startFirestoreSyncAction: () -> (() -> Unit),
    private val rollbackCloudSyncAction: () -> (suspend (Application) -> Unit),
    private val logError: (String, Throwable?) -> Unit
) {
    private val pairingSessionMutex = Mutex()
    private val activePairingGenerations = AtomicInteger(0)
    private val pairingRequestVersion = AtomicLong(0L)

    @Volatile
    private var loadPairingCodeJob: Job? = null
    private var pairingCountdownJob: Job? = null

    fun observeUidChanges() {
        scope.launch(ioDispatcherProvider()) {
            try {
                accountabilityRepo.uidChangedFlow.collect { (_, newUid) ->
                    val app = appProvider()
                    val currentState = uiState.value
                    val activeSession = CloudSyncManager.getActivePairingSession(app)
                    val isCodeLocked = currentState.isPairingCodeLocked ||
                        currentState.myPairingCode == AccountabilityRepository.CODE_LOCKED
                    val hasDisplayedCode = currentState.isTemporaryPairingActive ||
                        (currentState.wards.isEmpty() &&
                            currentState.myPairingCode.isNotBlank() &&
                            currentState.myPairingCode != PLACEHOLDER_CODE &&
                            !isCodeLocked)
                    val hasStaleSession = activeSession != null &&
                        activeSession.ownerUid != null &&
                        activeSession.ownerUid != newUid
                    if (!currentState.isSupervised && !isCodeLocked && (hasDisplayedCode || hasStaleSession)) {
                        if (CloudSyncManager.isCloudSyncEnabled(app)) {
                            startTemporaryPairingSession { result ->
                                if (result.isSuccess && result.getOrNull() != AccountabilityRepository.CODE_LOCKED) {
                                    pairingCodeAutoRefreshedPending.value = true
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logError("Failed observing uidChangedFlow", e)
            }
        }
    }

    fun loadPairingCode() {
        loadPairingCodeJob?.cancel()
        loadPairingCodeJob = scope.launch(ioDispatcherProvider()) {
            pairingSessionMutex.withLock {
                val app = appProvider()
                val isCloudEnabled = CloudSyncManager.isCloudSyncEnabled(app)
                val activeSession = CloudSyncManager.getActivePairingSession(app)
                val mainDispatcher = mainDispatcherProvider()

                if (activeSession != null) {
                    withContext(mainDispatcher) {
                        uiState.update {
                            it.copy(
                                isCloudSyncEnabled = isCloudEnabled, isTemporaryPairingActive = true,
                                myPairingCode = activeSession.code, pairingExpiresAt = activeSession.expiresAt
                            )
                        }
                        startPairingTicker(activeSession.expiresAt)
                    }
                    return@withLock
                }
                if (!isCloudEnabled) {
                    withContext(mainDispatcher) {
                        cancelPairingCountdown()
                        uiState.update {
                            it.copy(
                                isCloudSyncEnabled = false, isTemporaryPairingActive = false,
                                myPairingCode = "", pairingExpiresAt = 0L, pairingRemainingMs = 0L
                            )
                        }
                    }
                    return@withLock
                }
                try {
                    if (policyProvider().invoke().isSupervised) {
                        withContext(mainDispatcher) {
                            cancelPairingCountdown()
                            uiState.update {
                                it.copy(
                                    isCloudSyncEnabled = isCloudEnabled, isPairingCodeLocked = true,
                                    myPairingCode = PLACEHOLDER_CODE
                                )
                            }
                        }
                        return@withLock
                    }
                    if (accountabilityRepo.getWards().isNotEmpty()) {
                        withContext(mainDispatcher) {
                            cancelPairingCountdown()
                            uiState.update {
                                it.copy(
                                    isCloudSyncEnabled = isCloudEnabled, isTemporaryPairingActive = false,
                                    myPairingCode = "", pairingExpiresAt = 0L, pairingRemainingMs = 0L
                                )
                            }
                        }
                        return@withLock
                    }
                    val code = accountabilityRepo.getOrCreateMyPairingCode()
                    val session = CloudSyncManager.getActivePairingSession(app)
                    withContext(mainDispatcher) {
                        uiState.update {
                            it.copy(
                                isCloudSyncEnabled = isCloudEnabled, myPairingCode = code,
                                isPairingCodeLocked = (code == AccountabilityRepository.CODE_LOCKED),
                                isTemporaryPairingActive = session != null, pairingExpiresAt = session?.expiresAt ?: 0L
                            )
                        }
                        if (session != null) startPairingTicker(session.expiresAt) else cancelPairingCountdown()
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logError("Failed loading pairing code", e)
                    withContext(mainDispatcher) {
                        uiState.update { it.copy(isCloudSyncEnabled = isCloudEnabled, myPairingCode = PLACEHOLDER_CODE) }
                    }
                }
            }
        }
    }

    fun startTemporaryPairingSession(onComplete: (Result<String>) -> Unit) {
        loadPairingCodeJob?.cancel()
        cancelPairingCountdown()
        val requestVersion = pairingRequestVersion.incrementAndGet()
        activePairingGenerations.incrementAndGet()
        uiState.update { it.copy(isGeneratingPairingCode = true) }
        scope.launch(ioDispatcherProvider()) {
            val mainDispatcher = mainDispatcherProvider()
            var callbackResult: Result<String>? = null
            try {
                pairingSessionMutex.withLock {
                    if (pairingRequestVersion.get() != requestVersion) {
                        callbackResult = Result.failure(CancellationException("Superseded by newer pairing request"))
                        return@withLock
                    }
                    val app = appProvider()
                    try {
                        if (!CloudSyncManager.isCloudSyncEnabled(app)) {
                            CloudSyncManager.setCloudSyncEnabled(app, true)
                            startFirestoreSyncAction().invoke()
                        }
                        val code = accountabilityRepo.getOrCreateMyPairingCode()
                        if (pairingRequestVersion.get() != requestVersion) {
                            if (code != AccountabilityRepository.CODE_LOCKED) {
                                try {
                                    accountabilityRepo.cancelMyPairingCode()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    logError("Failed cancelling superseded pairing code", e)
                                }
                            }
                            callbackResult = Result.failure(CancellationException("Superseded by newer pairing request"))
                            return@withLock
                        }
                        if (code == AccountabilityRepository.CODE_LOCKED) {
                            withContext(mainDispatcher) {
                                cancelPairingCountdown()
                                uiState.update {
                                    it.copy(
                                        isPairingCodeLocked = true,
                                        isTemporaryPairingActive = false,
                                        myPairingCode = code,
                                        pairingExpiresAt = 0L,
                                        pairingRemainingMs = 0L
                                    )
                                }
                            }
                            callbackResult = Result.success(code)
                            return@withLock
                        }
                        val session = CloudSyncManager.getActivePairingSession(app)
                        val expiresAt = session?.expiresAt
                            ?: (TrustedTimeProvider.currentTimeMillis(app) + PAIRING_SESSION_DURATION_MS)
                        withContext(mainDispatcher) {
                            uiState.update {
                                it.copy(
                                    isCloudSyncEnabled = true,
                                    isTemporaryPairingActive = true,
                                    myPairingCode = code,
                                    pairingExpiresAt = expiresAt
                                )
                            }
                            startPairingTicker(expiresAt)
                        }
                        callbackResult = Result.success(code)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logError("Failed starting temporary pairing session", e)
                        rollbackCloudSyncAction().invoke(app)
                        val cloudStillEnabled = CloudSyncManager.isCloudSyncEnabled(app)
                        withContext(mainDispatcher) {
                            cancelPairingCountdown()
                            uiState.update {
                                it.copy(
                                    isTemporaryPairingActive = false,
                                    myPairingCode = "",
                                    pairingExpiresAt = 0L,
                                    pairingRemainingMs = 0L,
                                    isCloudSyncEnabled = cloudStillEnabled
                                )
                            }
                        }
                        callbackResult = Result.failure(e)
                    }
                }
            } finally {
                if (activePairingGenerations.decrementAndGet() == 0) {
                    withContext(NonCancellable + mainDispatcher) {
                        uiState.update { it.copy(isGeneratingPairingCode = false) }
                    }
                }
            }
            callbackResult?.let { result ->
                withContext(mainDispatcher) { onComplete(result) }
            }
        }
    }

    fun cancelTemporaryPairingSession(onComplete: ((Boolean) -> Unit)? = null) {
        pairingRequestVersion.incrementAndGet()
        loadPairingCodeJob?.cancel()
        cancelPairingCountdown()
        scope.launch(ioDispatcherProvider()) {
            pairingSessionMutex.withLock {
                var cancelledOk = false
                try {
                    val result = accountabilityRepo.cancelMyPairingCode()
                    cancelledOk = result.isSuccess
                    result.exceptionOrNull()?.let { logError("Failed cancelling temporary pairing session", it) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logError("Failed cancelling temporary pairing session", e)
                } finally {
                    val cloudStillEnabled = CloudSyncManager.isCloudSyncEnabled(appProvider())
                    withContext(NonCancellable + mainDispatcherProvider()) {
                        uiState.update {
                            it.copy(
                                isTemporaryPairingActive = false,
                                myPairingCode = "",
                                pairingExpiresAt = 0L,
                                pairingRemainingMs = 0L,
                                isCloudSyncEnabled = cloudStillEnabled
                            )
                        }
                        onComplete?.invoke(cancelledOk)
                    }
                }
            }
        }
    }

    fun cancelPairingCountdown() {
        pairingCountdownJob?.cancel()
        pairingCountdownJob = null
    }

    fun clear() {
        loadPairingCodeJob?.cancel()
        loadPairingCodeJob = null
        cancelPairingCountdown()
    }

    private fun startPairingTicker(expiresAt: Long) {
        pairingCountdownJob?.cancel()
        val app = appProvider()
        pairingCountdownJob = scope.launch(mainDispatcherProvider()) {
            while (isActive) {
                val remainingMs = (expiresAt - TrustedTimeProvider.currentTimeMillis(app)).coerceAtLeast(0L)
                uiState.update { it.copy(pairingRemainingMs = remainingMs) }
                if (remainingMs <= 0L) {
                    cancelTemporaryPairingSession()
                    break
                }
                delay(1000L)
            }
        }
    }

    companion object {
        private const val PLACEHOLDER_CODE = "------"
        private const val PAIRING_SESSION_DURATION_MS = 15L * 60L * 1000L
    }
}
