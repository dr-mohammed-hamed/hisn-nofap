package com.drmohammed.antiporn.core.settings

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SafeSecureSettingsGatewayTest {

    private lateinit var mockContext: Context

    @Before
    fun setUp() {
        SafeSecureSettingsGateway.resetForTesting()
        mockContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
    }

    @After
    fun tearDown() {
        SafeSecureSettingsGateway.resetForTesting()
    }

    @Test
    fun skipsAllWritesWhenWriteSecureSettingsDenied() {
        var writeCalls = 0
        SafeSecureSettingsGateway.canWriteSecureSettingsOverride = { false }
        SafeSecureSettingsGateway.secureStringWriter = { _, _, _ -> writeCalls++; true }
        SafeSecureSettingsGateway.secureIntWriter = { _, _, _ -> writeCalls++; true }
        SafeSecureSettingsGateway.globalStringWriter = { _, _, _ -> writeCalls++; true }
        SafeSecureSettingsGateway.globalIntWriter = { _, _, _ -> writeCalls++; true }

        assertFalse(SafeSecureSettingsGateway.putSecureStringIfChanged(mockContext, "k1", "v1"))
        assertFalse(SafeSecureSettingsGateway.putSecureIntIfChanged(mockContext, "k2", 1))
        assertFalse(SafeSecureSettingsGateway.putGlobalStringIfChanged(mockContext, "k3", "v3"))
        assertFalse(SafeSecureSettingsGateway.putGlobalIntIfChanged(mockContext, "k4", 2))
        assertFalse(SafeSecureSettingsGateway.putGlobalStringDirect(mockContext, "k5", "v5"))
        assertEquals(0, writeCalls)
    }

    @Test
    fun checkBeforeWrite_skipsWriteWhenValueAlreadyMatches() {
        var writeCalls = 0
        SafeSecureSettingsGateway.canWriteSecureSettingsOverride = { true }
        SafeSecureSettingsGateway.secureStringReader = { _, _ -> "same" }
        SafeSecureSettingsGateway.secureIntReader = { _, _ -> 42 }
        SafeSecureSettingsGateway.globalStringReader = { _, _ -> "global_same" }
        SafeSecureSettingsGateway.globalIntReader = { _, _ -> 7 }

        SafeSecureSettingsGateway.secureStringWriter = { _, _, _ -> writeCalls++; true }
        SafeSecureSettingsGateway.secureIntWriter = { _, _, _ -> writeCalls++; true }
        SafeSecureSettingsGateway.globalStringWriter = { _, _, _ -> writeCalls++; true }
        SafeSecureSettingsGateway.globalIntWriter = { _, _, _ -> writeCalls++; true }

        assertTrue(SafeSecureSettingsGateway.putSecureStringIfChanged(mockContext, "k1", "same"))
        assertTrue(SafeSecureSettingsGateway.putSecureIntIfChanged(mockContext, "k2", 42))
        assertTrue(SafeSecureSettingsGateway.putGlobalStringIfChanged(mockContext, "k3", "global_same"))
        assertTrue(SafeSecureSettingsGateway.putGlobalIntIfChanged(mockContext, "k4", 7))
        assertEquals(0, writeCalls)
    }

    @Test
    fun checkBeforeWrite_writesWhenValueDiffersAndHandlesSecurityExceptionSafely() {
        var writtenSecureString: Pair<String, String>? = null
        var writtenSecureInt: Pair<String, Int>? = null
        SafeSecureSettingsGateway.canWriteSecureSettingsOverride = { true }
        SafeSecureSettingsGateway.secureStringReader = { _, _ -> "old" }
        SafeSecureSettingsGateway.secureStringWriter = { _, k, v -> writtenSecureString = k to v; true }
        SafeSecureSettingsGateway.secureIntReader = { _, _ -> 0 }
        SafeSecureSettingsGateway.secureIntWriter = { _, k, v -> writtenSecureInt = k to v; true }
        SafeSecureSettingsGateway.globalStringReader = { _, _ -> "old" }
        SafeSecureSettingsGateway.globalStringWriter = { _, _, _ -> throw SecurityException("denied") }
        SafeSecureSettingsGateway.globalIntReader = { _, _ -> 0 }
        SafeSecureSettingsGateway.globalIntWriter = { _, _, _ -> throw SecurityException("denied") }

        assertTrue(SafeSecureSettingsGateway.putSecureStringIfChanged(mockContext, "ks", "new"))
        assertTrue(SafeSecureSettingsGateway.putSecureIntIfChanged(mockContext, "ki", 1))
        assertEquals("ks" to "new", writtenSecureString)
        assertEquals("ki" to 1, writtenSecureInt)

        assertFalse(SafeSecureSettingsGateway.putGlobalStringIfChanged(mockContext, "kg", "new"))
        assertFalse(SafeSecureSettingsGateway.putGlobalIntIfChanged(mockContext, "kgi", 1))
    }

    @Test
    fun putGlobalStringDirect_propagatesSecurityExceptionForAtomicDnsCaller() {
        SafeSecureSettingsGateway.canWriteSecureSettingsOverride = { true }
        SafeSecureSettingsGateway.globalStringWriter = { _, _, _ -> throw SecurityException("boom") }

        try {
            SafeSecureSettingsGateway.putGlobalStringDirect(mockContext, "private_dns_mode", "hostname")
            fail("Expected SecurityException to propagate")
        } catch (se: SecurityException) {
            assertEquals("boom", se.message)
        }
    }

    @Test
    fun checkBeforeWrite_writesEmptyStringOrZeroWhenCurrentValueIsNull() {
        val writes = mutableListOf<Pair<String, Any>>()
        SafeSecureSettingsGateway.canWriteSecureSettingsOverride = { true }
        SafeSecureSettingsGateway.secureStringReader = { _, _ -> null }
        SafeSecureSettingsGateway.secureIntReader = { _, _ -> null }
        SafeSecureSettingsGateway.globalStringReader = { _, _ -> null }
        SafeSecureSettingsGateway.globalIntReader = { _, _ -> null }

        SafeSecureSettingsGateway.secureStringWriter = { _, k, v -> writes.add(k to v); true }
        SafeSecureSettingsGateway.secureIntWriter = { _, k, v -> writes.add(k to v); true }
        SafeSecureSettingsGateway.globalStringWriter = { _, k, v -> writes.add(k to v); true }
        SafeSecureSettingsGateway.globalIntWriter = { _, k, v -> writes.add(k to v); true }

        assertTrue(SafeSecureSettingsGateway.putSecureStringIfChanged(mockContext, "s_str", ""))
        assertTrue(SafeSecureSettingsGateway.putSecureIntIfChanged(mockContext, "s_int", 0))
        assertTrue(SafeSecureSettingsGateway.putGlobalStringIfChanged(mockContext, "g_str", ""))
        assertTrue(SafeSecureSettingsGateway.putGlobalIntIfChanged(mockContext, "g_int", 0))
        assertEquals(
            listOf("s_str" to "", "s_int" to 0, "g_str" to "", "g_int" to 0),
            writes
        )
    }

    @Test
    fun putSecureIfChanged_catchesSecurityExceptionSafely() {
        SafeSecureSettingsGateway.canWriteSecureSettingsOverride = { true }
        SafeSecureSettingsGateway.secureStringReader = { _, _ -> "old" }
        SafeSecureSettingsGateway.secureStringWriter = { _, _, _ -> throw SecurityException("denied") }
        SafeSecureSettingsGateway.secureIntReader = { _, _ -> 0 }
        SafeSecureSettingsGateway.secureIntWriter = { _, _, _ -> throw SecurityException("denied") }

        assertFalse(SafeSecureSettingsGateway.putSecureStringIfChanged(mockContext, "s_str", "new"))
        assertFalse(SafeSecureSettingsGateway.putSecureIntIfChanged(mockContext, "s_int", 1))
    }

    @Test
    fun canWriteSecureSettings_returnsFalseWhenSystemCheckThrows() {
        val throwingContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
                throw SecurityException("pm unavailable")
            }
        }
        assertFalse(SafeSecureSettingsGateway.canWriteSecureSettings(throwingContext))
    }
}
