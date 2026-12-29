package com.drmohammed.antiporn.pageshield.rules

import com.drmohammed.antiporn.pageshield.registry.PageDetectorStrategy

const val SUPPORTED_SCHEMA_VERSION = 1

enum class RuleSourceTier {
    REMOTE_CACHED,
    BUNDLED_ASSET,
    KOTLIN_FALLBACK
}

data class SignedRulesEnvelope(
    val schemaVersion: Int,
    val rulesVersion: Int,
    val generatedAtUtc: String,
    val payloadB64: String,
    val signatureB64: String
)

data class CompiledRuleSet(
    val schemaVersion: Int,
    val rulesVersion: Int,
    val minAppVersionCode: Int,
    val strategiesByPageId: Map<String, PageDetectorStrategy>,
    val sourceTier: RuleSourceTier
)
