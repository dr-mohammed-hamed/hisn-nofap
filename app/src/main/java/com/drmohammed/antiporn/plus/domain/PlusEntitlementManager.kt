package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.data.PlusApiClient
import com.drmohammed.antiporn.plus.data.PlusApiException
import com.drmohammed.antiporn.plus.data.PlusEntitlementStore
import com.drmohammed.antiporn.plus.data.PlusInstallIdProvider
import com.drmohammed.antiporn.plus.data.PlusSubmitRequestResult
import com.drmohammed.antiporn.plus.data.TokenVerificationResult
import com.drmohammed.antiporn.plus.model.PlusAccountSnapshot
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Central Single Source of Truth for Hisn Plus entitlement state, verification, and sync.
 * Manages optional expiry downgrade listeners (for branding, app icon, and widget resets).
 */
class PlusEntitlementManager(
    private val entitlementStore: PlusEntitlementStore,
    private val apiClient: PlusApiClient,
    private val installIdProvider: PlusInstallIdProvider,
    private val onPendingStateChanged: (isPending: Boolean, submittedAtMs: Long) -> Unit = { _, _ -> },
    private val onBecameActive: () -> Unit = {},
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val mutationMutex = Mutex()

    private val _snapshot = MutableStateFlow(entitlementStore.currentSnapshot())
    val snapshot: StateFlow<PlusAccountSnapshot> = _snapshot.asStateFlow()

    private val expiryDowngradeListeners = CopyOnWriteArrayList<() -> Unit>()
    private val entitlementChangedListeners = CopyOnWriteArrayList<() -> Unit>()

    private val lastKnownActive = AtomicBoolean(_snapshot.value.isPlusActive)

    fun registerExpiryDowngradeListener(listener: () -> Unit) {
        expiryDowngradeListeners.addIfAbsent(listener)
    }

    fun unregisterExpiryDowngradeListener(listener: () -> Unit) {
        expiryDowngradeListeners.remove(listener)
    }

    fun registerEntitlementChangedListener(listener: () -> Unit) {
        entitlementChangedListeners.addIfAbsent(listener)
    }

    fun unregisterEntitlementChangedListener(listener: () -> Unit) {
        entitlementChangedListeners.remove(listener)
    }

    fun isPlusActiveNow(): Boolean {
        val active = entitlementStore.isPlusActiveNow()
        handleDowngradeIfNeeded(active)
        return active
    }

    fun getActiveTokenForApi(): String? {
        val token = entitlementStore.getActiveTokenForApi()
        handleDowngradeIfNeeded(token != null)
        return token
    }

    fun hasPendingPaymentRequest(): Boolean {
        val snap = _snapshot.value
        return snap.state is PlusEntitlementState.PendingReview ||
            snap.latestRequest?.status.equals("PENDING", ignoreCase = true)
    }

    fun getUnwelcomedActivation(): PlusEntitlementState.Active? =
        entitlementStore.getUnwelcomedActiveEntitlement()

    fun getMeterBaseline() = entitlementStore.getMeterBaseline()

    suspend fun markActivationWelcomed(licenseId: String, epoch: Int): Boolean =
        entitlementStore.markActivationWelcomed(licenseId, epoch)

    suspend fun refreshFromServer(force: Boolean = false): Result<PlusAccountSnapshot> =
        withContext(Dispatchers.IO) {
            if (!force) {
                if (!mutationMutex.tryLock()) {
                    return@withContext Result.success(_snapshot.value)
                }
            } else {
                mutationMutex.lock()
            }
            try {
                val wasActive = _snapshot.value.isPlusActive
                _snapshot.value = _snapshot.value.copy(isRefreshing = true)
                installIdProvider.recordDeviceOwnerActivatedIfNeeded()
                val doAgeDays = installIdProvider.computeDeviceOwnerAgeDays()

                val remoteResult = apiClient.fetchEntitlementStatus(doAgeDays)
                val remote = remoteResult.getOrNull()
                if (remote == null) {
                    val updated = entitlementStore.currentSnapshot().copy(isRefreshing = false)
                    _snapshot.value = updated
                    handleDowngradeIfNeeded(updated.isPlusActive)
                    return@withContext Result.failure(
                        remoteResult.exceptionOrNull() ?: IllegalStateException("Sync failed")
                    )
                }

                if (!remote.token.isNullOrBlank()) {
                    val verify = entitlementStore.saveVerifiedToken(remote.token)
                    if (verify is TokenVerificationResult.Invalid) {
                        Timber.tag(TAG).w("Server returned invalid Plus token: %s", verify.reason)
                        if (!remote.active) {
                            entitlementStore.clearToken()
                        }
                        entitlementStore.updateSyncMetadata(
                            latestRequest = remote.latestRequest,
                            giftVaultAvailable = remote.giftVaultAvailable,
                            trialEligible = remote.trialEligible
                        )
                        val updated = entitlementStore.currentSnapshot().copy(isRefreshing = false)
                        _snapshot.value = updated
                        handleDowngradeIfNeeded(updated.isPlusActive)
                        return@withContext Result.failure(
                            IllegalStateException("Remote token verification failed: ${verify.reason}")
                        )
                    }
                } else if (!remote.active) {
                    entitlementStore.clearToken()
                }

                entitlementStore.updateSyncMetadata(
                    latestRequest = remote.latestRequest,
                    giftVaultAvailable = remote.giftVaultAvailable,
                    trialEligible = remote.trialEligible
                )

                val preliminarySnapshot = entitlementStore.currentSnapshot()
                val latestStatus = preliminarySnapshot.latestRequest?.status
                val isPendingNow = !preliminarySnapshot.isPlusActive &&
                    latestStatus.equals("PENDING", ignoreCase = true)
                if (!preliminarySnapshot.isPlusActive && !isPendingNow) {
                    entitlementStore.clearMeterBaseline()
                }

                val updated = entitlementStore.currentSnapshot().copy(isRefreshing = false)
                _snapshot.value = updated
                handleDowngradeIfNeeded(updated.isPlusActive)
                if (!wasActive && updated.isPlusActive) {
                    safeInvokeCallback("onBecameActive", onBecameActive)
                }
                if (isPendingNow) {
                    var submittedAt = entitlementStore.getMeterBaseline().submittedAtMs
                    if (submittedAt <= 0L) {
                        submittedAt = nowMsProvider()
                        val existing = entitlementStore.getMeterBaseline()
                        entitlementStore.saveMeterBaseline(
                            supportersCount = existing.supportersCountAtSubmit,
                            configUpdatedAtMs = existing.configUpdatedAtSubmitMs,
                            submittedAtMs = submittedAt
                        )
                    }
                    safeInvokePendingCallback(true, submittedAt)
                } else {
                    safeInvokePendingCallback(false, 0L)
                }
                Result.success(updated)
            } finally {
                val latest = entitlementStore.currentSnapshot().copy(isRefreshing = false)
                _snapshot.value = latest
                mutationMutex.unlock()
            }
        }

    suspend fun submitPaymentRequest(
        planId: String,
        channelId: String,
        amountEgp: Int,
        senderRef: String,
        note: String? = null,
        giftMode: PlusGiftMode = PlusGiftMode.SELF,
        receiptBytes: ByteArray? = null,
        receiptMimeType: String? = null,
        meterSupportersCount: Int = -1,
        meterConfigUpdatedAtMs: Long = -1L,
        submittedAtMs: Long = nowMsProvider()
    ): Result<PlusSubmitRequestResult> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val wasActive = _snapshot.value.isPlusActive
            val result = apiClient.submitPaymentRequest(
                planId = planId,
                channelId = channelId,
                amountEgp = amountEgp,
                senderRef = senderRef,
                note = note,
                giftMode = giftMode,
                receiptBytes = receiptBytes,
                receiptMimeType = receiptMimeType
            )
            var finalResult = result
            result.getOrNull()?.let { submitted ->
                entitlementStore.savePendingRequest(submitted.request)
                val provisionalSaved = if (!submitted.provisionalToken.isNullOrBlank()) {
                    entitlementStore.saveVerifiedToken(submitted.provisionalToken) is TokenVerificationResult.Valid
                } else {
                    false
                }
                if (submitted.instantActivationGranted && !provisionalSaved) {
                    finalResult = Result.success(
                        submitted.copy(
                            instantActivationGranted = false,
                            provisionalToken = null
                        )
                    )
                }
                val isPersonalActivation = giftMode == PlusGiftMode.SELF && !wasActive
                val existingBaseline = entitlementStore.getMeterBaseline()
                entitlementStore.saveMeterBaseline(
                    supportersCount = if (isPersonalActivation) meterSupportersCount else existingBaseline.supportersCountAtSubmit,
                    configUpdatedAtMs = if (isPersonalActivation) meterConfigUpdatedAtMs else existingBaseline.configUpdatedAtSubmitMs,
                    submittedAtMs = submittedAtMs
                )
                val updated = entitlementStore.currentSnapshot().copy(
                    isRefreshing = _snapshot.value.isRefreshing
                )
                _snapshot.value = updated
                notifyEntitlementChangedIfNeeded(updated.isPlusActive)
                if (!wasActive && updated.isPlusActive) {
                    safeInvokeCallback("onBecameActive", onBecameActive)
                }
                if (!wasActive) {
                    safeInvokePendingCallback(true, submittedAtMs)
                }
            }
            finalResult
        }
    }

    suspend fun redeemGiftCode(code: String): Result<PlusAccountSnapshot> =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val wasActive = _snapshot.value.isPlusActive
                val wasPendingSelf = !wasActive &&
                    _snapshot.value.latestRequest?.status.equals("PENDING", ignoreCase = true) &&
                    _snapshot.value.latestRequest?.giftMode == PlusGiftMode.SELF
                val remote = apiClient.redeemGiftCode(code).getOrElse { return@withLock Result.failure(it) }
                val verify = entitlementStore.saveVerifiedToken(remote.token)
                if (verify is TokenVerificationResult.Invalid) {
                    return@withLock Result.failure(IllegalStateException("Gift token verification failed: ${verify.reason}"))
                }
                if (!wasPendingSelf) {
                    entitlementStore.clearMeterBaseline()
                }
                val updated = entitlementStore.currentSnapshot().copy(
                    isRefreshing = _snapshot.value.isRefreshing
                )
                _snapshot.value = updated
                notifyEntitlementChangedIfNeeded(updated.isPlusActive)
                if (!wasActive && updated.isPlusActive) {
                    safeInvokeCallback("onBecameActive", onBecameActive)
                }
                safeInvokePendingCallback(false, 0L)
                Result.success(updated)
            }
        }

    suspend fun claimGiftVault(): Result<PlusAccountSnapshot> =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val wasActive = _snapshot.value.isPlusActive
                val wasPendingSelf = !wasActive &&
                    _snapshot.value.latestRequest?.status.equals("PENDING", ignoreCase = true) &&
                    _snapshot.value.latestRequest?.giftMode == PlusGiftMode.SELF
                installIdProvider.recordDeviceOwnerActivatedIfNeeded()
                val doAgeDays = installIdProvider.computeDeviceOwnerAgeDays()
                val remote = apiClient.claimGiftVault(doAgeDays).getOrElse { return@withLock Result.failure(it) }
                val verify = entitlementStore.saveVerifiedToken(remote.token)
                if (verify is TokenVerificationResult.Invalid) {
                    return@withLock Result.failure(IllegalStateException("Vault token verification failed: ${verify.reason}"))
                }
                if (!wasPendingSelf) {
                    entitlementStore.clearMeterBaseline()
                }
                val freshLatestRequest = entitlementStore.currentSnapshot().latestRequest
                entitlementStore.updateSyncMetadata(
                    latestRequest = freshLatestRequest,
                    giftVaultAvailable = false
                )
                val updated = entitlementStore.currentSnapshot().copy(
                    isRefreshing = _snapshot.value.isRefreshing
                )
                _snapshot.value = updated
                notifyEntitlementChangedIfNeeded(updated.isPlusActive)
                if (!wasActive && updated.isPlusActive) {
                    safeInvokeCallback("onBecameActive", onBecameActive)
                }
                safeInvokePendingCallback(false, 0L)
                Result.success(updated)
            }
        }

    suspend fun startFreeTrial(): Result<PlusAccountSnapshot> =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val wasActive = _snapshot.value.isPlusActive
                val remote = apiClient.startFreeTrial().getOrElse { error ->
                    val code = (error as? PlusApiException)?.errorCode
                    if (code == "trial_already_used" || code == "trial_ineligible") {
                        val current = entitlementStore.currentSnapshot()
                        entitlementStore.updateSyncMetadata(
                            latestRequest = current.latestRequest,
                            giftVaultAvailable = current.giftVaultAvailable,
                            trialEligible = false
                        )
                        _snapshot.value = entitlementStore.currentSnapshot().copy(
                            isRefreshing = _snapshot.value.isRefreshing
                        )
                    }
                    return@withLock Result.failure(error)
                }
                val verify = entitlementStore.saveVerifiedToken(remote.token)
                if (verify is TokenVerificationResult.Invalid) {
                    return@withLock Result.failure(IllegalStateException("Trial token verification failed: ${verify.reason}"))
                }
                val freshLatestRequest = entitlementStore.currentSnapshot().latestRequest
                entitlementStore.updateSyncMetadata(
                    latestRequest = freshLatestRequest,
                    giftVaultAvailable = entitlementStore.currentSnapshot().giftVaultAvailable,
                    trialEligible = false
                )
                val updated = entitlementStore.currentSnapshot().copy(
                    isRefreshing = _snapshot.value.isRefreshing
                )
                _snapshot.value = updated
                notifyEntitlementChangedIfNeeded(updated.isPlusActive)
                if (!wasActive && updated.isPlusActive) {
                    safeInvokeCallback("onBecameActive", onBecameActive)
                }
                Result.success(updated)
            }
        }

    suspend fun dismissTrialExpiredPrompt(): Boolean =
        withContext(Dispatchers.IO) {
            val committed = entitlementStore.dismissTrialExpiredPrompt()
            _snapshot.value = entitlementStore.currentSnapshot().copy(
                isRefreshing = _snapshot.value.isRefreshing
            )
            committed
        }

    private fun handleDowngradeIfNeeded(isActiveNow: Boolean) {
        val wasActive = lastKnownActive.getAndSet(isActiveNow)
        if (wasActive != isActiveNow || _snapshot.value.isPlusActive != isActiveNow) {
            _snapshot.value = entitlementStore.currentSnapshot().copy(
                isRefreshing = _snapshot.value.isRefreshing
            )
        }
        if (wasActive && !isActiveNow) {
            Timber.tag(TAG).i("Plus entitlement expired past grace window; invoking %d downgrade listeners", expiryDowngradeListeners.size)
            for (listener in expiryDowngradeListeners) {
                try {
                    listener()
                } catch (t: Throwable) {
                    Timber.tag(TAG).w(t, "Error in Plus expiry downgrade listener")
                }
            }
            dispatchEntitlementChanged()
        } else if (!wasActive && isActiveNow) {
            dispatchEntitlementChanged()
        }
    }

    private fun notifyEntitlementChangedIfNeeded(isActiveNow: Boolean) {
        val wasActive = lastKnownActive.getAndSet(isActiveNow)
        if (wasActive != isActiveNow) {
            dispatchEntitlementChanged()
        }
    }

    private fun dispatchEntitlementChanged() {
        for (listener in entitlementChangedListeners) {
            try {
                listener()
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Error in Plus entitlement changed listener")
            }
        }
    }

    private fun safeInvokeCallback(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Error in Plus callback %s", name)
        }
    }

    private fun safeInvokePendingCallback(isPending: Boolean, submittedAtMs: Long) {
        try {
            onPendingStateChanged(isPending, submittedAtMs)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Error in Plus callback onPendingStateChanged")
        }
    }

    companion object {
        private const val TAG = "Hisn_PlusManager"
    }
}
