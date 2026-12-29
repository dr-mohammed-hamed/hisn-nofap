package com.drmohammed.antiporn.ota.remote

import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale

/**
 * Remote data source for Over-The-Air (OTA) updates using Cloudflare R2 bucket distribution.
 *
 * Implements resilient network communication on [Dispatchers.IO] with timeout management,
 * streamed buffered downloads, debounced progress callbacks, and atomic file replacement.
 */
object OtaRemoteSource {

    private const val TAG = "OtaRemoteSource"

    /**
     * Default Cloudflare R2 public distribution endpoint for version.json.
     * Evaluated dynamically from BuildConfig.OTA_BASE_URL.
     */
    val DEFAULT_VERSION_URL: String
        get() = "${com.drmohammed.antiporn.BuildConfig.OTA_BASE_URL.trimEnd('/')}/version.json"

    val BETA_VERSION_URL: String
        get() = "${com.drmohammed.antiporn.BuildConfig.OTA_BASE_URL.trimEnd('/')}/version-beta.json"

    fun versionUrlForChannel(isBeta: Boolean): String =
        if (isBeta) BETA_VERSION_URL else DEFAULT_VERSION_URL

    private const val CONNECT_TIMEOUT_MS = 15_000 // 15 seconds
    private const val READ_TIMEOUT_MS = 15_000    // 15 seconds
    private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000 // 60 seconds for slow cellular streaming
    private const val MAX_DOWNLOAD_ATTEMPTS = 3
    private val RETRY_BACKOFF_MS = longArrayOf(2_000L, 5_000L)
    private const val BUFFER_SIZE = 64 * 1024     // 64 KB chunk size
    private const val PROGRESS_DEBOUNCE_INTERVAL_MS = 100L // Min interval between progress updates

    private val ALLOWED_STATIC_OTA_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    /**
     * Validates that [url] is an HTTPS URI whose host matches either the configured
     * [baseUrl] host (defaults to [com.drmohammed.antiporn.BuildConfig.OTA_BASE_URL])
     * or an official GitHub release asset host.
     */
    fun isAllowedOtaUri(
        url: String,
        baseUrl: String = com.drmohammed.antiporn.BuildConfig.OTA_BASE_URL
    ): Boolean {
        if (url.isBlank()) return false
        val parsed = try {
            URI(url.trim())
        } catch (_: Exception) {
            return false
        }
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        if (!parsed.userInfo.isNullOrEmpty()) return false
        val host = parsed.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return false
        if (host in ALLOWED_STATIC_OTA_HOSTS) return true

        val configuredHost = try {
            URI(baseUrl.trim()).host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
        return configuredHost != null && host == configuredHost
    }

    /**
     * Fetches the latest version metadata from the specified URL.
     * Uses [HttpURLConnection] with a 15-second timeout, verifies HTTP 200, and parses JSON.
     *
     * @param url Remote endpoint URL for version metadata. Defaults to [DEFAULT_VERSION_URL].
     * @return [Result] containing parsed [OtaVersionInfo] or failure exception.
     */
    suspend fun fetchLatestVersion(url: String = DEFAULT_VERSION_URL): Result<OtaVersionInfo> =
        withContext(Dispatchers.IO) {
            val trimmedUrl = url.trim()
            if (!isAllowedOtaUri(trimmedUrl)) {
                return@withContext Result.failure(
                    IOException("Untrusted OTA version metadata URL rejected: $trimmedUrl")
                )
            }
            var connection: HttpURLConnection? = null
            try {
                var currentUrl = trimmedUrl
                var redirectCount = 0
                val maxRedirects = 5
                while (redirectCount < maxRedirects) {
                    currentCoroutineContext().ensureActive()
                    val parsedUri = URI.create(currentUrl)
                    val conn = (parsedUri.toURL().openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        instanceFollowRedirects = false
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("User-Agent", "AntiPorn-OTA-Client")
                    }
                    connection = conn
                    val code = conn.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == HttpURLConnection.HTTP_SEE_OTHER ||
                        code == 307 || code == 308
                    ) {
                        val redirectLocation = conn.getHeaderField("Location")
                        conn.disconnect()
                        connection = null
                        if (redirectLocation.isNullOrBlank()) {
                            return@withContext Result.failure(
                                IOException("Redirect HTTP $code missing Location header")
                            )
                        }
                        val resolvedLocation = try {
                            parsedUri.resolve(redirectLocation.trim()).toString()
                        } catch (_: Exception) {
                            redirectLocation.trim()
                        }
                        if (!isAllowedOtaUri(resolvedLocation)) {
                            return@withContext Result.failure(
                                IOException("Untrusted OTA metadata redirect rejected: $resolvedLocation")
                            )
                        }
                        currentUrl = resolvedLocation
                        redirectCount++
                        continue
                    }
                    break
                }

                val finalConn = connection
                    ?: return@withContext Result.failure(IOException("Failed to fetch version metadata from $trimmedUrl"))
                val responseCode = finalConn.responseCode
                if (responseCode != HttpURLConnection.HTTP_OK) {
                    val errorMsg = "HTTP $responseCode: ${finalConn.responseMessage}"
                    Timber.tag(TAG).e("Version fetch failed: $errorMsg")
                    return@withContext Result.failure(IOException("Failed to fetch version metadata ($errorMsg)"))
                }

                val jsonResponse = finalConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (jsonResponse.isBlank()) {
                    return@withContext Result.failure(IOException("Empty response received from $trimmedUrl"))
                }

                val versionInfo = OtaVersionInfo.fromJson(jsonResponse)
                Result.success(versionInfo)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error fetching version info from $trimmedUrl")
                Result.failure(e)
            } finally {
                try {
                    connection?.disconnect()
                } catch (ignored: Exception) {
                    Timber.tag(TAG).w("Error disconnecting HTTP connection: ${ignored.message}")
                }
            }
        }

    internal fun parseTotalBytesFromContentRange(contentRangeHeader: String?): Long {
        if (contentRangeHeader.isNullOrBlank()) return -1L
        val slashIndex = contentRangeHeader.lastIndexOf('/')
        if (slashIndex == -1 || slashIndex == contentRangeHeader.lastIndex) return -1L
        val totalPart = contentRangeHeader.substring(slashIndex + 1).trim()
        if (totalPart == "*") return -1L
        return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: -1L
    }

    internal fun isRetryableDownloadFailure(error: Throwable): Boolean {
        if (error is CancellationException) return false
        val msg = error.message.orEmpty()
        if (msg.contains("Insecure HTTP", ignoreCase = true) ||
            msg.contains("Untrusted OTA", ignoreCase = true) ||
            msg.contains("missing Location header", ignoreCase = true)
        ) return false
        if (msg.contains("HTTP 4", ignoreCase = true) && !msg.contains("HTTP 416") && !msg.contains("HTTP 429")) {
            return false
        }
        return error is IOException
    }

    /**
     * Downloads an APK binary from [downloadUrl] to [destinationFile].
     *
     * Uses a temporary `.tmp` file during download, streams in 64KB chunks,
     * throttles/debounces progress reporting, and atomically replaces [destinationFile]
     * upon successful download. The temp file is automatically cleaned up on failure.
     *
     * @param downloadUrl Public HTTPS URL of the APK.
     * @param destinationFile Local destination file for the verified APK.
     * @param onProgress Callback invoked on [Dispatchers.IO] reporting:
     *                   `downloadedBytes`, `totalBytes` (-1 if unknown), and `progressPercent` (0-100, or -1 if unknown).
     * @return [Result] containing destination [File] on success, or failure exception.
     */
    suspend fun downloadApk(
        downloadUrl: String,
        destinationFile: File,
        forceRestart: Boolean = false,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit = { _, _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        val parentDir = destinationFile.parentFile ?: destinationFile.absoluteFile.parentFile ?: File(".")
        if (!parentDir.exists()) {
            parentDir.mkdirs()
        }

        val trimmedDownloadUrl = downloadUrl.trim()
        if (!isAllowedOtaUri(trimmedDownloadUrl)) {
            return@withContext Result.failure(
                IOException("Untrusted OTA APK download URL rejected: $trimmedDownloadUrl")
            )
        }

        val tempFile = File(parentDir, "${destinationFile.name}.tmp")
        if (forceRestart && tempFile.exists()) {
            tempFile.delete()
        }

        for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            var connection: HttpURLConnection? = null
            try {
                val existingBytes = if (tempFile.exists() && tempFile.length() > 0L) tempFile.length() else 0L
                var currentUrl = trimmedDownloadUrl
                var redirectCount = 0
                val maxRedirects = 5

                // Follow HTTPS redirects manually while enforcing host allowlist on every hop
                while (redirectCount < maxRedirects) {
                    currentCoroutineContext().ensureActive()

                    val uri = URI.create(currentUrl)
                    val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                        instanceFollowRedirects = false
                        setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
                        setRequestProperty("User-Agent", "AntiPorn-OTA-Client")
                        if (existingBytes > 0L) {
                            setRequestProperty("Range", "bytes=$existingBytes-")
                        }
                    }
                    connection = conn

                    val code = conn.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == HttpURLConnection.HTTP_SEE_OTHER ||
                        code == 307 || code == 308
                    ) {
                        val redirectLocation = conn.getHeaderField("Location")
                        conn.disconnect()
                        connection = null
                        if (redirectLocation.isNullOrBlank()) {
                            throw IOException("Redirect HTTP $code missing Location header")
                        }
                        val resolvedLocation = try {
                            uri.resolve(redirectLocation.trim()).toString()
                        } catch (_: Exception) {
                            redirectLocation.trim()
                        }
                        if (!isAllowedOtaUri(resolvedLocation)) {
                            if (tempFile.exists()) tempFile.delete()
                            return@withContext Result.failure(
                                IOException("Untrusted OTA redirect rejected: $resolvedLocation")
                            )
                        }
                        currentUrl = resolvedLocation
                        redirectCount++
                        continue
                    }

                    break
                }

                val finalConn = connection
                    ?: throw IOException("Failed to establish connection to $trimmedDownloadUrl")

                val responseCode = finalConn.responseCode
                val appendMode: Boolean
                var downloadedBytes: Long
                val totalBytes: Long

                when (responseCode) {
                    HttpURLConnection.HTTP_PARTIAL -> {
                        val contentRange = finalConn.getHeaderField("Content-Range")
                        if (!contentRange.isNullOrBlank() && !contentRange.trim().startsWith("bytes $existingBytes-")) {
                            if (tempFile.exists()) tempFile.delete()
                            throw IOException("Invalid Content-Range for resume: $contentRange (expected start $existingBytes)")
                        }
                        appendMode = true
                        downloadedBytes = existingBytes
                        totalBytes = parseTotalBytesFromContentRange(contentRange)
                            .takeIf { it > 0L }
                            ?: (finalConn.getHeaderField("Content-Length")?.toLongOrNull()?.let { existingBytes + it } ?: -1L)
                        if (totalBytes > 0L && downloadedBytes > totalBytes) {
                            if (tempFile.exists()) tempFile.delete()
                            throw IOException("Resume buffer exceeds total size ($downloadedBytes > $totalBytes)")
                        }
                        Timber.tag(TAG).i(
                            String.format(
                                Locale.US,
                                "Resuming APK download at %d / %d bytes (attempt %d/%d)",
                                downloadedBytes,
                                totalBytes,
                                attempt,
                                MAX_DOWNLOAD_ATTEMPTS
                            )
                        )
                    }
                    HttpURLConnection.HTTP_OK -> {
                        appendMode = false
                        downloadedBytes = 0L
                        totalBytes = finalConn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    }
                    416 -> {
                        if (tempFile.exists()) tempFile.delete()
                        throw IOException("HTTP 416: Range Not Satisfiable")
                    }
                    else -> {
                        throw IOException("APK download failed (HTTP $responseCode: ${finalConn.responseMessage})")
                    }
                }

                var lastProgressTime = 0L
                var lastReportedPercent = if (totalBytes > 0L && downloadedBytes > 0L) {
                    ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                } else {
                    0
                }

                onProgress(downloadedBytes, totalBytes, lastReportedPercent)

                finalConn.inputStream.use { input ->
                    FileOutputStream(tempFile, appendMode).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var bytesRead: Int

                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            currentCoroutineContext().ensureActive()

                            output.write(buffer, 0, bytesRead)
                            downloadedBytes += bytesRead

                            val percent = if (totalBytes > 0L) {
                                ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }

                            val now = System.currentTimeMillis()
                            val shouldReport = (percent != lastReportedPercent) &&
                                (percent == 100 || (now - lastProgressTime >= PROGRESS_DEBOUNCE_INTERVAL_MS))

                            if (shouldReport) {
                                lastReportedPercent = percent
                                lastProgressTime = now
                                onProgress(downloadedBytes, totalBytes, percent)
                            }
                        }
                        output.flush()
                    }
                }

                if (totalBytes > 0L && downloadedBytes != totalBytes) {
                    throw IOException("Incomplete APK download: received $downloadedBytes of $totalBytes bytes")
                }

                // Ensure final 100% progress callback
                if (lastReportedPercent != 100 && totalBytes > 0L) {
                    onProgress(downloadedBytes, totalBytes, 100)
                }

                // Atomic rename to destination
                if (destinationFile.exists()) {
                    destinationFile.delete()
                }

                val renameSuccess = tempFile.renameTo(destinationFile)
                if (!renameSuccess) {
                    // Fallback copy if renameTo fails across file systems
                    tempFile.copyTo(destinationFile, overwrite = true)
                    tempFile.delete()
                }

                Timber.tag(TAG).i(
                    String.format(
                        Locale.US,
                        "Downloaded APK successfully saved to %s (%d bytes)",
                        destinationFile.absolutePath,
                        downloadedBytes
                    )
                )
                return@withContext Result.success(destinationFile)
            } catch (ce: CancellationException) {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
                throw ce
            } catch (e: Exception) {
                val retryable = isRetryableDownloadFailure(e)
                val willRetry = attempt < MAX_DOWNLOAD_ATTEMPTS && retryable
                if (willRetry) {
                    val backoffMs = RETRY_BACKOFF_MS[(attempt - 1).coerceAtMost(RETRY_BACKOFF_MS.lastIndex)]
                    Timber.tag(TAG).w(
                        e,
                        String.format(
                            Locale.US,
                            "APK download attempt %d/%d failed; retrying in %dms (partialBytes=%d)",
                            attempt,
                            MAX_DOWNLOAD_ATTEMPTS,
                            backoffMs,
                            if (tempFile.exists()) tempFile.length() else 0L
                        )
                    )
                    delay(backoffMs)
                } else {
                    val msg = e.message.orEmpty()
                    if (!retryable || msg.contains("Incomplete APK download", ignoreCase = true) ||
                        msg.contains("exceeds total size", ignoreCase = true) ||
                        msg.contains("Invalid Content-Range", ignoreCase = true)
                    ) {
                        if (tempFile.exists()) tempFile.delete()
                    }
                    Timber.tag(TAG).e(e, "Error downloading APK from $trimmedDownloadUrl")
                    return@withContext Result.failure(e)
                }
            } finally {
                try {
                    connection?.disconnect()
                } catch (ignored: Exception) {
                    Timber.tag(TAG).w("Error disconnecting HTTP connection: ${ignored.message}")
                }
            }
        }

        Result.failure(IOException("APK download failed after $MAX_DOWNLOAD_ATTEMPTS attempts"))
    }
}
