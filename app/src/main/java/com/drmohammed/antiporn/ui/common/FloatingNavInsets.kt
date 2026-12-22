package com.drmohammed.antiporn.ui.common

import android.view.View
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.main.MainViewModel
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/**
 * Reactively applies bottom scroll clearance to top-level tab fragments so scrollable content
 * glides smoothly behind the floating glass bottom navigation bar while remaining 100% reachable.
 */
object FloatingNavInsets {

    /**
     * Binds one or more scrollable containers (ScrollView / RecyclerView) to receive the live
     * floating navigation bar height as additional bottom padding (preserving base XML padding).
     */
    fun bindScrollClearance(fragment: Fragment, vararg scrollContainers: View) {
        val mainViewModel: MainViewModel by fragment.activityViewModel()
        val baseBottomPaddings = scrollContainers.map { view ->
            val existing = view.getTag(R.id.tag_floating_nav_base_bottom_padding) as? Int
            existing ?: view.paddingBottom.also { base ->
                view.setTag(R.id.tag_floating_nav_base_bottom_padding, base)
            }
        }

        fragment.viewLifecycleOwner.lifecycleScope.launch {
            fragment.viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainViewModel.bottomNavClearancePx.collect { clearancePx ->
                    scrollContainers.forEachIndexed { index, view ->
                        val targetBottom = baseBottomPaddings[index] + clearancePx
                        if (view.paddingBottom != targetBottom) {
                            view.setPadding(
                                view.paddingLeft,
                                view.paddingTop,
                                view.paddingRight,
                                targetBottom
                            )
                        }
                    }
                }
            }
        }
    }
}
