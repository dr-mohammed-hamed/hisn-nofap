package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import timber.log.Timber

/**
 * High-performance, memory-safe Smart Hybrid App Icon Resolver.
 *
 * Implements a 5-tier resolution pipeline:
 * 1. Memory LRU Cache (0ms, 60/120fps smooth scrolling)
 * 2. Disk Cache (persistent across app restarts)
 * 3. Local PackageManager (in local mode)
 * 4. Google Play CDN Resolver (in remote mode)
 * 4b. Local PackageManager fallback (on remote miss for sideloaded / non-Play-Store apps)
 * 5. Elegant Material Avatar fallback (deterministic color + initial letter)
 */
object AppIconResolver {

    private const val TARGET_ICON_SIZE_PX = 128
    private val SAFE_NAME_REGEX = Regex("[^a-zA-Z0-9._-]")
    private val diskCacheLock = Any()

    private data class ResolvedIcon(
        val bitmap: Bitmap,
        val cacheInMemory: Boolean
    )

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val activeJobs = Collections.synchronizedMap(WeakHashMap<ImageView, Job>())
    private val avatarCache = LruCache<String, Bitmap>(64)

    // Allocate 1/8th of available runtime memory for icon caching (max 8MB)
    private val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
    private val cacheSizeKb = (maxMemoryKb / 8).coerceIn(2048, 8192)

    private val memoryCache = object : LruCache<String, Bitmap>(cacheSizeKb) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int {
            return bitmap.byteCount / 1024
        }
    }

    internal fun buildCacheKey(packageName: String, isLocalMode: Boolean): String =
        if (isLocalMode) "local:$packageName" else "remote:$packageName"

    internal fun resolveScopeSubdir(isLocalMode: Boolean): String =
        if (isLocalMode) "local" else "remote"

    internal fun shouldUseLocalPackageManager(isLocalMode: Boolean): Boolean = isLocalMode

    internal fun shouldUseLocalFallbackAfterRemoteMiss(isLocalMode: Boolean): Boolean = !isLocalMode

    // Vibrant Material 3 harmonious palette for deterministic avatar backgrounds
    private val avatarColors = intArrayOf(
        0xFF1E88E5.toInt(), // Blue
        0xFF43A047.toInt(), // Green
        0xFFE53935.toInt(), // Red
        0xFF8E24AA.toInt(), // Purple
        0xFFFB8C00.toInt(), // Orange
        0xFF00ACC1.toInt(), // Cyan
        0xFF3949AB.toInt(), // Indigo
        0xFF00897B.toInt(), // Teal
        0xFFD81B60.toInt(), // Pink
        0xFF5E35B1.toInt(), // Deep Purple
        0xFFF4511E.toInt(), // Deep Orange
        0xFF546E7A.toInt()  // Blue Grey
    )

    /**
     * Asynchronously loads the icon for [packageName] into [imageView].
     * Synchronously sets an instant placeholder/avatar or cached bitmap to prevent RecyclerView flickering.
     */
    fun loadIcon(
        imageView: ImageView,
        packageName: String,
        appName: String,
        isLocalMode: Boolean
    ) {
        if (packageName.isBlank()) {
            cancelLoad(imageView)
            imageView.tag = null
            val fallback = generateAvatarBitmap(imageView.context, appName, packageName)
            imageView.setImageBitmap(fallback)
            return
        }

        val cacheKey = buildCacheKey(packageName, isLocalMode)
        imageView.tag = cacheKey

        // Tier 1: Instant Memory Cache hit (0ms)
        val cached = memoryCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            cancelLoad(imageView)
            imageView.setImageBitmap(cached)
            return
        }

        // Show instant deterministic avatar from avatarCache (do NOT poison memoryCache)
        val fallbackAvatar = generateAvatarBitmap(imageView.context, appName, packageName)
        imageView.setImageBitmap(fallbackAvatar)

        // Cancel previous ongoing job for this reused ImageView
        cancelLoad(imageView)

        val context = imageView.context.applicationContext
        val viewRef = WeakReference(imageView)
        val job = scope.launch {
            try {
                val resolved = withContext(Dispatchers.IO) {
                    resolveIconBitmap(context, packageName, isLocalMode)
                }

                if (resolved != null && resolved.cacheInMemory && !resolved.bitmap.isRecycled) {
                    memoryCache.put(cacheKey, resolved.bitmap)
                }
                val targetView = viewRef.get()
                if (isActive && targetView != null && targetView.tag == cacheKey) {
                    if (resolved != null && !resolved.bitmap.isRecycled) {
                        targetView.setImageBitmap(resolved.bitmap)
                    }
                }
            } finally {
                val currentJob = coroutineContext[Job]
                val targetView = viewRef.get()
                if (targetView != null) {
                    synchronized(activeJobs) {
                        if (activeJobs[targetView] === currentJob) {
                            activeJobs.remove(targetView)
                        }
                    }
                }
            }
        }

        synchronized(activeJobs) {
            activeJobs[imageView] = job
        }
    }

    /**
     * Cancels any pending background load job for the specified [ImageView].
     * Should be called in RecyclerView adapter's onViewRecycled.
     */
    fun cancelLoad(imageView: ImageView) {
        synchronized(activeJobs) {
            activeJobs.remove(imageView)?.cancel()
        }
    }

    /**
     * Cancels all pending background loads and cleans up job tracking.
     * Should be called when hosting Activity is destroyed.
     */
    fun clear() {
        synchronized(activeJobs) {
            activeJobs.values.forEach { it.cancel() }
            activeJobs.clear()
        }
    }

    /**
     * Resolves the icon bitmap through Disk Cache -> Local PackageManager -> Google Play CDN.
     */
    private suspend fun resolveIconBitmap(
        context: Context,
        packageName: String,
        isLocalMode: Boolean
    ): ResolvedIcon? {
        val diskFile = getDiskCacheFile(context, packageName, isLocalMode)

        // Tier 2: Partitioned Disk Cache
        synchronized(diskCacheLock) {
            if (diskFile.exists()) {
                if (diskFile.length() > 0) {
                    try {
                        val bitmap = decodeSampledFile(diskFile.absolutePath, TARGET_ICON_SIZE_PX)
                        if (bitmap != null) return ResolvedIcon(bitmap, cacheInMemory = true)
                        diskFile.delete()
                    } catch (e: Exception) {
                        Timber.w(e, "Corrupted disk icon cache for %s", packageName)
                        diskFile.delete()
                    }
                } else {
                    diskFile.delete()
                }
            }
        }

        // Tier 3: Local PackageManager (strictly gated to local mode)
        coroutineContext.ensureActive()
        if (shouldUseLocalPackageManager(isLocalMode)) {
            val localBitmap = tryExtractFromPackageManager(context, packageName)
            coroutineContext.ensureActive()
            if (localBitmap != null) {
                saveBitmapToDisk(localBitmap, diskFile)
                return ResolvedIcon(localBitmap, cacheInMemory = true)
            }
        }

        // Tier 4: Fetch from Google Play Store CDN (only in remote ward mode)
        coroutineContext.ensureActive()
        if (!isLocalMode) {
            val playStoreBitmap = AppIconPlayStoreClient.fetchIcon(packageName)
            coroutineContext.ensureActive()
            if (playStoreBitmap != null) {
                saveBitmapToDisk(playStoreBitmap, diskFile)
                return ResolvedIcon(playStoreBitmap, cacheInMemory = true)
            }

            // Tier 4b: Fallback to guardian's local PackageManager for sideloaded / non-Play-Store apps
            // (e.g., HisnGram, Hisn Tube, GitHub APKs) installed on the guardian's device.
            // Intentionally NOT persisted to remote disk/memory caches so a transient Play Store miss
            // does not permanently override the remote icon.
            if (shouldUseLocalFallbackAfterRemoteMiss(isLocalMode)) {
                val localFallbackBitmap = tryExtractFromPackageManager(context, packageName)
                coroutineContext.ensureActive()
                if (localFallbackBitmap != null) {
                    return ResolvedIcon(localFallbackBitmap, cacheInMemory = false)
                }
            }
        }

        return null
    }

    private fun tryExtractFromPackageManager(context: Context, packageName: String): Bitmap? {
        return try {
            val pm = context.packageManager
            val drawable = try {
                pm.getApplicationIcon(packageName)
            } catch (_: PackageManager.NameNotFoundException) {
                val appInfo = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(
                        packageName,
                        PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                }
                appInfo.loadIcon(pm)
            }
            drawableToBitmap(drawable)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        } catch (e: Exception) {
            Timber.w(e, "Failed extracting local icon for %s", packageName)
            null
        }
    }

    private fun decodeSampledFile(path: String, targetSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= targetSize && bounds.outHeight / (sampleSize * 2) >= targetSize) {
            sampleSize *= 2
        }
        val raw = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sampleSize }) ?: return null
        return if (raw.width == targetSize && raw.height == targetSize) raw
        else Bitmap.createScaledBitmap(raw, targetSize, targetSize, true)
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            val b = drawable.bitmap
            return if (b.width == TARGET_ICON_SIZE_PX && b.height == TARGET_ICON_SIZE_PX) b
            else Bitmap.createScaledBitmap(b, TARGET_ICON_SIZE_PX, TARGET_ICON_SIZE_PX, true)
        }
        val bitmap = Bitmap.createBitmap(TARGET_ICON_SIZE_PX, TARGET_ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        if (iw > 0 && ih > 0 && iw != ih) {
            val scale = minOf(canvas.width.toFloat() / iw, canvas.height.toFloat() / ih)
            val dw = (iw * scale).toInt()
            val dh = (ih * scale).toInt()
            val left = (canvas.width - dw) / 2
            val top = (canvas.height - dh) / 2
            drawable.setBounds(left, top, left + dw, top + dh)
        } else {
            drawable.setBounds(0, 0, canvas.width, canvas.height)
        }
        drawable.draw(canvas)
        return bitmap
    }

    private fun saveBitmapToDisk(bitmap: Bitmap, file: File) {
        synchronized(diskCacheLock) {
            val tempFile = File(file.parentFile, "${file.name}.${Thread.currentThread().id}.tmp")
            try {
                val compressed = FileOutputStream(tempFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                if (!compressed) {
                    Timber.w("Bitmap compression failed for %s", file.name)
                    return
                }
                if (file.exists()) {
                    file.delete()
                }
                if (!tempFile.renameTo(file)) {
                    tempFile.delete()
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed saving icon to disk for %s", file.name)
            } finally {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            }
        }
    }

    private fun getDiskCacheFile(context: Context, packageName: String, isLocalMode: Boolean): File {
        val dir = File(File(context.cacheDir, "app_icons"), resolveScopeSubdir(isLocalMode))
        if (!dir.exists()) {
            dir.mkdirs()
        }
        // Sanitize package name for safe filesystem naming
        val safeName = packageName.replace(SAFE_NAME_REGEX, "_")
        return File(dir, "${safeName}.png")
    }

    /**
     * Generates a deterministic, aesthetically pleasing Material avatar bitmap
     * with the first character of the app's real name.
     * Caches generated avatars by (letter + colorIndex) in [avatarCache] to prevent UI jank.
     */
    fun generateAvatarBitmap(context: Context, appName: String, packageName: String): Bitmap {
        val colorIndex = (packageName.hashCode() and 0x7FFFFFFF) % avatarColors.size
        val letter = appName.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()
            ?: packageName.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()
            ?: '?'
        val cacheKey = "${letter}_${colorIndex}"

        val cached = avatarCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            return cached
        }

        val size = TARGET_ICON_SIZE_PX
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val bgColor = avatarColors[colorIndex]
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }

        // Draw rounded rectangle background (12dp relative radius)
        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val cornerRadius = size * 0.26f // ~33px rounded corner
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size * 0.48f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }

        val bounds = Rect()
        textPaint.getTextBounds(letter.toString(), 0, 1, bounds)
        val x = size / 2f
        val y = (size / 2f) + (bounds.height() / 2f) - bounds.bottom

        canvas.drawText(letter.toString(), x, y, textPaint)

        avatarCache.put(cacheKey, bitmap)
        return bitmap
    }
}
