package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AtomicSetupBypassRunnerTest {

    private val validApk = "/data/app/~~abc==/com.drmohammed.antiporn-xyz==/base.apk"
    private val admin = "com.drmohammed.antiporn/.AdminReceiver"

    @After
    fun tearDown() {
        BlackBoxRecorder.awaitPendingWritesBlocking()
    }

    private fun shellOk(stdout: String = "", stderr: String = ""): ShellResult =
        ShellResult(stdout.toByteArray(), stderr.toByteArray(), 0)

    @Test
    fun isSafeApkPath_validatesStrictly() {
        assertTrue(AtomicSetupBypassRunner.isSafeApkPath(validApk))
        val invalid = listOf(
            null,
            "",
            "/data/app/../base.apk",
            "/data/app/'quote'/base.apk",
            "/data/app/\"dquote\"/base.apk",
            "/data/app/with space/base.apk",
            "/data/app/semi;id/base.apk",
            "/data/app/com.drmohammed.antiporn/base.dex"
        )
        for (path in invalid) {
            assertFalse("Expected unsafe path to be rejected: $path", AtomicSetupBypassRunner.isSafeApkPath(path))
        }
    }

    @Test
    fun buildAtomicBypassScript_enforcesTrapSafetySanitizationAndAbortBeforeDpm() {
        val script = AtomicSetupBypassRunner.buildAtomicBypassScript(0, admin, validApk)
        assertTrue(script.startsWith("trap '' HUP PIPE; "))
        assertTrue(script.contains("trap restore EXIT; trap 'restore; exit 130' INT; trap 'restore; exit 143' TERM;"))
        assertTrue(script.contains("trap - EXIT INT TERM;"))
        assertFalse("Script must never contain arithmetic expansion collision \$((", script.contains("\$(("))
        assertFalse("timeout must never receive CLASSPATH= as argv", script.contains("timeout 10 CLASSPATH="))
        assertTrue(script.contains("CLASSPATH='$validApk' timeout 10 app_process /system/bin "))
        assertTrue(script.contains("timeout 1 true >/dev/null 2>&1"))
        assertTrue(script.contains("timeout 15 dpm set-device-owner"))
        assertTrue(script.contains("orig_prov=\$(settings get global device_provisioned 2>/dev/null | tr -d '\\r\\n ');"))
        assertTrue(script.contains("elif [ \"\$orig_setup\" = \"0\" ] && [ \"\$orig_prov\" = \"1\" ]; then did_toggle=1; fi;"))
        assertFalse("restore trap must never bind HUP", Regex("""trap\s+["']?restore[^;]*HUP""").containsMatchIn(script))
        assertTrue(script.contains("settings --user 0 get secure user_setup_complete 2>/dev/null | tr -d '\\r\\n '"))
        assertTrue(script.contains("usb debugging (security settings)"))
        assertTrue(script.contains("permission monitoring"))

        val abortIdx = script.indexOf(AtomicSetupBypassRunner.ABORT_REFRESH_FAILED)
        val dpmIdx = script.indexOf("dpm set-device-owner")
        assertTrue("ABORT_REFRESH_FAILED branch must exist", abortIdx > 0)
        assertTrue("REFRESH_FAILED must call restore and exit before calling dpm", abortIdx < dpmIdx)
        val refreshGuardSegment = script.substring(script.indexOf("if [ \"\$refresh_ok\" != \"1\" ];"), dpmIdx)
        assertTrue(refreshGuardSegment.contains("restore;"))
        assertTrue(refreshGuardSegment.contains("exit 0;"))
    }

    @Test
    fun execute_noWriteSecureSettings_skipsWithoutTouchingShellOrSettings() = runBlocking {
        val ctx = FakeProvisioningContext()
        var shellCalls = 0
        var writerCalls = 0

        val outcome = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = { shellCalls++; shellOk("") },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { false },
            apkPathProvider = { validApk },
            userSetupWriter = { _, _ -> writerCalls++; true }
        )

        assertTrue(outcome is SetupBypassOutcome.FallbackToPackageFreeze)
        assertFalse((outcome as SetupBypassOutcome.FallbackToPackageFreeze).didSetupBypass)
        assertEquals(0, shellCalls)
        assertEquals(0, writerCalls)
    }

    @Test
    fun execute_putFailed_routesOemPermissionOrFallback() = runBlocking {
        val ctx = FakeProvisioningContext()
        val xiaomiOutcome = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = {
                shellOk("${AtomicSetupBypassRunner.ABORT_PUT_FAILED_PREFIX}SecurityException: denied\n${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}1")
            },
            adminComponent = admin,
            userId = 0,
            isXiaomi = true,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            recoveryRepair = { true }
        )
        assertTrue(xiaomiOutcome is SetupBypassOutcome.OemPermissionRequired)
        assertEquals(OemPermissionType.XIAOMI_SECURITY_SETTINGS, (xiaomiOutcome as SetupBypassOutcome.OemPermissionRequired).oemType)

        val genericOutcome = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = {
                shellOk("${AtomicSetupBypassRunner.ABORT_PUT_FAILED_PREFIX}SecurityException: denied\n${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}1")
            },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            recoveryRepair = { true }
        )
        assertTrue(genericOutcome is SetupBypassOutcome.FallbackToPackageFreeze)
        assertFalse((genericOutcome as SetupBypassOutcome.FallbackToPackageFreeze).didSetupBypass)
    }

    @Test
    fun execute_refreshFailedSuccessSecondaryUsersAccountsAndThrownShell() = runBlocking {
        val ctx = FakeProvisioningContext()

        val refreshFailed = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = { shellOk("${AtomicSetupBypassRunner.ABORT_REFRESH_FAILED}\n${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}1") },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            recoveryRepair = { true }
        )
        assertTrue(refreshFailed is SetupBypassOutcome.FallbackToPackageFreeze)
        assertTrue((refreshFailed as SetupBypassOutcome.FallbackToPackageFreeze).didSetupBypass)

        val success = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = {
                shellOk("${AdbShellValidation.DPM_BEGIN_MARKER}\nSuccess: Device owner set to package $admin\n${AdbShellValidation.DPM_END_MARKER}\n${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}1")
            },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            recoveryRepair = { true }
        )
        assertEquals(SetupBypassOutcome.Success, success)

        val secondaryErr = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = {
                shellOk("${AdbShellValidation.DPM_BEGIN_MARKER}\nIllegalStateException: already several users\n${AdbShellValidation.DPM_END_MARKER}\n${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}1")
            },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            recoveryRepair = { true }
        )
        assertTrue(secondaryErr is SetupBypassOutcome.SecondaryUsersError)

        val accountsBlocked = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = {
                shellOk("${AdbShellValidation.DPM_BEGIN_MARKER}\nIllegalStateException: already some accounts on the device\n${AdbShellValidation.DPM_END_MARKER}\n${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}1")
            },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            recoveryRepair = { true }
        )
        assertTrue(accountsBlocked is SetupBypassOutcome.AccountsBlockedFailure)

        val writtenValues = mutableListOf<Int>()
        val thrownOutcome = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = { throw IOException("ADB dropped") },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            userSetupWriter = { _, value -> writtenValues += value; true },
            recoveryRepair = { true }
        )
        assertTrue(thrownOutcome is SetupBypassOutcome.FallbackToPackageFreeze)
        assertTrue((thrownOutcome as SetupBypassOutcome.FallbackToPackageFreeze).didSetupBypass)
        assertEquals(listOf(1), writtenValues)
        assertTrue("Sentinel must remain set when shell throws so startup/boot re-verifies", SetupStateRecoveryGuard.isPending(ctx))
    }

    @Test
    fun execute_truncatedWithoutEndMarker_andMissingSetupAfter_runsAdbFallbackAndRefresh() = runBlocking {
        val ctx = FakeProvisioningContext()
        val calls = mutableListOf<String>()
        var recoveryCalled = false
        val outcome = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = { cmd ->
                calls += cmd
                if (cmd.startsWith("trap '' HUP PIPE;")) {
                    shellOk("${AdbShellValidation.DPM_BEGIN_MARKER}\nSuccess: Device owner set")
                } else {
                    shellOk("")
                }
            },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            userSetupWriter = { _, _ -> false },
            recoveryRepair = {
                recoveryCalled = true
                SetupStateRecoveryGuard.clearPending(it)
                true
            }
        )

        assertTrue(outcome is SetupBypassOutcome.FallbackToPackageFreeze)
        assertTrue(calls.any { it == "settings --user 0 put secure user_setup_complete 1" })
        val refreshRecoveryCmd = calls.firstOrNull { it.contains("SetupStateRefreshMain 0") && !it.startsWith("trap '' HUP PIPE;") }
        assertTrue("Expected finally recovery refresh command", refreshRecoveryCmd != null)
        assertTrue(refreshRecoveryCmd?.contains("timeout 1 true >/dev/null 2>&1") == true)
        assertTrue(refreshRecoveryCmd?.contains("CLASSPATH='$validApk' timeout 3 app_process /system/bin ") == true)
        assertFalse("finally recovery must not pass CLASSPATH= after timeout 3", refreshRecoveryCmd?.contains("timeout 3 CLASSPATH=") == true)
        assertTrue(recoveryCalled)
        assertFalse(SetupStateRecoveryGuard.isPending(ctx))
    }

    @Test
    fun execute_failedExplicitRepair_retainsSentinel() = runBlocking {
        val ctx = FakeProvisioningContext()
        var recoveryCalled = false
        val outcome = AtomicSetupBypassRunner.execute(
            context = ctx,
            shellExecutor = { cmd ->
                if (cmd.startsWith("trap '' HUP PIPE;")) {
                    shellOk("${AtomicSetupBypassRunner.ABORT_REFRESH_FAILED}\n${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}0")
                } else {
                    ShellResult(ByteArray(0), "failed".toByteArray(), 1)
                }
            },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk },
            userSetupWriter = { _, _ -> false },
            recoveryRepair = {
                recoveryCalled = true
                true
            }
        )

        assertTrue(outcome is SetupBypassOutcome.FallbackToPackageFreeze)
        assertFalse(recoveryCalled)
        assertTrue(SetupStateRecoveryGuard.isPending(ctx))
    }

    @Test
    fun execute_markPendingFails_skipsShellInvocation() = runBlocking {
        val failingPrefsContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences {
                throw SecurityException("Simulated prefs failure")
            }
        }
        var shellCalls = 0
        val outcome = AtomicSetupBypassRunner.execute(
            context = failingPrefsContext,
            shellExecutor = { shellCalls++; shellOk("") },
            adminComponent = admin,
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { validApk }
        )

        assertTrue(outcome is SetupBypassOutcome.FallbackToPackageFreeze)
        assertFalse((outcome as SetupBypassOutcome.FallbackToPackageFreeze).didSetupBypass)
        assertEquals(0, shellCalls)
    }
}
