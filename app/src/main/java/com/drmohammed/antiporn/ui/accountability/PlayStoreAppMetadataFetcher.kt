package com.drmohammed.antiporn.ui.accountability

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class PlayStoreAppMetadata(
    val packageName: String,
    val appName: String?,
    val iconUrl: String?,
    val iconBitmap: Bitmap? = null
)

/**
 * Lightweight, zero-dependency, on-device metadata fetcher for Google Play Store app pages.
 * Reads only Open Graph meta tags (og:title, og:image) with strict host/redirect/byte/bitmap caps
 * and falls back gracefully to null on offline/network errors.
 */
object PlayStoreAppMetadataFetcher {

    private const val CONNECT_TIMEOUT_MS = 4_500
    private const val READ_TIMEOUT_MS = 4_500
    private const val MAX_HTML_BYTES = 512 * 1024
    private const val MAX_ICON_BYTES = 256 * 1024
    private const val MAX_ICON_DIMENSION_PX = 2048
    private const val TARGET_ICON_SIZE_PX = 128
    private const val MAX_CACHE_KB = 2 * 1024
    private const val MAX_REDIRECT_HOPS = 3
    private const val NEGATIVE_CACHE_TTL_MS = 10 * 60 * 1000L

    private val META_TAG_REGEX = Regex("""<meta\s[^>]{0,1024}>""", RegexOption.IGNORE_CASE)
    private val PROPERTY_ATTR_REGEX = Regex("""\bproperty=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val CONTENT_ATTR_REGEX = Regex("""\bcontent=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    private val ALLOWED_HTML_HOSTS = setOf("play.google.com")
    private val ALLOWED_ICON_HOST_SUFFIXES = listOf(
        ".googleusercontent.com",
        ".ggpht.com",
        "play.google.com"
    )

    private val cache = object : LruCache<String, PlayStoreAppMetadata>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: PlayStoreAppMetadata): Int {
            val bitmapKb = (value.iconBitmap?.allocationByteCount ?: 0) / 1024
            return bitmapKb.coerceAtLeast(1)
        }
    }

    private val failedTimestamps = ConcurrentHashMap<String, Long>()

    fun getCached(packageName: String): PlayStoreAppMetadata? =
        cache.get(packageName.trim().lowercase())

    fun isRecentlyFailed(packageName: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val norm = packageName.trim().lowercase()
        val failedAt = failedTimestamps[norm] ?: return false
        return (nowMs - failedAt) < NEGATIVE_CACHE_TTL_MS
    }

    /**
     * Pure HTML parser (unit-testable on JVM without network).
     */
    internal fun parseOpenGraphMetadata(packageName: String, html: String): PlayStoreAppMetadata {
        var rawTitle: String? = null
        var rawImage: String? = null

        for (match in META_TAG_REGEX.findAll(html)) {
            val tag = match.value
            val prop = PROPERTY_ATTR_REGEX.find(tag)?.groupValues?.getOrNull(1)?.lowercase() ?: continue
            val content = CONTENT_ATTR_REGEX.find(tag)?.groupValues?.getOrNull(1) ?: continue
            when (prop) {
                "og:title" -> if (rawTitle == null) rawTitle = content
                "og:image" -> if (rawImage == null) rawImage = content
            }
            if (rawTitle != null && rawImage != null) break
        }

        val cleanedTitle = rawTitle
            ?.let(::decodeBasicHtmlEntities)
            ?.replace(Regex("""\s*-\s*(Apps on Google Play|التطبيقات على Google Play)\s*$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val cleanedImage = rawImage
            ?.let(::decodeBasicHtmlEntities)
            ?.trim()
            ?.takeIf { isAllowedIconUrl(it) }

        return PlayStoreAppMetadata(
            packageName = packageName.trim().lowercase(),
            appName = cleanedTitle,
            iconUrl = cleanedImage
        )
    }

    internal fun isAllowedIconUrl(urlString: String): Boolean {
        val url = runCatching { URL(urlString) }.getOrNull() ?: return false
        if (!url.protocol.equals("https", ignoreCase = true)) return false
        val host = url.host.lowercase()
        return ALLOWED_ICON_HOST_SUFFIXES.any { suffix ->
            if (suffix.startsWith(".")) host.endsWith(suffix) else host == suffix
        }
    }

    private fun isAllowedHtmlUrl(urlString: String): Boolean {
        val url = runCatching { URL(urlString) }.getOrNull() ?: return false
        if (!url.protocol.equals("https", ignoreCase = true)) return false
        return url.host.lowercase() in ALLOWED_HTML_HOSTS
    }

    private fun decodeBasicHtmlEntities(text: String): String = text
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    suspend fun fetchMetadata(packageName: String): PlayStoreAppMetadata? = withContext(Dispatchers.IO) {
        val normPkg = NewInstallFreezeCatalog.parsePackageInput(packageName) ?: return@withContext null
        cache.get(normPkg)?.let { return@withContext it }
        if (isRecentlyFailed(normPkg)) return@withContext null

        val encodedPkg = URLEncoder.encode(normPkg, Charsets.UTF_8.name())
        val html = try {
            fetchBoundedBytes(
                "https://play.google.com/store/apps/details?id=$encodedPkg&hl=en",
                MAX_HTML_BYTES,
                ::isAllowedHtmlUrl
            )?.toString(Charsets.UTF_8)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
        if (html == null) {
            failedTimestamps[normPkg] = System.currentTimeMillis()
            return@withContext null
        }

        val parsed = parseOpenGraphMetadata(normPkg, html)
        val bitmap = parsed.iconUrl?.let { url ->
            try {
                val bytes = fetchBoundedBytes(url, MAX_ICON_BYTES, ::isAllowedIconUrl) ?: return@let null
                decodeSampledBitmap(bytes)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }
        val result = parsed.copy(iconBitmap = bitmap)
        if (result.appName != null || result.iconBitmap != null) {
            failedTimestamps.remove(normPkg)
            cache.put(normPkg, result)
            result
        } else {
            failedTimestamps[normPkg] = System.currentTimeMillis()
            null
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w > MAX_ICON_DIMENSION_PX || h > MAX_ICON_DIMENSION_PX) {
            return null
        }
        var sampleSize = 1
        while (w / sampleSize > TARGET_ICON_SIZE_PX * 2 || h / sampleSize > TARGET_ICON_SIZE_PX * 2) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private suspend fun fetchBoundedBytes(
        initialUrl: String,
        maxBytes: Int,
        isAllowedUrl: (String) -> Boolean
    ): ByteArray? {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            currentCoroutineContext().ensureActive()
            if (!isAllowedUrl(currentUrl)) return null
            val conn = (URL(currentUrl).openConnection() as? HttpURLConnection) ?: return null
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return null
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) return null
                if (conn.contentLengthLong > maxBytes) return null
                return conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) return null
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }
        return null
    }
}
