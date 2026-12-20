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
            isRealmeOrOppo = false,
            sdkInt = 34,
            isTeardownInProgress = { false },
            isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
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
            isRealmeOrOppo = false,
            sdkInt = 34,
            isTeardownInProgress = { false },
            isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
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
            isRealmeOrOppo = true,
            sdkInt = 34,
            isTeardownInProgress = { false },
            isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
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
            isRealmeOrOppo = false,
            sdkInt = 34,
            isTeardownInProgress = { false },
            isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
        )

        assertTrue(result is PromotionResult.Failure)
    }

    @Test
    fun postProcessor_skipsCancelStaleWhenManualRequired_andDoesNotSilentlyDisableDevOptions() {
        val steps = mutableListOf<String>()

        SilentUpgradePostProcessor.deps = SilentUpgradePostProcessorDeps(
            ledgerReader = { LedgerReadResult.Empty },
            disableWirelessAdb = {
                steps.add("disableWirelessAdb")
                true
            },
            isDebuggingOrDevOptionsEnabled = {
                steps.add("checkDevOpts")
                true
            },
            ensureActivatedOrRequireManual = { _, allowDirect ->
                steps.add("gate:$allowDirect")
                AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
            },
            reconcileForceUncloak = { steps.add("reconcileForceUncloak") },
            notifyCapabilitiesChanged = { steps.add("notifyCapabilitiesChanged") },
            cancelStaleNotifications = { steps.add("cancelStaleNotifications") },
            recordSuccess = { _, allowDirect, result ->
                steps.add("record:${allowDirect}:${result.activationOutcome.name}:${result.shouldPromptDisableDevOptions}")
            }
        )

        val result = SilentUpgradePostProcessor.applyPostUpgradeActions(context, allowDirectEnable = false)

        assertEquals(
            listOf(
                "disableWirelessAdb",
                "checkDevOpts",
                "gate:false",
                "reconcileForceUncloak",
                "notifyCapabilitiesChanged",
                "record:false:REQUIRES_MANUAL_ACTIVATION:true"
            ),
            steps
        )
        assertTrue(result.wirelessAdbDisabled)
        assertFalse(result.freezeLedgerPending)
        assertTrue(result.shouldPromptDisableDevOptions)
        assertEquals(AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION, result.activationOutcome)
    }

    @Test
    fun postProcessor_skipsReconcile_andCancelsStale_whenDirectEnableTrue() {
        val steps = mutableListOf<String>()

        SilentUpgradePostProcessor.deps = SilentUpgradePostProcessorDeps(
            ledgerReader = { LedgerReadResult.Empty },
            disableWirelessAdb = {
                steps.add("disableWirelessAdb")
                true
            },
            isDebuggingOrDevOptionsEnabled = { false },
            ensureActivatedOrRequireManual = { _, allowDirect ->
                steps.add("gate:$allowDirect")
                AccessibilityActivationOutcome.ENABLED_SILENTLY
            },
            reconcileForceUncloak = { steps.add("reconcileForceUncloak") },
            notifyCapabilitiesChanged = { steps.add("notifyCapabilitiesChanged") },
            cancelStaleNotifications = { steps.add("cancelStaleNotifications") },
            recordSuccess = { _, allowDirect, _ -> steps.add("recordSuccess:$allowDirect") }
        )

        val result = SilentUpgradePostProcessor.applyPostUpgradeActions(context, allowDirectEnable = true)

        assertEquals(
            listOf(
                "disableWirelessAdb",
                "gate:true",
                "notifyCapabilitiesChanged",
                "cancelStaleNotifications",
                "recordSuccess:true"
            ),
            steps
        )
        assertTrue(result.wirelessAdbDisabled)
        assertFalse(result.shouldPromptDisableDevOptions)
    }

    @Test
    fun postProcessor_keepsDebuggingOpenWhenFreezeLedgerIsPendingOrCorrupt() {
        var disableWifiCalled = false
        var checkDevOptsCalled = false
        SilentUpgradePostProcessor.deps = SilentUpgradePostProcessorDeps(
            ledgerReader = { LedgerReadResult.Loaded(FreezeRecoveryLedger(0, listOf("com.example.app"), 1L)) },
            disableWirelessAdb = {
                disableWifiCalled = true
                true
            },
            isDebuggingOrDevOptionsEnabled = {
                checkDevOptsCalled = true
                true
            },
            ensureActivatedOrRequireManual = { _, _ -> AccessibilityActivationOutcome.ENABLED_SILENTLY },
            notifyCapabilitiesChanged = {},
            cancelStaleNotifications = {},
            recordSuccess = { _, _, _ -> }
        )

        val pendingResult = SilentUpgradePostProcessor.applyPostUpgradeActions(context, allowDirectEnable = false)
        assertTrue(pendingResult.freezeLedgerPending)
        assertFalse(pendingResult.wirelessAdbDisabled)
        assertFalse(pendingResult.shouldPromptDisableDevOptions)
        assertFalse(disableWifiCalled)
        assertFalse(checkDevOptsCalled)

        SilentUpgradePostProcessor.deps = SilentUpgradePostProcessor.deps.copy(
            ledgerReader = { LedgerReadResult.Corrupt(IllegalStateException("corrupt")) }
        )
        val corruptResult = SilentUpgradePostProcessor.applyPostUpgradeActions(context, allowDirectEnable = false)
        assertTrue(corruptResult.freezeLedgerPending)
        assertFalse(disableWifiCalled)
    }

    @Test
    fun executeSilentPermissionUpgrade_skipsRestrictedSettingsOnApi30To32() = runBlocking {
        val commands = mutableListOf<String>()
        var wssGranted = false

        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = { cmd ->
                commands.add(cmd)
                if (cmd.startsWith("pm grant ")) wssGranted = true
                shellOk()
            },
            canWriteSecureSettingsChecker = { wssGranted },
            usageStatsGrantedChecker = { true },
            isXiaomi = false,
            isRealmeOrOppo = false,
            sdkInt = 32,
            isTeardownInProgress = { false },
            isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
        )

        assertEquals(PromotionResult.Success, result)
        assertEquals(
            listOf(
                "pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS",
                "appops set com.drmohammed.antiporn GET_USAGE_STATS allow"
            ),
            commands
        )
    }

    @Test
    fun executeSilentPermissionUpgrade_succeedsWhenGrantAppliedBeforeSocketException() = runBlocking {
        var wssCheckCount = 0
        val commands = mutableListOf<String>()

        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = { cmd ->
                commands.add(cmd)
                if (cmd.startsWith("pm grant ")) {
                    throw java.io.IOException("socket closed after applying grant")
                }
                shellOk()
            },
            canWriteSecureSettingsChecker = {
                wssCheckCount++
                wssCheckCount >= 2 // false in precondition, true after exception
            },
            usageStatsGrantedChecker = { true },
            isXiaomi = false,
            isRealmeOrOppo = false,
            sdkInt = 34,
            isTeardownInProgress = { false },
            isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
        )

        assertEquals(PromotionResult.Success, result)
        assertTrue(commands.any { it.contains("ACCESS_RESTRICTED_SETTINGS") })
    }

    @Test
    fun executeSilentPermissionUpgrade_returnsOemPermissionRequired_whenShellThrowsSecurityExceptionOnXiaomi() = runBlocking {
        val result = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context,
            shellExecutor = { throw SecurityException("Permission denial: grantRuntimePermission") },
            canWriteSecureSettingsChecker = { false },
            isXiaomi = true,
            isRealmeOrOppo = false,
            sdkInt = 34,
            isTeardownInProgress = { false },
            isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
        )

        assertTrue(result is PromotionResult.OemPermissionRequired)
        assertEquals(
            OemPermissionType.XIAOMI_SECURITY_SETTINGS,
            (result as PromotionResult.OemPermissionRequired).oemType
        )
    }

    @Test
    fun executeSilentPermissionUpgrade_rechecksPreconditionsBeforePmGrant() = runBlocking {
        var shellInvoked = false
        val shell: suspend (String) -> ShellResult = { shellInvoked = true; shellOk() }

        // 1. API < 30 -> abort
        val api29 = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context, shellExecutor = shell, canWriteSecureSettingsChecker = { false },
            sdkInt = 29, isTeardownInProgress = { false }, isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
        )
        assertTrue(api29 is PromotionResult.Failure)

        // 2. Teardown active -> abort
        val teardown = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context, shellExecutor = shell, canWriteSecureSettingsChecker = { false },
            sdkInt = 34, isTeardownInProgress = { true }, isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
        )
        assertTrue(teardown is PromotionResult.Failure)

        // 3. Not Device Owner -> abort
        val notDo = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context, shellExecutor = shell, canWriteSecureSettingsChecker = { false },
            sdkInt = 34, isTeardownInProgress = { false }, isDeviceOwnerChecker = { false },
            ledgerReader = { LedgerReadResult.Empty }
        )
        assertTrue(notDo is PromotionResult.Failure)

        // 4. Pending ledger -> abort
        val pendingLedger = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context, shellExecutor = shell, canWriteSecureSettingsChecker = { false },
            sdkInt = 34, isTeardownInProgress = { false }, isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Loaded(FreezeRecoveryLedger(0, listOf("com.whatsapp"), 1L)) }
        )
        assertTrue(pendingLedger is PromotionResult.Failure)

        // 5. Corrupt ledger -> abort (fail closed)
        val corruptLedger = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context, shellExecutor = shell, canWriteSecureSettingsChecker = { false },
            sdkInt = 34, isTeardownInProgress = { false }, isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Corrupt(IllegalStateException("bad json")) }
        )
        assertTrue(corruptLedger is PromotionResult.Failure)

        // 6. WRITE_SECURE_SETTINGS already granted -> return Success WITHOUT running pm grant
        val alreadyGranted = AdbSilentUpgradeExecutor.executeSilentPermissionUpgradeWithShell(
            context = context, shellExecutor = shell, canWriteSecureSettingsChecker = { true },
            sdkInt = 34, isTeardownInProgress = { false }, isDeviceOwnerChecker = { true },
            ledgerReader = { LedgerReadResult.Empty }
        )
        assertEquals(PromotionResult.Success, alreadyGranted)
        assertFalse("pm grant must never run when any W01 guard triggers", shellInvoked)
    }

    @Test
    fun outcomeDispatcher_consumesBackgroundSilentPostResultExactlyOnce() {
        val recorded = SilentUpgradePostResult(
            activationOutcome = AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION,
            wirelessAdbDisabled = true,
            freezeLedgerPending = false,
            shouldPromptDisableDevOptions = true
        )
        com.drmohammed.antiporn.provisioning.service.AdbPairingOutcomeDispatcher
            .recordCompletedSilentPostResult(recorded)

        val first = com.drmohammed.antiporn.provisioning.service.AdbPairingOutcomeDispatcher
            .consumeCompletedSilentPostResult()
        val second = com.drmohammed.antiporn.provisioning.service.AdbPairingOutcomeDispatcher
            .consumeCompletedSilentPostResult()

        assertEquals(recorded, first)
        assertEquals(null, second)
    }
}
