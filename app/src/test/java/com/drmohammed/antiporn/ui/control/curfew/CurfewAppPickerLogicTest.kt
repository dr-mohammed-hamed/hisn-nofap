package com.drmohammed.antiporn.ui.control.curfew

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurfewAppPickerLogicTest {

    // =========================================================================
    // 1. CurfewPickerDataHelper.partitionVisibleAndHidden
    // =========================================================================

    @Test
    fun `partitionVisibleAndHidden excludes uninstalled apps from visible items while preserving hidden whitelist and vpnBypass`() {
        val installedApps = listOf(
            InstalledAppDto("com.seen.app", "Seen App"),
            InstalledAppDto("com.other.app", "Other App")
        )
        val initialWhitelist = setOf("com.seen.app", "com.uninstalled.runonly", "com.uninstalled.runandnet")
        val initialVpnBypass = setOf("com.seen.app", "com.uninstalled.runandnet", "com.uninstalled.vpnonly")

        val result = CurfewPickerDataHelper.partitionVisibleAndHidden(
            installedApps = installedApps,
            initialWhitelist = initialWhitelist,
            initialVpnBypass = initialVpnBypass,
            isBlockMode = false,
            isRestricted = { false }
        )

        val visibleByPkg = result.visibleItems.associateBy { it.packageName }
        assertEquals(2, visibleByPkg.size)
        assertFalse(visibleByPkg.containsKey("com.uninstalled.runonly"))
        assertFalse(visibleByPkg.containsKey("com.uninstalled.runandnet"))
        assertFalse(visibleByPkg.containsKey("com.uninstalled.vpnonly"))

        assertTrue(visibleByPkg.getValue("com.seen.app").isRunAllowed)
        assertTrue(visibleByPkg.getValue("com.seen.app").isNetAllowed)
        assertFalse(visibleByPkg.getValue("com.other.app").isRunAllowed)
        assertFalse(visibleByPkg.getValue("com.other.app").isNetAllowed)

        assertEquals(
            setOf("com.uninstalled.runonly", "com.uninstalled.runandnet"),
            result.hiddenRunPackages
        )
        assertEquals(
            setOf("com.uninstalled.runandnet"),
            result.hiddenNetPackages
        )
    }

    @Test
    fun `partitionVisibleAndHidden drops restricted packages from both visible and hidden sets`() {
        val restricted = setOf("com.android.vending", "com.blacklisted.app", "com.restricted.installed")
        val installedApps = listOf(
            InstalledAppDto("com.restricted.installed", "Restricted Installed"),
            InstalledAppDto("com.allowed.installed", "Allowed Installed")
        )

        val result = CurfewPickerDataHelper.partitionVisibleAndHidden(
            installedApps = installedApps,
            initialWhitelist = setOf("com.android.vending", "com.blacklisted.app", "com.allowed.orphan"),
            initialVpnBypass = setOf("com.blacklisted.app", "com.allowed.orphan"),
            isBlockMode = false,
            isRestricted = { restricted.contains(it) }
        )

        assertEquals(listOf("com.allowed.installed"), result.visibleItems.map { it.packageName })
        assertEquals(setOf("com.allowed.orphan"), result.hiddenRunPackages)
        assertEquals(setOf("com.allowed.orphan"), result.hiddenNetPackages)
    }

    @Test
    fun `partitionVisibleAndHidden clears net flags and hiddenNetPackages in block mode`() {
        val installedApps = listOf(InstalledAppDto("com.seen.app", "Seen App"))

        val result = CurfewPickerDataHelper.partitionVisibleAndHidden(
            installedApps = installedApps,
            initialWhitelist = setOf("com.seen.app", "com.uninstalled.blocked"),
            initialVpnBypass = setOf("com.seen.app", "com.uninstalled.blocked"),
            isBlockMode = true,
            isRestricted = { false }
        )

        assertTrue(result.visibleItems.single().isRunAllowed)
        assertFalse(result.visibleItems.single().isNetAllowed)
        assertEquals(setOf("com.uninstalled.blocked"), result.hiddenRunPackages)
        assertEquals(emptySet<String>(), result.hiddenNetPackages)
    }

    // =========================================================================
    // 2. RemoteAppManagerUiState.isSaveEnabled
    // =========================================================================

    @Test
    fun `RemoteAppManagerUiState isSaveEnabled is false when remote policy load failed even with unsaved changes`() {
        val failedRemoteState = RemoteAppManagerUiState(
            isLocalMode = false,
            isLoading = false,
            isPolicyLoadFailed = true,
            isSaving = false,
            isRepairing = false,
            initialBlacklist = emptySet(),
            customBlacklist = setOf("com.example.blocked")
        )

        assertTrue(failedRemoteState.hasUnsavedChanges)
        assertFalse(failedRemoteState.isSaveEnabled)
    }

    @Test
    fun `RemoteAppManagerUiState isSaveEnabled is true when remote policy loaded and changes are unsaved`() {
        val readyRemoteState = RemoteAppManagerUiState(
            isLocalMode = false,
            isLoading = false,
            isPolicyLoadFailed = false,
            isSaving = false,
            isRepairing = false,
            initialCurfewWhitelist = emptySet(),
            customCurfewWhitelist = setOf("com.whatsapp")
        )

        assertTrue(readyRemoteState.hasUnsavedChanges)
        assertTrue(readyRemoteState.isSaveEnabled)

        assertFalse(readyRemoteState.copy(isLoading = true).isSaveEnabled)
        assertFalse(readyRemoteState.copy(isSaving = true).isSaveEnabled)
        assertFalse(readyRemoteState.copy(isRepairing = true).isSaveEnabled)
        assertFalse(readyRemoteState.copy(customCurfewWhitelist = emptySet()).isSaveEnabled)
    }

    // =========================================================================
    // 3. CurfewAppPickerBottomSheet.resolvePickerHeaderStrings
    // =========================================================================

    @Test
    fun `resolvePickerHeaderStrings returns fortress strings when context is CONTEXT_FORTRESS`() {
        val allowWithNet = CurfewAppPickerBottomSheet.resolvePickerHeaderStrings(
            pickerContext = CurfewAppPickerBottomSheet.CONTEXT_FORTRESS,
            isBlockMode = false,
            allowNetSelection = true
        )
        assertEquals(R.string.fortress_picker_title_allowlist, allowWithNet.titleRes)
        assertEquals(R.string.fortress_picker_desc_allowlist, allowWithNet.descRes)

        val allowRunOnly = CurfewAppPickerBottomSheet.resolvePickerHeaderStrings(
            pickerContext = CurfewAppPickerBottomSheet.CONTEXT_FORTRESS,
            isBlockMode = false,
            allowNetSelection = false
        )
        assertEquals(R.string.fortress_picker_title_allowlist, allowRunOnly.titleRes)
        assertEquals(R.string.fortress_picker_desc_run_only, allowRunOnly.descRes)

        val block = CurfewAppPickerBottomSheet.resolvePickerHeaderStrings(
            pickerContext = CurfewAppPickerBottomSheet.CONTEXT_FORTRESS,
            isBlockMode = true,
            allowNetSelection = true
        )
        assertEquals(R.string.fortress_picker_title_blocklist, block.titleRes)
        assertEquals(R.string.fortress_picker_desc_blocklist, block.descRes)
    }

    @Test
    fun `resolvePickerHeaderStrings preserves curfew strings for CONTEXT_CURFEW and null`() {
        for (ctx in listOf(CurfewAppPickerBottomSheet.CONTEXT_CURFEW, null)) {
            val allowWithNet = CurfewAppPickerBottomSheet.resolvePickerHeaderStrings(
                pickerContext = ctx,
                isBlockMode = false,
                allowNetSelection = true
            )
            assertEquals(R.string.curfew_picker_title, allowWithNet.titleRes)
            assertEquals(R.string.curfew_picker_desc, allowWithNet.descRes)

            val allowRunOnly = CurfewAppPickerBottomSheet.resolvePickerHeaderStrings(
                pickerContext = ctx,
                isBlockMode = false,
                allowNetSelection = false
            )
            assertEquals(R.string.curfew_picker_title, allowRunOnly.titleRes)
            assertEquals(R.string.curfew_picker_desc_run_only, allowRunOnly.descRes)

            val block = CurfewAppPickerBottomSheet.resolvePickerHeaderStrings(
                pickerContext = ctx,
                isBlockMode = true,
                allowNetSelection = false
            )
            assertEquals(R.string.curfew_picker_title_blocklist, block.titleRes)
            assertEquals(R.string.curfew_picker_desc_blocklist, block.descRes)
        }
    }
}
