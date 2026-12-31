package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdbPostPromotionVerifierTest {

    private lateinit var context: FakeProvisioningContext

    @Before
    fun setUp() {
        context = FakeProvisioningContext()
        ProvisioningFreezeRecoveryStore.resetForTesting()
        ProvisioningFreezeRecoveryStore.clearLedger(context)
    }

    @After
    fun tearDown() {
        BlackBoxRecorder.awaitPendingWritesBlocking()
        ProvisioningFreezeRecoveryStore.clearLedger(context)
        ProvisioningFreezeRecoveryStore.resetForTesting()
    }

    private fun shellOk(stdout: String = "", stderr: String = ""): ShellResult =
        ShellResult(stdout.toByteArray(), stderr.toByteArray(), 0)

    private fun shellFail(stdout: String = "", stderr: String = "", exitCode: Int = 1): ShellResult =
        ShellResult(stdout.toByteArray(), stderr.toByteArray(), exitCode)

    @Test
    fun postPromotionVerifier_whenDeviceOwnerConfirmed_repairsStateTriggersDnsGateAndDisablesWirelessAdbLast() = runBlocking {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.google.android.gms"))
        var gmsDisabled = true
        ProvisioningFreezeRecoveryStore.disabledStateCheckerOverride = { _, pkg ->
            pkg == "com.google.android.gms" && gmsDisabled
        }

        var pollCount = 0
        var secureSettingsGranted = false
        var usageStatsGranted = false
        var dnsProvisioned = false
        val timeline = mutableListOf<String>()

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = true,
            shellExecutor = { cmd ->
                timeline += "shell:$cmd"
                when (cmd) {
                    "settings --user 0 get secure user_setup_complete" -> {
                        val repaired = timeline.contains("shell:settings --user 0 put secure user_setup_complete 1")
                        shellOk(if (repaired) "1" else "0")
                    }
                    "settings --user 0 put secure user_setup_complete 1" -> shellOk("")
                    "pm enable --user 0 com.google.android.gms" -> {
                        gmsDisabled = false
                        shellOk("")
                    }
                    "pm list packages -d --user 0" -> shellOk(if (gmsDisabled) "package:com.google.android.gms" else "")
                    "rm -f /data/local/tmp/antiporn_freeze_0_*.lock" -> shellOk("")
                    "pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS" -> {
                        secureSettingsGranted = true
                        shellOk("")
                    }
                    "appops set com.drmohammed.antiporn ACCESS_RESTRICTED_SETTINGS allow" -> shellOk("")
                    "appops set com.drmohammed.antiporn GET_USAGE_STATS allow" -> {
                        usageStatsGranted = true
                        shellOk("")
                    }
                    "settings put global adb_wifi_enabled 0" -> shellOk("")
                    else -> error("Unexpected command: $cmd")
                }
            },
            isDeviceOwnerChecker = {
                pollCount++
                timeline += "do_poll:$pollCount"
                pollCount >= 2
            },
            canWriteSecureSettingsChecker = { secureSettingsGranted },
            hasUsageStatsChecker = { usageStatsGranted },
            privateDnsProvisioner = {
                dnsProvisioned = true
                timeline += "provision_dns"
            },
            applyEnforcement = {
                timeline += "apply_enforcement"
            },
            pollIntervalMs = 0L,
            sdkInt = 34,
            postDisableCheckDelayMs = 0L,
            localAdbWifiEnabledChecker = { false }
        )

        assertEquals(PromotionResult.Success, result)
        assertNull("Stranded frozen package ledger must be healed and cleared", ProvisioningFreezeRecoveryStore.getPendingLedger(context))
        assertTrue(secureSettingsGranted)
        assertTrue(usageStatsGranted)
        assertTrue("Private DNS gate must run on SDK >= 29", dnsProvisioned)

        val setupRepairIdx = timeline.indexOf("shell:settings --user 0 put secure user_setup_complete 1")
        val healEnableIdx = timeline.indexOf("shell:pm enable --user 0 com.google.android.gms")
        val grantSecureIdx = timeline.indexOf("shell:pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS")
        val grantRestrictedIdx = timeline.indexOf("shell:appops set com.drmohammed.antiporn ACCESS_RESTRICTED_SETTINGS allow")
        val grantUsageStatsIdx = timeline.indexOf("shell:appops set com.drmohammed.antiporn GET_USAGE_STATS allow")
        val dnsIdx = timeline.indexOf("provision_dns")
        val enforcementIdx = timeline.indexOf("apply_enforcement")
        val disableWifiAdbIdx = timeline.indexOf("shell:settings put global adb_wifi_enabled 0")

        assertTrue("ACCESS_RESTRICTED_SETTINGS retry must execute when usage stats is missing", grantRestrictedIdx >= 0)
        assertTrue("GET_USAGE_STATS retry must execute when permission is missing", grantUsageStatsIdx >= 0)
        assertTrue("ACCESS_RESTRICTED_SETTINGS must run before GET_USAGE_STATS", grantRestrictedIdx < grantUsageStatsIdx)
        assertTrue("DO confirmation polling must happen before repairs", timeline.indexOf("do_poll:2") < setupRepairIdx)
        assertTrue("user_setup_complete repair must run before freeze heal", setupRepairIdx < healEnableIdx)
        assertTrue("freeze heal must run before WRITE_SECURE_SETTINGS retry", healEnableIdx < grantSecureIdx)
        assertTrue("WRITE_SECURE_SETTINGS retry must run before ACCESS_RESTRICTED_SETTINGS retry", grantSecureIdx < grantRestrictedIdx)
        assertTrue("GET_USAGE_STATS retry must run before DNS check", grantUsageStatsIdx < dnsIdx)
        assertTrue("DNS check must run before enforcement", dnsIdx < enforcementIdx)
        assertTrue("enforcement must run before disabling Wireless ADB", enforcementIdx < disableWifiAdbIdx)
        assertEquals("Disabling adb_wifi_enabled must be the absolute final step", timeline.lastIndex, disableWifiAdbIdx)
    }

    @Test
    fun postPromotionVerifier_whenUsageStatsAlreadyGranted_skipsRestrictedSettingsAndUsageStatsRetry() = runBlocking {
        val executedCommands = mutableListOf<String>()
        var usageStatsChecks = 0

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = false,
            shellExecutor = { cmd ->
                executedCommands += cmd
                shellOk("")
            },
            isDeviceOwnerChecker = { true },
            canWriteSecureSettingsChecker = { true },
            hasUsageStatsChecker = {
                usageStatsChecks++
                true
            },
            privateDnsProvisioner = {},
            postDoHardeningRunner = {},
            applyEnforcement = {},
            pollIntervalMs = 0L,
            sdkInt = 34,
            postDisableCheckDelayMs = 0L,
            localAdbWifiEnabledChecker = { false }
        )

        assertEquals(PromotionResult.Success, result)
        assertEquals(1, usageStatsChecks)
        assertFalse(executedCommands.any { it.contains("ACCESS_RESTRICTED_SETTINGS") })
        assertFalse(executedCommands.any { it.contains("GET_USAGE_STATS") })
        assertEquals(listOf("settings put global adb_wifi_enabled 0"), executedCommands)
    }

    @Test
    fun postPromotionVerifier_whenUsageStatsMissingThenGranted_runsRestrictedSettingsThenUsageStatsAndReverifies() = runBlocking {
        val executedCommands = mutableListOf<String>()
        var usageStatsGranted = false
        var checkCalls = 0

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = false,
            shellExecutor = { cmd ->
                executedCommands += cmd
                when (cmd) {
                    "appops set com.drmohammed.antiporn ACCESS_RESTRICTED_SETTINGS allow" -> shellOk("")
                    "appops set com.drmohammed.antiporn GET_USAGE_STATS allow" -> {
                        usageStatsGranted = true
                        shellOk("")
                    }
                    "settings put global adb_wifi_enabled 0" -> shellOk("")
                    else -> error("Unexpected command: $cmd")
                }
            },
            isDeviceOwnerChecker = { true },
            canWriteSecureSettingsChecker = { true },
            hasUsageStatsChecker = {
                checkCalls++
                usageStatsGranted
            },
            privateDnsProvisioner = {},
            postDoHardeningRunner = {},
            applyEnforcement = {},
            pollIntervalMs = 0L,
            sdkInt = 34,
            postDisableCheckDelayMs = 0L,
            localAdbWifiEnabledChecker = { false }
        )

        assertEquals(PromotionResult.Success, result)
        assertTrue(usageStatsGranted)
        assertEquals(2, checkCalls)
        assertEquals(
            listOf(
                "appops set com.drmohammed.antiporn ACCESS_RESTRICTED_SETTINGS allow",
                "appops set com.drmohammed.antiporn GET_USAGE_STATS allow",
                "settings put global adb_wifi_enabled 0"
            ),
            executedCommands
        )
    }

    @Test
    fun postPromotionVerifier_whenStrandedPackagesRemainDisabled_keepsWirelessAdbOpenAndFails() = runBlocking {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.google.android.gms"))
        ProvisioningFreezeRecoveryStore.disabledStateCheckerOverride = { _, _ -> true }
        val executedCommands = mutableListOf<String>()

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = false,
            shellExecutor = { cmd ->
                executedCommands += cmd
                when (cmd) {
                    "pm enable --user 0 com.google.android.gms" -> shellFail("", "Failure", 1)
                    "pm list packages -d --user 0" -> shellOk("package:com.google.android.gms")
                    else -> shellOk("")
                }
            },
            isDeviceOwnerChecker = { true },
            canWriteSecureSettingsChecker = { true },
            hasUsageStatsChecker = { true },
            applyEnforcement = {},
            pollIntervalMs = 0L,
            sdkInt = 34
        )

        assertTrue(result is PromotionResult.Failure)
        assertEquals("heal_failed", (result as PromotionResult.Failure).message)
        assertFalse(
            "Wireless ADB must remain open when stranded packages still need recovery",
            executedCommands.contains("settings put global adb_wifi_enabled 0")
        )
    }

    @Test
    fun postPromotionVerifier_whenDeviceOwnerNeverConfirmed_failsWithoutDisablingWirelessAdb() = runBlocking {
        val executedCommands = mutableListOf<String>()
        var enforcementCalled = false

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = true,
            shellExecutor = { cmd ->
                executedCommands += cmd
                shellOk("")
            },
            isDeviceOwnerChecker = { false },
            applyEnforcement = { enforcementCalled = true },
            pollIntervalMs = 0L
        )

        assertTrue(result is PromotionResult.Failure)
        assertEquals("post_verify_failed", (result as PromotionResult.Failure).message)
        assertFalse("Enforcement must not run when DO verification fails", enforcementCalled)
        assertTrue("Wireless ADB must remain untouched when DO verification fails", executedCommands.isEmpty())
    }

    @Test
    fun postPromotionVerifier_whenMissingWssOrUsageStatsWithDoConfirmed_returnsPartialSuccessAndStillAppliesEnforcement() = runBlocking {
        val executedCommands = mutableListOf<String>()
        var enforcementCalled = false

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = false,
            shellExecutor = { cmd ->
                executedCommands += cmd
                shellOk("")
            },
            isDeviceOwnerChecker = { true },
            canWriteSecureSettingsChecker = { false },
            hasUsageStatsChecker = { false },
            privateDnsProvisioner = {},
            postDoHardeningRunner = {},
            applyEnforcement = { enforcementCalled = true },
            pollIntervalMs = 0L,
            sdkInt = 34,
            postDisableCheckDelayMs = 0L,
            localAdbWifiEnabledChecker = { true }
        )

        assertTrue("D11: Must return PartialSuccess, not Failure", result is PromotionResult.PartialSuccess)
        val partial = result as PromotionResult.PartialSuccess
        assertTrue(partial.missingWriteSecureSettings)
        assertTrue(partial.missingUsageStats)
        assertTrue("D11: Must accurately reflect live adb_wifi_enabled state", partial.adbWifiStillEnabled)
        assertTrue("D11: ProtectionEngine.applyAllSync must still run when WSS is missing", enforcementCalled)
        assertTrue(
            "GET_USAGE_STATS retry must have been attempted",
            executedCommands.any { it.contains("GET_USAGE_STATS") }
        )
        assertFalse(
            "Wireless ADB must remain open when capabilities are missing",
            executedCommands.contains("settings put global adb_wifi_enabled 0")
        )
    }

    @Test
    fun postPromotionVerifier_whenLocalAdbWifiStillEnabledAfterDisable_reportsPartialSuccessWithoutReadingShell() = runBlocking {
        val executedCommands = mutableListOf<String>()
        var localChecks = 0

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = false,
            shellExecutor = { cmd ->
                executedCommands += cmd
                if (cmd.contains("get global adb_wifi_enabled")) {
                    error("D11: Must NEVER read adb_wifi_enabled over the dead ADB shell")
                }
                shellOk("")
            },
            isDeviceOwnerChecker = { true },
            canWriteSecureSettingsChecker = { true },
            hasUsageStatsChecker = { true },
            privateDnsProvisioner = {},
            postDoHardeningRunner = {},
            applyEnforcement = {},
            pollIntervalMs = 0L,
            sdkInt = 34,
            postDisableCheckDelayMs = 0L,
            localAdbWifiEnabledChecker = {
                localChecks++
                true
            }
        )

        assertEquals(1, localChecks)
        assertTrue(result is PromotionResult.PartialSuccess)
        assertTrue((result as PromotionResult.PartialSuccess).adbWifiStillEnabled)
        assertEquals(listOf("settings put global adb_wifi_enabled 0"), executedCommands)
    }

    @Test
    fun postPromotionVerifier_runsPostDoHardeningBeforeDisablingWirelessAdb() = runBlocking {
        val timeline = mutableListOf<String>()
        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = false,
            shellExecutor = { cmd ->
                timeline += "shell:$cmd"
                shellOk("")
            },
            isDeviceOwnerChecker = {
                timeline += "do_confirmed"
                true
            },
            canWriteSecureSettingsChecker = { true },
            hasUsageStatsChecker = { true },
            privateDnsProvisioner = { timeline += "private_dns" },
            postDoHardeningRunner = { timeline += "post_do_hardening" },
            applyEnforcement = { timeline += "apply_enforcement" },
            pollIntervalMs = 0L,
            sdkInt = 34,
            postDisableCheckDelayMs = 0L,
            localAdbWifiEnabledChecker = { false }
        )

        assertEquals(PromotionResult.Success, result)
        val hardeningIdx = timeline.indexOf("post_do_hardening")
        val dnsIdx = timeline.indexOf("private_dns")
        val enforcementIdx = timeline.indexOf("apply_enforcement")
        val disableWifiIdx = timeline.indexOf("shell:settings put global adb_wifi_enabled 0")
        assertTrue(hardeningIdx > dnsIdx)
        assertTrue(hardeningIdx < enforcementIdx)
        assertTrue(enforcementIdx < disableWifiIdx)
    }

    @Test
    fun p42_isSafeReadOnlyShellCommand_allowsStrictReadOnlyAndRejectsMutationsAndMetacharacters() {
        assertTrue(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("settings --user 0 get secure user_setup_complete"))
        assertTrue(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("settings get global private_dns_mode"))
        assertTrue(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("pm list packages -d --user 0"))
        assertTrue(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("dumpsys deviceidle whitelist"))
        assertTrue(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("cmd netpolicy list restrict-background-whitelist"))
        assertTrue(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("getprop ro.build.version.sdk"))

        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("appops set com.drmohammed.antiporn GET_USAGE_STATS allow"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("pm enable --user 0 com.google.android.gms"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("settings --user 0 put secure user_setup_complete 1"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("settings put global adb_wifi_enabled 0"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("dumpsys deviceidle whitelist +com.drmohammed.antiporn"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("cmd netpolicy add restrict-background-whitelist 10123"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("rm -f /data/local/tmp/antiporn_freeze_0_*.lock"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("getprop ro.build.version.sdk; pm grant a b"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("settings get global x && settings put global y 1"))
        assertFalse(AdbPostPromotionVerifier.isSafeReadOnlyShellCommand("pm list packages | rm -f /tmp/a"))
    }

    @Test
    fun p42_resilientShell_retriesSafeReadOnlyOnce_neverReplaysMutatingOrReconnectsOnDisableAdb() = runBlocking {
        val session1Cmds = mutableListOf<String>()
        val session2Cmds = mutableListOf<String>()
        var reconnectCalls = 0

        val readOnlyResilient = AdbPostPromotionVerifier.createResilientShell(
            initialShell = { cmd ->
                session1Cmds += cmd
                throw java.io.IOException("connection dropped")
            },
            reconnectShellProvider = {
                reconnectCalls++
                { cmd ->
                    session2Cmds += cmd
                    shellOk("1")
                }
            }
        )
        val readResult = readOnlyResilient("settings --user 0 get secure user_setup_complete")
        assertEquals("1", readResult.stdoutText)
        assertEquals(1, reconnectCalls)
        assertEquals(listOf("settings --user 0 get secure user_setup_complete"), session1Cmds)
        assertEquals(listOf("settings --user 0 get secure user_setup_complete"), session2Cmds)

        val mutSession1 = mutableListOf<String>()
        val mutSession2 = mutableListOf<String>()
        var mutReconnects = 0
        val mutResilient = AdbPostPromotionVerifier.createResilientShell(
            initialShell = { cmd ->
                mutSession1 += cmd
                throw java.io.IOException("response lost after execution")
            },
            reconnectShellProvider = {
                mutReconnects++
                { cmd ->
                    mutSession2 += cmd
                    shellOk("reconnected")
                }
            }
        )
        var mutThrew = false
        try {
            mutResilient("pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS")
        } catch (_: java.io.IOException) {
            mutThrew = true
        }
        assertTrue("Mutating command must rethrow after reconnect instead of blindly replaying", mutThrew)
        assertEquals("Session must still reconnect for subsequent verification checks", 1, mutReconnects)
        assertEquals(1, mutSession1.size)
        assertTrue("Mutating command must NEVER be re-executed on the reconnected session", mutSession2.isEmpty())

        // Subsequent read-only command uses the already-reconnected session 2.
        assertEquals("reconnected", mutResilient("getprop ro.build.version.sdk").stdoutText)
        assertEquals(listOf("getprop ro.build.version.sdk"), mutSession2)

        // Turning off adb_wifi_enabled must NEVER trigger reconnect attempts.
        var disableReconnects = 0
        val disableResilient = AdbPostPromotionVerifier.createResilientShell(
            initialShell = { throw java.io.IOException("adb turned off") },
            reconnectShellProvider = {
                disableReconnects++
                { shellOk("") }
            }
        )
        var disableThrew = false
        try {
            disableResilient("settings put global adb_wifi_enabled 0")
        } catch (_: java.io.IOException) {
            disableThrew = true
        }
        assertTrue(disableThrew)
        assertEquals("Disabling adb_wifi_enabled must never invoke reconnectProvider", 0, disableReconnects)
    }

    @Test
    fun p42_postPromotionVerifier_whenMutatingGrantLosesResponseAfterDeviceEffect_verifiesLocallyWithoutReplay() = runBlocking {
        var secureSettingsGranted = false
        var usageStatsGranted = false
        val allExecuted = mutableListOf<String>()
        var reconnectCount = 0

        val resilientShell = AdbPostPromotionVerifier.createResilientShell(
            initialShell = { cmd ->
                allExecuted += "s1:$cmd"
                when (cmd) {
                    "pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS" -> {
                        // Command succeeded on device, then socket dropped before reply arrived.
                        secureSettingsGranted = true
                        throw java.io.IOException("EOF after pm grant")
                    }
                    else -> shellOk("")
                }
            },
            reconnectShellProvider = {
                reconnectCount++
                val idx = reconnectCount
                { cmd ->
                    allExecuted += "s${idx + 1}:$cmd"
                    when (cmd) {
                        "appops set com.drmohammed.antiporn GET_USAGE_STATS allow" -> {
                            // Command succeeded on device, then socket dropped before reply arrived.
                            usageStatsGranted = true
                            throw java.io.IOException("EOF after appops set")
                        }
                        else -> shellOk("")
                    }
                }
            }
        )

        val result = AdbPostPromotionVerifier.verifyAndFinalizeWithShell(
            context = context,
            userId = 0,
            didSetupBypass = false,
            shellExecutor = resilientShell,
            isDeviceOwnerChecker = { true },
            canWriteSecureSettingsChecker = { secureSettingsGranted },
            hasUsageStatsChecker = { usageStatsGranted },
            privateDnsProvisioner = {},
            postDoHardeningRunner = {},
            applyEnforcement = {},
            pollIntervalMs = 0L,
            sdkInt = 34,
            postDisableCheckDelayMs = 0L,
            localAdbWifiEnabledChecker = { false }
        )

        assertEquals(PromotionResult.Success, result)
        assertEquals(
            "pm grant must be executed strictly ONCE (never replayed after response loss)",
            1,
            allExecuted.count { it.endsWith("pm grant com.drmohammed.antiporn android.permission.WRITE_SECURE_SETTINGS") }
        )
        assertEquals(
            "appops GET_USAGE_STATS must be executed strictly ONCE (never replayed after response loss)",
            1,
            allExecuted.count { it.endsWith("appops set com.drmohammed.antiporn GET_USAGE_STATS allow") }
        )
        assertEquals(2, reconnectCount)
    }
}
