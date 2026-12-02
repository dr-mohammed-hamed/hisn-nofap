package com.drmohammed.antiporn.ui.guide

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityAppGuideBinding
import java.util.Locale

class AppGuideActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppGuideBinding
    private lateinit var slideAdapter: AppGuideAdapter

    private val slidePaths: List<String> by lazy {
        (1..TOTAL_SLIDES).map { index ->
            "guide/slide_%02d.webp".format(Locale.US, index)
        }
    }

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            updateSlideUi(position)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityAppGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val initialSlide = savedInstanceState
            ?.getInt(KEY_CURRENT_SLIDE, 0)
            ?.coerceIn(0, slidePaths.lastIndex)
            ?: 0

        applySystemBarInsets()
        setupSlides(initialSlide)
        setupControls()
        updateSlideUi(initialSlide)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::binding.isInitialized) {
            outState.putInt(KEY_CURRENT_SLIDE, binding.vpGuideSlides.currentItem)
        }
    }

    private fun applySystemBarInsets() {
        val topBar = binding.layoutGuideTopBar
        val topLeft = topBar.paddingLeft
        val topTop = topBar.paddingTop
        val topRight = topBar.paddingRight
        val topBottom = topBar.paddingBottom

        val bottomBar = binding.layoutGuideBottomBar
        val bottomLeft = bottomBar.paddingLeft
        val bottomTop = bottomBar.paddingTop
        val bottomRight = bottomBar.paddingRight
        val bottomBottom = bottomBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootAppGuide) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBar.updatePadding(
                left = topLeft + insets.left,
                top = topTop + insets.top,
                right = topRight + insets.right,
                bottom = topBottom
            )
            bottomBar.updatePadding(
                left = bottomLeft + insets.left,
                top = bottomTop,
                right = bottomRight + insets.right,
                bottom = bottomBottom + insets.bottom
            )
            windowInsets
        }
    }

    private fun setupSlides(initialSlide: Int) {
        slideAdapter = AppGuideAdapter(
            slidePaths = slidePaths,
            assetManager = assets,
            coroutineScope = lifecycleScope
        )
        binding.progressGuideSlides.max = slidePaths.size
        binding.vpGuideSlides.apply {
            adapter = slideAdapter
            offscreenPageLimit = 1
            registerOnPageChangeCallback(pageChangeCallback)
            if (initialSlide > 0) {
                setCurrentItem(initialSlide, false)
            }
        }
    }

    private fun setupControls() {
        binding.btnCloseGuide.setOnClickListener {
            finish()
        }

        binding.btnRotateGuide.setOnClickListener {
            val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (isLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        binding.btnPrevSlide.setOnClickListener {
            val current = binding.vpGuideSlides.currentItem
            if (current > 0) {
                binding.vpGuideSlides.setCurrentItem(current - 1, true)
            }
        }

        binding.btnNextSlide.setOnClickListener {
            val current = binding.vpGuideSlides.currentItem
            if (current < slidePaths.lastIndex) {
                binding.vpGuideSlides.setCurrentItem(current + 1, true)
            }
        }
    }

    private fun updateSlideUi(position: Int) {
        if (slidePaths.isEmpty() || position !in slidePaths.indices) return
        val total = slidePaths.size
        binding.tvSlideCounter.text = getString(R.string.guide_slide_counter, position + 1, total)
        binding.progressGuideSlides.setProgressCompat(position + 1, true)
        binding.btnPrevSlide.isEnabled = position > 0
        binding.btnNextSlide.isEnabled = position < slidePaths.lastIndex
    }

    override fun onDestroy() {
        if (::binding.isInitialized) {
            binding.vpGuideSlides.unregisterOnPageChangeCallback(pageChangeCallback)
        }
        if (::slideAdapter.isInitialized) {
            slideAdapter.clearCache()
        }
        super.onDestroy()
    }

    private companion object {
        const val TOTAL_SLIDES = 15
        const val KEY_CURRENT_SLIDE = "current_slide"
    }
}
