package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbExistingOwnerInspectorTest {

    @After
    fun tearDown() {
        BlackBoxRecorder.awaitPendingWritesBlocking()
    }

    private fun shellOk(stdout: String): ShellResult =
        ShellResult(stdout.toByteArray(), ByteArray(0), 0)

    @Test
    fun parseDeviceOwnerFromDumpsys_handlesStandardFormatsNullAndIgnoresProfileOwner() {
        val standardAosp = """
            Current Device Policy Manager state:
              Device Owner:
                admin=ComponentInfo{com.other.mdm/com.other.mdm.AdminReceiver}
                name=Other MDM
              Profile Owner (User 10):
                admin=ComponentInfo{com.work.app/com.work.app.Receiver}
        """.trimIndent()
        assertEquals("com.other.mdm", AdbExistingOwnerInspector.parseDeviceOwnerFromDumpsys(standardAosp))

        val user0Header = """
            Device Owner (User 0):
              admin=com.example.owner/.MyAdmin
        """.trimIndent()
        assertEquals("com.example.owner", AdbExistingOwnerInspector.parseDeviceOwnerFromDumpsys(user0Header))

        val packageLine = """
            Device Owner:
              package=com.vendor.locker
        """.trimIndent()
        assertEquals("com.vendor.locker", AdbExistingOwnerInspector.parseDeviceOwnerFromDumpsys(packageLine))

        val bareComponentInfo = "Device Owner: ComponentInfo{com.inline.mdm/com.inline.mdm.Admin}"
        assertEquals("com.inline.mdm", AdbExistingOwnerInspector.parseDeviceOwnerFromDumpsys(bareComponentInfo))

        val nullOwner = """
            Device Owner: null
            Profile Owner (User 10):
              admin=ComponentInfo{com.work.app/com.work.app.Receiver}
        """.trimIndent()
        assertNull(AdbExistingOwnerInspector.parseDeviceOwnerFromDumpsys(nullOwner))

        val profileOwnerOnly = """
            Profile Owner (User 10):
              admin=ComponentInfo{com.work.app/com.work.app.Receiver}
        """.trimIndent()
        assertNull(AdbExistingOwnerInspector.parseDeviceOwnerFromDumpsys(profileOwnerOnly))
    }

    @Test
    fun parseDeviceOwnerFromListOwners_extractsDeviceOwnerAndIgnoresProfileOwner() {
        val listOwners = """
            2 owners:
              User 10: admin=com.work.app/.ProfileAdmin,ProfileOwner
              User 0: admin=com.other.dpm/.DeviceAdmin,DeviceOwner
        """.trimIndent()
        assertEquals("com.other.dpm", AdbExistingOwnerInspector.parseDeviceOwnerFromListOwners(listOwners))

        val profileOnly = """
            1 owners:
              User 10: admin=com.work.app/.ProfileAdmin,ProfileOwner
        """.trimIndent()
        assertNull(AdbExistingOwnerInspector.parseDeviceOwnerFromListOwners(profileOnly))
    }

    @Test
    fun inspectOtherDeviceOwner_handlesSelfOtherAndSdk33Vs34Fallback() = runBlocking {
        val ctx = FakeProvisioningContext()

        val selfRes = AdbExistingOwnerInspector.inspectOtherDeviceOwner(ctx, 34) { cmd ->
            if (cmd == "dumpsys device_policy") {
                shellOk("Device Owner:\n  admin=ComponentInfo{com.drmohammed.antiporn/com.drmohammed.antiporn.AdminReceiver}")
            } else error("Should not call $cmd")
        }
        assertEquals(ExistingOwnerCheckResult.SelfOwner, selfRes)

        val otherRes = AdbExistingOwnerInspector.inspectOtherDeviceOwner(ctx, 33) { cmd ->
            if (cmd == "dumpsys device_policy") {
                shellOk("Device Owner:\n  admin=ComponentInfo{com.other.locker/com.other.locker.Admin}")
            } else error("Should not call $cmd")
        }
        assertTrue(otherRes is ExistingOwnerCheckResult.OtherOwner)
        otherRes as ExistingOwnerCheckResult.OtherOwner
        assertEquals("com.other.locker", otherRes.packageName)
        assertEquals("com.other.locker", otherRes.appLabel)

        val api33Commands = mutableListOf<String>()
        val api33None = AdbExistingOwnerInspector.inspectOtherDeviceOwner(ctx, 33) { cmd ->
            api33Commands += cmd
            shellOk("")
        }
        assertEquals(ExistingOwnerCheckResult.None, api33None)
        assertEquals(listOf("dumpsys device_policy"), api33Commands)

        val api34Commands = mutableListOf<String>()
        val api34Fallback = AdbExistingOwnerInspector.inspectOtherDeviceOwner(ctx, 34) { cmd ->
            api34Commands += cmd
            when (cmd) {
                "dumpsys device_policy" -> shellOk("")
                "dpm list-owners" -> shellOk("User 0: admin=com.api34.owner/.Admin,DeviceOwner")
                else -> error("Unexpected cmd: $cmd")
            }
        }
        assertEquals(listOf("dumpsys device_policy", "dpm list-owners"), api34Commands)
        assertTrue(api34Fallback is ExistingOwnerCheckResult.OtherOwner)
        assertEquals("com.api34.owner", (api34Fallback as ExistingOwnerCheckResult.OtherOwner).packageName)

        val api34ThrowFallback = AdbExistingOwnerInspector.inspectOtherDeviceOwner(ctx, 34) { cmd ->
            when (cmd) {
                "dumpsys device_policy" -> throw RuntimeException("dumpsys failed")
                "dpm list-owners" -> shellOk("User 0: admin=com.api34.thrown/.Admin,DeviceOwner")
                else -> error("Unexpected cmd: $cmd")
            }
        }
        assertTrue(api34ThrowFallback is ExistingOwnerCheckResult.OtherOwner)
        assertEquals("com.api34.thrown", (api34ThrowFallback as ExistingOwnerCheckResult.OtherOwner).packageName)
    }
}
