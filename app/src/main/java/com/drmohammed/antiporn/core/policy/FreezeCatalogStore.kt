package com.drmohammed.antiporn.core.policy

import android.content.Context
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.core.crypto.Ed25519SignatureVerifier
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicReference

enum class FreezeCatalogApplyResult {
    APPLIED,
    UNCHANGED,
    REJECTED,
    PERSIST_FAILED
}

/**
 * Thread-safe 3-tier New Install Freeze catalog store:
 *  Tier 1: Verified cached remote JSON (`${filesDir}/policy/freeze_catalog_cache.json`)
 *  Tier 2: Bundled asset (`assets/freeze_catalog.json`)
 *  Tier 3: Compiled Kotlin fallback (`NewInstallFreezeCatalog`)
 *
 * Fail-closed: any missing/invalid Ed25519 signature, malformed JSON, unsupported schemaVersion,
 * rollback catalogVersion, or incompatible minAppVersionCode is rejected.
 */
object FreezeCatalogStore {

    private const val TAG = "FreezeCatalogStore"
    private const val ASSET_FILE_NAME = "freeze_catalog.json"
    private const val CACHE_RELATIVE_PATH = "policy/freeze_catalog_cache.json"
    internal const val MAX_CATALOG_BYTES = 512 * 1024
    internal const val SIGNATURE_DOMAIN_PREFIX = "hisn-freeze-catalog-v1\n"

    private val activeCatalogRef = AtomicReference<CompiledFreezeCatalog?>(null)
    private val storeLock = Any()

    fun initialize(
        context: Context,
        publicKeyB64: String = BuildConfig.FREEZE_CATALOG_PUBLIC_KEY_B64
    ) {
        val appContext = context.applicationContext ?: context
        val bundled = try {
            val bundledJson = appContext.assets.open(ASSET_FILE_NAME)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            FreezeCatalogParser.parsePayload(bundledJson, FreezeCatalogSourceTier.BUNDLED_ASSET)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed loading bundled %s", ASSET_FILE_NAME)
            null
        }

        val cacheFile = File(appContext.filesDir, CACHE_RELATIVE_PATH)
        synchronized(storeLock) {
            val cached = readVerifiedCachedCatalog(cacheFile, publicKeyB64, BuildConfig.VERSION_CODE)
            val selected = if (cached != null && cached.catalogVersion >= (bundled?.catalogVersion ?: 0)) {
                cached
            } else {
                bundled
            }
            val existing = activeCatalogRef.get()
            if (existing == null ||
                (selected?.catalogVersion ?: 0) > existing.catalogVersion ||
                ((selected?.catalogVersion ?: 0) == existing.catalogVersion &&
                    selected?.sourceTier == FreezeCatalogSourceTier.REMOTE_CACHED)
            ) {
                activeCatalogRef.set(selected)
            }
            val current = activeCatalogRef.get()
            Timber.tag(TAG).i(
                "Initialized FreezeCatalogStore: version=%d, tier=%s, apps=%d",
                current?.catalogVersion ?: 0,
                current?.sourceTier ?: FreezeCatalogSourceTier.KOTLIN_FALLBACK,
                current?.entries?.size ?: 0
            )
        }
    }

    fun verifyAndApplyRemoteEnvelope(
        context: Context,
        rawEnvelopeJson: String,
        publicKeyB64: String = BuildConfig.FREEZE_CATALOG_PUBLIC_KEY_B64,
        currentAppVersionCode: Int = BuildConfig.VERSION_CODE
    ): FreezeCatalogApplyResult {
        val appContext = context.applicationContext ?: context
        if (activeCatalogRef.get() == null) {
            initialize(appContext, publicKeyB64)
        }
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
    ): FreezeCatalogApplyResult {
        if (publicKeyB64.isBlank()) return FreezeCatalogApplyResult.REJECTED
        val rawBytes = rawEnvelopeJson.toByteArray(Charsets.UTF_8)
        if (rawBytes.size > MAX_CATALOG_BYTES) {
            Timber.tag(TAG).w("Rejected Freeze Catalog: envelope exceeds size cap (%d bytes)", rawBytes.size)
            return FreezeCatalogApplyResult.REJECTED
        }
        val compiled = verifyAndCompileSignedEnvelope(
            rawEnvelopeJson = rawEnvelopeJson,
            publicKeyB64 = publicKeyB64,
            sourceTier = FreezeCatalogSourceTier.REMOTE_CACHED,
            currentAppVersionCode = currentAppVersionCode
        ) ?: return FreezeCatalogApplyResult.REJECTED

        return synchronized(storeLock) {
            val active = activeCatalogRef.get() ?: readVerifiedCachedCatalog(
                cacheFile = cacheFile,
                publicKeyB64 = publicKeyB64,
                currentAppVersionCode = currentAppVersionCode
            )
            val currentVersion = active?.catalogVersion ?: 0
            if (compiled.catalogVersion < currentVersion) {
                Timber.tag(TAG).w(
                    "Rejected rollback Freeze Catalog: incoming=%d < active=%d",
                    compiled.catalogVersion,
                    currentVersion
                )
                return@synchronized FreezeCatalogApplyResult.REJECTED
            }
            if (compiled.catalogVersion == currentVersion &&
                active?.sourceTier == FreezeCatalogSourceTier.REMOTE_CACHED
            ) {
                activeCatalogRef.compareAndSet(null, active)
                Timber.tag(TAG).d("Freeze Catalog unchanged at version=%d", compiled.catalogVersion)
                return@synchronized FreezeCatalogApplyResult.UNCHANGED
            }

            val parent = cacheFile.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                Timber.tag(TAG).w("Failed creating cache directory: %s", parent.absolutePath)
                return@synchronized FreezeCatalogApplyResult.PERSIST_FAILED
            }
            val tmpFile = try {
                File.createTempFile("${cacheFile.name}.", ".tmp", parent)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed creating temp file for Freeze Catalog cache")
                return@synchronized FreezeCatalogApplyResult.PERSIST_FAILED
            }
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(rawBytes)
                    fos.fd.sync()
                }
                if (!tmpFile.renameTo(cacheFile)) {
                    tmpFile.copyTo(cacheFile, overwrite = true)
                }
                activeCatalogRef.set(compiled)
                Timber.tag(TAG).i(
                    "Applied verified remote Freeze Catalog: version=%d, apps=%d",
                    compiled.catalogVersion,
                    compiled.entries.size
                )
                FreezeCatalogApplyResult.APPLIED
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed persisting verified Freeze Catalog cache")
                FreezeCatalogApplyResult.PERSIST_FAILED
            } finally {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }
    }

    internal fun verifyAndCompileSignedEnvelope(
        rawEnvelopeJson: String,
        publicKeyB64: String,
        sourceTier: FreezeCatalogSourceTier,
        currentAppVersionCode: Int
    ): CompiledFreezeCatalog? {
        val envelope = FreezeCatalogParser.parseEnvelope(rawEnvelopeJson) ?: return null
        val signedMessage = (SIGNATURE_DOMAIN_PREFIX + envelope.payloadB64).toByteArray(Charsets.UTF_8)
        val verified = Ed25519SignatureVerifier.verify(
            payloadBytes = signedMessage,
            signatureB64 = envelope.signatureB64,
            publicKeyB64 = publicKeyB64
        )
        if (!verified) {
            Timber.tag(TAG).w("Rejected Freeze Catalog: invalid Ed25519 signature")
            return null
        }
        val payloadBytes = Ed25519SignatureVerifier.decodeBase64Url(envelope.payloadB64) ?: return null
        val payloadJson = decodeUtf8Strictly(payloadBytes) ?: run {
            Timber.tag(TAG).w("Rejected Freeze Catalog: invalid UTF-8 payload")
            return null
        }
        val compiled = FreezeCatalogParser.parsePayload(payloadJson, sourceTier) ?: return null
        if (compiled.catalogVersion != envelope.catalogVersion) {
            Timber.tag(TAG).w(
                "Rejected Freeze Catalog: envelope version (%d) != payload version (%d)",
                envelope.catalogVersion,
                compiled.catalogVersion
            )
            return null
        }
        if (currentAppVersionCode < compiled.minAppVersionCode) {
            Timber.tag(TAG).w(
                "Rejected Freeze Catalog: minAppVersionCode=%d > current=%d",
                compiled.minAppVersionCode,
                currentAppVersionCode
            )
            return null
        }
        return compiled
    }

    private fun readVerifiedCachedCatalog(
        cacheFile: File,
        publicKeyB64: String,
        currentAppVersionCode: Int
    ): CompiledFreezeCatalog? {
        if (!cacheFile.exists() || publicKeyB64.isBlank()) return null
        val size = cacheFile.length()
        if (size <= 0L || size > MAX_CATALOG_BYTES) {
            Timber.tag(TAG).w("Ignoring cached Freeze Catalog with invalid size: %d bytes", size)
            return null
        }
        return try {
            val cachedJson = cacheFile.readText(Charsets.UTF_8)
            verifyAndCompileSignedEnvelope(
                rawEnvelopeJson = cachedJson,
                publicKeyB64 = publicKeyB64,
                sourceTier = FreezeCatalogSourceTier.REMOTE_CACHED,
                currentAppVersionCode = currentAppVersionCode
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading cached Freeze Catalog")
            null
        }
    }

    private fun decodeUtf8Strictly(bytes: ByteArray): String? = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        null
    }

    fun activeCatalog(): CompiledFreezeCatalog? = activeCatalogRef.get()

    fun currentCatalogVersion(): Int = activeCatalogRef.get()?.catalogVersion ?: 0

    fun currentSourceTier(): FreezeCatalogSourceTier =
        activeCatalogRef.get()?.sourceTier ?: FreezeCatalogSourceTier.KOTLIN_FALLBACK

    internal fun setActiveCatalogForTesting(catalog: CompiledFreezeCatalog?) {
        synchronized(storeLock) {
            activeCatalogRef.set(catalog)
        }
    }

    internal fun resetForTesting() {
        synchronized(storeLock) {
            activeCatalogRef.set(null)
        }
    }
}
