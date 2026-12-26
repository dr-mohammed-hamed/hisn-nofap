package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.data.PlusApiClient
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
    private val installIdProvider: PlusInstallIdProvider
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
                            giftVaultAvailable = remote.giftVaultAvailable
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
                    giftVaultAvailable = remote.giftVaultAvailable
                )

                val updated = entitlementStore.currentSnapshot().copy(isRefreshing = false)
                _snapshot.value = updated
                handleDowngradeIfNeeded(updated.isPlusActive)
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
        receiptMimeType: String? = null
    ): Result<PlusSubmitRequestResult> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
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
            result.getOrNull()?.let { submitted ->
                entitlementStore.savePendingRequest(submitted.request)
                _snapshot.value = entitlementStore.currentSnapshot().copy(
                    isRefreshing = _snapshot.value.isRefreshing
                )
            }
            result
        }
    }

    suspend fun redeemGiftCode(code: String): Result<PlusAccountSnapshot> =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val remote = apiClient.redeemGiftCode(code).getOrElse { return@withLock Result.failure(it) }
                val verify = entitlementStore.saveVerifiedToken(remote.token)
                if (verify is TokenVerificationResult.Invalid) {
                    return@withLock Result.failure(IllegalStateException("Gift token verification failed: ${verify.reason}"))
                }
                val updated = entitlementStore.currentSnapshot().copy(
                    isRefreshing = _snapshot.value.isRefreshing
                )
                _snapshot.value = updated
                notifyEntitlementChangedIfNeeded(updated.isPlusActive)
                Result.success(updated)
            }
        }

    suspend fun claimGiftVault(): Result<PlusAccountSnapshot> =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                installIdProvider.recordDeviceOwnerActivatedIfNeeded()
                val doAgeDays = installIdProvider.computeDeviceOwnerAgeDays()
                val remote = apiClient.claimGiftVault(doAgeDays).getOrElse { return@withLock Result.failure(it) }
                val verify = entitlementStore.saveVerifiedToken(remote.token)
                if (verify is TokenVerificationResult.Invalid) {
                    return@withLock Result.failure(IllegalStateException("Vault token verification failed: ${verify.reason}"))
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
                Result.success(updated)
            }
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

    companion object {
        private const val TAG = "Hisn_PlusManager"
    }
}
