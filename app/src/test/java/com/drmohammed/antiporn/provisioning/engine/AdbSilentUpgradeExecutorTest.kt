package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdbSilentUpgradeExecutorTest {

    private lateinit var context: FakeProvisioningContext

    @Before
    fun setUp() {
        context = FakeProvisioningContext()
        SilentUpgradePostProcessor.resetForTesting()
    }

    @After
    fun tearDown() {
        BlackBoxRecorder.awaitPendingWritesBlocking()
        SilentUpgradePostProcessor.resetForTesting()
    }

    private fun shellOk(stdout: String = "", stderr: String = ""): ShellResult =
        ShellResult(stdout.toByteArray(), stderr.toByteArray(), 0)

    private fun shellFail(stdout: String = "", stderr: String = "", exitCode: Int = 1): ShellResult =
        ShellResult(stdout.toByteArray(), stderr.toByteArray(), exitCode)

    @Test
    fun executeSilentPermissionUpgrade_grantsOnlyPermissionsAndNeverRunsDestructiveCommands() = runBlocking {
        val commands = mutableListOf<String>()
        var wssGranted = false

        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = { cmd ->
                commands.add(cmd)
                if (cmd.startsWith("pm grant ")) {
                    wssGranted = true
                }
                shellOk()
            },
            canWriteSecureSettingsChecker = { wssGranted },
            isXiaomi = false,
            isRealmeOrOppo = false
        )

        assertEquals(PromotionResult.Success, result)
        assertEquals(
            listOf(
                "pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS",
                "appops set com.drmohammed.antiporn ACCESS_RESTRICTED_SETTINGS allow",
                "appops set com.drmohammed.antiporn GET_USAGE_STATS allow"
            ),
            commands
        )
        assertFalse(commands.any { it.contains("dpm") || it.contains("account") || it.contains("user") || it.contains("disable") })
    }

    @Test
    fun executeSilentPermissionUpgrade_returnsOemPermissionRequired_onXiaomiPermissionDenial() = runBlocking {
        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = {
                shellFail(stderr = "java.lang.SecurityException: grantRuntimePermission: Neither user 2000 nor current process has android.permission.GRANT_RUNTIME_PERMISSIONS.")
            },
            canWriteSecureSettingsChecker = { false },
            isXiaomi = true,
            isRealmeOrOppo = false
        )

        assertTrue(result is PromotionResult.OemPermissionRequired)
        val oem = result as PromotionResult.OemPermissionRequired
        assertEquals(OemPermissionType.XIAOMI_SECURITY_SETTINGS, oem.oemType)
    }

    @Test
    fun executeSilentPermissionUpgrade_returnsOemPermissionRequired_onRealmePermissionMonitoringDenial() = runBlocking {
        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = {
                shellFail(stderr = "Permission Denial: permission monitoring is active")
            },
            canWriteSecureSettingsChecker = { false },
            isXiaomi = false,
            isRealmeOrOppo = true
        )

        assertTrue(result is PromotionResult.OemPermissionRequired)
        val oem = result as PromotionResult.OemPermissionRequired
        assertEquals(OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, oem.oemType)
    }

    @Test
    fun executeSilentPermissionUpgrade_returnsFailure_whenWssNotGrantedOnGenericOem() = runBlocking {
        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = { shellFail(stderr = "Unknown failure") },
            canWriteSecureSettingsChecker = { false },
            isXiaomi = false,
            isRealmeOrOppo = false
        )

        assertTrue(result is PromotionResult.Failure)
    }

    @Test
    fun postProcessor_runsAllPostUpgradeActionsInOrder_andReconcilesWhenDirectEnableFalseAndManualRequired() {
        val steps = mutableListOf<String>()

        SilentUpgradePostProcessor.deps = SilentUpgradePostProcessorDeps(
            disableWirelessAdb = { steps.add("disableWirelessAdb") },
            disableDeveloperOptions = {
                steps.add("disableDeveloperOptions")
                DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY
            },
            ensureActivatedOrRequireManual = { _, allowDirect ->
                steps.add("gate:$allowDirect")
                AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
            },
            reconcileForceUncloak = { steps.add("reconcileForceUncloak") },
            notifyCapabilitiesChanged = { steps.add("notifyCapabilitiesChanged") },
            cancelStaleNotifications = { steps.add("cancelStaleNotifications") },
            recordSuccess = { _, allowDirect -> steps.add("recordSuccess:$allowDirect") }
        )

        SilentUpgradePostProcessor.applyPostUpgradeActions(context, allowDirectEnable = false)

        assertEquals(
            listOf(
                "disableWirelessAdb",
                "disableDeveloperOptions",
                "gate:false",
                "reconcileForceUncloak",
                "notifyCapabilitiesChanged",
                "cancelStaleNotifications",
                "recordSuccess:false"
            ),
            steps
        )
    }

    @Test
    fun postProcessor_skipsReconcile_whenDirectEnableTrue() {
        val steps = mutableListOf<String>()

        SilentUpgradePostProcessor.deps = SilentUpgradePostProcessorDeps(
            disableWirelessAdb = { steps.add("disableWirelessAdb") },
            disableDeveloperOptions = {
                steps.add("disableDeveloperOptions")
                DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY
            },
            ensureActivatedOrRequireManual = { _, allowDirect ->
                steps.add("gate:$allowDirect")
                AccessibilityActivationOutcome.ENABLED_SILENTLY
            },
            reconcileForceUncloak = { steps.add("reconcileForceUncloak") },
            notifyCapabilitiesChanged = { steps.add("notifyCapabilitiesChanged") },
            cancelStaleNotifications = { steps.add("cancelStaleNotifications") },
            recordSuccess = { _, allowDirect -> steps.add("recordSuccess:$allowDirect") }
        )

        SilentUpgradePostProcessor.applyPostUpgradeActions(context, allowDirectEnable = true)

        assertEquals(
            listOf(
                "disableWirelessAdb",
                "disableDeveloperOptions",
                "gate:true",
                "notifyCapabilitiesChanged",
                "cancelStaleNotifications",
                "recordSuccess:true"
            ),
            steps
        )
    }

    @Test
    fun executeSilentPermissionUpgrade_returnsOemPermissionRequired_whenShellThrowsSecurityExceptionOnXiaomi() = runBlocking {
        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = { throw SecurityException("Permission denial: grantRuntimePermission") },
            canWriteSecureSettingsChecker = { false },
            isXiaomi = true,
            isRealmeOrOppo = false
        )

        assertTrue(result is PromotionResult.OemPermissionRequired)
        assertEquals(
            OemPermissionType.XIAOMI_SECURITY_SETTINGS,
            (result as PromotionResult.OemPermissionRequired).oemType
        )
    }
}
