package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * HMAC-SHA256 signed local store for per-target Guardian Approval request state, active
 * persistent single-use ready grants, and bounded consumed nonces for replay defense.
 */
class GuardianApprovalGrantStore @VisibleForTesting internal constructor(
    private val prefs: SharedPreferences,
    private val signer: LockPayloadSigner,
    private val trustedTimeProvider: () -> Long,
    private val isTrustedTimeProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long,
    private val onTamperDetected: (String) -> Unit = {},
    private val guard: Any = Any()
) {
    constructor(context: Context) : this(
        context = context,
        signer = AndroidKeyStoreLockHmacSigner(),
        onTamperDetected = {}
    )

    internal constructor(
        context: Context,
        signer: LockPayloadSigner,
        onTamperDetected: (String) -> Unit = {}
    ) : this(
        prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        signer = signer,
        trustedTimeProvider = { TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context) },
        isTrustedTimeProvider = { TrustedTimeProvider.isTrusted() },
        elapsedRealtimeProvider = { SystemClock.elapsedRealtime() },
        onTamperDetected = onTamperDetected
    )

    data class TargetApprovalState(
        val requestStatus: UnlockRequestStatus,
        val requestedAtMs: Long = 0L,
        val decidedAtMs: Long = 0L,
        val resolutionType: UnlockResolutionType? = null,
        val grantNonce: String? = null,
        val grantDurationMs: Long = GuardianApprovalBounds.READY_WINDOW_MS,
        val readyWindowExpiresAtTrustedMs: Long = 0L,
        val readyWindowExpiresAtElapsedMs: Long = 0L,
        val isOfflineMonotonic: Boolean = false
    )

    private data class StorePayload(
        val targets: MutableMap<String, TargetApprovalState> = mutableMapOf(),
        val consumedNonces: MutableList<String> = mutableListOf()
    )

    private val evaluator = GuardianApprovalEvaluator()
    private val _stateVersion = MutableStateFlow(0L)
    val stateVersion: StateFlow<Long> = _stateVersion.asStateFlow()

    @Volatile
    private var cachedPayload: StorePayload? = null
    private var isSelfWriting = false

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_PAYLOAD_JSON ||
            key == KEY_PAYLOAD_HMAC ||
            key == KEY_PAYLOAD_JSON_BACKUP ||
            key == KEY_PAYLOAD_HMAC_BACKUP ||
            key == KEY_CONSUMED_NONCES_BACKUP ||
            key == KEY_CONSUMED_NONCES_HMAC ||
            key == null
        ) {
            synchronized(guard) {
                if (!isSelfWriting) cachedPayload = null
            }
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
    }

    private fun <T> withLockedPayload(block: (MutableList<String>) -> T): T {
        val tamperMessages = mutableListOf<String>()
        val result = synchronized(guard) {
            block(tamperMessages)
        }
        tamperMessages.forEach { onTamperDetected(it) }
        return result
    }

    fun getState(targetId: String): TargetApprovalState? = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload null
        loadPayloadLocked(tamperMessages).targets[cleanTarget]
    }

    /**
     * Returns a defensive copy of all target states whose status is actively
     * `PENDING` or `APPROVED` (persistent Ready grants).
     */
    fun getAllActiveStates(): Map<String, TargetApprovalState> = withLockedPayload { tamperMessages ->
        loadPayloadLocked(tamperMessages).targets
            .filterValues {
                it.requestStatus == UnlockRequestStatus.PENDING ||
                    it.requestStatus == UnlockRequestStatus.APPROVED
            }
            .toMap()
    }

    fun isNonceConsumed(nonce: String): Boolean = withLockedPayload { tamperMessages ->
        val clean = nonce.trim()
        clean.isNotEmpty() && clean in loadPayloadLocked(tamperMessages).consumedNonces
    }

    fun recordPendingRequest(targetId: String, requestedAtMs: Long): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        payload.targets[cleanTarget] = TargetApprovalState(
            requestStatus = UnlockRequestStatus.PENDING,
            requestedAtMs = requestedAtMs.coerceAtLeast(0L)
        )
        persistPayloadLocked(payload)
    }

    fun recordCancelled(targetId: String): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        payload.targets[cleanTarget] = TargetApprovalState(
            requestStatus = UnlockRequestStatus.CANCELLED,
            requestedAtMs = payload.targets[cleanTarget]?.requestedAtMs ?: 0L
        )
        persistPayloadLocked(payload)
    }

    /**
     * Transitions [targetId] to `CANCELLED` only when its current status is `PENDING`.
     * Never overwrites a concurrently `APPROVED` grant.
     */
    fun cancelIfPending(targetId: String): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        val existing = payload.targets[cleanTarget] ?: return@withLockedPayload false
        if (existing.requestStatus != UnlockRequestStatus.PENDING) return@withLockedPayload false
        payload.targets[cleanTarget] = TargetApprovalState(
            requestStatus = UnlockRequestStatus.CANCELLED,
            requestedAtMs = existing.requestedAtMs
        )
        persistPayloadLocked(payload)
    }

    fun recordRejected(targetId: String, decidedAtMs: Long): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        val prevRequested = payload.targets[cleanTarget]?.requestedAtMs ?: 0L
        payload.targets[cleanTarget] = TargetApprovalState(
            requestStatus = UnlockRequestStatus.REJECTED,
            requestedAtMs = prevRequested,
            decidedAtMs = decidedAtMs.coerceAtLeast(0L)
        )
        persistPayloadLocked(payload)
    }

    /**
     * Records a Guardian-approved single-use grant anchored to both trusted and monotonic clocks.
     * Returns `false` for blank nonces, replayed/consumed nonces, or duplicate delivery of an
     * already-recorded active grant (preventing reconnects from extending the ready window).
     */
    fun recordApprovedGrant(
        targetId: String,
        grantNonce: String,
        grantDurationMs: Long = GuardianApprovalBounds.READY_WINDOW_MS,
        decidedAtMs: Long = 0L
    ): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        val cleanNonce = grantNonce.trim()
        if (cleanTarget.isEmpty() || cleanNonce.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        if (cleanNonce in payload.consumedNonces) return@withLockedPayload false
        val existing = payload.targets[cleanTarget]
        if (existing?.requestStatus == UnlockRequestStatus.APPROVED && existing.grantNonce == cleanNonce) {
            return@withLockedPayload false
        }

        val boundedDuration = grantDurationMs
            .takeIf { it > 0L }
            ?.coerceAtMost(GuardianApprovalBounds.READY_WINDOW_MS)
            ?: GuardianApprovalBounds.READY_WINDOW_MS
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider().coerceAtLeast(0L)

        payload.targets[cleanTarget] = TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            requestedAtMs = existing?.requestedAtMs ?: 0L,
            decidedAtMs = decidedAtMs.coerceAtLeast(0L),
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = cleanNonce,
            grantDurationMs = boundedDuration,
            readyWindowExpiresAtTrustedMs = if (isTrusted) safeAdd(nowTrusted, boundedDuration) else 0L,
            readyWindowExpiresAtElapsedMs = if (nowElapsed > 0L) safeAdd(nowElapsed, boundedDuration) else 0L,
            isOfflineMonotonic = !isTrusted
        )
        persistPayloadLocked(payload)
    }

    /**
     * Atomically records [grantNonce] as consumed and clears pending/approved state for [targetId]
     * without ever persisting or emitting a transient `APPROVED` state.
     */
    fun recordAndConsumeRemovedGrant(
        targetId: String,
        grantNonce: String,
        decidedAtMs: Long,
        nowTrustedMs: Long,
        nowElapsedMs: Long
    ): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        val cleanNonce = grantNonce.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        if (cleanNonce.isNotEmpty()) {
            appendConsumedNonce(payload.consumedNonces, cleanNonce)
        }
        payload.targets.remove(cleanTarget)
        persistPayloadLocked(payload)
    }

    fun hasValidReadyGrant(
        targetId: String,
        nowTrustedMs: Long = trustedTimeProvider(),
        isTrusted: Boolean = isTrustedTimeProvider(),
        nowElapsedMs: Long = elapsedRealtimeProvider()
    ): Boolean {
        val state = getState(targetId) ?: return false
        return evaluator.evaluateReadyWindowRemainingMs(
            state = state,
            nowTrustedMs = nowTrustedMs,
            isTrusted = isTrusted,
            nowElapsedMs = nowElapsedMs
        ) > 0L && state.requestStatus == UnlockRequestStatus.APPROVED && !state.grantNonce.isNullOrBlank()
    }

    /**
     * Atomically consumes the active grant for [targetId], records its nonce inside the bounded
     * replay-prevention list, persists with HMAC, and returns the consumed nonce (or `null`).
     */
    fun consumeGrant(targetId: String): String? = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload null
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        val existing = payload.targets[cleanTarget] ?: return@withLockedPayload null
        val nonce = existing.grantNonce?.trim()?.takeIf { it.isNotEmpty() } ?: return@withLockedPayload null
        if (existing.requestStatus != UnlockRequestStatus.APPROVED) return@withLockedPayload null

        payload.targets[cleanTarget] = TargetApprovalState(
            requestStatus = UnlockRequestStatus.CONSUMED,
            requestedAtMs = existing.requestedAtMs,
            decidedAtMs = existing.decidedAtMs,
            resolutionType = existing.resolutionType
        )
        appendConsumedNonce(payload.consumedNonces, nonce)
        return@withLockedPayload if (persistPayloadLocked(payload)) nonce else null
    }

    /**
     * Atomically consumes an `APPROVED` grant matching [expectedNonce] (if present) and clears
     * or marks cancelled in a single lock acquisition and single HMAC-signed commit.
     * Returns `false` if persistence fails or if a newer unrelated state replaced it.
     */
    fun consumeAndClearIfMatches(
        targetId: String,
        expectedNonce: String? = null
    ): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        val existing = payload.targets[cleanTarget] ?: return@withLockedPayload false
        if (existing.requestStatus == UnlockRequestStatus.APPROVED) {
            val existingNonce = existing.grantNonce?.trim()?.takeIf { it.isNotEmpty() }
            val cleanExpected = expectedNonce?.trim()?.takeIf { it.isNotEmpty() }
            if (existingNonce != null && existingNonce != cleanExpected) {
                return@withLockedPayload false
            }
            if (existingNonce != null) {
                appendConsumedNonce(payload.consumedNonces, existingNonce)
            }
        } else if (existing.requestStatus != UnlockRequestStatus.PENDING) {
            return@withLockedPayload false
        }
        payload.targets.remove(cleanTarget)
        persistPayloadLocked(payload)
    }

    /**
     * Atomically consumes an `APPROVED` grant matching [expectedNonce] (if present) and transitions
     * the target state to `CANCELLED` in a single lock acquisition and single HMAC-signed commit.
     * Returns `false` if persistence fails or if a newer unrelated state replaced it.
     */
    fun consumeAndCancelIfMatches(
        targetId: String,
        expectedNonce: String? = null
    ): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        val existing = payload.targets[cleanTarget] ?: return@withLockedPayload false
        if (existing.requestStatus == UnlockRequestStatus.APPROVED) {
            val existingNonce = existing.grantNonce?.trim()?.takeIf { it.isNotEmpty() }
            val cleanExpected = expectedNonce?.trim()?.takeIf { it.isNotEmpty() }
            if (existingNonce != null && existingNonce != cleanExpected) {
                return@withLockedPayload false
            }
            if (existingNonce != null) {
                appendConsumedNonce(payload.consumedNonces, existingNonce)
            }
        } else if (existing.requestStatus != UnlockRequestStatus.PENDING) {
            return@withLockedPayload false
        }
        payload.targets[cleanTarget] = TargetApprovalState(
            requestStatus = UnlockRequestStatus.CANCELLED,
            requestedAtMs = existing.requestedAtMs,
            decidedAtMs = existing.decidedAtMs,
            resolutionType = existing.resolutionType
        )
        persistPayloadLocked(payload)
    }

    fun clearTargetState(targetId: String): Boolean = withLockedPayload { tamperMessages ->
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return@withLockedPayload false
        val payload = loadPayloadLocked(tamperMessages).deepCopy()
        if (payload.targets.remove(cleanTarget) == null) return@withLockedPayload false
        persistPayloadLocked(payload)
    }

    fun clearAll(): Boolean = synchronized(guard) {
        val committed = try {
            isSelfWriting = true
            prefs.edit()
                .remove(KEY_PAYLOAD_JSON)
                .remove(KEY_PAYLOAD_HMAC)
                .remove(KEY_PAYLOAD_JSON_BACKUP)
                .remove(KEY_PAYLOAD_HMAC_BACKUP)
                .remove(KEY_CONSUMED_NONCES_BACKUP)
                .remove(KEY_CONSUMED_NONCES_HMAC)
                .commit()
        } finally {
            isSelfWriting = false
        }
        if (committed) {
            cachedPayload = StorePayload()
            _stateVersion.update { it + 1L }
        }
        committed
    }

    private fun appendConsumedNonce(list: MutableList<String>, nonce: String) {
        list.remove(nonce)
        list.add(nonce)
        while (list.size > GuardianApprovalBounds.MAX_CONSUMED_NONCES) {
            list.removeAt(0)
        }
    }

    private fun loadPayloadLocked(tamperMessages: MutableList<String>): StorePayload {
        cachedPayload?.let { return it }
        val rawJson = prefs.getString(KEY_PAYLOAD_JSON, null)
        if (rawJson.isNullOrBlank()) {
            val restored = tryRestoreBackupLocked("Primary $KEY_PAYLOAD_JSON missing or blank")
            if (restored != null) {
                mergeVerifiedConsumedNoncesBackupLocked(restored.consumedNonces)
                tamperMessages.add("Primary $KEY_PAYLOAD_JSON missing or blank; restored from backup")
                return restored.also { cachedPayload = it }
            }
            val preservedNonces = loadVerifiedConsumedNoncesBackupLocked()
            if (preservedNonces.isNotEmpty()) {
                tamperMessages.add("Primary $KEY_PAYLOAD_JSON missing while consumed-nonces backup exists")
            }
            return StorePayload(consumedNonces = preservedNonces).also { cachedPayload = it }
        }
        val savedMac = prefs.getString(KEY_PAYLOAD_HMAC, null)
        val verification = signer.verify(rawJson, savedMac)
        if (verification == LockPayloadSigner.VerificationResult.TAMPERED) {
            Timber.tag(TAG).e("GuardianApprovalGrantStore HMAC mismatch; failing closed and attempting backup restore.")
            tamperMessages.add("HMAC mismatch on $KEY_PAYLOAD_JSON")
            val restored = tryRestoreBackupLocked("HMAC mismatch on primary")
            val fallback = restored ?: StorePayload()
            mergeVerifiedConsumedNoncesBackupLocked(fallback.consumedNonces)
            return fallback.also { cachedPayload = it }
        }
        val parsed = deserializeStrict(rawJson)
        if (parsed != null) {
            mergeVerifiedConsumedNoncesBackupLocked(parsed.consumedNonces)
            return parsed.also { cachedPayload = it }
        }
        tamperMessages.add("Corrupt JSON in $KEY_PAYLOAD_JSON")
        val restored = tryRestoreBackupLocked("Corrupt JSON in primary")
        val fallback = restored ?: StorePayload()
        mergeVerifiedConsumedNoncesBackupLocked(fallback.consumedNonces)
        return fallback.also { cachedPayload = it }
    }

    private fun mergeVerifiedConsumedNoncesBackupLocked(target: MutableList<String>) {
        for (nonce in loadVerifiedConsumedNoncesBackupLocked()) {
            if (nonce !in target) {
                appendConsumedNonce(target, nonce)
            }
        }
    }

    private fun loadVerifiedConsumedNoncesBackupLocked(): MutableList<String> {
        val rawNonces = prefs.getString(KEY_CONSUMED_NONCES_BACKUP, null) ?: return mutableListOf()
        if (rawNonces.isBlank()) return mutableListOf()
        val mac = prefs.getString(KEY_CONSUMED_NONCES_HMAC, null)
        if (signer.verify(rawNonces, mac) != LockPayloadSigner.VerificationResult.VALID) {
            return mutableListOf()
        }
        return try {
            val arr = JSONArray(rawNonces)
            val result = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val n = arr.optString(i, "").trim()
                if (n.isNotEmpty() && n != "null") appendConsumedNonce(result, n)
            }
            result
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Failed deserializing consumed nonces backup")
            mutableListOf()
        }
    }

    private fun tryRestoreBackupLocked(reason: String): StorePayload? {
        val backupJson = prefs.getString(KEY_PAYLOAD_JSON_BACKUP, null) ?: return null
        if (backupJson.isBlank()) return null
        val backupMac = prefs.getString(KEY_PAYLOAD_HMAC_BACKUP, null)
        if (signer.verify(backupJson, backupMac) != LockPayloadSigner.VerificationResult.VALID) {
            return null
        }
        val parsed = deserializeStrict(backupJson) ?: return null
        Timber.tag(TAG).w("Restored GuardianApprovalGrantStore from verified backup (%s)", reason)
        try {
            isSelfWriting = true
            prefs.edit()
                .putString(KEY_PAYLOAD_JSON, backupJson)
                .putString(KEY_PAYLOAD_HMAC, backupMac)
                .commit()
        } finally {
            isSelfWriting = false
        }
        return parsed
    }

    private fun persistPayloadLocked(payload: StorePayload): Boolean {
        val json = serialize(payload)
        val mac = signer.sign(json)
        val noncesArr = JSONArray().apply { payload.consumedNonces.forEach { put(it) } }
        val noncesJson = noncesArr.toString()
        val noncesMac = signer.sign(noncesJson)
        val hasSignedBackup = !prefs.getString(KEY_PAYLOAD_JSON_BACKUP, null).isNullOrBlank() ||
            !prefs.getString(KEY_PAYLOAD_HMAC_BACKUP, null).isNullOrBlank() ||
            !prefs.getString(KEY_CONSUMED_NONCES_BACKUP, null).isNullOrBlank() ||
            !prefs.getString(KEY_CONSUMED_NONCES_HMAC, null).isNullOrBlank()
        val editor = if (mac != null && noncesMac != null) {
            prefs.edit()
                .putString(KEY_PAYLOAD_JSON, json)
                .putString(KEY_PAYLOAD_HMAC, mac)
                .putString(KEY_PAYLOAD_JSON_BACKUP, json)
                .putString(KEY_PAYLOAD_HMAC_BACKUP, mac)
                .putString(KEY_CONSUMED_NONCES_BACKUP, noncesJson)
                .putString(KEY_CONSUMED_NONCES_HMAC, noncesMac)
        } else if (hasSignedBackup) {
            Timber.tag(TAG).e("Refusing unsigned write to GuardianApprovalGrantStore while signed backup exists")
            return false
        } else {
            Timber.tag(TAG).w("KeyStore HMAC unavailable with no signed backup; persisting unsigned payload")
            prefs.edit()
                .putString(KEY_PAYLOAD_JSON, json)
                .remove(KEY_PAYLOAD_HMAC)
        }
        val committed = try {
            isSelfWriting = true
            editor.commit()
        } finally {
            isSelfWriting = false
        }
        if (committed) {
            cachedPayload = payload
            _stateVersion.update { it + 1L }
        } else {
            Timber.tag(TAG).e("Failed committing GuardianApprovalGrantStore SharedPreferences")
        }
        return committed
    }

    private fun serialize(payload: StorePayload): String {
        val root = JSONObject()
        val targetsObj = JSONObject()
        for (targetId in payload.targets.keys.sorted()) {
            val s = payload.targets[targetId] ?: continue
            targetsObj.put(targetId, JSONObject().apply {
                put("status", s.requestStatus.wireValue)
                put("requestedAtMs", s.requestedAtMs)
                put("decidedAtMs", s.decidedAtMs)
                s.resolutionType?.let { put("resolutionType", it.wireValue) }
                s.grantNonce?.let { put("grantNonce", it) }
                put("grantDurationMs", s.grantDurationMs)
                put("readyWindowExpiresAtTrustedMs", s.readyWindowExpiresAtTrustedMs)
                put("readyWindowExpiresAtElapsedMs", s.readyWindowExpiresAtElapsedMs)
                put("isOfflineMonotonic", s.isOfflineMonotonic)
            })
        }
        val noncesArr = JSONArray()
        payload.consumedNonces.forEach { noncesArr.put(it) }
        root.put("targets", targetsObj)
        root.put("consumedNonces", noncesArr)
        return root.toString()
    }

    private fun deserializeStrict(rawJson: String): StorePayload? = try {
        val root = JSONObject(rawJson)
        val targets = mutableMapOf<String, TargetApprovalState>()
        val targetsObj = root.optJSONObject("targets")
        if (targetsObj != null) {
            val keys = targetsObj.keys()
            while (keys.hasNext()) {
                val targetId = keys.next()
                val obj = targetsObj.optJSONObject(targetId) ?: continue
                val status = UnlockRequestStatus.fromWireValue(obj.optString("status", "")) ?: continue
                targets[targetId] = TargetApprovalState(
                    requestStatus = status,
                    requestedAtMs = obj.optLong("requestedAtMs", 0L),
                    decidedAtMs = obj.optLong("decidedAtMs", 0L),
                    resolutionType = UnlockResolutionType.fromWireValue(obj.optString("resolutionType", "")),
                    grantNonce = obj.optString("grantNonce", "").takeIf { it.isNotBlank() },
                    grantDurationMs = obj.optLong("grantDurationMs", GuardianApprovalBounds.READY_WINDOW_MS)
                        .takeIf { it > 0L }
                        ?.coerceAtMost(GuardianApprovalBounds.READY_WINDOW_MS)
                        ?: GuardianApprovalBounds.READY_WINDOW_MS,
                    readyWindowExpiresAtTrustedMs = obj.optLong("readyWindowExpiresAtTrustedMs", 0L),
                    readyWindowExpiresAtElapsedMs = obj.optLong("readyWindowExpiresAtElapsedMs", 0L),
                    isOfflineMonotonic = obj.optBoolean("isOfflineMonotonic", false)
                )
            }
        }
        val nonces = mutableListOf<String>()
        val arr = root.optJSONArray("consumedNonces")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val n = arr.optString(i, "").trim()
                if (n.isNotEmpty() && n != "null") appendConsumedNonce(nonces, n)
            }
        }
        StorePayload(targets = targets, consumedNonces = nonces)
    } catch (t: Throwable) {
        Timber.tag(TAG).e(t, "Failed deserializing GuardianApprovalGrantStore JSON")
        null
    }

    private fun StorePayload.deepCopy(): StorePayload = StorePayload(
        targets = targets.toMutableMap(),
        consumedNonces = consumedNonces.toMutableList()
    )

    companion object {
        private const val TAG = "GuardianApprovalStore"
        const val PREFS_NAME = "hisn_guardian_approval_grants_v1_prefs"
        internal const val KEY_PAYLOAD_JSON = "guardian_approval_grants_json"
        internal const val KEY_PAYLOAD_HMAC = "guardian_approval_grants_hmac"
        internal const val KEY_PAYLOAD_JSON_BACKUP = "guardian_approval_grants_json_backup"
        internal const val KEY_PAYLOAD_HMAC_BACKUP = "guardian_approval_grants_hmac_backup"
        internal const val KEY_CONSUMED_NONCES_BACKUP = "guardian_approval_consumed_nonces_backup"
        internal const val KEY_CONSUMED_NONCES_HMAC = "guardian_approval_consumed_nonces_hmac"
    }
}
