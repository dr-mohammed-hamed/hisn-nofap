package com.drmohammed.antiporn.telemetry

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.SocketBlockClassifier
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/**
 * Uploads sanitized diagnostic markdown reports directly to the Cloudflare Worker
 * telemetry endpoint for developer troubleshooting and Beta crash reporting.
 */
object TelemetryCloudUploader {

    private const val TIMEOUT_MS = 15_000
    private const val MAX_UPLOAD_BYTES = 240_000
    private const val HEAD_KEEP_BYTES = 120_000
    private const val TAIL_KEEP_BYTES = 100_000
    private const val TRUNCATION_MARKER = "\n\n[TRUNCATED_FOR_UPLOAD_LIMIT]\n\n"

    private const val LOGS_PATH = "/v1/logs"

    enum class UploadTrigger(val wireName: String) {
        MANUAL("manual"),
        AUTO_BETA("auto_beta"),
        CRASH_RECOVERY("crash_recovery")
    }

    data class UploadSuccess(val referenceCode: String)

    class TelemetryUploadException(
        val userReason: String,
        message: String,
        cause: Throwable? = null
    ) : IOException(message, cause)

    internal fun normalizeUploadEndpoint(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val withoutTrailingSlash = trimmed.trimEnd('/')
        return if (withoutTrailingSlash.endsWith(LOGS_PATH)) {
            withoutTrailingSlash
        } else {
            "$withoutTrailingSlash$LOGS_PATH"
        }
    }

    suspend fun uploadCurrentReport(
        context: Context,
        trigger: UploadTrigger,
        userNote: String? = null
    ): Result<UploadSuccess> = withContext(Dispatchers.IO) {
        val endpoint = normalizeUploadEndpoint(BuildConfig.TELEMETRY_UPLOAD_URL)
        val clientKey = BuildConfig.TELEMETRY_CLIENT_KEY.trim()
        if (endpoint.isEmpty() || clientKey.isEmpty()) {
            recordUploadOutcome(
                context = context,
                trigger = trigger,
                isSuccess = false,
                details = "trigger=${trigger.wireName}",
                error = "not_configured"
            )
            return@withContext Result.failure(
                TelemetryUploadException("Not configured", "Telemetry upload endpoint not configured")
            )
        }

        var connection: HttpURLConnection? = null
        val startNs = System.nanoTime()
        try {
            val rawReport = AiTelemetryReporter.generateMarkdownReport(context)
            val withUserNote = TelemetryUserNoteFormatter.prependUserNote(rawReport, userNote)
            val sanitized = TelemetryRedactor.sanitizeForCloudUpload(withUserNote)
            val payloadBytes = truncateUtf8Safely(sanitized)

            val versionCode = resolveVersionCode(context)
            val channel = OtaChannelManager.getChannel(context).wireName
            val deviceModel = "${Build.MANUFACTURER}_${Build.MODEL}"
            val installId = OtaChannelManager.getOrCreateAnonymousInstallId(context)

            val url = URI.create(endpoint).toURL()
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "text/markdown; charset=utf-8")
                setRequestProperty("X-Hisn-Client-Key", clientKey)
                setRequestProperty("X-Hisn-Channel", channel)
                setRequestProperty("X-Hisn-Trigger", trigger.wireName)
                setRequestProperty("X-Hisn-Version-Code", versionCode.toString())
                setRequestProperty("X-Hisn-Device-Model", deviceModel)
                setRequestProperty("X-Hisn-Install-Id", installId)
                setFixedLengthStreamingMode(payloadBytes.size)
            }

            connection.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }

            val statusCode = connection.responseCode
            if (statusCode != HttpURLConnection.HTTP_OK) {
                val errBody = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull().orEmpty()
                Timber.w("Telemetry upload failed with HTTP $statusCode: $errBody")
                recordUploadOutcome(
                    context = context,
                    trigger = trigger,
                    isSuccess = false,
                    details = "trigger=${trigger.wireName}, http=$statusCode",
                    error = "HTTP $statusCode"
                )
                return@withContext Result.failure(
                    TelemetryUploadException("HTTP $statusCode", "Upload failed with HTTP $statusCode")
                )
            }

            val responseBody = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(responseBody)
            val referenceCode = json.optString("referenceCode", "")
            if (referenceCode.isBlank()) {
                recordUploadOutcome(
                    context = context,
                    trigger = trigger,
                    isSuccess = false,
                    details = "trigger=${trigger.wireName}, http=200",
                    error = "missing_reference_code"
                )
                return@withContext Result.failure(
                    TelemetryUploadException("Invalid response", "Missing referenceCode in server response")
                )
            }

            Timber.i("Telemetry uploaded successfully (trigger=${trigger.wireName}, ref=$referenceCode)")
            AppNetworkHealthMonitor.reportOutboundSuccess("telemetry", context)
            recordUploadOutcome(
                context = context,
                trigger = trigger,
                isSuccess = true,
                details = "trigger=${trigger.wireName}, ref=$referenceCode"
            )
            Result.success(UploadSuccess(referenceCode))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            val errno = SocketBlockClassifier.extractErrnoLabel(t)
            Timber.w(t, "Telemetry cloud upload failed")
            val reason = when (t) {
                is java.net.SocketTimeoutException -> "Timeout"
                is java.net.UnknownHostException -> "Offline/DNS"
                else -> t.javaClass.simpleName.ifBlank { "Network error" }
            }
            AppNetworkHealthMonitor.reportOutboundFailure(context, "telemetry", t, elapsedMs, host = "workers.dev")
            recordUploadOutcome(
                context = context,
                trigger = trigger,
                isSuccess = false,
                details = "trigger=${trigger.wireName}, elapsedMs=$elapsedMs",
                error = "$reason (errno=${errno ?: "NONE"}): ${t.message ?: "unknown"}"
            )
            Result.failure(
                if (t is TelemetryUploadException) t else TelemetryUploadException(reason, t.message ?: reason, t)
            )
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /**
     * Uploads a pre-built, already-redacted crash report directly to the telemetry endpoint
     * without touching Room, Koin, BlackBoxRecorder, or AppNetworkHealthMonitor.
     * Safe to invoke from the isolated `:crash_reporter` process on explicit user action only.
     */
    suspend fun uploadRawReport(
        context: Context,
        rawReport: String,
        trigger: UploadTrigger = UploadTrigger.CRASH_RECOVERY,
        userNote: String? = null
    ): Result<UploadSuccess> = withContext(Dispatchers.IO) {
        val endpoint = normalizeUploadEndpoint(BuildConfig.TELEMETRY_UPLOAD_URL)
        val clientKey = BuildConfig.TELEMETRY_CLIENT_KEY.trim()
        if (endpoint.isEmpty() || clientKey.isEmpty()) {
            return@withContext Result.failure(
                TelemetryUploadException("Not configured", "Telemetry upload endpoint not configured")
            )
        }

        var connection: HttpURLConnection? = null
        try {
            val withUserNote = TelemetryUserNoteFormatter.prependUserNote(rawReport, userNote)
            val sanitized = TelemetryRedactor.sanitizeForCloudUpload(withUserNote)
            val payloadBytes = truncateUtf8Safely(sanitized)

            val versionCode = resolveVersionCode(context)
            val channel = runCatching { OtaChannelManager.getChannel(context).wireName }.getOrDefault("stable")
            val deviceModel = "${Build.MANUFACTURER}_${Build.MODEL}"
            val installId = runCatching {
                OtaChannelManager.getOrCreateAnonymousInstallId(context)
            }.getOrDefault("recovery_unknown")

            val url = URI.create(endpoint).toURL()
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "text/markdown; charset=utf-8")
                setRequestProperty("X-Hisn-Client-Key", clientKey)
                setRequestProperty("X-Hisn-Channel", channel)
                setRequestProperty("X-Hisn-Trigger", trigger.wireName)
                setRequestProperty("X-Hisn-Version-Code", versionCode.toString())
                setRequestProperty("X-Hisn-Device-Model", deviceModel)
                setRequestProperty("X-Hisn-Install-Id", installId)
                setFixedLengthStreamingMode(payloadBytes.size)
            }

            connection.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }

            val statusCode = connection.responseCode
            if (statusCode != HttpURLConnection.HTTP_OK) {
                val errBody = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull().orEmpty()
                android.util.Log.w("TelemetryCloudUploader", "Recovery upload failed with HTTP $statusCode: $errBody")
                return@withContext Result.failure(
                    TelemetryUploadException("HTTP $statusCode", "Upload failed with HTTP $statusCode")
                )
            }

            val responseBody = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(responseBody)
            val referenceCode = json.optString("referenceCode", "")
            if (referenceCode.isBlank()) {
                return@withContext Result.failure(
                    TelemetryUploadException("Invalid response", "Missing referenceCode in server response")
                )
            }

            Result.success(UploadSuccess(referenceCode))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            android.util.Log.w("TelemetryCloudUploader", "Recovery telemetry upload failed", t)
            val reason = when (t) {
                is java.net.SocketTimeoutException -> "Timeout"
                is java.net.UnknownHostException -> "Offline/DNS"
                else -> t.javaClass.simpleName.ifBlank { "Network error" }
            }
            Result.failure(
                if (t is TelemetryUploadException) t else TelemetryUploadException(reason, t.message ?: reason, t)
            )
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun recordUploadOutcome(
        context: Context,
        trigger: UploadTrigger,
        isSuccess: Boolean,
        details: String,
        error: String? = null
    ) {
        runCatching {
            BlackBoxRecorder.recordCloudSync(
                context = context,
                action = "TELEMETRY_UPLOAD",
                isSuccess = isSuccess,
                details = details,
                error = error
            )
        }.onFailure {
            Timber.w(it, "Failed recording telemetry upload outcome")
        }
    }

    private fun resolveVersionCode(context: Context): Long {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            PackageInfoCompat.getLongVersionCode(pkgInfo)
        } catch (e: Exception) {
            Timber.w(e, "Failed to resolve versionCode for telemetry")
            0L
        }
    }

    private fun truncateUtf8Safely(text: String): ByteArray {
        val fullBytes = text.toByteArray(Charsets.UTF_8)
        if (fullBytes.size <= MAX_UPLOAD_BYTES) {
            return fullBytes
        }
        val head = utf8Prefix(text, HEAD_KEEP_BYTES)
        val tail = utf8Suffix(text, TAIL_KEEP_BYTES)
        return (head + TRUNCATION_MARKER + tail).toByteArray(Charsets.UTF_8)
    }

    private fun utf8Prefix(text: String, maxBytes: Int): String {
        var bytes = 0
        var endIndex = 0
        while (endIndex < text.length) {
            val charCount = Character.charCount(text.codePointAt(endIndex))
            val nextBytes = text.substring(endIndex, endIndex + charCount).toByteArray(Charsets.UTF_8).size
            if (bytes + nextBytes > maxBytes) break
            bytes += nextBytes
            endIndex += charCount
        }
        return text.substring(0, endIndex)
    }

    private fun utf8Suffix(text: String, maxBytes: Int): String {
        var bytes = 0
        var startIndex = text.length
        while (startIndex > 0) {
            val codePoint = text.codePointBefore(startIndex)
            val charCount = Character.charCount(codePoint)
            val prevBytes = text.substring(startIndex - charCount, startIndex).toByteArray(Charsets.UTF_8).size
            if (bytes + prevBytes > maxBytes) break
            bytes += prevBytes
            startIndex -= charCount
        }
        return text.substring(startIndex)
    }
}
