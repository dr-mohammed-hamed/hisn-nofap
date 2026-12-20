package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class AccountabilityIdentityRaceTest {

    private lateinit var fakePrefs: SharedPreferences
    private lateinit var fakeContext: Context
    private val prefsStore = mutableMapOf<String, Any?>()
    private val fakeElapsed = 50_000L
    private val fakeWall = 1_700_000_000_000L

    @Before
    fun setUp() {
        CloudSyncManager.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsed }
        TrustedTimeProvider.wallTimeProvider = { fakeWall }
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.setAnchorForTesting(fakeWall, fakeElapsed, isStrictlyTrusted = true)
        prefsStore.clear()
        fakePrefs = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = prefsStore.toMutableMap()
            override fun getString(key: String?, defValue: String?): String? = prefsStore[key] as? String ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                (prefsStore[key] as? Set<String>)?.toMutableSet() ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = prefsStore[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = prefsStore[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = prefsStore[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = prefsStore[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = prefsStore.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private val pending = mutableMapOf<String, Any?>()
                private val removed = mutableSetOf<String>()
                private var cleared = false
                override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                    if (key != null) { removed.remove(key); pending[key] = value }
                    return this
                }
                override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                    if (key != null) { removed.remove(key); pending[key] = values }
                    return this
                }
                override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                    if (key != null) { removed.remove(key); pending[key] = value }
                    return this
                }
                override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                    if (key != null) { removed.remove(key); pending[key] = value }
                    return this
                }
                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                    if (key != null) { removed.remove(key); pending[key] = value }
                    return this
                }
                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                    if (key != null) { removed.remove(key); pending[key] = value }
                    return this
                }
                override fun remove(key: String?): SharedPreferences.Editor {
                    if (key != null) { pending.remove(key); removed.add(key) }
                    return this
                }
                override fun clear(): SharedPreferences.Editor {
                    cleared = true; pending.clear(); removed.clear()
                    return this
                }
                override fun commit(): Boolean { apply(); return true }
                override fun apply() {
                    if (cleared) prefsStore.clear()
                    removed.forEach { prefsStore.remove(it) }
                    prefsStore.putAll(pending)
                }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = fakePrefs
        }
        CloudSyncManager.init(fakeContext)
    }

    @After
    fun tearDown() {
        CloudSyncManager.resetForTesting()
        TrustedTimeProvider.resetForTesting()
    }

    @Test
    fun pairingSession_persistsAndRestoresOwnerUid() {
        val expiresAt = fakeWall + 15 * 60 * 1000L
        CloudSyncManager.startTemporaryPairingSession(
            context = fakeContext,
            code = "Z8A9V9",
            expiresAt = expiresAt,
            ownerUid = "uid-owner-1"
        )

        CloudSyncManager.resetForTesting()

        val restored = CloudSyncManager.getActivePairingSession(fakeContext)
        assertNotNull(restored)
        assertEquals("Z8A9V9", restored?.code)
        assertEquals(expiresAt, restored?.expiresAt)
        assertEquals("uid-owner-1", restored?.ownerUid)
    }

    @Test
    fun pairingSession_backwardCompatibleDefaultNullOwnerUid_andClearsOnCancel() = runBlocking {
        val expiresAt = fakeWall + 10 * 60 * 1000L
        CloudSyncManager.startTemporaryPairingSession(
            context = fakeContext,
            code = "LEGACY",
            expiresAt = expiresAt
        )
        assertNull(CloudSyncManager.getActivePairingSession(fakeContext)?.ownerUid)

        CloudSyncManager.startTemporaryPairingSession(
            context = fakeContext,
            code = "OWNER2",
            expiresAt = expiresAt,
            ownerUid = "uid-owner-2"
        )
        assertEquals("uid-owner-2", prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_OWNER_UID])

        CloudSyncManager.cancelTemporaryPairingSession(fakeContext, "OWNER2")
        assertNull(prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_OWNER_UID])
        assertNull(CloudSyncManager.getActivePairingSession(fakeContext))
    }

    @Test
    fun pairingSession_clearsOwnerUidOnConfirmSuccess() {
        val expiresAt = fakeWall + 10 * 60 * 1000L
        CloudSyncManager.startTemporaryPairingSession(
            context = fakeContext,
            code = "PAIR01",
            expiresAt = expiresAt,
            ownerUid = "uid-owner-3"
        )
        assertEquals("uid-owner-3", prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_OWNER_UID])

        CloudSyncManager.confirmPairingSuccess(fakeContext)
        assertNull(prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_OWNER_UID])
        assertNull(CloudSyncManager.getActivePairingSession(fakeContext))
    }

    @Test
    fun cancelTemporaryPairingSession_doesNotWipeNewerSessionPrefs() = runBlocking {
        val expiresAt = fakeWall + 10 * 60 * 1000L
        CloudSyncManager.startTemporaryPairingSession(
            context = fakeContext,
            code = "NEW999",
            expiresAt = expiresAt,
            ownerUid = "uid-new"
        )

        CloudSyncManager.cancelTemporaryPairingSession(
            context = fakeContext,
            code = "OLD111",
            expectedOwnerUid = "uid-old",
            evaluateAutoRollback = false
        )

        val active = CloudSyncManager.getActivePairingSession(fakeContext)
        assertNotNull(active)
        assertEquals("NEW999", active?.code)
        assertEquals("uid-new", active?.ownerUid)
        assertEquals("NEW999", prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_CODE])
        assertEquals("uid-new", prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_OWNER_UID])
    }

    @Test
    fun clearStalePairingSessionIfMismatched_clearsOldOwnerOnly() {
        val expiresAt = fakeWall + 10 * 60 * 1000L
        CloudSyncManager.startTemporaryPairingSession(
            context = fakeContext,
            code = "CODE01",
            expiresAt = expiresAt,
            ownerUid = "uid-old"
        )

        val keptForSameOwner = CloudSyncManager.clearStalePairingSessionIfMismatched(
            context = fakeContext,
            code = "CODE01",
            newOwnerUid = "uid-old"
        )
        assertEquals(false, keptForSameOwner)
        assertNotNull(CloudSyncManager.getActivePairingSession(fakeContext))

        val clearedForNewOwner = CloudSyncManager.clearStalePairingSessionIfMismatched(
            context = fakeContext,
            code = "CODE01",
            newOwnerUid = "uid-new"
        )
        assertEquals(true, clearedForNewOwner)
        assertNull(CloudSyncManager.getActivePairingSession(fakeContext))
        assertNull(prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_CODE])
        assertNull(prefsStore[CloudSyncManager.KEY_PAIRING_SESSION_OWNER_UID])
    }
}
