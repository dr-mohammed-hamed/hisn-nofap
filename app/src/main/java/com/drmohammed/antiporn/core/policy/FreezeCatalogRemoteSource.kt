package com.drmohammed.antiporn.core.policy

import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.ota.remote.OtaRemoteSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/**
 * Fetches signed `freeze-catalog.json` envelopes from the existing Cloudflare R2 bucket.
 * Enforces HTTPS host allowlisting via [OtaRemoteSource.isAllowedOtaUri], disables redirects,
 * and caps response size to prevent memory abuse.
 */
object FreezeCatalogRemoteSource {

    private const val TAG = "FreezeCatalogRemote"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RESPONSE_BYTES = 512 * 1024 // 512 KB cap
    private const val BUFFER_SIZE = 8 * 1024

    val DEFAULT_CATALOG_URL: String
        get() = "${BuildConfig.OTA_BASE_URL.trimEnd('/')}/freeze-catalog.json"

    suspend fun fetchSignedEnvelope(url: String = DEFAULT_CATALOG_URL): Result<String> =
        withContext(Dispatchers.IO) {
            val trimmedUrl = url.trim()
            if (!OtaRemoteSource.isAllowedOtaUri(trimmedUrl)) {
                return@withContext Result.failure(
                    IOException("Untrusted Freeze Catalog URL rejected: $trimmedUrl")
                )
            }
            var connection: HttpURLConnection? = null
            try {
                val conn = (URI.create(trimmedUrl).toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "Hisn-FreezeCatalog/1")
                }
                connection = conn
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    return@withContext Result.failure(
                        IOException("HTTP $code: ${conn.responseMessage}")
                    )
                }
                val contentLength = conn.contentLengthLong
                if (contentLength > MAX_RESPONSE_BYTES) {
                    return@withContext Result.failure(
                        IOException("Catalog response exceeds max size cap ($contentLength bytes)")
                    )
                }
                val body = conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(BUFFER_SIZE)
                    var total = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > MAX_RESPONSE_BYTES) {
                            throw IOException("Catalog stream exceeded max size cap ($MAX_RESPONSE_BYTES bytes)")
                        }
                        out.write(buf, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                }
                if (body.isBlank()) {
                    return@withContext Result.failure(IOException("Empty Freeze Catalog response"))
                }
                Result.success(body)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed fetching remote Freeze Catalog from %s", trimmedUrl)
                Result.failure(e)
            } finally {
                try {
                    connection?.disconnect()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Ignored disconnect error for Freeze Catalog request")
                }
            }
        }
}
