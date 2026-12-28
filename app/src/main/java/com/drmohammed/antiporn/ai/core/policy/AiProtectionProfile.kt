package com.drmohammed.antiporn.ai.core.policy

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import java.util.Locale

enum class AiProtectionLevel(val wireValue: String) {
    BALANCED("BALANCED"),
    STRICT("STRICT"),
    MAXIMUM("MAXIMUM");

    companion object {
        const val WIRE_BALANCED = "BALANCED"
        const val WIRE_STRICT = "STRICT"
        const val WIRE_MAXIMUM = "MAXIMUM"

        fun parseStrictOrNull(raw: String?): AiProtectionLevel? {
            val normalized = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireValue == normalized }
        }

        fun isSupportedWireValue(raw: String?): Boolean = parseStrictOrNull(raw) != null

        /**
         * Preserves unknown future wire values untouched (trimmed) so reading a newer
         * policy document never silently overwrites it with BALANCED on round-trip.
         */
        fun normalizeForRoundTrip(raw: String?): String {
            if (raw.isNullOrBlank()) return WIRE_BALANCED
            val parsed = parseStrictOrNull(raw)
            return parsed?.wireValue ?: raw.trim()
        }

        fun resolveForRead(raw: String?): AiProtectionLevelResolution {
            if (raw.isNullOrBlank()) {
                return AiProtectionLevelResolution(
                    effectiveLevel = BALANCED,
                    isUnsupportedValue = false,
                    rawValue = null
                )
            }
            val parsed = parseStrictOrNull(raw)
            return if (parsed != null) {
                AiProtectionLevelResolution(
                    effectiveLevel = parsed,
                    isUnsupportedValue = false,
                    rawValue = parsed.wireValue
                )
            } else {
                AiProtectionLevelResolution(
                    effectiveLevel = BALANCED,
                    isUnsupportedValue = true,
                    rawValue = raw.trim()
                )
            }
        }
    }
}

data class AiProtectionLevelResolution(
    val effectiveLevel: AiProtectionLevel,
    val isUnsupportedValue: Boolean,
    val rawValue: String?
)

enum class AiSensitivity(
    val wireValue: String,
    val candidateThreshold: Float,
    val instantThreshold: Float
) {
    QUIET("QUIET", candidateThreshold = 0.45f, instantThreshold = 0.60f),
    BALANCED("BALANCED", candidateThreshold = 0.35f, instantThreshold = 0.55f),
    STRICT("STRICT", candidateThreshold = 0.30f, instantThreshold = 0.30f);

    companion object {
        const val WIRE_QUIET = "QUIET"
        const val WIRE_BALANCED = "BALANCED"
        const val WIRE_STRICT = "STRICT"

        fun parseStrictOrNull(raw: String?): AiSensitivity? {
            val normalized = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireValue == normalized }
        }

        fun isSupportedWireValue(raw: String?): Boolean = parseStrictOrNull(raw) != null

        fun resolveForRead(raw: String?): AiSensitivity =
            parseStrictOrNull(raw) ?: BALANCED

        fun normalizeForRoundTrip(raw: String?): String {
            if (raw.isNullOrBlank()) return WIRE_BALANCED
            return parseStrictOrNull(raw)?.wireValue ?: WIRE_BALANCED
        }
    }
}

enum class AiProtectionFallbackReason {
    NONE,
    UNSUPPORTED_LEVEL_VALUE,
    CLEAN_CAPTURE_UNAVAILABLE,
    PROJECTION_CAPTURE_DEGRADED,
    OVERLAY_UNAVAILABLE,
    TOUCH_PASSTHROUGH_RESTRICTED,
    SCANNER_STOPPED
}

/**
 * Concrete runtime pipeline selection separating full V2 multi-stage execution from a
 * conservative V1 safe legacy path (single overview/direct inference, no precautionary curtain,
 * no cross-frame dHash cache reuse).
 */
enum class AiRuntimePipelineMode(val wireValue: String) {
    V2_FULL_SWEEP("V2_FULL_SWEEP"),
    V1_SAFE_LEGACY("V1_SAFE_LEGACY")
}

/**
 * Immutable policy snapshot consumed by the Vision AI engine.
 * Protection level never alters sensitivity thresholds, and sensitivity never enables cover.
 */
data class AiEnginePolicySnapshot(
    val isEnabled: Boolean,
    val configuredLevel: AiProtectionLevel,
    val effectiveLevel: AiProtectionLevel,
    val sensitivity: AiSensitivity,
    val policyVersion: Long,
    val fallbackReason: AiProtectionFallbackReason = AiProtectionFallbackReason.NONE,
    val isUnsupportedConfiguredLevel: Boolean = false,
    val rawConfiguredLevel: String? = null,
    val engineV2Enabled: Boolean = false,
    val pipelineMode: AiRuntimePipelineMode = if (engineV2Enabled) {
        AiRuntimePipelineMode.V2_FULL_SWEEP
    } else {
        AiRuntimePipelineMode.V1_SAFE_LEGACY
    }
) {
    fun shouldAcceptRevision(previous: AiEnginePolicySnapshot?): Boolean {
        if (previous == null) return true
        return policyVersion >= previous.policyVersion
    }

    fun requiresRescanComparedTo(previous: AiEnginePolicySnapshot?): Boolean {
        if (previous == null) return isEnabled
        if (!isEnabled) return false
        if (!previous.isEnabled) return true
        return configuredLevel != previous.configuredLevel ||
            effectiveLevel != previous.effectiveLevel ||
            sensitivity != previous.sensitivity
    }

    companion object {
        fun defaultDisabled(): AiEnginePolicySnapshot = AiEnginePolicySnapshot(
            isEnabled = false,
            configuredLevel = AiProtectionLevel.BALANCED,
            effectiveLevel = AiProtectionLevel.BALANCED,
            sensitivity = AiSensitivity.BALANCED,
            policyVersion = 0L,
            fallbackReason = AiProtectionFallbackReason.NONE,
            isUnsupportedConfiguredLevel = false,
            rawConfiguredLevel = AiProtectionLevel.WIRE_BALANCED,
            engineV2Enabled = AiEngineFlags.isEngineV2Enabled
        )

        fun fromPolicy(
            bundle: DevicePolicyBundle,
            engineV2Enabled: Boolean = AiEngineFlags.isEngineV2Enabled,
            requestedFallbackReason: AiProtectionFallbackReason = AiProtectionFallbackReason.NONE
        ): AiEnginePolicySnapshot {
            val levelResolution = AiProtectionLevel.resolveForRead(bundle.screenAiProtectionLevel)
            val sensitivity = AiSensitivity.resolveForRead(bundle.screenAiSensitivity)
            val fallbackReason = when {
                levelResolution.isUnsupportedValue -> AiProtectionFallbackReason.UNSUPPORTED_LEVEL_VALUE
                else -> requestedFallbackReason
            }
            val effectiveLevel = when {
                levelResolution.isUnsupportedValue -> AiProtectionLevel.BALANCED
                !engineV2Enabled && levelResolution.effectiveLevel == AiProtectionLevel.MAXIMUM ->
                    AiProtectionLevel.STRICT
                else -> levelResolution.effectiveLevel
            }
            return AiEnginePolicySnapshot(
                isEnabled = bundle.isScreenAiEnabledGlobally,
                configuredLevel = levelResolution.effectiveLevel,
                effectiveLevel = effectiveLevel,
                sensitivity = sensitivity,
                policyVersion = bundle.version,
                fallbackReason = fallbackReason,
                isUnsupportedConfiguredLevel = levelResolution.isUnsupportedValue,
                rawConfiguredLevel = levelResolution.rawValue,
                engineV2Enabled = engineV2Enabled
            )
        }
    }
}

/**
 * Runtime feature switch scoping the precautionary curtain used by [AiProtectionLevel.MAXIMUM].
 *
 * NOTE: There is no separate legacy V1 inference engine in this repository. Turning this switch off
 * degrades `MAXIMUM` safely to `STRICT` (disabling the precautionary curtain while preserving the
 * user's configured policy choice and sensitivity). Never persisted into [DevicePolicyBundle].
 */
object AiEngineFlags {
    @Volatile
    var activePipelineMode: AiRuntimePipelineMode = AiRuntimePipelineMode.V2_FULL_SWEEP

    @Volatile
    var isPrecautionaryCurtainEnabled: Boolean = true

    /** Compatibility alias synchronized with [activePipelineMode] and [isPrecautionaryCurtainEnabled]. */
    var isEngineV2Enabled: Boolean
        get() = activePipelineMode == AiRuntimePipelineMode.V2_FULL_SWEEP && isPrecautionaryCurtainEnabled
        set(value) {
            isPrecautionaryCurtainEnabled = value
            activePipelineMode = if (value) {
                AiRuntimePipelineMode.V2_FULL_SWEEP
            } else {
                AiRuntimePipelineMode.V1_SAFE_LEGACY
            }
        }
}

/**
 * Named remote patch request carrying ward identity, draft base values, and only modified fields.
 */
data class RemoteAiPolicyPatchRequest(
    val wardId: String,
    val baseEnabled: Boolean? = null,
    val baseProtectionLevel: String? = null,
    val baseSensitivity: String? = null,
    val baseCustomScanPackages: Set<String>? = null,
    val baseExcludedScanPackages: Set<String>? = null,
    val updatedEnabled: Boolean? = null,
    val updatedProtectionLevel: String? = null,
    val updatedSensitivity: String? = null,
    val updatedCustomScanPackages: Set<String>? = null,
    val updatedExcludedScanPackages: Set<String>? = null
) {
    fun modifiedFields(): Set<String> = buildSet {
        if (updatedEnabled != null) add(FIELD_ENABLED)
        if (updatedProtectionLevel != null) add(FIELD_PROTECTION_LEVEL)
        if (updatedSensitivity != null) add(FIELD_SENSITIVITY)
        if (updatedCustomScanPackages != null) add(FIELD_CUSTOM_SCAN_PACKAGES)
        if (updatedExcludedScanPackages != null) add(FIELD_EXCLUDED_SCAN_PACKAGES)
    }

    fun isNoOp(): Boolean = modifiedFields().isEmpty()

    companion object {
        const val FIELD_ENABLED = "isScreenAiEnabledGlobally"
        const val FIELD_PROTECTION_LEVEL = "screenAiProtectionLevel"
        const val FIELD_SENSITIVITY = "screenAiSensitivity"
        const val FIELD_CUSTOM_SCAN_PACKAGES = "customAiScanPackages"
        const val FIELD_EXCLUDED_SCAN_PACKAGES = "excludedAiScanPackages"
    }
}

sealed class AiPolicyMergeOutcome {
    data class Merged(
        val policy: DevicePolicyBundle,
        val changedFields: Set<String>,
        val savedVersion: Long = policy.version,
        val wardAckConfirmed: Boolean = false
    ) : AiPolicyMergeOutcome()

    data class Conflict(
        val conflictingFields: Set<String>,
        val latestPolicy: DevicePolicyBundle
    ) : AiPolicyMergeOutcome()

    data class InvalidInput(
        val field: String,
        val rawValue: String?
    ) : AiPolicyMergeOutcome()

    data class Unauthorized(
        val reason: String
    ) : AiPolicyMergeOutcome()

    data object Offline : AiPolicyMergeOutcome()

    data class Error(
        val message: String,
        val cause: Throwable? = null
    ) : AiPolicyMergeOutcome()
}

object AiPolicyPatchMerger {

    fun mergeRemotePatch(
        targetWardId: String,
        latestWardId: String,
        latest: DevicePolicyBundle,
        request: RemoteAiPolicyPatchRequest
    ): AiPolicyMergeOutcome {
        if (request.wardId.isBlank() ||
            targetWardId.isBlank() ||
            request.wardId != targetWardId ||
            (latestWardId.isNotBlank() && latestWardId != request.wardId)
        ) {
            return AiPolicyMergeOutcome.Unauthorized("ward_id_mismatch")
        }

        val normalizedLevelWrite = request.updatedProtectionLevel?.let { raw ->
            AiProtectionLevel.parseStrictOrNull(raw)?.wireValue
                ?: return AiPolicyMergeOutcome.InvalidInput(
                    RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL,
                    raw
                )
        }
        val normalizedSensitivityWrite = request.updatedSensitivity?.let { raw ->
            AiSensitivity.parseStrictOrNull(raw)?.wireValue
                ?: return AiPolicyMergeOutcome.InvalidInput(
                    RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY,
                    raw
                )
        }

        val conflicts = linkedSetOf<String>()
        if (request.updatedEnabled != null &&
            request.baseEnabled != null &&
            latest.isScreenAiEnabledGlobally != request.baseEnabled
        ) {
            conflicts.add(RemoteAiPolicyPatchRequest.FIELD_ENABLED)
        }
        if (normalizedLevelWrite != null && request.baseProtectionLevel != null) {
            val baseNorm = AiProtectionLevel.normalizeForRoundTrip(request.baseProtectionLevel)
            val latestNorm = AiProtectionLevel.normalizeForRoundTrip(latest.screenAiProtectionLevel)
            if (latestNorm != baseNorm) {
                conflicts.add(RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL)
            }
        }
        if (normalizedSensitivityWrite != null && request.baseSensitivity != null) {
            val baseNorm = AiSensitivity.normalizeForRoundTrip(request.baseSensitivity)
            val latestNorm = AiSensitivity.normalizeForRoundTrip(latest.screenAiSensitivity)
            if (latestNorm != baseNorm) {
                conflicts.add(RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY)
            }
        }
        if (request.updatedCustomScanPackages != null &&
            request.baseCustomScanPackages != null &&
            latest.customAiScanPackages != request.baseCustomScanPackages
        ) {
            conflicts.add(RemoteAiPolicyPatchRequest.FIELD_CUSTOM_SCAN_PACKAGES)
        }
        if (request.updatedExcludedScanPackages != null &&
            request.baseExcludedScanPackages != null &&
            latest.excludedAiScanPackages != request.baseExcludedScanPackages
        ) {
            conflicts.add(RemoteAiPolicyPatchRequest.FIELD_EXCLUDED_SCAN_PACKAGES)
        }

        if (conflicts.isNotEmpty()) {
            return AiPolicyMergeOutcome.Conflict(conflictingFields = conflicts, latestPolicy = latest)
        }

        val merged = latest.copy(
            isScreenAiEnabledGlobally = request.updatedEnabled ?: latest.isScreenAiEnabledGlobally,
            screenAiProtectionLevel = normalizedLevelWrite ?: latest.screenAiProtectionLevel,
            screenAiSensitivity = normalizedSensitivityWrite ?: latest.screenAiSensitivity,
            customAiScanPackages = request.updatedCustomScanPackages ?: latest.customAiScanPackages,
            excludedAiScanPackages = request.updatedExcludedScanPackages ?: latest.excludedAiScanPackages,
            screenAiSchemaVersion = maxOf(
                latest.screenAiSchemaVersion,
                DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
            )
        )
        return AiPolicyMergeOutcome.Merged(
            policy = merged,
            changedFields = request.modifiedFields(),
            savedVersion = merged.version,
            wardAckConfirmed = false
        )
    }

    /**
     * Validates and applies local changes to protection level / sensitivity.
     * Per product decision, when effectively supervised, both fields are gated solely by
     * `isSelfControlAllowed` — NOT by `selfControlAppsAllowed`.
     */
    fun mergeLocalSelfAiPatch(
        current: DevicePolicyBundle,
        isEffectivelySupervised: Boolean,
        newProtectionLevel: String? = null,
        newSensitivity: String? = null
    ): AiPolicyMergeOutcome {
        val normalizedLevelWrite = newProtectionLevel?.let { raw ->
            AiProtectionLevel.parseStrictOrNull(raw)?.wireValue
                ?: return AiPolicyMergeOutcome.InvalidInput(
                    RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL,
                    raw
                )
        }
        val normalizedSensitivityWrite = newSensitivity?.let { raw ->
            AiSensitivity.parseStrictOrNull(raw)?.wireValue
                ?: return AiPolicyMergeOutcome.InvalidInput(
                    RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY,
                    raw
                )
        }

        if (isEffectivelySupervised && !current.isSelfControlAllowed) {
            return AiPolicyMergeOutcome.Unauthorized("supervised_self_control_disabled")
        }

        val changed = linkedSetOf<String>()
        if (normalizedLevelWrite != null && normalizedLevelWrite != current.screenAiProtectionLevel) {
            changed.add(RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL)
        }
        if (normalizedSensitivityWrite != null && normalizedSensitivityWrite != current.screenAiSensitivity) {
            changed.add(RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY)
        }

        val merged = current.copy(
            screenAiProtectionLevel = normalizedLevelWrite ?: current.screenAiProtectionLevel,
            screenAiSensitivity = normalizedSensitivityWrite ?: current.screenAiSensitivity,
            screenAiSchemaVersion = maxOf(
                current.screenAiSchemaVersion,
                DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
            )
        )
        return AiPolicyMergeOutcome.Merged(
            policy = merged,
            changedFields = changed,
            savedVersion = merged.version,
            wardAckConfirmed = true
        )
    }

    fun isWardVersionAcknowledged(savedVersion: Long, acknowledgedVersion: Long?): Boolean =
        acknowledgedVersion != null && acknowledgedVersion >= savedVersion && savedVersion > 0L
}
