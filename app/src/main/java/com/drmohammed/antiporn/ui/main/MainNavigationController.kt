package com.drmohammed.antiporn.ui.main

import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager2.widget.ViewPager2
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityMainBinding
import com.drmohammed.antiporn.ui.common.HisnFloatingNavBar
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.google.android.material.navigation.NavigationBarView
import kotlinx.coroutines.launch

/**
 * Owns MainActivity's bottom/rail navigation wiring, ViewPager2 synchronization,
 * window-inset distribution, and IME dock transitions.
 */
class MainNavigationController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val viewPager: ViewPager2,
    private val mainViewModel: MainViewModel,
    private val backPressedCallback: OnBackPressedCallback
) {
    private val floatingNavBar: HisnFloatingNavBar? = binding.cardBottomNavFloating
    private val navRail: NavigationBarView? = binding.navigationRailView
    private var isImeVisible: Boolean = false
    private var isAttached: Boolean = false

    val hasNavigationControl: Boolean
        get() = floatingNavBar != null || navRail != null

    val currentSelectedTabId: Int
        get() = floatingNavBar?.selectedItemId?.takeIf { it != View.NO_ID }
            ?: navRail?.selectedItemId
            ?: R.id.nav_home

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
            super.onPageScrolled(position, positionOffset, positionOffsetPixels)
            floatingNavBar?.onPagerScrolled(position, positionOffset)
        }

        override fun onPageScrollStateChanged(state: Int) {
            super.onPageScrollStateChanged(state)
            floatingNavBar?.onPagerScrollStateChanged(state)
        }

        override fun onPageSelected(position: Int) {
            super.onPageSelected(position)
            val targetMenuId = MainViewModel.positionToMenuId(position)
            floatingNavBar?.onPageSelectedFromPager(position)
            navRail?.let { rail ->
                if (rail.selectedItemId != targetMenuId) {
                    rail.selectedItemId = targetMenuId
                }
            }
            mainViewModel.selectTab(position)
            backPressedCallback.isEnabled = (position != 0)
        }
    }

    fun applyWindowInsets() {
        val localFloatingNav = floatingNavBar
        val localNavRail = navRail
        val isRailMode = localNavRail != null
        if (isRailMode) {
            mainViewModel.updateBottomNavClearance(0)
        }

        val navInsetTarget: View = localNavRail
            ?: binding.bottomNavDock
            ?: localFloatingNav
            ?: throw IllegalStateException("Navigation control missing from activity_main layout")

        val resources = activity.resources
        val scrimTopPaddingPx = if (!isRailMode) {
            resources.getDimensionPixelSize(R.dimen.hisn_floating_nav_scrim_top_padding)
        } else {
            0
        }

        ViewCompat.setOnApplyWindowInsetsListener(navInsetTarget) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            if (isRailMode) {
                val isRtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
                    resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
                if (isRtl) {
                    view.setPadding(0, insets.top, insets.right, insets.bottom)
                } else {
                    view.setPadding(insets.left, insets.top, 0, insets.bottom)
                }
            } else {
                view.setPadding(insets.left, scrimTopPaddingPx, insets.right, insets.bottom)
                val pillHeight = resources.getDimensionPixelSize(R.dimen.hisn_floating_nav_height)
                val pillMarginBottom = resources.getDimensionPixelSize(R.dimen.hisn_floating_nav_margin_bottom)
                val breathingGap = resources.getDimensionPixelSize(R.dimen.hisn_space_xs)
                mainViewModel.updateBottomNavClearance(pillHeight + pillMarginBottom + insets.bottom + breathingGap)

                val imeBottom = windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                updateFloatingDockImeVisibility(view, imeVisible = imeBottom > 0)
            }
            windowInsets
        }

        ViewCompat.setOnApplyWindowInsetsListener(viewPager) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            if (isRailMode) {
                val isRtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
                    resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
                if (isRtl) {
                    view.setPadding(insets.left, insets.top, 0, insets.bottom)
                } else {
                    view.setPadding(0, insets.top, insets.right, insets.bottom)
                }
            } else {
                view.setPadding(insets.left, insets.top, insets.right, 0)
            }

            // On Android, IME bottom inset includes system navigation bar height.
            // Strip already-consumed system bar bottom in rail mode to avoid double padding.
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val adjustedImeBottom = if (isRailMode) {
                (imeInsets.bottom - insets.bottom).coerceAtLeast(0)
            } else {
                imeInsets.bottom
            }

            WindowInsetsCompat.Builder(windowInsets)
                .setInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                    Insets.NONE
                )
                .setInsets(
                    WindowInsetsCompat.Type.ime(),
                    Insets.of(imeInsets.left, imeInsets.top, imeInsets.right, adjustedImeBottom)
                )
                .build()
        }

        ViewCompat.requestApplyInsets(binding.layoutMainRoot)
    }

    fun setup(savedInstanceState: Bundle?) {
        if (!isAttached) {
            viewPager.registerOnPageChangeCallback(pageChangeCallback)
            isAttached = true
        }

        floatingNavBar?.apply {
            setTabs(buildTabItems())
            setOnTabSelectedListener { targetPosition, _, _ ->
                if (viewPager.currentItem != targetPosition) {
                    viewPager.setCurrentItem(targetPosition, false)
                }
                mainViewModel.selectTab(targetPosition)
                backPressedCallback.isEnabled = (targetPosition != 0)
            }
        }

        navRail?.setOnItemSelectedListener { item ->
            val targetPosition = MainViewModel.menuIdToPosition(item.itemId)
            if (viewPager.currentItem != targetPosition) {
                HisnHaptics.toggle(navRail)
                viewPager.setCurrentItem(targetPosition, false)
            }
            mainViewModel.selectTab(targetPosition)
            backPressedCallback.isEnabled = (targetPosition != 0)
            true
        }

        val restoredTabId = savedInstanceState?.getInt(KEY_SELECTED_TAB, R.id.nav_home) ?: R.id.nav_home
        val targetPosition = MainViewModel.menuIdToPosition(restoredTabId)
        viewPager.setCurrentItem(targetPosition, false)
        floatingNavBar?.selectTab(targetPosition, animate = false, notifyListener = false)
        navRail?.selectedItemId = restoredTabId
        mainViewModel.selectTab(targetPosition)
        backPressedCallback.isEnabled = (targetPosition != 0)

        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainViewModel.navigationEvents.collect { event ->
                    when (event) {
                        is MainViewModel.MainNavigationEvent.OpenHome -> navigateToTab(R.id.nav_home)
                        is MainViewModel.MainNavigationEvent.OpenAssistant -> navigateToTab(R.id.nav_assistant)
                        is MainViewModel.MainNavigationEvent.OpenSelfControl -> navigateToTab(R.id.nav_self_control)
                        is MainViewModel.MainNavigationEvent.OpenAccountability -> navigateToTab(R.id.nav_accountability)
                        is MainViewModel.MainNavigationEvent.OpenSettings -> navigateToTab(R.id.nav_settings)
                    }
                }
            }
        }
    }

    fun navigateToTab(tabId: Int) {
        val targetPosition = MainViewModel.menuIdToPosition(tabId)
        if (viewPager.currentItem != targetPosition) {
            viewPager.setCurrentItem(targetPosition, false)
        }
        floatingNavBar?.let { bar ->
            if (bar.selectedIndex != targetPosition) {
                bar.selectTab(targetPosition, animate = true, notifyListener = false)
            }
        }
        navRail?.let { rail ->
            if (rail.selectedItemId != tabId) {
                rail.selectedItemId = tabId
            }
        }
        mainViewModel.selectTab(targetPosition)
        backPressedCallback.isEnabled = (targetPosition != 0)
    }

    fun dispose() {
        if (isAttached) {
            viewPager.unregisterOnPageChangeCallback(pageChangeCallback)
            isAttached = false
        }
        binding.bottomNavDock?.animate()?.cancel()
        floatingNavBar?.animate()?.cancel()
    }

    private fun updateFloatingDockImeVisibility(dock: View, imeVisible: Boolean) {
        if (isImeVisible == imeVisible) return
        isImeVisible = imeVisible
        dock.animate().cancel()
        if (imeVisible) {
            val offset = (dock.height.takeIf { it > 0 }
                ?: (120 * activity.resources.displayMetrics.density).toInt()).toFloat()
            dock.animate()
                .translationY(offset)
                .alpha(0f)
                .setDuration(160L)
                .withEndAction {
                    if (isImeVisible) {
                        dock.visibility = View.INVISIBLE
                    }
                }
                .start()
        } else {
            dock.visibility = View.VISIBLE
            dock.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(200L)
                .start()
        }
    }

    private fun buildTabItems(): List<HisnFloatingNavBar.TabItem> = listOf(
        HisnFloatingNavBar.TabItem(
            id = R.id.nav_home,
            labelRes = R.string.nav_home,
            outlinedIconRes = R.drawable.ic_nav_home_outlined,
            filledIconRes = R.drawable.ic_nav_home_filled
        ),
        HisnFloatingNavBar.TabItem(
            id = R.id.nav_assistant,
            labelRes = R.string.nav_assistant,
            outlinedIconRes = R.drawable.ic_nav_assistant_outlined,
            filledIconRes = R.drawable.ic_nav_assistant_filled
        ),
        HisnFloatingNavBar.TabItem(
            id = R.id.nav_self_control,
            labelRes = R.string.nav_self_control,
            outlinedIconRes = R.drawable.ic_nav_self_control_outlined,
            filledIconRes = R.drawable.ic_nav_self_control_filled
        ),
        HisnFloatingNavBar.TabItem(
            id = R.id.nav_accountability,
            labelRes = R.string.nav_accountability,
            outlinedIconRes = R.drawable.ic_nav_accountability_outlined,
            filledIconRes = R.drawable.ic_nav_accountability_filled
        ),
        HisnFloatingNavBar.TabItem(
            id = R.id.nav_settings,
            labelRes = R.string.nav_settings,
            outlinedIconRes = R.drawable.ic_nav_settings_outlined,
            filledIconRes = R.drawable.ic_nav_settings_filled
        )
    )

    companion object {
        const val KEY_SELECTED_TAB = "key_selected_tab"
    }
}
