package com.drmohammed.antiporn.ui.main

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.router.NotificationActionRouter
import org.junit.Assert.assertEquals
import org.junit.Test

class MainNavigationMappingTest {

    @Test
    fun `positionToMenuId maps all 5 tab positions accurately`() {
        assertEquals(R.id.nav_home, MainViewModel.positionToMenuId(0))
        assertEquals(R.id.nav_assistant, MainViewModel.positionToMenuId(1))
        assertEquals(R.id.nav_self_control, MainViewModel.positionToMenuId(2))
        assertEquals(R.id.nav_accountability, MainViewModel.positionToMenuId(3))
        assertEquals(R.id.nav_settings, MainViewModel.positionToMenuId(4))
        // Out-of-bounds falls back safely to nav_home
        assertEquals(R.id.nav_home, MainViewModel.positionToMenuId(-1))
        assertEquals(R.id.nav_home, MainViewModel.positionToMenuId(5))
    }

    @Test
    fun `menuIdToPosition maps all 5 menu IDs accurately`() {
        assertEquals(0, MainViewModel.menuIdToPosition(R.id.nav_home))
        assertEquals(1, MainViewModel.menuIdToPosition(R.id.nav_assistant))
        assertEquals(2, MainViewModel.menuIdToPosition(R.id.nav_self_control))
        assertEquals(3, MainViewModel.menuIdToPosition(R.id.nav_accountability))
        assertEquals(4, MainViewModel.menuIdToPosition(R.id.nav_settings))
        // Unknown ID falls back safely to 0
        assertEquals(0, MainViewModel.menuIdToPosition(-999))
    }

    @Test
    fun `NotificationActionRouter tab constants match 5-tab order`() {
        assertEquals(0, NotificationActionRouter.TAB_HOME)
        assertEquals(1, NotificationActionRouter.TAB_ASSISTANT)
        assertEquals(2, NotificationActionRouter.TAB_SELF_CONTROL)
        assertEquals(3, NotificationActionRouter.TAB_ACCOUNTABILITY)
        assertEquals(4, NotificationActionRouter.TAB_SETTINGS)
    }

    @Test
    fun `MainViewModel selectTab accepts 0 through 4 and ignores out-of-range`() {
        val vm = MainViewModel()
        for (tab in 0..4) {
            vm.selectTab(tab)
            assertEquals(tab, vm.selectedTabPosition.value)
        }
        vm.selectTab(5)
        assertEquals(4, vm.selectedTabPosition.value)
        vm.selectTab(-1)
        assertEquals(4, vm.selectedTabPosition.value)
    }

    @Test
    fun `MainViewModel navigateTo helpers select expected tab positions`() {
        val vm = MainViewModel()

        vm.navigateToAssistant()
        assertEquals(1, vm.selectedTabPosition.value)

        vm.navigateToSelfControl()
        assertEquals(2, vm.selectedTabPosition.value)

        vm.navigateToAccountability()
        assertEquals(3, vm.selectedTabPosition.value)

        vm.navigateToSettings()
        assertEquals(4, vm.selectedTabPosition.value)

        vm.navigateToHome()
        assertEquals(0, vm.selectedTabPosition.value)
    }
}
