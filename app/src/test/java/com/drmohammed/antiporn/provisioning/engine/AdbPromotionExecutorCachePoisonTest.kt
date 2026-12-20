package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdbPromotionExecutorCachePoisonTest {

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

    @Test
    fun isGenericCantSetDeviceOwnerError_matchesGenericRuntimeExceptionOnly() {
        assertTrue(
            AdbPromotionExecutor.isGenericCantSetDeviceOwnerError(
                "java.lang.RuntimeException: Can't set package ComponentInfo{com.drmohammed.antiporn/.AdminReceiver} as device owner."
            )
        )
        assertTrue(
            AdbPromotionExecutor.isGenericCantSetDeviceOwnerError(
                "java.lang.RuntimeException: Cannot set package ComponentInfo{com.drmohammed.antiporn/.AdminReceiver} as device owner."
            )
        )
        assertTrue(
            AdbPromotionExecutor.isGenericCantSetDeviceOwnerError(
                "java.lang.RuntimeException: Can\u2019t set package ComponentInfo{com.drmohammed.antiporn/.AdminReceiver} as device owner."
            )
        )
        assertFalse(
            AdbPromotionExecutor.isGenericCantSetDeviceOwnerError(
                "java.lang.IllegalStateException: Not allowed to set the device owner because there are already some accounts on the device."
            )
        )
    }

    @Test
    fun probeDpmAccountCachePoisoned_matchingLogcat_returnsHardStopWithoutFreezeFallback() = runBlocking {
        val logcatOutput = """
            1734685205.123  1000  2000 E DevicePolicyManager: Non test-only owner can't be installed with existing accounts
        """.trimIndent()
        var freezeInvoked = false
        var queriedLogcat = false

        val shellExecutor: suspend (String) -> ShellResult = { cmd ->
            when {
                cmd == "date +%s" -> shellOk("1734685200\n")
                cmd.startsWith("logcat -d -t 50 -v epoch -s DevicePolicyManager:*") -> {
                    queriedLogcat = true
                    shellOk(logcatOutput)
                }
                cmd.startsWith("dumpsys user") -> shellOk("")
                cmd.contains(AdbShellValidation.DPM_BEGIN_MARKER) -> {
                    shellOk(
                        buildString {
                            appendLine("HISN_SETUP_REFRESH=HISN_SETUP_REFRESH_OK")
                            appendLine(AdbShellValidation.DPM_BEGIN_MARKER)
                            appendLine("java.lang.RuntimeException: Can't set package com.drmohammed.antiporn/.AdminReceiver as device owner.")
                            appendLine(AdbShellValidation.DPM_END_MARKER)
                            appendLine("${AtomicSetupBypassRunner.SETUP_AFTER_PREFIX}1")
                        }
                    )
                }
                else -> shellOk("")
            }
        }

        val outcome = AtomicSetupBypassRunner.execute(
            context = context,
            shellExecutor = shellExecutor,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            userId = 0,
            isXiaomi = false,
            isRealmeOrOppo = false,
            canWriteSecureSettingsChecker = { true },
            apkPathProvider = { "/data/app/base.apk" },
            userSetupWriter = { _, _ -> true },
            recoveryRepair = { true }
        )

        assertTrue("Expected epoch-scoped logcat probe to execute via AtomicSetupBypassRunner", queriedLogcat)
        assertTrue("Expected HardStopFailure when DPM cache poisoning is confirmed", outcome is SetupBypassOutcome.HardStopFailure)
        assertFalse("Must NOT fall back to package freeze on DPM cache poisoning", outcome is SetupBypassOutcome.FallbackToPackageFreeze)
        assertFalse("Must NOT return AccountsBlockedFailure on DPM cache poisoning", outcome is SetupBypassOutcome.AccountsBlockedFailure)

        val execResult = AdbPromotionExecutor.executeZeroAccountPromotionWithShell(
            context = context,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            userId = 0,
            shellExecutor = shellExecutor,
            isDeviceOwnerChecker = { false },
            canWriteSecureSettingsChecker = { true },
            hasUsageStatsChecker = { true },
            blockingUsersInspector = { emptyList() },
            sdkVersionProvider = { 35 },
            isXiaomi = false,
            isRealmeOrOppo = false,
            isSamsung = false,
            postPromotionVerifier = { _, _, _ -> PromotionResult.Success },
            packageFreezeRunner = { _, _, _ ->
                freezeInvoked = true
                PromotionResult.Failure("Should never freeze on DPM cache poisoning")
            },
            localMultiAuthenticatorProvider = { LocalAuthDiscoveryResult(emptyMap(), 0) },
            liveConnectivityProbe = {},
            existingOwnerInspector = { _, _, _ -> ExistingOwnerCheckResult.None },
            setupBypassRunner = { ctx, exec, admin, uId, x, r, canWrite ->
                AtomicSetupBypassRunner.execute(
                    context = ctx,
                    shellExecutor = exec,
                    adminComponent = admin,
                    userId = uId,
                    isXiaomi = x,
                    isRealmeOrOppo = r,
                    canWriteSecureSettingsChecker = canWrite,
                    apkPathProvider = { "/data/app/base.apk" },
                    userSetupWriter = { _, _ -> true },
                    recoveryRepair = { true }
                )
            }
        )

        assertTrue("Expected Failure on DPM account cache poisoning", execResult is PromotionResult.Failure)
        assertFalse("Must NEVER fall back to package freeze on DPM account cache poisoning", freezeInvoked)
    }

    @Test
    fun probeDpmAccountCachePoisoned_staleEpochLogLine_returnsNull() = runBlocking {
        val result = AdbPromotionExecutor.probeDpmAccountCachePoisoned(
            appContext = context,
            shellExecutor = { cmd ->
                if (cmd.startsWith("logcat -d -t 50 -v epoch -s DevicePolicyManager:*")) {
                    shellOk("1734685199.999  1000  2000 E DevicePolicyManager: Non test-only owner can't be installed with existing accounts")
                } else {
                    shellOk("")
                }
            },
            sinceEpochSec = 1734685200L
        )
        assertNull("Expected null when logcat line predates current DPM attempt", result)
    }

    @Test
    fun probeDpmAccountCachePoisoned_nonMatchingLogcat_returnsNull() = runBlocking {
        val result = AdbPromotionExecutor.probeDpmAccountCachePoisoned(
            appContext = context,
            shellExecutor = { cmd ->
                if (cmd.startsWith("logcat -d -t 50 -s DevicePolicyManager:*")) {
                    shellOk("12-20 09:00:00.123  1000  2000 I DevicePolicyManager: Some unrelated log line")
                } else {
                    shellOk("")
                }
            }
        )
        assertNull("Expected null when DPM logcat does not contain cache poisoning marker", result)
    }
}
