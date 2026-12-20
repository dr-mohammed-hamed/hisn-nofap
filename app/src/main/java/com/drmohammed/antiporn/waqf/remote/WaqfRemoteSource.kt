package com.drmohammed.antiporn.waqf.remote

import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.ota.remote.OtaRemoteSource
import com.drmohammed.antiporn.waqf.model.WaqfActionValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/**
 * Remote data source for fetching `waqf_config.json` from Cloudflare R2 distribution.
 *
 * Uses strict tight timeouts (3s connect / 3.5s read), host allowlisting via
 * [OtaRemoteSource.isAllowedOtaUri], manual redirect validation (`instanceFollowRedirects = false`),
 * bounded response streaming on [Dispatchers.IO], and optional RFC 8032 Ed25519 signature
 * verification when [BuildConfig.WAQF_PUBLIC_KEY_B64] is configured.
 */
object WaqfRemoteSource {

    private const val TAG = "AntiPorn_WaqfRemote"

    const val CONNECT_TIMEOUT_MS = 3_000
    const val READ_TIMEOUT_MS = 3_500
    const val MAX_RESPONSE_BYTES = 256 * 1024 // 256 KB safety limit
    private const val MAX_SIGNATURE_BYTES = 512
    private const val MAX_REDIRECTS = 5
    private const val BUFFER_SIZE = 8 * 1024
    private const val HEADER_WAQF_SIGNATURE = "X-Waqf-Signature"

    val DEFAULT_WAQF_CONFIG_URL: String
        get() = "${BuildConfig.OTA_BASE_URL.trimEnd('/')}/waqf_config.json"

    @VisibleForTesting
    @Volatile
    internal var fetchJsonOverride: (suspend (String) -> Result<String>)? = null

    /**
     * Fetches the raw `waqf_config.json` payload from [url].
     * Enforces HTTPS, allowlisted host, manual redirect validation, HTTP 200, tight timeouts,
     * 256 KB maximum payload size, and Ed25519 signature verification when configured.
     */
    suspend fun fetchWaqfConfigJson(url: String = DEFAULT_WAQF_CONFIG_URL): Result<String> =
        withContext(Dispatchers.IO) {
            fetchJsonOverride?.let { override ->
                return@withContext try {
                    override(url)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }

            if (!WaqfActionValidator.isSafeHttpsUrl(url) || !OtaRemoteSource.isAllowedOtaUri(url)) {
                return@withContext Result.failure(
                    IOException("Rejected untrusted or non-HTTPS Waqf config URL: $url")
                )
            }

            try {
                val response = fetchAllowlistedBytes(
                    initialUrl = url.trim(),
                    acceptHeader = "application/json",
                    maxBytes = MAX_RESPONSE_BYTES
                )

                val configuredPublicKey = BuildConfig.WAQF_PUBLIC_KEY_B64.trim()
                if (configuredPublicKey.isNotEmpty()) {
                    val signatureB64 = response.signatureHeader?.takeIf { it.isNotBlank() }
                        ?: fetchDetachedSignature(response.finalUrl)
                    if (signatureB64.isNullOrBlank() ||
                        !verifyEd25519Signature(response.bytes, signatureB64, configuredPublicKey)
                    ) {
                        Timber.tag(TAG).w("Waqf config Ed25519 signature verification failed")
                        return@withContext Result.failure(
                            IOException("Waqf config Ed25519 signature verification failed")
                        )
                    }
                }

                val jsonText = String(response.bytes, Charsets.UTF_8)
                if (jsonText.isBlank()) {
                    return@withContext Result.failure(IOException("Empty Waqf config response from $url"))
                }

                Result.success(jsonText)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Error fetching Waqf config from %s", url)
                Result.failure(t)
            }
        }

    private data class FetchedPayload(
        val finalUrl: String,
        val bytes: ByteArray,
        val signatureHeader: String?
    )

    private suspend fun fetchDetachedSignature(configFinalUrl: String): String? {
        val sigUrl = "$configFinalUrl.sig"
        if (!WaqfActionValidator.isSafeHttpsUrl(sigUrl) || !OtaRemoteSource.isAllowedOtaUri(sigUrl)) {
            return null
        }
        return try {
            val sigResp = fetchAllowlistedBytes(
                initialUrl = sigUrl,
                acceptHeader = "text/plain, application/octet-stream",
                maxBytes = MAX_SIGNATURE_BYTES
            )
            String(sigResp.bytes, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed fetching detached Waqf signature from %s", sigUrl)
            null
        }
    }

    private suspend fun fetchAllowlistedBytes(
        initialUrl: String,
        acceptHeader: String,
        maxBytes: Int
    ): FetchedPayload {
        var currentUrl = initialUrl
        var redirectCount = 0
        var finalConnection: HttpURLConnection? = null

        try {
            while (redirectCount < MAX_REDIRECTS) {
                currentCoroutineContext().ensureActive()
                val uri = URI(currentUrl)
                val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", acceptHeader)
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", "Hisn-Waqf-Client")
                }

                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 || code == 308
                ) {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (location.isNullOrBlank()) {
                        throw IOException("Waqf redirect missing Location header (HTTP $code)")
                    }
                    val resolved = try {
                        uri.resolve(location.trim()).toString()
                    } catch (_: Exception) {
                        location.trim()
                    }
                    if (!WaqfActionValidator.isSafeHttpsUrl(resolved) || !OtaRemoteSource.isAllowedOtaUri(resolved)) {
                        throw IOException("Rejected untrusted Waqf redirect URL: $resolved")
                    }
                    currentUrl = resolved
                    redirectCount++
                    continue
                }

                finalConnection = conn
                break
            }

            val conn = finalConnection
                ?: throw IOException("Too many redirects while fetching Waqf resource: $initialUrl")

            val responseCode = conn.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                val errorMsg = "HTTP $responseCode: ${conn.responseMessage}"
                Timber.tag(TAG).w("Waqf resource fetch failed: %s", errorMsg)
                throw IOException("Failed to fetch Waqf config ($errorMsg)")
            }

            val declaredLength = conn.contentLengthLong
            if (declaredLength > maxBytes) {
                throw IOException("Waqf payload exceeds max size ($declaredLength bytes)")
            }

            val sigHeader = conn.getHeaderField(HEADER_WAQF_SIGNATURE)?.trim()
            val payloadBytes = conn.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(BUFFER_SIZE)
                var totalRead = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val bytesRead = input.read(buffer)
                    if (bytesRead == -1) break
                    totalRead += bytesRead
                    if (totalRead > maxBytes) {
                        throw IOException("Waqf payload exceeded max size ($maxBytes bytes)")
                    }
                    output.write(buffer, 0, bytesRead)
                }
                output.toByteArray()
            }

            return FetchedPayload(
                finalUrl = currentUrl,
                bytes = payloadBytes,
                signatureHeader = sigHeader
            )
        } finally {
            try {
                finalConnection?.disconnect()
            } catch (ignored: Exception) {
                Timber.tag(TAG).w(ignored, "Error disconnecting Waqf HTTP connection")
            }
        }
    }

    /**
     * Verifies a Base64-encoded RFC 8032 Ed25519 signature over [payloadBytes] using
     * a Base64-encoded public key (either raw 32-byte Ed25519 key or 44-byte X.509/SPKI DER key).
     * Pure-Kotlin implementation so verification works identically on Android API 24–36 and JVM.
     */
    internal fun verifyEd25519Signature(
        payloadBytes: ByteArray,
        signatureB64: String,
        publicKeyB64: String
    ): Boolean {
        return try {
            val sigBytes = decodeBase64(signatureB64.trim())
            val pubKeyBytes = extractRawEd25519PublicKey(decodeBase64(publicKeyB64.trim()))
                ?: return false
            Ed25519Verifier.verify(payloadBytes, sigBytes, pubKeyBytes)
        } catch (_: Throwable) {
            false
        }
    }

    private val ED25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    )

    private fun extractRawEd25519PublicKey(decoded: ByteArray): ByteArray? {
        if (decoded.size == 32) return decoded
        if (decoded.size == 44 && decoded.copyOfRange(0, 12).contentEquals(ED25519_SPKI_PREFIX)) {
            return decoded.copyOfRange(12, 44)
        }
        return null
    }

    @Suppress("NewApi")
    private fun decodeBase64(b64: String): ByteArray = try {
        android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
    } catch (_: Throwable) {
        java.util.Base64.getDecoder().decode(b64)
    }

    /**
     * Self-contained RFC 8032 §5.1.7 Ed25519 signature verifier using [BigInteger] and SHA-512.
     */
    private object Ed25519Verifier {
        private val TWO = BigInteger.valueOf(2)
        private val P = TWO.pow(255).subtract(BigInteger.valueOf(19))
        private val L = TWO.pow(252).add(BigInteger("27742317777372353535851937790883648493"))
        private val D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P)
        private val TWO_D = TWO.multiply(D).mod(P)
        private val SQRT_M1 = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
        private val P_MINUS_5_OVER_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3)

        private data class ExtPoint(
            val x: BigInteger,
            val y: BigInteger,
            val z: BigInteger,
            val t: BigInteger
        )

        private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        private val BASE_POINT: ExtPoint by lazy {
            val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val bx = recoverX(by, 0) ?: error("Invalid Ed25519 base point")
            ExtPoint(bx, by, BigInteger.ONE, bx.multiply(by).mod(P))
        }

        fun verify(message: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean {
            if (signature.size != 64 || publicKey.size != 32) return false

            val rEnc = signature.copyOfRange(0, 32)
            val sEnc = signature.copyOfRange(32, 64)

            val s = fromLittleEndian(sEnc)
            if (s >= L) return false

            val aPoint = decodePoint(publicKey) ?: return false
            val rPoint = decodePoint(rEnc) ?: return false

            val digest = MessageDigest.getInstance("SHA-512").apply {
                update(rEnc)
                update(publicKey)
                update(message)
            }.digest()
            val k = fromLittleEndian(digest).mod(L)

            val lhs = scalarMul(BASE_POINT, s)
            val rhs = pointAdd(rPoint, scalarMul(aPoint, k))
            return pointsEqual(lhs, rhs)
        }

        private fun fromLittleEndian(bytes: ByteArray): BigInteger {
            val be = ByteArray(bytes.size)
            for (i in bytes.indices) {
                be[i] = bytes[bytes.size - 1 - i]
            }
            return BigInteger(1, be)
        }

        private fun decodePoint(encoded: ByteArray): ExtPoint? {
            if (encoded.size != 32) return null
            val yBytes = encoded.copyOf()
            val xSign = (yBytes[31].toInt() ushr 7) and 1
            yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()

            val y = fromLittleEndian(yBytes)
            if (y >= P) return null

            val x = recoverX(y, xSign) ?: return null
            return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
        }

        private fun recoverX(y: BigInteger, xSign: Int): BigInteger? {
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)

            val v3 = v.multiply(v).mod(P).multiply(v).mod(P)
            val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
            var x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_OVER_8, P))
                .mod(P)

            val check = v.multiply(x).mod(P).multiply(x).mod(P)
            when (check) {
                u -> Unit
                P.subtract(u).mod(P) -> x = x.multiply(SQRT_M1).mod(P)
                else -> return null
            }

            if (x == BigInteger.ZERO && xSign == 1) return null
            val isOdd = x.testBit(0)
            if (isOdd != (xSign == 1)) {
                x = P.subtract(x)
            }
            return x
        }

        private fun pointAdd(p1: ExtPoint, p2: ExtPoint): ExtPoint {
            val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
            val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
            val c = TWO_D.multiply(p1.t).mod(P).multiply(p2.t).mod(P)
            val d = TWO.multiply(p1.z).mod(P).multiply(p2.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)
            return ExtPoint(
                x = e.multiply(f).mod(P),
                y = g.multiply(h).mod(P),
                z = f.multiply(g).mod(P),
                t = e.multiply(h).mod(P)
            )
        }

        private fun scalarMul(point: ExtPoint, scalar: BigInteger): ExtPoint {
            var acc = IDENTITY
            var base = point
            val bitLen = scalar.bitLength()
            for (i in 0 until bitLen) {
                if (scalar.testBit(i)) {
                    acc = pointAdd(acc, base)
                }
                base = pointAdd(base, base)
            }
            return acc
        }

        private fun pointsEqual(p1: ExtPoint, p2: ExtPoint): Boolean {
            val xEq = p1.x.multiply(p2.z).mod(P) == p2.x.multiply(p1.z).mod(P)
            val yEq = p1.y.multiply(p2.z).mod(P) == p2.y.multiply(p1.z).mod(P)
            return xEq && yEq
        }
    }
}
