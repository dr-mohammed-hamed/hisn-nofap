package com.drmohammed.antiporn.plus.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.data.PlusApiException
import com.drmohammed.antiporn.plus.data.PlusConfigRepository
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.model.PlusAccountSnapshot
import com.drmohammed.antiporn.plus.model.PlusConfigSnapshot
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import com.drmohammed.antiporn.plus.model.PlusMeterBaseline
import com.drmohammed.antiporn.plus.model.PlusPlan
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

sealed interface HisnPlusFeedbackEvent {
    data class ShowMessage(
        val messageRes: Int,
        val isError: Boolean = false,
        val messageText: String? = null
    ) : HisnPlusFeedbackEvent
    data object RequestSubmitted : HisnPlusFeedbackEvent
    data object GiftRedeemed : HisnPlusFeedbackEvent
    data object VaultClaimed : HisnPlusFeedbackEvent
}

data class HisnPlusUiState(
    val account: PlusAccountSnapshot = PlusAccountSnapshot(),
    val configSnapshot: PlusConfigSnapshot = PlusConfigSnapshot(),
    val selectedPlanId: String = DEFAULT_PLAN_ID,
    val isSubmitting: Boolean = false,
    val isPullRefreshing: Boolean = false,
    val meterBaseline: PlusMeterBaseline = PlusMeterBaseline()
) {
    val selectedPlan: PlusPlan?
        get() {
            val enabled = configSnapshot.config.enabledPlans()
            return enabled.firstOrNull { it.id == selectedPlanId }
                ?: configSnapshot.config.defaultPlan()
                ?: enabled.firstOrNull()
        }

    companion object {
        const val DEFAULT_PLAN_ID = "quarterly_150"
    }
}

class HisnPlusViewModel(
    private val entitlementManager: PlusEntitlementManager,
    private val configRepository: PlusConfigRepository
) : ViewModel() {

    private val selectedPlanId = MutableStateFlow(
        configRepository.currentConfig().defaultPlan()?.id ?: HisnPlusUiState.DEFAULT_PLAN_ID
    )
    private val isSubmitting = MutableStateFlow(false)
    private val isPullRefreshing = MutableStateFlow(false)
    private val activePullRefreshCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val submitGate = AtomicBoolean(false)

    private val _feedbackEvents = Channel<HisnPlusFeedbackEvent>(Channel.BUFFERED)
    val feedbackEvents: Flow<HisnPlusFeedbackEvent> = _feedbackEvents.receiveAsFlow()

    val uiState: StateFlow<HisnPlusUiState> = combine(
        entitlementManager.snapshot,
        configRepository.snapshot,
        selectedPlanId,
        isSubmitting,
        isPullRefreshing
    ) { account, configSnap, planId, submitting, pullRefreshing ->
        HisnPlusUiState(
            account = account,
            configSnapshot = configSnap,
            selectedPlanId = planId,
            isSubmitting = submitting,
            isPullRefreshing = pullRefreshing,
            meterBaseline = entitlementManager.getMeterBaseline()
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = HisnPlusUiState(
            account = entitlementManager.snapshot.value,
            configSnapshot = configRepository.snapshot.value,
            selectedPlanId = selectedPlanId.value,
            meterBaseline = entitlementManager.getMeterBaseline()
        )
    )

    fun refreshAll(
        forceConfig: Boolean = false,
        forceEntitlement: Boolean = false,
        fromPullToRefresh: Boolean = false
    ) {
        viewModelScope.launch {
            if (fromPullToRefresh) {
                activePullRefreshCount.incrementAndGet()
                isPullRefreshing.value = true
            }
            try {
                coroutineScope {
                    launch {
                        try {
                            configRepository.refresh(force = forceConfig)
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Exception) {
                            Timber.tag(TAG).w(t, "Failed refreshing Plus config")
                        }
                    }
                    launch {
                        try {
                            entitlementManager.refreshFromServer(force = forceEntitlement)
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Exception) {
                            Timber.tag(TAG).w(t, "Failed refreshing Plus entitlement status")
                        }
                    }
                }
            } finally {
                if (fromPullToRefresh && activePullRefreshCount.decrementAndGet() <= 0) {
                    activePullRefreshCount.set(0)
                    isPullRefreshing.value = false
                }
            }
        }
    }

    fun getUnwelcomedActivation(): PlusEntitlementState.Active? =
        entitlementManager.getUnwelcomedActivation()

    fun markActivationWelcomed(licenseId: String, epoch: Int, onResult: ((Boolean) -> Unit)? = null) {
        viewModelScope.launch {
            val persisted = entitlementManager.markActivationWelcomed(licenseId, epoch)
            onResult?.invoke(persisted)
        }
    }

    fun selectPlan(planId: String) {
        selectedPlanId.value = planId
    }

    fun submitPaymentRequest(
        planId: String,
        channelId: String,
        amountEgp: Int,
        senderRef: String,
        note: String?,
        giftMode: PlusGiftMode,
        receiptBytes: ByteArray?,
        receiptMimeType: String?
    ) {
        if (!submitGate.compareAndSet(false, true)) return
        isSubmitting.value = true
        viewModelScope.launch {
            try {
                val currentConfig = configRepository.snapshot.value.config
                val result = entitlementManager.submitPaymentRequest(
                    planId = planId,
                    channelId = channelId,
                    amountEgp = amountEgp,
                    senderRef = senderRef,
                    note = note,
                    giftMode = giftMode,
                    receiptBytes = receiptBytes,
                    receiptMimeType = receiptMimeType,
                    meterSupportersCount = currentConfig.transparencyMeter.activeSupportersCount,
                    meterConfigUpdatedAtMs = currentConfig.updatedAtMs
                )
                result.onSuccess {
                    _feedbackEvents.trySend(HisnPlusFeedbackEvent.RequestSubmitted)
                }.onFailure { err ->
                    Timber.tag(TAG).w(err, "Payment confirmation submit failed")
                    _feedbackEvents.trySend(
                        buildErrorMessage(err, R.string.plus_sheet_submit_failed)
                    )
                }
            } finally {
                isSubmitting.value = false
                submitGate.set(false)
            }
        }
    }

    fun redeemGiftCode(code: String) {
        if (!submitGate.compareAndSet(false, true)) return
        isSubmitting.value = true
        viewModelScope.launch {
            try {
                val result = entitlementManager.redeemGiftCode(code.trim().uppercase())
                result.onSuccess {
                    _feedbackEvents.trySend(HisnPlusFeedbackEvent.GiftRedeemed)
                }.onFailure { err ->
                    Timber.tag(TAG).w(err, "Gift code redemption failed")
                    _feedbackEvents.trySend(
                        buildErrorMessage(err, R.string.plus_redeem_failed)
                    )
                }
            } finally {
                isSubmitting.value = false
                submitGate.set(false)
            }
        }
    }

    fun claimGiftVault() {
        if (!submitGate.compareAndSet(false, true)) return
        isSubmitting.value = true
        viewModelScope.launch {
            try {
                val result = entitlementManager.claimGiftVault()
                result.onSuccess {
                    _feedbackEvents.trySend(HisnPlusFeedbackEvent.VaultClaimed)
                }.onFailure { err ->
                    Timber.tag(TAG).w(err, "Gift vault claim failed")
                    _feedbackEvents.trySend(
                        buildErrorMessage(err, R.string.plus_sheet_submit_failed)
                    )
                }
            } finally {
                isSubmitting.value = false
                submitGate.set(false)
            }
        }
    }

    private fun buildErrorMessage(err: Throwable, fallbackRes: Int): HisnPlusFeedbackEvent.ShowMessage {
        val apiErr = err as? PlusApiException
        val isArabic = Locale.getDefault().language.startsWith("ar")
        val serverMsg = if (isArabic) {
            apiErr?.messageAr?.takeIf { it.isNotBlank() }
        } else {
            apiErr?.messageEn?.takeIf { it.isNotBlank() }
        }
        return HisnPlusFeedbackEvent.ShowMessage(
            messageRes = fallbackRes,
            isError = true,
            messageText = serverMsg ?: apiErr?.errorCode?.takeIf { it.isNotBlank() && !it.startsWith("http_") }
        )
    }

    companion object {
        private const val TAG = "Hisn_PlusVM"
    }
}
