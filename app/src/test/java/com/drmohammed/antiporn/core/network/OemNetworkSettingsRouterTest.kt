package com.drmohammed.antiporn.core.network

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.provider.Settings
import com.drmohammed.antiporn.core.network.OemNetworkSettingsRouter.ResolvedActivityInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OemNetworkSettingsRouterTest {

    private val fakeContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
    }

    @Before
    fun setUp() {
        OemNetworkSettingsRouter.resetForTesting()
    }

    @After
    fun tearDown() {
        OemNetworkSettingsRouter.resetForTesting()
    }

    @Test
    fun detectsXiaomiAndHyperOsManufacturers() {
        assertTrue(OemNetworkSettingsRouter.isXiaomiOrHyperOs("Xiaomi"))
        assertTrue(OemNetworkSettingsRouter.isXiaomiOrHyperOs("Redmi"))
        assertTrue(OemNetworkSettingsRouter.isXiaomiOrHyperOs("POCO"))
        assertFalse(OemNetworkSettingsRouter.isXiaomiOrHyperOs("Samsung"))
        assertFalse(OemNetworkSettingsRouter.isXiaomiOrHyperOs("Google"))
    }

    @Test
    fun skipsNonExportedMiuiFirewallAndFallsBackSafelyOnSecurityException() {
        OemNetworkSettingsRouter.manufacturerProvider = { "Xiaomi" }
        OemNetworkSettingsRouter.sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE }

        val launchedActions = mutableListOf<String>()
        OemNetworkSettingsRouter.targetResolver = { _, target ->
            val cls = target.componentClass.orEmpty()
            when {
                cls.contains("FirewallActivity") ->
                    ResolvedActivityInfo("com.miui.networkassistant", cls, exported = false)
                cls.contains("DataSaverSummaryActivity") ->
                    ResolvedActivityInfo("com.android.settings", cls, exported = true)
                target.action == Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS ->
                    ResolvedActivityInfo("com.android.settings", "BgData", exported = true)
                target.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS ->
                    ResolvedActivityInfo("com.android.settings", "AppDetails", exported = true)
                else -> null
            }
        }
        OemNetworkSettingsRouter.targetLauncher = { _, target ->
            val cls = target.componentClass.orEmpty()
            if (cls.contains("DataSaverSummaryActivity")) {
                throw SecurityException("Permission Denial")
            }
            if (target.action == Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS) {
                throw ActivityNotFoundException("Not found")
            }
            launchedActions += target.key()
        }

        val ok = OemNetworkSettingsRouter.openOemFirewallOrAppSettings(fakeContext)
        assertTrue(ok)
        assertEquals(listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS), launchedActions)
    }

    @Test
    fun nonXiaomiDoesNotAttemptMiuiFirewallActivity() {
        OemNetworkSettingsRouter.manufacturerProvider = { "Google" }
        OemNetworkSettingsRouter.sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE }

        val resolvedTargets = mutableListOf<String>()
        OemNetworkSettingsRouter.targetResolver = { _, target ->
            resolvedTargets += target.key()
            if (target.action == Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS) {
                ResolvedActivityInfo("com.android.settings", "BgData", exported = true)
            } else {
                null
            }
        }
        OemNetworkSettingsRouter.targetLauncher = { _, _ -> }

        assertTrue(OemNetworkSettingsRouter.openDataSaverOrAppSettings(fakeContext))
        assertEquals(
            listOf(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS),
            resolvedTargets
        )
    }

    @Test
    fun skipsSignaturePermissionGatedExportedTarget() {
        OemNetworkSettingsRouter.manufacturerProvider = { "Xiaomi" }
        OemNetworkSettingsRouter.sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE }

        val launchedTargets = mutableListOf<String>()
        OemNetworkSettingsRouter.targetResolver = { _, target ->
            val cls = target.componentClass.orEmpty()
            when {
                cls.contains("FirewallActivity") && target.componentPackage == "com.miui.securitycenter" ->
                    ResolvedActivityInfo(
                        packageName = "com.miui.securitycenter",
                        className = cls,
                        exported = true,
                        permission = "miui.permission.USE_INTERNAL_GENERAL_API"
                    )
                cls.contains("NetworkAssistantActivity") ->
                    ResolvedActivityInfo(
                        packageName = "com.miui.securitycenter",
                        className = cls,
                        exported = true,
                        permission = null
                    )
                else -> null
            }
        }
        OemNetworkSettingsRouter.targetLauncher = { _, target ->
            launchedTargets += "${target.componentPackage}/${target.componentClass}"
        }

        assertTrue(OemNetworkSettingsRouter.openOemFirewallOrAppSettings(fakeContext))
        assertEquals(
            listOf("com.miui.securitycenter/com.miui.networkassistant.ui.NetworkAssistantActivity"),
            launchedTargets
        )
    }

    @Test
    fun xiaomiDataSaverPrefersSummaryAndDataSaverBeforeBgRestrictions() {
        OemNetworkSettingsRouter.manufacturerProvider = { "Xiaomi" }
        OemNetworkSettingsRouter.sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE }

        val resolvedOrder = mutableListOf<String>()
        OemNetworkSettingsRouter.targetResolver = { _, target ->
            resolvedOrder += target.key()
            if (target.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                ResolvedActivityInfo("com.android.settings", "AppDetails", exported = true)
            } else {
                null
            }
        }
        OemNetworkSettingsRouter.targetLauncher = { _, _ -> }

        assertTrue(OemNetworkSettingsRouter.openDataSaverOrAppSettings(fakeContext))
        assertEquals(
            listOf(
                "com.android.settings.Settings\$DataSaverSummaryActivity",
                "android.settings.DATA_SAVER_SETTINGS",
                Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            ),
            resolvedOrder
        )
    }

    @Test
    fun xiaomiFirewallUsesSecurityCenterAndFallbacksBeforeAppDetails() {
        OemNetworkSettingsRouter.manufacturerProvider = { "Redmi" }
        OemNetworkSettingsRouter.sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE }

        val resolvedOrder = mutableListOf<String>()
        OemNetworkSettingsRouter.targetResolver = { _, target ->
            resolvedOrder += "${target.componentPackage.orEmpty()}:${target.key()}"
            if (target.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                ResolvedActivityInfo("com.android.settings", "AppDetails", exported = true)
            } else {
                null
            }
        }
        OemNetworkSettingsRouter.targetLauncher = { _, _ -> }

        assertTrue(OemNetworkSettingsRouter.openOemFirewallOrAppSettings(fakeContext))
        assertEquals(
            listOf(
                "com.miui.securitycenter:com.miui.networkassistant.ui.activity.FirewallActivity",
                "com.miui.securitycenter:com.miui.networkassistant.ui.NetworkAssistantActivity",
                "com.miui.networkassistant:com.miui.networkassistant.ui.activity.FirewallActivity",
                ":miui.intent.action.NETWORKASSISTANT_FIREWALL",
                "com.android.settings:com.android.settings.Settings\$DataSaverSummaryActivity",
                ":${Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS}",
                ":android.settings.DATA_SAVER_SETTINGS",
                ":${Settings.ACTION_APPLICATION_DETAILS_SETTINGS}"
            ),
            resolvedOrder
        )
    }
}
