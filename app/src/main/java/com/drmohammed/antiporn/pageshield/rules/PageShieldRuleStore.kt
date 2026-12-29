package com.drmohammed.antiporn.pageshield.rules

import android.content.Context
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.core.crypto.Ed25519SignatureVerifier
import com.drmohammed.antiporn.pageshield.registry.PageDetectorStrategy
import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe 3-tier Page Shield rule store:
 *  Tier 1: Verified cached remote JSON (`${filesDir}/pageshield/rules_cache.json`)
 *  Tier 2: Bundled asset (`assets/page_shield_rules.json`)
 *  Tier 3: Compiled Kotlin fallback (`PageShieldDefaultCatalog`)
 *
 * Fail-closed: any missing/invalid Ed25519 signature, malformed JSON, unsupported schemaVersion,
 * rollback rulesVersion, or incompatible minAppVersionCode is silently rejected.
 */
object PageShieldRuleStore {

    private const val TAG = "PageShieldRuleStore"
    private const val ASSET_FILE_NAME = "page_shield_rules.json"
    private const val CACHE_RELATIVE_PATH = "pageshield/rules_cache.json"

    private val activeRuleSet = AtomicReference<CompiledRuleSet?>(null)

    fun initialize(
        context: Context,
        publicKeyB64: String = BuildConfig.PAGE_SHIELD_RULES_PUBLIC_KEY_B64
    ) {
        val appContext = context.applicationContext ?: context
        val bundled = try {
            val bundledJson = appContext.assets.open(ASSET_FILE_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
            PageShieldRuleCompiler.compilePayload(bundledJson, RuleSourceTier.BUNDLED_ASSET)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed loading bundled %s", ASSET_FILE_NAME)
            null
        }

        val cacheFile = File(appContext.filesDir, CACHE_RELATIVE_PATH)
        val cached = if (cacheFile.exists() && publicKeyB64.isNotBlank()) {
            try {
                val cachedJson = cacheFile.readText(Charsets.UTF_8)
                verifyAndCompileSignedEnvelope(
                    rawEnvelopeJson = cachedJson,
                    publicKeyB64 = publicKeyB64,
                    sourceTier = RuleSourceTier.REMOTE_CACHED,
                    currentAppVersionCode = BuildConfig.VERSION_CODE
                )
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed reading cached Page Shield rules")
                null
            }
        } else {
            null
        }

        val selected = if (cached != null && cached.rulesVersion >= (bundled?.rulesVersion ?: 0)) {
            cached
        } else {
            bundled
        }
        activeRuleSet.set(selected)
        Timber.tag(TAG).i(
            "Initialized PageShieldRuleStore: version=%d, tier=%s, pages=%d",
            selected?.rulesVersion ?: 0,
            selected?.sourceTier ?: RuleSourceTier.KOTLIN_FALLBACK,
            selected?.strategiesByPageId?.size ?: 0
        )
    }

    fun verifyAndApplyRemoteEnvelope(
        context: Context,
        rawEnvelopeJson: String,
        publicKeyB64: String = BuildConfig.PAGE_SHIELD_RULES_PUBLIC_KEY_B64,
        currentAppVersionCode: Int = BuildConfig.VERSION_CODE
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val cacheFile = File(appContext.filesDir, CACHE_RELATIVE_PATH)
        return verifyAndApplyRemoteEnvelopeToFile(
            cacheFile = cacheFile,
            rawEnvelopeJson = rawEnvelopeJson,
            publicKeyB64 = publicKeyB64,
            currentAppVersionCode = currentAppVersionCode
        )
    }

    internal fun verifyAndApplyRemoteEnvelopeToFile(
        cacheFile: File,
        rawEnvelopeJson: String,
        publicKeyB64: String,
        currentAppVersionCode: Int
    ): Boolean {
        if (publicKeyB64.isBlank()) return false
        val compiled = verifyAndCompileSignedEnvelope(
            rawEnvelopeJson = rawEnvelopeJson,
            publicKeyB64 = publicKeyB64,
            sourceTier = RuleSourceTier.REMOTE_CACHED,
            currentAppVersionCode = currentAppVersionCode
        ) ?: return false

        val currentVersion = activeRuleSet.get()?.rulesVersion ?: 0
        if (compiled.rulesVersion < currentVersion) {
            Timber.tag(TAG).w(
                "Rejected rollback Page Shield rules: incoming=%d < active=%d",
                compiled.rulesVersion,
                currentVersion
            )
            return false
        }

        return try {
            val parent = cacheFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val tmpFile = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmpFile.writeText(rawEnvelopeJson, Charsets.UTF_8)
            if (cacheFile.exists()) {
                cacheFile.delete()
            }
            if (!tmpFile.renameTo(cacheFile)) {
                tmpFile.copyTo(cacheFile, overwrite = true)
                tmpFile.delete()
            }
            activeRuleSet.set(compiled)
            Timber.tag(TAG).i(
                "Applied verified remote Page Shield rules: version=%d, pages=%d",
                compiled.rulesVersion,
                compiled.strategiesByPageId.size
            )
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed persisting verified Page Shield rules cache")
            false
        }
    }

    internal fun verifyAndCompileSignedEnvelope(
        rawEnvelopeJson: String,
        publicKeyB64: String,
        sourceTier: RuleSourceTier,
        currentAppVersionCode: Int
    ): CompiledRuleSet? {
        val envelope = PageShieldRuleCompiler.parseEnvelope(rawEnvelopeJson) ?: return null
        val verified = Ed25519SignatureVerifier.verify(
            payloadBytes = envelope.payloadB64.toByteArray(Charsets.UTF_8),
            signatureB64 = envelope.signatureB64,
            publicKeyB64 = publicKeyB64
        )
        if (!verified) {
            Timber.tag(TAG).w("Rejected Page Shield rules: invalid Ed25519 signature")
            return null
        }
        val payloadBytes = Ed25519SignatureVerifier.decodeBase64Url(envelope.payloadB64) ?: return null
        val payloadJson = payloadBytes.toString(Charsets.UTF_8)
        val compiled = PageShieldRuleCompiler.compilePayload(payloadJson, sourceTier) ?: return null
        if (compiled.rulesVersion != envelope.rulesVersion) {
            Timber.tag(TAG).w(
                "Rejected Page Shield rules: envelope version (%d) != payload version (%d)",
                envelope.rulesVersion,
                compiled.rulesVersion
            )
            return null
        }
        if (currentAppVersionCode < compiled.minAppVersionCode) {
            Timber.tag(TAG).w(
                "Rejected Page Shield rules: minAppVersionCode=%d > current=%d",
                compiled.minAppVersionCode,
                currentAppVersionCode
            )
            return null
        }
        return compiled
    }

    fun resolveStrategy(pageId: String, fallback: PageDetectorStrategy): PageDetectorStrategy {
        return activeRuleSet.get()?.strategiesByPageId?.get(pageId) ?: fallback
    }

    fun currentRulesVersion(): Int = activeRuleSet.get()?.rulesVersion ?: 0

    fun currentSourceTier(): RuleSourceTier = activeRuleSet.get()?.sourceTier ?: RuleSourceTier.KOTLIN_FALLBACK

    internal fun resetForTesting() {
        activeRuleSet.set(null)
    }
}
