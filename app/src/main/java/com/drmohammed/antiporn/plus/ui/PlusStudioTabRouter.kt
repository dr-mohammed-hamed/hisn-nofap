package com.drmohammed.antiporn.plus.ui

import android.graphics.Rect
import android.view.ViewGroup
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusCustomizationBinding
import com.google.android.material.tabs.TabLayout

/**
 * Manages the 4-tab layout and initial deep-link tab routing for [PlusCustomizationActivity].
 */
class PlusStudioTabRouter(
    private val binding: ActivityPlusCustomizationBinding
) {
    var selectedTabIndex: Int = TAB_STEALTH
        private set

    fun setup(savedTabIndex: Int, initialSection: String?) {
        val titles = listOf(
            R.string.plus_studio_tab_stealth,
            R.string.plus_studio_tab_appearance,
            R.string.plus_studio_tab_home_waqfa,
            R.string.plus_studio_tab_badges
        )
        titles.forEach { resId ->
            binding.tabLayoutPlusStudio.addTab(
                binding.tabLayoutPlusStudio.newTab().setText(resId)
            )
        }
        val initialTab = if (savedTabIndex in TAB_STEALTH..TAB_BADGES) {
            savedTabIndex
        } else {
            resolveInitialTab(initialSection)
        }
        binding.tabLayoutPlusStudio.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = applyTab(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        binding.tabLayoutPlusStudio.getTabAt(initialTab)?.select()
        applyTab(initialTab)
        if (savedTabIndex !in TAB_STEALTH..TAB_BADGES) {
            val targetView = when (initialSection) {
                PlusCustomizationActivity.SECTION_APP_LOCK -> binding.sectionAppLock
                PlusCustomizationActivity.SECTION_HERO_DO -> binding.sectionHeroDo
                PlusCustomizationActivity.SECTION_FONTS -> binding.sectionFonts
                PlusCustomizationActivity.SECTION_WAQFA -> binding.sectionWaqfa
                else -> null
            }
            targetView?.let { anchor ->
                binding.scrollPlusStudio.post {
                    val content = binding.scrollPlusStudio.getChildAt(0) as? ViewGroup ?: return@post
                    val rect = Rect()
                    anchor.getDrawingRect(rect)
                    content.offsetDescendantRectToMyCoords(anchor, rect)
                    binding.scrollPlusStudio.smoothScrollTo(0, rect.top)
                }
            }
        }
    }

    private fun resolveInitialTab(section: String?): Int = when (section) {
        PlusCustomizationActivity.SECTION_THEMES,
        PlusCustomizationActivity.SECTION_FONTS -> TAB_APPEARANCE
        PlusCustomizationActivity.SECTION_HOME_HERO,
        PlusCustomizationActivity.SECTION_WAQFA -> TAB_HOME_WAQFA
        else -> TAB_STEALTH
    }

    private fun applyTab(tabIndex: Int) {
        selectedTabIndex = tabIndex
        binding.tabContainerStealth.isVisible = tabIndex == TAB_STEALTH
        binding.tabContainerAppearance.isVisible = tabIndex == TAB_APPEARANCE
        binding.tabContainerHomeWaqfa.isVisible = tabIndex == TAB_HOME_WAQFA
        binding.tabContainerBadges.isVisible = tabIndex == TAB_BADGES
        binding.scrollPlusStudio.scrollTo(0, 0)
    }

    companion object {
        const val TAB_STEALTH = 0
        const val TAB_APPEARANCE = 1
        const val TAB_HOME_WAQFA = 2
        const val TAB_BADGES = 3
    }
}
