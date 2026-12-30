package com.drmohammed.antiporn.plus.data

import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

class PlusApiException(
    val statusCode: Int,
    val errorCode: String,
    val messageAr: String? = null,
    val messageEn: String? = null,
    override val message: String = "Plus API error ($statusCode: $errorCode)"
) : IOException(message)

data class PlusSubmitRequestResult(
    val request: PlusPendingRequestSummary,
    val provisionalToken: String? = null,
    val instantActivationGranted: Boolean = false
)

data class PlusRemoteStatusResponse(
    val active: Boolean,
    val token: String?,
    val latestRequest: PlusPendingRequestSummary?,
    val giftVaultAvailable: Boolean,
    val trialEligible: Boolean = false
)

data class PlusTokenResponse(
    val token: String,
    val vaultId: String? = null
)

/**
 * HTTPS-only API client for `hisn-plus-worker` using [HttpURLConnection] on [Dispatchers.IO].
 * Sends `X-Hisn-Client-Key` and `X-Hisn-Install-Id` headers with strict timeouts and bounded reads.
 */
open class PlusApiClient(
    private val installIdProvider: PlusInstallIdProvider
) {
    @androidx.annotation.VisibleForTesting
    internal var baseUrlProvider: () -> String = { BuildConfig.PLUS_API_URL }

    @androidx.annotation.VisibleForTesting
    internal var clientKeyProvider: () -> String = { BuildConfig.PLUS_CLIENT_KEY }
    open suspend fun fetchSignedConfig(): Result<Pair<ByteArray, String?>> =
        withContext(Dispatchers.IO) {
            runApiCall {
                val base = requireConfiguredBaseUrl()
                val conn = openConnection("$base/v1/config", "GET")
                try {
                    val code = conn.responseCode
                    val bytes = readResponseBytes(conn, code)
                    if (code !in 200..299) {
                        throw parseApiError(code, String(bytes, Charsets.UTF_8))
                    }
                    val sig = conn.getHeaderField(HEADER_PLUS_SIGNATURE)?.trim()?.takeIf { it.isNotEmpty() }
                    bytes to sig
                } finally {
                    conn.disconnect()
                }
            }
        }

    open suspend fun submitPaymentRequest(
        planId: String,
        channelId: String,
        amountEgp: Int,
        senderRef: String,
        note: String?,
        giftMode: PlusGiftMode,
        receiptBytes: ByteArray? = null,
        receiptMimeType: String? = null
    ): Result<PlusSubmitRequestResult> = withContext(Dispatchers.IO) {
        runApiCall {
            val base = requireConfiguredBaseUrl()
            val installId = installIdProvider.getOrCreateInstallId()
            val conn = openConnection("$base/v1/requests", "POST")
            try {
                conn.doOutput = true
                if (receiptBytes != null && receiptBytes.isNotEmpty() && !receiptMimeType.isNullOrBlank()) {
                    val normalizedMime = receiptMimeType.trim().lowercase()
                    if (normalizedMime !in ALLOWED_RECEIPT_MIME_TYPES ||
                        normalizedMime.contains('\r') || normalizedMime.contains('\n')
                    ) {
                        throw PlusApiException(
                            statusCode = 0,
                            errorCode = "unsupported_receipt_type",
                            messageAr = "صيغة صورة الإيصال غير مدعومة. الصيغ المقبولة: JPEG وPNG وWebP.",
                            messageEn = "Unsupported receipt format. Allowed: JPEG, PNG, WebP."
                        )
                    }
                    val boundary = "----HisnPlus${UUID.randomUUID().toString().replace("-", "")}"
                    val body = buildMultipartBody(
                        boundary = boundary,
                        installId = installId,
                        planId = planId,
                        channelId = channelId,
                        amountEgp = amountEgp,
                        senderRef = senderRef,
                        note = note,
                        giftMode = giftMode,
                        receiptBytes = receiptBytes,
                        receiptMimeType = normalizedMime
                    )
                    conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    conn.setFixedLengthStreamingMode(body.size)
                    conn.outputStream.use { it.write(body) }
                } else {
                    val json = JSONObject().apply {
                        put("installId", installId)
                        put("planId", planId)
                        put("channelId", channelId)
                        put("amountEgp", amountEgp)
                        put("senderRef", senderRef)
                        if (!note.isNullOrBlank()) put("note", note)
                        put("giftMode", giftMode.wireName)
                    }.toString().toByteArray(Charsets.UTF_8)
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setFixedLengthStreamingMode(json.size)
                    conn.outputStream.use { it.write(json) }
                }

                val code = conn.responseCode
                val bodyText = String(readResponseBytes(conn, code), Charsets.UTF_8)
                if (code !in 200..299) {
                    throw parseApiError(code, bodyText)
                }
                val root = JSONObject(bodyText)
                val summary = PlusPendingRequestSummary.fromJsonObject(root.optJSONObject("request"))
                    ?: throw PlusApiException(code, "invalid_response", message = "Missing request summary")
                val provisionalToken = root.optString("provisionalToken").trim().takeIf {
                    it.isNotEmpty() && !root.isNull("provisionalToken")
                }
                val instantGranted = root.optBoolean("instantActivationGranted", false)
                PlusSubmitRequestResult(summary, provisionalToken, instantGranted)
            } finally {
                conn.disconnect()
            }
        }
    }

    open suspend fun fetchEntitlementStatus(doAgeDays: Int): Result<PlusRemoteStatusResponse> =
        withContext(Dispatchers.IO) {
            runApiCall {
                val base = requireConfiguredBaseUrl()
                val installId = installIdProvider.getOrCreateInstallId()
                val encodedId = URLEncoder.encode(installId, Charsets.UTF_8.name())
                val url = "$base/v1/entitlement/status?installId=$encodedId&doAgeDays=${doAgeDays.coerceAtLeast(0)}"
                val conn = openConnection(url, "GET")
                try {
                    val code = conn.responseCode
                    val bodyText = String(readResponseBytes(conn, code), Charsets.UTF_8)
                    if (code !in 200..299) {
                        throw parseApiError(code, bodyText)
                    }
                    val root = JSONObject(bodyText)
                    val token = root.optString("token").trim().takeIf {
                        it.isNotEmpty() && !root.isNull("token")
                    }
                    val latestReq = PlusPendingRequestSummary.fromJsonObject(root.optJSONObject("latestRequest"))
                        ?: PlusPendingRequestSummary.fromJsonObject(root.optJSONObject("pendingRequest"))
                    PlusRemoteStatusResponse(
                        active = root.optBoolean("active", false),
                        token = token,
                        latestRequest = latestReq,
                        giftVaultAvailable = root.optBoolean("giftVaultAvailable", false),
                        trialEligible = root.optBoolean("trialEligible", false)
                    )
                } finally {
                    conn.disconnect()
                }
            }
        }

    open suspend fun redeemGiftCode(code: String): Result<PlusTokenResponse> =
        withContext(Dispatchers.IO) {
            runApiCall {
                val base = requireConfiguredBaseUrl()
                val installId = installIdProvider.getOrCreateInstallId()
                val payload = JSONObject().apply {
                    put("installId", installId)
                    put("code", code.trim().uppercase())
                }
                val root = postJson("$base/v1/gifts/redeem", payload)
                val token = root.optString("token").trim().takeIf {
                    it.isNotEmpty() && !root.isNull("token")
                } ?: throw PlusApiException(200, "missing_token", message = "Missing entitlement token")
                PlusTokenResponse(token = token)
            }
        }

    open suspend fun claimGiftVault(doAgeDays: Int): Result<PlusTokenResponse> =
        withContext(Dispatchers.IO) {
            runApiCall {
                val base = requireConfiguredBaseUrl()
                val installId = installIdProvider.getOrCreateInstallId()
                val payload = JSONObject().apply {
                    put("installId", installId)
                    put("doAgeDays", doAgeDays.coerceAtLeast(0))
                }
                val root = postJson("$base/v1/gifts/vault/claim", payload)
                val token = root.optString("token").trim().takeIf {
                    it.isNotEmpty() && !root.isNull("token")
                } ?: throw PlusApiException(200, "missing_token", message = "Missing entitlement token")
                val vaultId = root.optString("vaultId").trim().takeIf {
                    it.isNotEmpty() && !root.isNull("vaultId")
                }
                PlusTokenResponse(token = token, vaultId = vaultId)
            }
        }

    open suspend fun startFreeTrial(): Result<PlusTokenResponse> =
        withContext(Dispatchers.IO) {
            runApiCall {
                val base = requireConfiguredBaseUrl()
                val installId = installIdProvider.getOrCreateInstallId()
                val payload = JSONObject().apply { put("installId", installId) }
                val root = postJson("$base/v1/trial/start", payload)
                val token = root.optString("token").trim().takeIf {
                    it.isNotEmpty() && !root.isNull("token")
                } ?: throw PlusApiException(200, "missing_token", message = "Missing trial token")
                PlusTokenResponse(token = token)
            }
        }

    private suspend fun postJson(url: String, payload: JSONObject): JSONObject {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val conn = openConnection(url, "POST")
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val bodyText = String(readResponseBytes(conn, code), Charsets.UTF_8)
            if (code !in 200..299) {
                throw parseApiError(code, bodyText)
            }
            return JSONObject(bodyText)
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun <T> runApiCall(block: suspend () -> T): Result<T> {
        return try {
            currentCoroutineContext().ensureActive()
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Plus API call failed")
            Result.failure(e)
        }
    }

    private fun requireConfiguredBaseUrl(): String {
        val raw = baseUrlProvider().trim().trimEnd('/')
        if (raw.isEmpty()) {
            throw PlusApiException(0, "not_configured", message = "PLUS_API_URL is not configured")
        }
        val uri = try {
            URI.create(raw)
        } catch (e: IllegalArgumentException) {
            throw PlusApiException(0, "invalid_url", message = "Invalid PLUS_API_URL")
        }
        if (!"https".equals(uri.scheme, ignoreCase = true) || uri.host.isNullOrBlank()) {
            throw PlusApiException(0, "insecure_url", message = "PLUS_API_URL must use HTTPS")
        }
        if (clientKeyProvider().trim().isEmpty()) {
            throw PlusApiException(0, "missing_client_key", message = "PLUS_CLIENT_KEY is not configured")
        }
        return raw
    }

    private fun openConnection(url: String, method: String): HttpURLConnection {
        val conn = URI.create(url).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Cache-Control", "no-cache")
        conn.setRequestProperty("X-Hisn-Client-Key", clientKeyProvider().trim())
        conn.setRequestProperty("X-Hisn-Install-Id", installIdProvider.getOrCreateInstallId())
        return conn
    }

    private fun readResponseBytes(conn: HttpURLConnection, statusCode: Int): ByteArray {
        val stream: InputStream? = if (statusCode in 200..299) conn.inputStream else conn.errorStream
        if (stream == null) return ByteArray(0)
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(BUFFER_SIZE)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("Plus API response exceeded $MAX_RESPONSE_BYTES bytes")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun parseApiError(statusCode: Int, bodyText: String): PlusApiException {
        return try {
            val obj = JSONObject(bodyText)
            val code = obj.optString("error", "http_$statusCode")
            val msgAr = obj.optString("messageAr").takeIf { it.isNotBlank() && !obj.isNull("messageAr") }
            val msgEn = obj.optString("messageEn").takeIf { it.isNotBlank() && !obj.isNull("messageEn") }
            PlusApiException(statusCode, code, msgAr, msgEn, msgEn ?: msgAr ?: code)
        } catch (_: org.json.JSONException) {
            PlusApiException(statusCode, "http_$statusCode")
        }
    }

    private fun buildMultipartBody(
        boundary: String,
        installId: String,
        planId: String,
        channelId: String,
        amountEgp: Int,
        senderRef: String,
        note: String?,
        giftMode: PlusGiftMode,
        receiptBytes: ByteArray,
        receiptMimeType: String
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeTextField(name: String, value: String) {
            out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
            out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray(Charsets.UTF_8))
            out.write(value.toByteArray(Charsets.UTF_8))
            out.write("\r\n".toByteArray(Charsets.UTF_8))
        }

        writeTextField("installId", installId)
        writeTextField("planId", planId)
        writeTextField("channelId", channelId)
        writeTextField("amountEgp", amountEgp.toString())
        writeTextField("senderRef", senderRef)
        if (!note.isNullOrBlank()) writeTextField("note", note)
        writeTextField("giftMode", giftMode.wireName)

        val ext = when (receiptMimeType.lowercase()) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> "jpg"
        }
        out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
        out.write(
            "Content-Disposition: form-data; name=\"receipt\"; filename=\"receipt.$ext\"\r\n".toByteArray(Charsets.UTF_8)
        )
        out.write("Content-Type: $receiptMimeType\r\n\r\n".toByteArray(Charsets.UTF_8))
        out.write(receiptBytes)
        out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    companion object {
        private const val TAG = "Hisn_PlusApi"
        private const val HEADER_PLUS_SIGNATURE = "X-Plus-Signature"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_RESPONSE_BYTES = 256 * 1024
        private const val BUFFER_SIZE = 4096
        private val ALLOWED_RECEIPT_MIME_TYPES = setOf("image/jpeg", "image/png", "image/webp")
    }
}
