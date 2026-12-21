package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import android.os.Bundle
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

data class GuardianSelfControlUiState(
    val wardId: String = "",
    val currentPolicy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
    val isPushing: Boolean = false
)

sealed class GuardianSelfControlEvent {
    data class ShowToastRes(val resId: Int) : GuardianSelfControlEvent()
    data object RevertSwitchesToPolicy : GuardianSelfControlEvent()
}

/**
 * ViewModel managing supervisor-configured granular self-control permissions
 * and remote QR reset requests for a ward, surviving rotation and serializing pushes.
 */
class GuardianSelfControlSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    @VisibleForTesting
    internal var pushPolicyAction: (suspend (String, DevicePolicyBundle) -> Boolean)? = null

    @VisibleForTesting
    internal var mergeAndPushPatchAction: suspend (
        wardUid: String,
        fallbackPolicy: DevicePolicyBundle,
        transform: (DevicePolicyBundle) -> DevicePolicyBundle
    ) -> DevicePolicyBundle? = { wardUid, fallbackPolicy, transform ->
        val accountabilityRepo = AccountabilityRepository.getInstance(getApplication())
        policyRepository.mergeAndPushRemotePolicyPatch(
            wardUid = wardUid,
            fallbackPolicy = fallbackPolicy,
            guardianUidFallback = accountabilityRepo.getCachedUid(),
            guardianNameFallback = accountabilityRepo.getMyDisplayName(),
            transform = transform
        )
    }

    @VisibleForTesting
    internal var nowProvider: () -> Long = {
        TrustedTimeProvider.currentTimeMillis(getApplication())
    }

    private val workScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    private val _uiState = MutableStateFlow(GuardianSelfControlUiState())
    val uiState: StateFlow<GuardianSelfControlUiState> = _uiState.asStateFlow()

    private val _events = Channel<GuardianSelfControlEvent>(Channel.BUFFERED)
    val events: Flow<GuardianSelfControlEvent> = _events.receiveAsFlow()

    private val pushMutex = Mutex()
    private val pendingPushCount = AtomicInteger(0)
    private val listenerLock = Any()
    @Volatile
    private var policyListenerRegistration: ListenerRegistration? = null
    @Volatile
    private var isListenerDesired: Boolean = false
    private var isInitialized = false
    private var isRestoredFromSavedState = false

    fun initialize(wardId: String, initialPolicy: DevicePolicyBundle): Boolean {
        if (isInitialized) return false
        isInitialized = true
        _uiState.value = GuardianSelfControlUiState(
            wardId = wardId,
            currentPolicy = initialPolicy,
            isPushing = false
        )
        return true
    }

    fun restoreFromSavedState(state: Bundle) {
        if (isRestoredFromSavedState) return
        isRestoredFromSavedState = true
        restorePolicyState(
            savedWardId = state.getString(STATE_WARD_ID),
            savedPolicyJson = state.getString(STATE_POLICY_JSON)
        )
    }

    @VisibleForTesting
    internal fun restorePolicyState(savedWardId: String?, savedPolicyJson: String?) {
        val parsed = if (!savedPolicyJson.isNullOrBlank()) {
            DevicePolicyBundle.fromJsonOrNull(savedPolicyJson)
        } else {
            null
        }
        _uiState.update { current ->
            val restoredPolicy = if (parsed != null && parsed.version >= current.currentPolicy.version) {
                parsed
            } else {
                current.currentPolicy
            }
            current.copy(
                wardId = savedWardId?.takeIf { it.isNotBlank() } ?: current.wardId,
                currentPolicy = restoredPolicy
            )
        }
    }

    fun writeToSavedState(outState: Bundle) {
        val state = _uiState.value
        outState.putString(STATE_WARD_ID, state.wardId)
        outState.putString(STATE_POLICY_JSON, state.currentPolicy.toJson())
    }

    fun pushPolicyChange(updater: (DevicePolicyBundle) -> DevicePolicyBundle) {
        val currentWardId = _uiState.value.wardId
        if (currentWardId.isBlank()) return

        pendingPushCount.incrementAndGet()
        _uiState.update { it.copy(isPushing = true) }

        workScope.launch(ioDispatcher) {
            try {
                pushMutex.withLock {
                    val basePolicy = _uiState.value.currentPolicy
                    val now = nowProvider()
                    val customPush = pushPolicyAction
                    val pushedPolicy = withContext(NonCancellable) {
                        if (customPush != null) {
                            val updated = updater(basePolicy).copy(
                                version = basePolicy.version + 1,
                                updatedAt = now
                            )
                            if (customPush(currentWardId, updated)) updated else null
                        } else {
                            mergeAndPushPatchAction(currentWardId, basePolicy) { latest ->
                                updater(latest).copy(
                                    version = latest.version + 1,
                                    updatedAt = now
                                )
                            }
                        }
                    }
                    if (pushedPolicy != null) {
                        _uiState.update { it.copy(currentPolicy = pushedPolicy) }
                        _events.send(GuardianSelfControlEvent.ShowToastRes(R.string.toast_guardian_permissions_saved))
                    } else {
                        _events.send(GuardianSelfControlEvent.RevertSwitchesToPolicy)
                        _events.send(GuardianSelfControlEvent.ShowToastRes(R.string.toast_guardian_policy_save_failed))
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed pushing self-control policy change")
                _events.send(GuardianSelfControlEvent.RevertSwitchesToPolicy)
                _events.send(GuardianSelfControlEvent.ShowToastRes(R.string.toast_guardian_policy_save_failed))
            } finally {
                val remaining = pendingPushCount.decrementAndGet().coerceAtLeast(0)
                _uiState.update { it.copy(isPushing = remaining > 0) }
            }
        }
    }

    fun executeRemoteQrReset() = executeRemoteLockReset(DevicePolicyBundle.REMOTE_LOCK_RESET_ALL)

    fun executeRemoteLockReset(target: String = DevicePolicyBundle.REMOTE_LOCK_RESET_ALL) {
        val currentWardId = _uiState.value.wardId
        if (currentWardId.isBlank()) return

        val normalizedTarget = target.trim().ifBlank { DevicePolicyBundle.REMOTE_LOCK_RESET_ALL }
        val isAll = normalizedTarget.equals(DevicePolicyBundle.REMOTE_LOCK_RESET_ALL, ignoreCase = true)

        pendingPushCount.incrementAndGet()
        _uiState.update { it.copy(isPushing = true) }

        workScope.launch(ioDispatcher) {
            try {
                pushMutex.withLock {
                    val basePolicy = _uiState.value.currentPolicy
                    val now = nowProvider()
                    val customPush = pushPolicyAction
                    val pushedPolicy = withContext(NonCancellable) {
                        if (customPush != null) {
                            val updated = basePolicy.copy(
                                remoteSelfControlResetRequestedAt = now,
                                remoteSelfControlResetTarget = normalizedTarget,
                                version = basePolicy.version + 1,
                                updatedAt = now
                            )
                            if (customPush(currentWardId, updated)) updated else null
                        } else {
                            mergeAndPushPatchAction(currentWardId, basePolicy) { latest ->
                                latest.copy(
                                    remoteSelfControlResetRequestedAt = now,
                                    remoteSelfControlResetTarget = normalizedTarget,
                                    version = latest.version + 1,
                                    updatedAt = now
                                )
                            }
                        }
                    }
                    if (pushedPolicy != null) {
                        _uiState.update { it.copy(currentPolicy = pushedPolicy) }
                        val toastRes = if (isAll) {
                            R.string.toast_reset_ward_qr_success
                        } else {
                            R.string.toast_guardian_lock_reset_sent
                        }
                        _events.send(GuardianSelfControlEvent.ShowToastRes(toastRes))
                    } else {
                        _events.send(GuardianSelfControlEvent.ShowToastRes(R.string.toast_reset_ward_qr_failed))
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed executing remote lock reset (target=%s)", normalizedTarget)
                _events.send(GuardianSelfControlEvent.ShowToastRes(R.string.toast_reset_ward_qr_failed))
            } finally {
                val remaining = pendingPushCount.decrementAndGet().coerceAtLeast(0)
                _uiState.update { it.copy(isPushing = remaining > 0) }
            }
        }
    }

    fun startPolicyListener() {
        synchronized(listenerLock) {
            isListenerDesired = true
            val targetWardId = _uiState.value.wardId.trim()
            if (targetWardId.isBlank()) return
            policyListenerRegistration?.remove()
            policyListenerRegistration = null
            try {
                policyListenerRegistration = FirebaseFirestore.getInstance()
                    .collection("policies")
                    .document(targetWardId)
                    .addSnapshotListener { snapshot, error ->
                        if (!isListenerDesired) return@addSnapshotListener
                        if (error != null) {
                            Timber.tag(TAG).w(error, "Live policy listener error on GuardianSelfControlSettings")
                            return@addSnapshotListener
                        }
                        if (snapshot == null || !snapshot.exists()) return@addSnapshotListener
                        val data = snapshot.data ?: return@addSnapshotListener
                        applyLivePolicySnapshot(data)
                    }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed attaching live policy listener on GuardianSelfControlSettings")
            }
        }
    }

    @VisibleForTesting
    internal fun applyLivePolicySnapshot(remoteData: Map<String, Any?>) {
        val remote = DevicePolicyBundle.fromMap(remoteData)
        _uiState.update { current ->
            current.copy(
                currentPolicy = current.currentPolicy.copy(
                    wardActiveLockTypes = remote.wardActiveLockTypes,
                    wardLockCombinationMode = remote.wardLockCombinationMode,
                    wardTimeLockUnlockAtMs = remote.wardTimeLockUnlockAtMs,
                    wardEmergencyRecoveryLocks = remote.wardEmergencyRecoveryLocks,
                    wardLockedOptionIds = remote.wardLockedOptionIds,
                    wardActiveModesUpdatedAt = remote.wardActiveModesUpdatedAt
                )
            )
        }
    }

    fun stopPolicyListener() {
        synchronized(listenerLock) {
            isListenerDesired = false
            policyListenerRegistration?.remove()
            policyListenerRegistration = null
        }
    }

    override fun onCleared() {
        stopPolicyListener()
        super.onCleared()
    }

    companion object {
        private const val TAG = "GuardianSelfControlVM"
        private const val STATE_WARD_ID = "vm_state_ward_id"
        private const val STATE_POLICY_JSON = "vm_state_policy_json"
    }
}
