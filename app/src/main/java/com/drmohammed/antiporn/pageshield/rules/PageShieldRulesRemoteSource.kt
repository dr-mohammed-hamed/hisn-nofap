package com.drmohammed.antiporn.pageshield.rules

import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.ota.remote.OtaRemoteSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/**
 * Fetches signed `page-shield-rules.json` envelopes from the existing Cloudflare R2 bucket.
 * Enforces HTTPS host allowlisting via [OtaRemoteSource.isAllowedOtaUri], disables redirects,
 * and caps response size to prevent memory abuse.
 */
object PageShieldRulesRemoteSource {

    private const val TAG = "PageShieldRulesRemote"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RESPONSE_BYTES = 512 * 1024 // 512 KB cap
    private const val BUFFER_SIZE = 8 * 1024

    val DEFAULT_RULES_URL: String
        get() = "${BuildConfig.OTA_BASE_URL.trimEnd('/')}/page-shield-rules.json"

    suspend fun fetchSignedEnvelope(url: String = DEFAULT_RULES_URL): Result<String> =
        withContext(Dispatchers.IO) {
            val trimmedUrl = url.trim()
            if (!OtaRemoteSource.isAllowedOtaUri(trimmedUrl)) {
                return@withContext Result.failure(
                    IOException("Untrusted Page Shield rules URL rejected: $trimmedUrl")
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
                    setRequestProperty("User-Agent", "Hisn-PageShield-Rules/1")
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
                        IOException("Rules response exceeds max size cap ($contentLength bytes)")
                    )
                }
                val body = conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(BUFFER_SIZE)
                    var total = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > MAX_RESPONSE_BYTES) {
                            throw IOException("Rules stream exceeded max size cap ($MAX_RESPONSE_BYTES bytes)")
                        }
                        out.write(buf, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                }
                if (body.isBlank()) {
                    return@withContext Result.failure(IOException("Empty Page Shield rules response"))
                }
                Result.success(body)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed fetching remote Page Shield rules from %s", trimmedUrl)
                Result.failure(e)
            } finally {
                try {
                    connection?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
}
