package com.drmohammed.antiporn.ui.control.gate

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SelfControlLockPrefsTest {

    private lateinit var prefs: InMemorySharedPreferences
    private var qrEnabled = false
    private var elapsedMs = 10_000L
    private var trustedMs = 1_700_000_000_000L

    @Before
    fun setUp() {
        prefs = InMemorySharedPreferences()
        qrEnabled = false
        elapsedMs = 10_000L
        trustedMs = 1_700_000_000_000L
    }

    private fun createLockPrefs(): SelfControlLockPrefs = SelfControlLockPrefs(
        prefs = prefs,
        qrLockEnabledProvider = { qrEnabled },
        elapsedRealtimeProvider = { elapsedMs },
        defaultPhraseProvider = { "I choose focus and discipline over distraction" },
        trustedTimeProvider = { trustedMs }
    )

    @Test
    fun `pin hashing stores salted hash without plaintext and verifies accurately`() = runBlocking {
        val lockPrefs = createLockPrefs()
        lockPrefs.savePin("4829")

        assertTrue(lockPrefs.hasPinConfigured())
        val storedHash = prefs.getString(SelfControlLockPrefs.KEY_PIN_HASH, null)
        val storedSalt = prefs.getString(SelfControlLockPrefs.KEY_PIN_SALT, null)
        assertFalse(storedHash.isNullOrBlank())
        assertFalse(storedSalt.isNullOrBlank())
        assertNotEquals("4829", storedHash)
        assertFalse(storedHash?.contains("4829") == true)

        assertTrue(lockPrefs.verifyPin("4829"))
        assertFalse(lockPrefs.verifyPin("0000"))
    }

    @Test
    fun `pin enforces cooldown after 5 wrong attempts`() = runBlocking {
        val lockPrefs = createLockPrefs()
        lockPrefs.savePin("1234")

        repeat(SelfControlLockPrefs.MAX_FAILED_ATTEMPTS) {
            assertFalse(lockPrefs.verifyPin("9999"))
        }
        assertTrue(lockPrefs.getRemainingCooldownSeconds() > 0)
        // Even correct PIN is rejected during cooldown
        assertFalse(lockPrefs.verifyPin("1234"))

        elapsedMs += SelfControlLockPrefs.COOLDOWN_DURATION_MS + 100L
        trustedMs += SelfControlLockPrefs.COOLDOWN_DURATION_MS + 100L
        assertEquals(0, lockPrefs.getRemainingCooldownSeconds())
        assertTrue(lockPrefs.verifyPin("1234"))
    }

    @Test
    fun `pin cooldown survives simulated reboot when elapsedRealtime resets`() = runBlocking {
        val lockPrefs = createLockPrefs()
        lockPrefs.savePin("1234")
        repeat(SelfControlLockPrefs.MAX_FAILED_ATTEMPTS) {
            assertFalse(lockPrefs.verifyPin("9999"))
        }
        assertTrue(lockPrefs.getRemainingCooldownSeconds() > 0)

        // Simulate device reboot: elapsedRealtime resets to 500ms while trusted epoch advances 10s
        elapsedMs = 500L
        trustedMs += 10_000L
        assertTrue(lockPrefs.getRemainingCooldownSeconds() in 45..55)
        assertFalse(lockPrefs.verifyPin("1234"))
    }

    @Test
    fun `session unlock expires after timeout`() {
        val lockPrefs = createLockPrefs()
        lockPrefs.unlockSession()
        assertTrue(lockPrefs.isSessionUnlocked())

        elapsedMs += SelfControlLockPrefs.SESSION_UNLOCK_TIMEOUT_MS + 1L
        assertFalse(lockPrefs.isSessionUnlocked())
    }

    @Test
    fun `migrates automatically from existing QR lock when lock_mode unset`() {
        qrEnabled = true
        val lockPrefs = createLockPrefs()
        assertEquals(SelfControlLockMode.QR, lockPrefs.getLockMode())
        assertEquals(
            SelfControlLockMode.QR.storageKey,
            prefs.getString(SelfControlLockPrefs.KEY_LOCK_MODE, null)
        )
    }

    @Test
    fun `text challenge normalizes whitespace and Latin case`() {
        val lockPrefs = createLockPrefs()
        assertTrue(lockPrefs.saveChallengePhrase("  Stay   Focused  Every  Single  Day  "))
        assertTrue(lockPrefs.verifyChallengePhrase("stay focused every single day"))
        assertFalse(lockPrefs.verifyChallengePhrase("stay focused"))
        assertFalse(lockPrefs.saveChallengePhrase("too short"))
    }

    @Test
    fun `testPinRecovery24HourDelayLifecycle`() = runBlocking {
        val lockPrefs = createLockPrefs()
        lockPrefs.savePin("5678")
        lockPrefs.setLockMode(SelfControlLockMode.PIN)

        assertFalse(lockPrefs.isPinRecoveryElapsed())
        assertTrue(lockPrefs.requestPinRecovery())
        assertFalse(lockPrefs.requestPinRecovery())
        assertTrue(lockPrefs.getPinRecoveryRemainingMs() > 0L)
        assertFalse(lockPrefs.isPinRecoveryElapsed())

        trustedMs += SelfControlLockPrefs.PIN_RECOVERY_DELAY_MS - 1_000L
        assertEquals(1_000L, lockPrefs.getPinRecoveryRemainingMs())
        assertFalse(lockPrefs.isPinRecoveryElapsed())

        trustedMs += 1_000L
        assertEquals(0L, lockPrefs.getPinRecoveryRemainingMs())
        assertTrue(lockPrefs.isPinRecoveryElapsed())

        lockPrefs.completePinRecovery()
        assertEquals(SelfControlLockMode.NONE, lockPrefs.getLockMode())
        assertFalse(lockPrefs.hasPinConfigured())
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (data[key] as? MutableSet<String> ?: defValues)
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
                pending.clear()
            }
        }
    }
}
