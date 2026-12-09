package com.drmohammed.antiporn.ui.guide

import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityAppGuideBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class AppGuideActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppGuideBinding
    private var slideAdapter: AppGuideAdapter? = null
    private var slidePaths: List<String> = emptyList()

    private var lastSelectedSlide = 0
    private var isChromeVisible = true
    private var hintDismissJob: Job? = null
    private var slidePickerDialog: AlertDialog? = null

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            if (lastSelectedSlide != position) {
                slideAdapter?.resetZoomAt(lastSelectedSlide)
                lastSelectedSlide = position
            }
            dismissGestureHint()
            updateSlideUi(position)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityAppGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val savedSlide = (savedInstanceState?.getInt(KEY_CURRENT_SLIDE, 0) ?: 0).coerceAtLeast(0)
        lastSelectedSlide = savedSlide
        isChromeVisible = savedInstanceState?.getBoolean(
            KEY_CHROME_VISIBLE,
            resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        ) ?: (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE)

        applySystemBarInsets()
        setupControls()
        setupBackNavigation()
        applyChromeVisibility(visible = isChromeVisible, animate = false)
        loadSlidesAsync(savedSlide)
        scheduleHintAutoDismiss()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val enteringLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (enteringLandscape && isChromeVisible) {
            applyChromeVisibility(visible = false, animate = true)
        } else if (!enteringLandscape && !isChromeVisible) {
            applyChromeVisibility(visible = true, animate = true)
        }
        ViewCompat.requestApplyInsets(binding.layoutRootAppGuide)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::binding.isInitialized) {
            val currentSlide = if (slideAdapter != null) binding.vpGuideSlides.currentItem else lastSelectedSlide
            outState.putInt(KEY_CURRENT_SLIDE, currentSlide)
            outState.putBoolean(KEY_CHROME_VISIBLE, isChromeVisible)
        }
    }

    private fun loadSlidesAsync(initialSlide: Int) {
        lifecycleScope.launch {
            val discovered = withContext(Dispatchers.IO) {
                try {
                    GuideZoomMath.sortGuideSlideAssetNames(assets.list(GUIDE_ASSETS_DIR))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed listing guide assets; using fallback count")
                    emptyList()
                }
            }
            if (isFinishing || isDestroyed) return@launch
            slidePaths = discovered.ifEmpty {
                GuideZoomMath.fallbackSlidePaths(FALLBACK_TOTAL_SLIDES)
            }
            val safeInitial = initialSlide.coerceIn(0, (slidePaths.lastIndex).coerceAtLeast(0))
            lastSelectedSlide = safeInitial
            setupSlides(safeInitial)
            updateSlideUi(safeInitial)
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
            val systemAndCutout = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val cutoutOnly = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())

            topBar.updatePadding(
                left = topLeft + systemAndCutout.left,
                top = topTop + systemAndCutout.top,
                right = topRight + systemAndCutout.right,
                bottom = topBottom
            )
            bottomBar.updatePadding(
                left = bottomLeft + systemAndCutout.left,
                top = bottomTop,
                right = bottomRight + systemAndCutout.right,
                bottom = bottomBottom + systemAndCutout.bottom
            )
            binding.vpGuideSlides.updatePadding(
                left = cutoutOnly.left,
                right = cutoutOnly.right
            )
            windowInsets
        }
    }

    private fun setupSlides(initialSlide: Int) {
        val adapter = AppGuideAdapter(
            slidePaths = slidePaths,
            assetManager = assets,
            coroutineScope = lifecycleScope,
            onSlideSingleTap = {
                dismissGestureHint()
                applyChromeVisibility(visible = !isChromeVisible, animate = true)
            }
        )
        slideAdapter = adapter
        binding.progressGuideSlides.max = slidePaths.size.coerceAtLeast(1)
        binding.vpGuideSlides.apply {
            this.adapter = adapter
            offscreenPageLimit = 1
            registerOnPageChangeCallback(pageChangeCallback)
            if (initialSlide > 0) {
                setCurrentItem(initialSlide, false)
            }
        }
    }

    private fun setupControls() {
        binding.btnPrevSlide.isEnabled = false
        binding.btnNextSlide.isEnabled = false
        binding.tvSlideCounter.isEnabled = false

        binding.btnCloseGuide.setOnClickListener {
            finish()
        }

        binding.btnRotateGuide.setOnClickListener {
            val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = GuideZoomMath.resolveOrientationToggle(isLandscape)
        }

        binding.tvSlideCounter.setOnClickListener {
            showSlidePickerDialog()
        }

        binding.btnPrevSlide.setOnClickListener {
            val current = binding.vpGuideSlides.currentItem
            if (current > 0) {
                binding.vpGuideSlides.setCurrentItem(current - 1, true)
            }
        }

        binding.btnNextSlide.setOnClickListener {
            if (slidePaths.isEmpty()) return@setOnClickListener
            val current = binding.vpGuideSlides.currentItem
            if (current < slidePaths.lastIndex) {
                binding.vpGuideSlides.setCurrentItem(current + 1, true)
            } else {
                finish()
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val current = binding.vpGuideSlides.currentItem
                    if (slideAdapter?.isZoomedAt(current) == true) {
                        slideAdapter?.resetZoomAt(current)
                    } else {
                        finish()
                    }
                }
            }
        )
    }

    private fun showSlidePickerDialog() {
        if (slidePaths.isEmpty() || slidePickerDialog?.isShowing == true) return
        val current = binding.vpGuideSlides.currentItem.coerceIn(0, slidePaths.lastIndex)
        val labels = Array(slidePaths.size) { index ->
            getString(R.string.guide_slide_item_label, index + 1)
        }
        slidePickerDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.guide_jump_to_slide_title)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                if (which in slidePaths.indices) {
                    binding.vpGuideSlides.setCurrentItem(which, false)
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.guide_close, null)
            .setOnDismissListener { slidePickerDialog = null }
            .show()
    }

    private fun applyChromeVisibility(visible: Boolean, animate: Boolean) {
        isChromeVisible = visible
        val topBar = binding.layoutGuideTopBar
        val bottomContainer = binding.layoutGuideBottomContainer
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        if (visible) {
            controller.show(WindowInsetsCompat.Type.systemBars())
            topBar.visibility = View.VISIBLE
            bottomContainer.visibility = View.VISIBLE
            if (animate) {
                topBar.animate().cancel()
                bottomContainer.animate().cancel()
                topBar.animate().translationY(0f).alpha(1f).setDuration(CHROME_ANIM_MS).start()
                bottomContainer.animate().translationY(0f).alpha(1f).setDuration(CHROME_ANIM_MS).start()
            } else {
                topBar.translationY = 0f
                topBar.alpha = 1f
                bottomContainer.translationY = 0f
                bottomContainer.alpha = 1f
            }
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            dismissGestureHint()
            val fallbackShiftPx = FALLBACK_BAR_SHIFT_DP * resources.displayMetrics.density
            val topShift = -(topBar.height.takeIf { it > 0 }?.toFloat() ?: fallbackShiftPx)
            val bottomShift = bottomContainer.height.takeIf { it > 0 }?.toFloat() ?: fallbackShiftPx
            if (animate) {
                topBar.animate().cancel()
                bottomContainer.animate().cancel()
                topBar.animate().translationY(topShift).alpha(0f).setDuration(CHROME_ANIM_MS)
                    .withEndAction { if (!isChromeVisible) topBar.visibility = View.GONE }
                    .start()
                bottomContainer.animate().translationY(bottomShift).alpha(0f).setDuration(CHROME_ANIM_MS)
                    .withEndAction { if (!isChromeVisible) bottomContainer.visibility = View.GONE }
                    .start()
            } else {
                topBar.translationY = topShift
                topBar.alpha = 0f
                topBar.visibility = View.GONE
                bottomContainer.translationY = bottomShift
                bottomContainer.alpha = 0f
                bottomContainer.visibility = View.GONE
            }
        }
    }

    private fun scheduleHintAutoDismiss() {
        if (!isChromeVisible) {
            binding.tvGuideHint.visibility = View.GONE
            return
        }
        hintDismissJob?.cancel()
        hintDismissJob = lifecycleScope.launch {
            delay(HINT_AUTO_DISMISS_MS)
            if (!isFinishing && !isDestroyed) {
                dismissGestureHint()
            }
        }
    }

    private fun dismissGestureHint() {
        hintDismissJob?.cancel()
        hintDismissJob = null
        val hint = binding.tvGuideHint
        if (hint.visibility != View.VISIBLE) return
        hint.animate().cancel()
        hint.animate()
            .alpha(0f)
            .setDuration(CHROME_ANIM_MS)
            .withEndAction { hint.visibility = View.GONE }
            .start()
    }

    private fun updateSlideUi(position: Int) {
        if (slidePaths.isEmpty() || position !in slidePaths.indices) return
        val total = slidePaths.size
        val isLastSlide = position == slidePaths.lastIndex
        binding.tvSlideCounter.isEnabled = true
        binding.tvSlideCounter.text = getString(R.string.guide_slide_counter, position + 1, total)
        binding.tvSlideCounter.contentDescription =
            getString(R.string.guide_counter_content_desc, position + 1, total)
        binding.progressGuideSlides.setProgressCompat(position + 1, true)
        binding.btnPrevSlide.isEnabled = position > 0
        binding.btnNextSlide.isEnabled = true
        binding.btnNextSlide.text = getString(
            if (isLastSlide) R.string.guide_finish else R.string.guide_next_slide
        )
    }

    override fun onDestroy() {
        hintDismissJob?.cancel()
        slidePickerDialog?.dismiss()
        slidePickerDialog = null
        if (::binding.isInitialized) {
            binding.vpGuideSlides.unregisterOnPageChangeCallback(pageChangeCallback)
            binding.layoutGuideTopBar.animate().cancel()
            binding.layoutGuideBottomContainer.animate().cancel()
            binding.tvGuideHint.animate().cancel()
        }
        slideAdapter?.clearCache()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "AppGuideActivity"
        const val GUIDE_ASSETS_DIR = "guide"
        const val FALLBACK_TOTAL_SLIDES = 15
        const val KEY_CURRENT_SLIDE = "current_slide"
        const val KEY_CHROME_VISIBLE = "chrome_visible"
        const val CHROME_ANIM_MS = 180L
        const val HINT_AUTO_DISMISS_MS = 3500L
        const val FALLBACK_BAR_SHIFT_DP = 96f
    }
}
