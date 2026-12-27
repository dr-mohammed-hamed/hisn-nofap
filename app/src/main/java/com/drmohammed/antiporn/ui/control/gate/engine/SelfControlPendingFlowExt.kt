package com.drmohammed.antiporn.ui.control.gate.engine

import android.os.Bundle
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import timber.log.Timber

private const val TAG_PENDING_FLOW = "SelfControlGuard"
private const val KEY_REQUEST_KEY = "req_key"
private const val KEY_SECTION = "section"
private const val KEY_LOCKS = "locks"
private const val KEY_INDEX = "index"
private const val KEY_QR_TOKEN = "qr_token"
private const val KEY_EMERGENCY = "emergency"
private const val KEY_QR_EMERGENCY = "qr_emergency"
private const val KEY_DEFERRED_EMERGENCY_TYPES = "deferred_emergency_types"
private const val KEY_PAYLOAD = "payload"
private const val KEY_TARGET_ID = "target_id"
private const val KEY_SATISFIED_LOCKS = "satisfied_locks"
private const val KEY_STEP_BADGE_TEXT = "step_badge_text"
private const val KEY_ALLOW_EXIT_DISCARD = "allow_exit_discard"

internal fun SelfControlGuard.PendingFlow.toBundle(): Bundle = Bundle().apply {
    putString(KEY_REQUEST_KEY, requestKey)
    putString(KEY_SECTION, section.name)
    putStringArrayList(KEY_LOCKS, ArrayList(locks.map { it.storageKey }))
    putInt(KEY_INDEX, index)
    putString(KEY_QR_TOKEN, accumulatedQrToken)
    putBoolean(KEY_EMERGENCY, accumulatedEmergency)
    putBoolean(KEY_QR_EMERGENCY, accumulatedQrEmergency)
    putStringArrayList(
        KEY_DEFERRED_EMERGENCY_TYPES,
        ArrayList(deferredEmergencyTypes.map { it.storageKey })
    )
    putString(KEY_PAYLOAD, payload)
    putString(KEY_TARGET_ID, targetId)
    putStringArrayList(
        KEY_SATISFIED_LOCKS,
        ArrayList(satisfiedLocks.map { it.storageKey })
    )
    putString(KEY_STEP_BADGE_TEXT, stepBadgeText)
    putBoolean(KEY_ALLOW_EXIT_DISCARD, allowExitDiscardOnBlocked)
}

internal fun pendingFlowFromBundle(bundle: Bundle?): SelfControlGuard.PendingFlow? {
    if (bundle == null) return null
    val reqKey = bundle.getString(KEY_REQUEST_KEY) ?: return null
    val sectionName = bundle.getString(KEY_SECTION) ?: return null
    val section = runCatching { SelfControlSection.valueOf(sectionName) }
        .onFailure { Timber.tag(TAG_PENDING_FLOW).w(it, "Unknown PendingFlow section: %s", sectionName) }
        .getOrDefault(SelfControlSection.GENERAL)
    val lockKeys = bundle.getStringArrayList(KEY_LOCKS) ?: return null
    val locks = lockKeys.mapNotNull { SelfControlLockType.fromKey(it) }
    val deferredTypes = bundle.getStringArrayList(KEY_DEFERRED_EMERGENCY_TYPES)
        ?.mapNotNull { SelfControlLockType.fromKey(it) }
        ?.toSet()
        .orEmpty()
    val satisfiedTypes = bundle.getStringArrayList(KEY_SATISFIED_LOCKS)
        ?.mapNotNull { SelfControlLockType.fromKey(it) }
        ?.toSet()
        .orEmpty()
    return SelfControlGuard.PendingFlow(
        requestKey = reqKey,
        section = section,
        locks = locks,
        index = bundle.getInt(KEY_INDEX, 0),
        accumulatedQrToken = bundle.getString(KEY_QR_TOKEN),
        accumulatedEmergency = bundle.getBoolean(KEY_EMERGENCY, false),
        accumulatedQrEmergency = bundle.getBoolean(KEY_QR_EMERGENCY, false),
        deferredEmergencyTypes = deferredTypes,
        payload = bundle.getString(KEY_PAYLOAD),
        targetId = bundle.getString(KEY_TARGET_ID),
        satisfiedLocks = satisfiedTypes,
        stepBadgeText = bundle.getString(KEY_STEP_BADGE_TEXT),
        allowExitDiscardOnBlocked = bundle.getBoolean(KEY_ALLOW_EXIT_DISCARD, false)
    )
}
