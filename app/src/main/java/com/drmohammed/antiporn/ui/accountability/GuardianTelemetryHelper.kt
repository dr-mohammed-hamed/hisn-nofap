package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer
import com.google.firebase.firestore.DocumentSnapshot

/**
 * Stateless telemetry extraction and state-mapping helper for [GuardianControlViewModel].
 */
internal object GuardianTelemetryHelper {

    internal data class WardTelemetrySnapshot(
        val version: Long,
        val acknowledgedVersion: Long,
        val lastAcknowledgedAt: Long,
        val lastHeartbeat: Long,
        val wardHasAccessibilityService: Boolean?,
        val wardHasUsageStats: Boolean?,
        val wardCanWriteSecureSettings: Boolean?,
        val wardLocalVpnFallbackActive: Boolean?,
        val wardCapabilitiesUpdatedAt: Long,
        val wardA11yTamperAt: Long,
        val wardSdkInt: Int?,
        val wardActiveFortressId: String?,
        val wardActiveFortressName: String?,
        val wardActiveFortressIsEmergency: Boolean,
        val wardActiveFortressEndsAtWall: Long,
        val wardIsCurfewActiveNow: Boolean,
        val wardActiveModesUpdatedAt: Long,
        val wardPlusBadgeVisible: Boolean
    )

    fun extractTelemetry(
        snapshot: DocumentSnapshot?,
        policy: DevicePolicyBundle
    ): WardTelemetrySnapshot = WardTelemetrySnapshot(
        version = snapshot?.getLong("version") ?: policy.version,
        acknowledgedVersion = snapshot?.getLong("acknowledgedVersion") ?: 0L,
        lastAcknowledgedAt = snapshot?.getLong("lastAcknowledgedAt") ?: 0L,
        lastHeartbeat = snapshot?.getLong("lastHeartbeat") ?: 0L,
        wardHasAccessibilityService = snapshot?.getBoolean("wardHasAccessibilityService")
            ?: policy.wardHasAccessibilityService,
        wardHasUsageStats = snapshot?.getBoolean("wardHasUsageStats")
            ?: policy.wardHasUsageStats,
        wardCanWriteSecureSettings = snapshot?.getBoolean("wardCanWriteSecureSettings")
            ?: policy.wardCanWriteSecureSettings,
        wardLocalVpnFallbackActive = snapshot?.getBoolean("wardLocalVpnFallbackActive")
            ?: policy.wardLocalVpnFallbackActive,
        wardCapabilitiesUpdatedAt = snapshot?.getLong("wardCapabilitiesUpdatedAt")
            ?: policy.wardCapabilitiesUpdatedAt,
        wardA11yTamperAt = snapshot?.getLong("wardA11yTamperAt")
            ?: policy.wardA11yTamperAt,
        wardSdkInt = snapshot?.getLong("wardSdkInt")?.toInt()
            ?: policy.wardSdkInt,
        wardActiveFortressId = snapshot?.getString("wardActiveFortressId")?.takeIf { it.isNotBlank() }
            ?: policy.wardActiveFortressId,
        wardActiveFortressName = snapshot?.getString("wardActiveFortressName")?.takeIf { it.isNotBlank() }
            ?: policy.wardActiveFortressName,
        wardActiveFortressIsEmergency = snapshot?.getBoolean("wardActiveFortressIsEmergency")
            ?: policy.wardActiveFortressIsEmergency,
        wardActiveFortressEndsAtWall = snapshot?.getLong("wardActiveFortressEndsAtWall")
            ?: policy.wardActiveFortressEndsAtWall,
        wardIsCurfewActiveNow = snapshot?.getBoolean("wardIsCurfewActiveNow")
            ?: policy.wardIsCurfewActiveNow,
        wardActiveModesUpdatedAt = snapshot?.getLong("wardActiveModesUpdatedAt")
            ?: policy.wardActiveModesUpdatedAt,
        wardPlusBadgeVisible = snapshot?.getBoolean(PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE) == true
    )

    fun applyTelemetryToState(
        state: GuardianControlUiState,
        telemetry: WardTelemetrySnapshot
    ): GuardianControlUiState = state.copy(
        version = telemetry.version,
        acknowledgedVersion = telemetry.acknowledgedVersion,
        lastAcknowledgedAt = telemetry.lastAcknowledgedAt,
        lastHeartbeat = telemetry.lastHeartbeat,
        wardHasAccessibilityService = telemetry.wardHasAccessibilityService,
        wardHasUsageStats = telemetry.wardHasUsageStats,
        wardCanWriteSecureSettings = telemetry.wardCanWriteSecureSettings,
        currentPolicy = state.currentPolicy.copy(
            wardLocalVpnFallbackActive = telemetry.wardLocalVpnFallbackActive
        ),
        wardCapabilitiesUpdatedAt = telemetry.wardCapabilitiesUpdatedAt,
        wardA11yTamperAt = telemetry.wardA11yTamperAt,
        wardSdkInt = telemetry.wardSdkInt,
        wardActiveFortressId = telemetry.wardActiveFortressId,
        wardActiveFortressName = telemetry.wardActiveFortressName,
        wardActiveFortressIsEmergency = telemetry.wardActiveFortressIsEmergency,
        wardActiveFortressEndsAtWall = telemetry.wardActiveFortressEndsAtWall,
        wardIsCurfewActiveNow = telemetry.wardIsCurfewActiveNow,
        wardActiveModesUpdatedAt = telemetry.wardActiveModesUpdatedAt,
        isWardPlusBadgeVisible = telemetry.wardPlusBadgeVisible
    )
}
