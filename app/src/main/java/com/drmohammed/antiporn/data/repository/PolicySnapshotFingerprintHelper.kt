package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Computes a deterministic semantic fingerprint for [DevicePolicyBundle] snapshots while
 * normalizing away volatile ward runtime/telemetry fields so routine heartbeats, capability
 * refreshes, active-mode updates, or metadata-only Firestore events do not trigger duplicate
 * sync logs.
 */
internal object PolicySnapshotFingerprintHelper {

    fun semanticFingerprint(policy: DevicePolicyBundle): Int = policy.copy(
        lastHeartbeat = 0L,
        wardHasAccessibilityService = null,
        wardHasUsageStats = null,
        wardCanWriteSecureSettings = null,
        wardLocalVpnFallbackActive = null,
        wardCapabilitiesUpdatedAt = 0L,
        wardA11yTamperAt = 0L,
        wardSdkInt = null,
        wardNeedsGalaxyStoreKsp = false,
        wardHasKnoxServicePlugin = false,
        wardSupportsDualApps = null,
        wardActiveFortressId = null,
        wardActiveFortressName = null,
        wardActiveFortressIsEmergency = false,
        wardActiveFortressEndsAtWall = 0L,
        wardIsCurfewActiveNow = false,
        wardActiveModesUpdatedAt = 0L,
        wardActiveLockTypes = emptyList(),
        wardLockCombinationMode = "and",
        wardTimeLockUnlockAtMs = 0L,
        wardEmergencyRecoveryLocks = emptyList(),
        wardLockedOptionIds = emptyList()
    ).hashCode()
}
