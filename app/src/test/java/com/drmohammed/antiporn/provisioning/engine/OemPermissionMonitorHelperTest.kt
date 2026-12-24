package com.drmohammed.antiporn.provisioning.engine

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OemPermissionMonitorHelperTest {

    private val context = Application()

    @After
    fun tearDown() {
        OemPermissionMonitorHelper.resetForTesting()
    }

    @Test
    fun `inspect returns NOT_APPLICABLE on non-Xiaomi non-Realme devices`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { false },
            isXiaomi = { false }
        )

        val result = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.NOT_APPLICABLE, result.status)
        assertNull(result.oemType)
        assertFalse(OemPermissionMonitorHelper.isPermissionMonitoringAlreadyDisabled(context))
    }

    @Test
    fun `inspect returns READY on Realme when disable_permission_monitor global int is 1`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { true },
            isXiaomi = { false },
            readGlobalInt = { _, key, _ ->
                if (key == "disable_permission_monitor") 1 else -1
            },
            readSystemProperty = { null }
        )

        val result = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.READY, result.status)
        assertEquals(OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, result.oemType)
        assertTrue(OemPermissionMonitorHelper.isPermissionMonitoringAlreadyDisabled(context))
    }

    @Test
    fun `inspect returns READY on Realme when persist_sys_permission_enable is false or 0`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { true },
            isXiaomi = { false },
            readGlobalInt = { _, _, defaultVal -> defaultVal },
            readSystemProperty = { prop ->
                if (prop == "persist.sys.permission.enable") "false" else null
            }
        )
        assertEquals(OemPreFlightStatus.READY, OemPermissionMonitorHelper.inspect(context).status)

        OemPermissionMonitorHelper.deps = OemPermissionMonitorHelper.deps.copy(
            readSystemProperty = { prop ->
                if (prop == "persist.sys.permission.enable") "0" else null
            }
        )
        assertEquals(OemPreFlightStatus.READY, OemPermissionMonitorHelper.inspect(context).status)
    }

    @Test
    fun `inspect returns NEEDS_ACTION on Realme when neither flag is disabled`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { true },
            isXiaomi = { false },
            readGlobalInt = { _, _, defaultVal -> defaultVal },
            readSystemProperty = { "true" }
        )

        val result = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.NEEDS_ACTION, result.status)
        assertEquals(OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, result.oemType)
        assertFalse(OemPermissionMonitorHelper.isPermissionMonitoringAlreadyDisabled(context))
    }

    @Test
    fun `inspect returns READY on Xiaomi when persist_security_adbinput is 1 or true`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { false },
            isXiaomi = { true },
            readSystemProperty = { prop ->
                if (prop == "persist.security.adbinput") "1" else null
            }
        )

        val result = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.READY, result.status)
        assertEquals(OemPermissionType.XIAOMI_SECURITY_SETTINGS, result.oemType)

        OemPermissionMonitorHelper.deps = OemPermissionMonitorHelper.deps.copy(
            readSystemProperty = { "true" }
        )
        assertEquals(OemPreFlightStatus.READY, OemPermissionMonitorHelper.inspect(context).status)
    }

    @Test
    fun `inspect returns NEEDS_ACTION on Xiaomi when persist_security_adbinput is 0`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { false },
            isXiaomi = { true },
            readSystemProperty = { "0" }
        )

        val result = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.NEEDS_ACTION, result.status)
        assertEquals(OemPermissionType.XIAOMI_SECURITY_SETTINGS, result.oemType)
    }

    @Test
    fun `inspect returns UNKNOWN on Xiaomi when persist_security_adbinput is missing or blank`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { false },
            isXiaomi = { true },
            readSystemProperty = { null }
        )
        assertEquals(OemPreFlightStatus.UNKNOWN, OemPermissionMonitorHelper.inspect(context).status)

        OemPermissionMonitorHelper.deps = OemPermissionMonitorHelper.deps.copy(
            readSystemProperty = { "  " }
        )
        assertEquals(OemPreFlightStatus.UNKNOWN, OemPermissionMonitorHelper.inspect(context).status)
    }

    @Test
    fun `inspect returns UNKNOWN when providers throw or return default sentinel`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { true },
            isXiaomi = { false },
            readGlobalInt = { _, _, _ -> throw SecurityException("denied") },
            readSystemProperty = { throw IllegalStateException("unavailable") }
        )

        val result = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.UNKNOWN, result.status)
        assertEquals(OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, result.oemType)
    }

    @Test
    fun `inspect returns NEEDS_ACTION on Realme when global flag is explicitly 0`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { true },
            isXiaomi = { false },
            readGlobalInt = { _, _, _ -> 0 },
            readSystemProperty = { null }
        )

        val result = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.NEEDS_ACTION, result.status)
        assertEquals(OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, result.oemType)
    }

    @Test
    fun `inspect detects Samsung Auto Blocker via rampart secure keys`() {
        OemPermissionMonitorHelper.deps = OemPermissionMonitorDeps(
            isRealmeOrOppo = { false },
            isXiaomi = { false },
            isSamsungAutoBlockerSupported = { true },
            readSecureInt = { _, key, defaultVal ->
                when (key) {
                    "rampart_blocked_adb_cmd" -> 1
                    "rampart_main_switch_enabled" -> 0
                    else -> defaultVal
                }
            }
        )
        val blockedByCmd = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.NEEDS_ACTION, blockedByCmd.status)
        assertEquals(OemPermissionType.SAMSUNG_AUTO_BLOCKER, blockedByCmd.oemType)

        OemPermissionMonitorHelper.deps = OemPermissionMonitorHelper.deps.copy(
            readSecureInt = { _, key, defaultVal ->
                if (key == "rampart_main_switch_enabled") 1 else defaultVal
            }
        )
        val blockedByMain = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.NEEDS_ACTION, blockedByMain.status)
        assertEquals(OemPermissionType.SAMSUNG_AUTO_BLOCKER, blockedByMain.oemType)

        OemPermissionMonitorHelper.deps = OemPermissionMonitorHelper.deps.copy(
            readSecureInt = { _, _, _ -> 0 }
        )
        val ready = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.READY, ready.status)
        assertEquals(OemPermissionType.SAMSUNG_AUTO_BLOCKER, ready.oemType)

        OemPermissionMonitorHelper.deps = OemPermissionMonitorHelper.deps.copy(
            readSecureInt = { _, _, defaultVal -> defaultVal }
        )
        val notPresent = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.NOT_APPLICABLE, notPresent.status)
        assertNull(notPresent.oemType)

        OemPermissionMonitorHelper.deps = OemPermissionMonitorHelper.deps.copy(
            readSecureInt = { _, key, _ ->
                if (key == "rampart_main_switch_enabled") {
                    throw SecurityException("denied")
                } else {
                    0
                }
            }
        )
        val mainSwitchError = OemPermissionMonitorHelper.inspect(context)
        assertEquals(OemPreFlightStatus.UNKNOWN, mainSwitchError.status)
        assertEquals(OemPermissionType.SAMSUNG_AUTO_BLOCKER, mainSwitchError.oemType)
    }
}
