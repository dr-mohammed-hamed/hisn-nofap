package com.drmohammed.antiporn.assistant.data.remote

import android.content.Context
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.assistant.domain.AssembledContextWindow
import com.drmohammed.antiporn.assistant.domain.AssistantResponsePreferences
import com.drmohammed.antiporn.assistant.domain.DeviceContextSnapshot
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicReference

data class SuggestedMemoryNote(
    val category: String,
    val content: String
)

sealed class AssistantApiResult {
    data class Success(
        val reply: String,
        val updatedSummary: String? = null,
        val suggestedMemoryNotes: List<SuggestedMemoryNote> = emptyList(),
        val remainingToday: Int? = null
    ) : AssistantApiResult()

    data class Unauthorized(val message: String) : AssistantApiResult()
    data class RateLimited(val retryAfterSeconds: Int?, val message: String) : AssistantApiResult()
    data class ServicePaused(val message: String) : AssistantApiResult()
    data class Offline(val reason: String) : AssistantApiResult()
    data class Error(val statusCode: Int, val message: String) : AssistantApiResult()
    data object NotConfigured : AssistantApiResult()
}

/**
 * HTTP client for the Hisn AI Assistant Cloudflare Worker proxy.
 * Uses [HttpURLConnection] with a 45s timeout and anonymous install-id headers.
 */
class AssistantApiClient(context: Context) {

    private val appContext: Context = context.applicationContext

    companion object {
        private const val TAG = "Hisn_AssistantApi"
        private const val TIMEOUT_MS = 45_000
        private const val MAX_RESPONSE_BYTES = 128 * 1024
        private const val CHAT_PATH = "/v1/chat"
    }

    internal fun normalizeEndpoint(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val withoutTrailingSlash = trimmed.trimEnd('/')
        return if (withoutTrailingSlash.endsWith(CHAT_PATH)) {
            withoutTrailingSlash
        } else {
            "$withoutTrailingSlash$CHAT_PATH"
        }
    }

    suspend fun sendChat(
        sessionId: String,
        userMessage: String,
        mode: String,
        contextWindow: AssembledContextWindow,
        deviceContext: DeviceContextSnapshot,
        preferences: AssistantResponsePreferences = AssistantResponsePreferences()
    ): AssistantApiResult = withContext(Dispatchers.IO) {
        val endpoint = normalizeEndpoint(BuildConfig.ASSISTANT_API_URL)
        val clientKey = BuildConfig.ASSISTANT_CLIENT_KEY.trim()
        if (endpoint.isEmpty() || clientKey.isEmpty()) {
            return@withContext AssistantApiResult.NotConfigured
        }

        val payloadBytes = buildRequestPayload(
            sessionId = sessionId,
            userMessage = userMessage,
            mode = mode,
            contextWindow = contextWindow,
            deviceContext = deviceContext,
            preferences = preferences
        ).toString().toByteArray(Charsets.UTF_8)

        val connectionRef = AtomicReference<HttpURLConnection?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { connectionRef.get()?.disconnect() }
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            val installId = OtaChannelManager.getOrCreateAnonymousInstallId(appContext)
            val channel = OtaChannelManager.getChannel(appContext).wireName
            val url = URI.create(endpoint).toURL()

            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Hisn-Client-Key", clientKey)
                setRequestProperty("X-Hisn-Install-Id", installId)
                setRequestProperty("X-Hisn-Channel", channel)
                setRequestProperty("X-Hisn-Version-Code", deviceContext.appVersionCode.toString())
                setFixedLengthStreamingMode(payloadBytes.size)
            }
            connectionRef.set(conn)

            conn.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }

            val statusCode = conn.responseCode
            val responseBody = if (statusCode in 200..299) {
                readBoundedUtf8(conn.inputStream)
            } else {
                runCatching { readBoundedUtf8(conn.errorStream) }.getOrDefault("")
            }

            currentCoroutineContext().ensureActive()
            return@withContext mapHttpResponse(statusCode, responseBody, conn)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            currentCoroutineContext().ensureActive()
            Timber.tag(TAG).w(ioe, "Assistant network I/O failure")
            return@withContext AssistantApiResult.Offline(ioe.message ?: "Network unavailable")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Unexpected assistant request failure")
            return@withContext AssistantApiResult.Error(-1, e.message ?: "Unexpected error")
        } finally {
            cancelHandle?.dispose()
            runCatching { connectionRef.getAndSet(null)?.disconnect() }
        }
    }

    private fun readBoundedUtf8(stream: InputStream?): String {
        if (stream == null) return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            var remaining = MAX_RESPONSE_BYTES
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read <= 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    private fun buildRequestPayload(
        sessionId: String,
        userMessage: String,
        mode: String,
        contextWindow: AssembledContextWindow,
        deviceContext: DeviceContextSnapshot,
        preferences: AssistantResponsePreferences = AssistantResponsePreferences()
    ): JSONObject {
        val historyArray = JSONArray().apply {
            contextWindow.recentMessages.forEach { msg ->
                put(
                    JSONObject().apply {
                        put("role", msg.role)
                        put("content", msg.content)
                    }
                )
            }
        }

        val notesArray = JSONArray().apply {
            contextWindow.memoryNotes.forEach { note ->
                put(
                    JSONObject().apply {
                        put("category", note.category)
                        put("content", note.content)
                    }
                )
            }
        }

        return JSONObject().apply {
            put("sessionId", sessionId)
            put("message", userMessage)
            put("mode", mode)
            put("language", deviceContext.language)
            put("rollingSummary", contextWindow.rollingSummary)
            put("memoryNotes", notesArray)
            put("history", historyArray)
            put("deviceContext", deviceContext.toJsonObject())
            put(
                "preferences",
                JSONObject().apply {
                    put("verbosity", preferences.verbosity.wireName)
                    put("tone", preferences.tone.wireName)
                }
            )
        }
    }

    private fun mapHttpResponse(
        statusCode: Int,
        body: String,
        connection: HttpURLConnection
    ): AssistantApiResult {
        val json = if (body.isNotBlank()) {
            try {
                JSONObject(body)
            } catch (e: JSONException) {
                Timber.tag(TAG).w(e, "Failed to parse assistant JSON response (status=%d)", statusCode)
                null
            }
        } else {
            null
        }
        val isArabic = java.util.Locale.getDefault().language.startsWith("ar", ignoreCase = true)
        val localizedMsg = if (isArabic) {
            json?.optString("messageAr")?.takeIf { it.isNotBlank() }
        } else {
            json?.optString("messageEn")?.takeIf { it.isNotBlank() }
        }
        val serverMsg = localizedMsg
            ?: json?.optString("message")?.takeIf { it.isNotBlank() }
            ?: ""

        return when (statusCode) {
            HttpURLConnection.HTTP_OK -> {
                val reply = json?.optString("reply")?.takeIf { it.isNotBlank() }
                    ?: json?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: ""
                if (reply.isBlank()) {
                    AssistantApiResult.Error(statusCode, "Empty assistant reply")
                } else {
                    val updatedSummary = json?.optString("updatedSummary")?.takeIf { it.isNotBlank() }
                    val notes = parseSuggestedNotes(json?.optJSONArray("suggestedMemoryNotes"))
                    val remainingToday = if (json?.has("remainingToday") == true && !json.isNull("remainingToday")) {
                        json.optInt("remainingToday", -1).takeIf { it >= 0 }
                    } else {
                        null
                    }
                    AssistantApiResult.Success(
                        reply = reply,
                        updatedSummary = updatedSummary,
                        suggestedMemoryNotes = notes,
                        remainingToday = remainingToday
                    )
                }
            }

            HttpURLConnection.HTTP_UNAUTHORIZED,
            HttpURLConnection.HTTP_FORBIDDEN -> {
                AssistantApiResult.Unauthorized(serverMsg.ifBlank { "Unauthorized client key" })
            }

            429 -> {
                val retryAfter = connection.getHeaderField("Retry-After")?.toIntOrNull()
                    ?: json?.optInt("retryAfterSeconds", -1)?.takeIf { it > 0 }
                AssistantApiResult.RateLimited(
                    retryAfterSeconds = retryAfter,
                    message = serverMsg.ifBlank { "Rate limit exceeded" }
                )
            }

            HttpURLConnection.HTTP_UNAVAILABLE -> {
                val code = json?.optString("error")?.takeIf { it.isNotBlank() }
                    ?: json?.optString("code").orEmpty()
                val paused = code == "service_paused" || body.contains("service_paused", ignoreCase = true)
                if (paused) {
                    AssistantApiResult.ServicePaused(serverMsg.ifBlank { "Service temporarily paused" })
                } else {
                    AssistantApiResult.ServicePaused(serverMsg.ifBlank { "Service unavailable" })
                }
            }

            else -> {
                AssistantApiResult.Error(statusCode, serverMsg.ifBlank { "HTTP $statusCode" })
            }
        }
    }

    private fun parseSuggestedNotes(array: JSONArray?): List<SuggestedMemoryNote> {
        if (array == null) return emptyList()
        val list = mutableListOf<SuggestedMemoryNote>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val category = obj.optString("category").trim()
            val content = obj.optString("content").trim()
            if (category.isNotEmpty() && content.isNotEmpty()) {
                list.add(SuggestedMemoryNote(category = category, content = content))
            }
        }
        return list
    }
}
