package com.drmohammed.antiporn.ui.guide

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemGuideSlideBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * ViewPager2 adapter that decodes WebP guide slides from assets on Dispatchers.IO
 * with sample-size downscaling and a byte-bounded LruCache.
 */
class AppGuideAdapter(
    private val slidePaths: List<String>,
    private val assetManager: AssetManager,
    private val coroutineScope: CoroutineScope
) : RecyclerView.Adapter<AppGuideAdapter.SlideViewHolder>() {

    private val maxCacheKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 8L)
        .toInt()
        .coerceAtLeast(MIN_CACHE_KB)

    private val bitmapCache = object : LruCache<Int, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: Int, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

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
        holder.binding.ivGuideSlide.resetZoom()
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
        val path = slidePaths.getOrNull(position) ?: return
        val cached = bitmapCache.get(position)
        if (cached != null && !cached.isRecycled) {
            holder.binding.layoutSlideError.visibility = View.GONE
            holder.binding.ivGuideSlide.setImageBitmap(cached)
            return
        }

        holder.binding.layoutSlideError.visibility = View.GONE
        holder.binding.ivGuideSlide.setImageDrawable(null)

        val metrics = holder.itemView.resources.displayMetrics
        val reqWidth = metrics.widthPixels.coerceAtLeast(1)
        val reqHeight = metrics.heightPixels.coerceAtLeast(1)

        holder.loadJob = coroutineScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeSampledSlide(path, reqWidth, reqHeight)
            }
            if (holder.bindingAdapterPosition != position) return@launch
            if (decoded != null) {
                bitmapCache.put(position, decoded)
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

            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(boundsOptions, reqWidth, reqHeight)
            }
            assetManager.open(path).use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to decode guide slide: %s", path)
            null
        }
    }

    private fun calculateInSampleSize(
        options: BitmapFactory.Options,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        val height = options.outHeight
        val width = options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    override fun onViewRecycled(holder: SlideViewHolder) {
        super.onViewRecycled(holder)
        holder.loadJob?.cancel()
        holder.loadJob = null
        holder.binding.layoutSlideError.visibility = View.GONE
        holder.binding.ivGuideSlide.resetZoom()
        holder.binding.ivGuideSlide.setImageDrawable(null)
    }

    override fun getItemCount(): Int = slidePaths.size

    fun clearCache() {
        bitmapCache.evictAll()
    }

    class SlideViewHolder(
        val binding: ItemGuideSlideBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        var loadJob: Job? = null
    }

    private companion object {
        const val TAG = "AppGuideAdapter"
        const val MIN_CACHE_KB = 4 * 1024
    }
}
