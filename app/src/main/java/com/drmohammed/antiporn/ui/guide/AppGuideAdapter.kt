package com.drmohammed.antiporn.ui.guide

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.util.SparseArray
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemGuideSlideBinding
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * ViewPager2 adapter that decodes guide slides from assets on Dispatchers.IO
 * with zoom-safe downscaling, resolution-aware LruCache, and active-view zoom control.
 */
class AppGuideAdapter(
    private val slidePaths: List<String>,
    private val assetManager: AssetManager,
    private val coroutineScope: CoroutineScope,
    private val onSlideSingleTap: () -> Unit = {}
) : RecyclerView.Adapter<AppGuideAdapter.SlideViewHolder>() {

    private val maxCacheKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 8L)
        .toInt()
        .coerceAtLeast(MIN_CACHE_KB)

    private val bitmapCache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    private val activeSlideViews = SparseArray<WeakReference<ZoomableImageView>>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SlideViewHolder {
        val binding = ItemGuideSlideBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return SlideViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SlideViewHolder, position: Int) {
        holder.loadJob?.cancel()
        holder.boundPosition = position
        activeSlideViews.put(position, WeakReference(holder.binding.ivGuideSlide))

        holder.binding.ivGuideSlide.resetZoom()
        holder.binding.ivGuideSlide.setOnClickListener {
            onSlideSingleTap()
        }
        holder.binding.ivGuideSlide.contentDescription = holder.itemView.context.getString(
            R.string.guide_slide_content_desc,
            position + 1,
            slidePaths.size
        )
        holder.binding.layoutSlideError.visibility = View.GONE
        holder.binding.btnRetrySlide.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION) {
                loadSlide(holder, adapterPos)
            }
        }

        loadSlide(holder, position)
    }

    private fun loadSlide(holder: SlideViewHolder, position: Int) {
        holder.loadJob?.cancel()
        val path = slidePaths.getOrNull(position) ?: return
        val metrics = holder.itemView.resources.displayMetrics
        val reqWidth = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val reqHeight = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val cacheKey = GuideZoomMath.buildSlideCacheKey(position, reqWidth, reqHeight)

        val cached = bitmapCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            holder.binding.pbSlideLoading.visibility = View.GONE
            holder.binding.layoutSlideError.visibility = View.GONE
            holder.binding.ivGuideSlide.setImageBitmap(cached)
            return
        }

        holder.binding.layoutSlideError.visibility = View.GONE
        holder.binding.pbSlideLoading.visibility = View.VISIBLE
        holder.binding.ivGuideSlide.setImageDrawable(null)

        holder.loadJob = coroutineScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeSampledSlide(path, reqWidth, reqHeight)
            }
            if (holder.bindingAdapterPosition != position) return@launch
            holder.binding.pbSlideLoading.visibility = View.GONE
            if (decoded != null) {
                bitmapCache.put(cacheKey, decoded)
                holder.binding.layoutSlideError.visibility = View.GONE
                holder.binding.ivGuideSlide.setImageBitmap(decoded)
            } else {
                holder.binding.layoutSlideError.visibility = View.VISIBLE
            }
        }
    }

    private fun decodeSampledSlide(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        return try {
            val boundsOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            assetManager.open(path).use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOptions)
            }
            if (boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) {
                return null
            }

            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = GuideZoomMath.calculateZoomSafeSampleSize(
                    outWidth = boundsOptions.outWidth,
                    outHeight = boundsOptions.outHeight,
                    reqWidth = reqWidth,
                    reqHeight = reqHeight
                )
            }
            assetManager.open(path).use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).e(oom, "OOM decoding guide slide: %s", path)
            bitmapCache.evictAll()
            null
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to decode guide slide: %s", path)
            null
        }
    }

    fun resetZoomAt(position: Int) {
        if (position < 0) return
        activeSlideViews.get(position)?.get()?.resetZoom()
    }

    fun isZoomedAt(position: Int): Boolean {
        if (position < 0) return false
        return activeSlideViews.get(position)?.get()?.isZoomed() == true
    }

    override fun onViewRecycled(holder: SlideViewHolder) {
        super.onViewRecycled(holder)
        holder.loadJob?.cancel()
        holder.loadJob = null
        if (holder.boundPosition != RecyclerView.NO_POSITION) {
            val currentRef = activeSlideViews.get(holder.boundPosition)?.get()
            if (currentRef === holder.binding.ivGuideSlide) {
                activeSlideViews.remove(holder.boundPosition)
            }
            holder.boundPosition = RecyclerView.NO_POSITION
        }
        holder.binding.pbSlideLoading.visibility = View.GONE
        holder.binding.layoutSlideError.visibility = View.GONE
        holder.binding.ivGuideSlide.setOnClickListener(null)
        holder.binding.ivGuideSlide.resetZoom()
        holder.binding.ivGuideSlide.setImageDrawable(null)
    }

    override fun getItemCount(): Int = slidePaths.size

    fun clearCache() {
        activeSlideViews.clear()
        bitmapCache.evictAll()
    }

    class SlideViewHolder(
        val binding: ItemGuideSlideBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        var loadJob: Job? = null
        var boundPosition: Int = RecyclerView.NO_POSITION
    }

    private companion object {
        const val TAG = "AppGuideAdapter"
        const val MIN_CACHE_KB = 4 * 1024
    }
}
