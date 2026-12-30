package com.drmohammed.antiporn.ui.accountability

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.regex.Pattern
import kotlin.coroutines.coroutineContext

/**
 * Fetches high-resolution app icons from the Google Play Store CDN via `og:image`
 * with bounded concurrency and a 10-minute negative-miss cache to avoid repeated lookups
 * for unlisted or private packages.
 */
internal object AppIconPlayStoreClient {

    private const val TARGET_ICON_SIZE_PX = 128
    private const val CONNECT_TIMEOUT_MS = 3500
    private const val READ_TIMEOUT_MS = 4000
    private const val MAX_ICON_BYTES = 2 * 1024 * 1024
    private const val MAX_HTML_BYTES = 512 * 1024
    private const val MAX_REDIRECT_HOPS = 3
    internal const val NEGATIVE_MISS_TTL_MS = 10 * 60 * 1000L

    private val packageNameRegex = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")
    private val disconnectExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "icon-http-disconnect").apply { isDaemon = true }
    }
    private val playStoreSemaphore = Semaphore(3)
    private val ogImagePattern =
        Pattern.compile("property=[\"']og:image[\"']\\s+content=[\"']([^\"']+)[\"']")
    private val negativeMissCache = ConcurrentHashMap<String, Long>()

    internal fun isNegativeCached(
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val missedAt = negativeMissCache[packageName] ?: return false
        if (nowMs - missedAt < NEGATIVE_MISS_TTL_MS) {
            return true
        }
        negativeMissCache.remove(packageName, missedAt)
        return false
    }

    internal fun recordNegativeMiss(
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        negativeMissCache[packageName] = nowMs
    }

    internal fun clearNegativeMissCache() {
        negativeMissCache.clear()
    }

    internal fun isAllowedIconUrl(urlStr: String): Boolean {
        val uri = try {
            URI(urlStr)
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "googleusercontent.com" ||
            host.endsWith(".googleusercontent.com") ||
            host.endsWith(".ggpht.com")
    }

    suspend fun fetchIcon(packageName: String): Bitmap? =
        fetchIcon(packageName) { url -> URL(url).openConnection() as HttpURLConnection }

    internal suspend fun fetchIcon(
        packageName: String,
        connectionFactory: (String) -> HttpURLConnection
    ): Bitmap? {
        if (!packageNameRegex.matches(packageName)) {
            val safePkg = packageName.take(64).replace(Regex("[^a-zA-Z0-9._-]"), "_")
            Timber.w("Refusing Play Store icon lookup for invalid packageName: %s", safePkg)
            return null
        }
        if (isNegativeCached(packageName)) {
            return null
        }

        return playStoreSemaphore.withPermit {
            if (isNegativeCached(packageName)) {
                return@withPermit null
            }

            var connection: HttpURLConnection? = null
            try {
                val currentJob = coroutineContext[Job]
                val encodedPkg = URLEncoder.encode(packageName, "UTF-8")
                val storeUrl = "https://play.google.com/store/apps/details?id=$encodedPkg&hl=en"
                val opened = openWithValidatedRedirects(
                    initialUrl = storeUrl,
                    validator = ::isAllowedPlayStoreUrl,
                    parentJob = currentJob,
                    connectionFactory = connectionFactory
                )
                connection = opened.first
                val conn = connection ?: return@withPermit null
                val responseCode = opened.second
                val iconUrl = if (responseCode == HttpURLConnection.HTTP_OK) {
                    val htmlBytes = BufferedInputStream(conn.inputStream).use { stream ->
                        readBoundedBytes(stream, MAX_HTML_BYTES)
                    }
                    if (htmlBytes != null) {
                        val matcher = ogImagePattern.matcher(htmlBytes.toString(Charsets.UTF_8))
                        if (matcher.find()) matcher.group(1)?.replace("&amp;", "&") else null
                    } else null
                } else {
                    null
                }

                val isDefinitiveMiss = responseCode == HttpURLConnection.HTTP_NOT_FOUND ||
                    (responseCode == HttpURLConnection.HTTP_OK && iconUrl == null)

                val bitmap = if (iconUrl != null) {
                    downloadBitmap(iconUrl, currentJob, connectionFactory)
                } else {
                    null
                }

                if (bitmap == null && isDefinitiveMiss && currentJob?.isCancelled != true) {
                    recordNegativeMiss(packageName)
                }
                bitmap
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (coroutineContext[Job]?.isCancelled == true) {
                    throw CancellationException("Play Store icon fetch cancelled", e)
                }
                Timber.d("Could not resolve Play Store icon for %s: %s", packageName, e.message)
                null
            } finally {
                try {
                    connection?.disconnect()
                } catch (e: Exception) {
                    Timber.v(e, "Error disconnecting HTTP connection")
                }
            }
        }
    }

    internal fun isAllowedPlayStoreUrl(urlStr: String): Boolean {
        val uri = try {
            URI(urlStr)
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "play.google.com"
    }

    private fun openWithValidatedRedirects(
        initialUrl: String,
        validator: (String) -> Boolean,
        parentJob: Job?,
        connectionFactory: (String) -> HttpURLConnection
    ): Pair<HttpURLConnection?, Int> {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            if (!validator(currentUrl)) {
                Timber.w("Blocked untrusted redirect/URL: %s", currentUrl)
                return null to -1
            }
            val conn = connectionFactory(currentUrl).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                )
                instanceFollowRedirects = false
            }
            val completionHandler = parentJob?.invokeOnCompletion { cause ->
                if (cause != null) {
                    disconnectExecutor.execute {
                        try {
                            conn.disconnect()
                        } catch (e: Exception) {
                            Timber.v(e, "Error disconnecting cancelled HTTP connection")
                        }
                    }
                }
            }
            val code = conn.responseCode
            completionHandler?.dispose()
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                try {
                    conn.disconnect()
                } catch (e: Exception) {
                    Timber.v(e, "Error disconnecting redirected HTTP connection")
                }
                if (location.isNullOrBlank() || hop == MAX_REDIRECT_HOPS) return null to code
                currentUrl = try {
                    URI(currentUrl).resolve(location).toString()
                } catch (_: Exception) {
                    return null to code
                }
                continue
            }
            return conn to code
        }
        return null to -1
    }

    private fun downloadBitmap(
        urlStr: String,
        parentJob: Job? = null,
        connectionFactory: (String) -> HttpURLConnection = { url ->
            URL(url).openConnection() as HttpURLConnection
        }
    ): Bitmap? {
        if (!isAllowedIconUrl(urlStr)) {
            Timber.w("Blocked untrusted icon URL: %s", urlStr)
            return null
        }
        var conn: HttpURLConnection? = null
        return try {
            val opened = openWithValidatedRedirects(
                initialUrl = urlStr,
                validator = ::isAllowedIconUrl,
                parentJob = parentJob,
                connectionFactory = connectionFactory
            )
            conn = opened.first
            val activeConn = conn ?: return null
            if (opened.second == HttpURLConnection.HTTP_OK) {
                val bytes = BufferedInputStream(activeConn.inputStream).use { stream ->
                    readBoundedBytes(stream, MAX_ICON_BYTES)
                }
                bytes?.let { decodeSampledBitmap(it, TARGET_ICON_SIZE_PX) }
            } else {
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (parentJob?.isCancelled == true) {
                throw CancellationException("Play Store bitmap download cancelled", e)
            }
            Timber.w(e, "Failed downloading bitmap from %s", urlStr)
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                Timber.v(e, "Error disconnecting download connection")
            }
        }
    }

    private fun readBoundedBytes(stream: BufferedInputStream, maxBytes: Int): ByteArray? {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                Timber.w("Icon payload exceeded max allowed bytes (%d)", maxBytes)
                return null
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun decodeSampledBitmap(bytes: ByteArray, targetSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= targetSize &&
            bounds.outHeight / (sampleSize * 2) >= targetSize
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        return scaleBitmap(raw, targetSize)
    }

    private fun scaleBitmap(bitmap: Bitmap, targetSize: Int): Bitmap {
        if (bitmap.width == targetSize && bitmap.height == targetSize) {
            return bitmap
        }
        return Bitmap.createScaledBitmap(bitmap, targetSize, targetSize, true)
    }
}
