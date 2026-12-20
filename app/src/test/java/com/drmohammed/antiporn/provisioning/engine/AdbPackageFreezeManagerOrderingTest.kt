package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdbPackageFreezeManagerOrderingTest {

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
    fun orderPackagesForSafeFreeze_ordersSecondaryAuthenticatorBeforeCanonicalWhatsapp() {
        val packages = listOf("com.whatsapp", "com.example.other", "com.universe.messenger")
        val packagesByType = mapOf(
            "com.whatsapp" to listOf("com.whatsapp", "com.universe.messenger"),
            "com.example.other" to listOf("com.example.other")
        )

        val ordered = AdbPackageFreezeManager.orderPackagesForSafeFreeze(packages, packagesByType)

        assertEquals(
            listOf("com.universe.messenger", "com.example.other", "com.whatsapp"),
            ordered
        )
    }

    @Test
    fun orderPackagesForSafeFreeze_preservesOrderWhenNoMultiAuthenticatorType() {
        val packages = listOf("com.whatsapp", "org.telegram.messenger", "com.example.app")
        val packagesByType = mapOf(
            "com.whatsapp" to listOf("com.whatsapp"),
            "org.telegram.messenger" to listOf("org.telegram.messenger")
        )

        val ordered = AdbPackageFreezeManager.orderPackagesForSafeFreeze(packages, packagesByType)

        assertEquals(packages, ordered)
    }

    @Test
    fun orderPackagesForSafeFreeze_handlesEmptyMapGracefully() {
        val packages = listOf("com.whatsapp", "com.universe.messenger")
        val ordered = AdbPackageFreezeManager.orderPackagesForSafeFreeze(packages)
        assertEquals(packages, ordered)
    }

    @Test
    fun executePackageFreezeWithShell_d06_abortsFailClosedWhenDisabledOrEnabledQueryFails() = runBlocking {
        val cmdsDisabledFail = mutableListOf<String>()
        val resDisabledFail = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = context,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                cmdsDisabledFail += cmd
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.google,1")
                    "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    "pm list packages -d --user 0" -> shellFail("", "SecurityException: denied")
                    else -> shellOk("")
                }
            }
        )
        assertTrue(resDisabledFail is PromotionResult.Failure)
        assertFalse(cmdsDisabledFail.any { it.startsWith("sh -c '") || it.contains("pm disable-user") })

        val cmdsEnabledFail = mutableListOf<String>()
        val resEnabledFail = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = context,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                cmdsEnabledFail += cmd
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.google,1")
                    "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    "pm list packages -d --user 0" -> shellOk("")
                    "pm list packages -e --user 0" -> shellFail("", "SecurityException: denied")
                    else -> shellOk("")
                }
            }
        )
        assertTrue(resEnabledFail is PromotionResult.Failure)
        assertFalse(cmdsEnabledFail.any { it.startsWith("sh -c '") || it.contains("pm disable-user") })
    }

    @Test
    fun executePackageFreezeWithShell_d06_excludesPackagesNotInEnabledList() = runBlocking {
        var atomicScript: String? = null
        val result = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = context,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                when {
                    cmd == "dumpsys account --checkin" -> shellOk("com.google,1")
                    cmd == "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    cmd == "pm list packages -d --user 0" -> shellOk("")
                    cmd == "pm list packages -e --user 0" -> shellOk("package:com.google.android.gms")
                    cmd.startsWith("( trap '' HUP;") -> shellOk("")
                    cmd.startsWith("sh -c '") -> {
                        atomicScript = cmd
                        shellOk(
                            "${AdbShellValidation.DPM_BEGIN_MARKER}\nSuccess: Device owner set\n${AdbShellValidation.DPM_END_MARKER}"
                        )
                    }
                    else -> shellOk("")
                }
            }
        )
        assertEquals(PromotionResult.Success, result)
        val script = atomicScript!!
        assertTrue(script.contains("pm disable-user --user 0 com.google.android.gms"))
        assertFalse("Uninstalled/non-enabled com.google.android.gsf must be excluded", script.contains("com.google.android.gsf"))
    }

    @Test
    fun executePackageFreezeWithShell_d07_abortsBeforeDisableOnCorruptLedgerOrPersistFailure() = runBlocking {
        val prefs = context.getSharedPreferences(ProvisioningFreezeRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("freeze_recovery_ledger_json", "{corrupt").commit()
        val cmdsCorrupt = mutableListOf<String>()
        val corruptResult = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = context,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                cmdsCorrupt += cmd
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.google,1")
                    "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    "pm list packages -d --user 0" -> shellOk("")
                    "pm list packages -e --user 0" -> shellOk("package:com.google.android.gms\npackage:com.google.android.gsf")
                    else -> shellOk("")
                }
            }
        )
        assertTrue(corruptResult is PromotionResult.Failure)
        assertFalse(cmdsCorrupt.any { it.startsWith("sh -c '") || it.contains("pm disable-user") })

        // Persist failure (commit() returns false)
        val failingPrefs = object : SharedPreferences by FakeSharedPreferences() {
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = this
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = this
                override fun putLong(key: String?, value: Long) = this
                override fun putFloat(key: String?, value: Float) = this
                override fun putBoolean(key: String?, value: Boolean) = this
                override fun remove(key: String?) = this
                override fun clear() = this
                override fun commit(): Boolean = false
                override fun apply() {}
            }
        }
        val failingCtx = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = context.packageName
            override fun getResources() = context.resources
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = failingPrefs
        }
        val cmdsPersistFail = mutableListOf<String>()
        val persistFailResult = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = failingCtx,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                cmdsPersistFail += cmd
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.google,1")
                    "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    "pm list packages -d --user 0" -> shellOk("")
                    "pm list packages -e --user 0" -> shellOk("package:com.google.android.gms\npackage:com.google.android.gsf")
                    else -> shellOk("")
                }
            }
        )
        assertTrue(persistFailResult is PromotionResult.Failure)
        assertFalse(cmdsPersistFail.any { it.startsWith("sh -c '") || it.contains("pm disable-user") })
    }

    @Test
    fun executePackageFreezeWithShell_d08_reconnectRunsWhenPrimaryNonEmptyAndPrioritizesHealFailure() = runBlocking {
        var reconnectTargets: List<String>? = null
        var atomicStarted = false

        val result = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = context,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                when {
                    cmd == "dumpsys account --checkin" -> shellOk("com.google,1")
                    cmd == "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    cmd == "pm list packages -d --user 0" -> {
                        if (!atomicStarted) shellOk("")
                        else shellOk("package:com.google.android.gms")
                    }
                    cmd == "pm list packages -e --user 0" -> shellOk("package:com.google.android.gms\npackage:com.google.android.gsf")
                    cmd.startsWith("( trap '' HUP;") -> {
                        delay(3_200L) // Exceeds WATCHDOG_LAUNCH_TIMEOUT_MS (3000ms) -> must NOT hard-abort!
                        shellOk("")
                    }
                    cmd.startsWith("sh -c '") -> {
                        atomicStarted = true
                        shellFail(
                            stdout = "${AdbShellValidation.DPM_BEGIN_MARKER}\n" +
                                "Not allowed to set the device owner because there are already some accounts on the device\n" +
                                "${AdbShellValidation.DPM_END_MARKER}"
                        )
                    }
                    else -> shellOk("")
                }
            },
            reconnectAndHeal = { pkgs, _ ->
                reconnectTargets = pkgs
                setOf("com.google.android.gms") // Still stranded!
            }
        )

        assertTrue("Watchdog timeout must not abort freeze", atomicStarted)
        assertEquals(
            "reconnectAndHeal must run with remaining non-empty primary list",
            listOf("com.google.android.gms"),
            reconnectTargets
        )
        assertTrue("Stranded recovery failure must override AccountsBlocking", result is PromotionResult.Failure)
        assertEquals("heal_failed", (result as PromotionResult.Failure).message)
    }

    @Test
    fun executePackageFreezeWithShell_packageNameContainingExceptionDoesNotAbortFreeze() = runBlocking {
        var atomicRan = false
        val result = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = context,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                when {
                    cmd == "dumpsys account --checkin" -> shellOk("com.google,1")
                    cmd == "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    cmd == "pm list packages -d --user 0" -> shellOk("package:com.example.exceptionhandler")
                    cmd == "pm list packages -e --user 0" -> shellOk("package:com.google.android.gms\npackage:com.example.myexceptionapp")
                    cmd.startsWith("( trap '' HUP;") -> shellOk("")
                    cmd.startsWith("sh -c '") -> {
                        atomicRan = true
                        shellOk(
                            "${AdbShellValidation.DPM_BEGIN_MARKER}\nSuccess: Device owner set\n${AdbShellValidation.DPM_END_MARKER}"
                        )
                    }
                    else -> shellOk("")
                }
            }
        )
        assertTrue("Package name containing 'exception' must not abort freeze", atomicRan)
        assertEquals(PromotionResult.Success, result)
    }

    @Test
    fun executePackageFreezeWithShell_abortsFailClosedOnZeroExitServiceErrorOutput() = runBlocking {
        var freezeAttempted = false
        val result = AdbPackageFreezeManager.executePackageFreezeWithShell(
            context = context,
            userId = 0,
            adminComponent = "com.drmohammed.antiporn/.AdminReceiver",
            accountAuthenticatorMap = emptyMap(),
            shellExecutor = { cmd ->
                when {
                    cmd == "dumpsys account --checkin" -> shellOk("com.google,1")
                    cmd == "dumpsys account" -> shellOk("Account {name=a@gmail.com, type=com.google}")
                    cmd == "pm list packages -d --user 0" -> shellOk("Error: Can't find service: package")
                    cmd.startsWith("pm disable-user") -> {
                        freezeAttempted = true
                        shellOk("")
                    }
                    else -> shellOk("")
                }
            }
        )
        assertFalse("Must not freeze packages when pm list packages -d returns service error", freezeAttempted)
        assertTrue(result is PromotionResult.AccountsBlocking || result is PromotionResult.Failure)
    }

    @Test
    fun healStrandedPackagesWithShell_failsClosedWhenLedgerIsCorrupt() = runBlocking {
        val prefs = context.getSharedPreferences(ProvisioningFreezeRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("freeze_recovery_ledger_json", "{corrupt_json").commit()

        var threw = false
        try {
            AdbPackageFreezeManager.healStrandedPackagesWithShell(context) { shellOk("") }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("Corrupt ledger must fail closed instead of silently returning 0", threw)
        assertTrue(
            "Corrupt ledger must remain preserved",
            ProvisioningFreezeRecoveryStore.readPendingLedgerResult(context) is LedgerReadResult.Corrupt
        )
    }
}
