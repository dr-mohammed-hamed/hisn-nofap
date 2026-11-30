package com.drmohammed.antiporn.waqfa

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.SystemClock
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.waqfa.data.WaqfaDao
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.data.WaqfaSessionEntity
import com.drmohammed.antiporn.waqfa.engine.WaqfaReactionExecutor
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaqfaSessionBehaviorTest {

    private class InMemoryWaqfaDao : WaqfaDao {
        private var nextId = 1L
        val sessions = mutableListOf<WaqfaSessionEntity>()

        override suspend fun insertSession(session: WaqfaSessionEntity): Long {
            val id = if (session.id == 0L) nextId++ else session.id
            val stored = session.copy(id = id)
            sessions.removeAll { it.id == id }
            sessions.add(stored)
            return id
        }

        override fun insertSessionBlocking(session: WaqfaSessionEntity): Long {
            val id = if (session.id == 0L) nextId++ else session.id
            val stored = session.copy(id = id)
            sessions.removeAll { it.id == id }
            sessions.add(stored)
            return id
        }

        override suspend fun updateSession(session: WaqfaSessionEntity) {
            sessions.replaceAll { if (it.id == session.id) session else it }
        }

        override fun updateSessionBlocking(session: WaqfaSessionEntity) {
            sessions.replaceAll { if (it.id == session.id) session else it }
        }

        override suspend fun getActiveSession(packageName: String): WaqfaSessionEntity? =
            getActiveSessionBlocking(packageName)

        override fun getActiveSessionBlocking(packageName: String): WaqfaSessionEntity? =
            sessions.filter { it.packageName == packageName && it.isActive == 1 }
                .maxByOrNull { it.startedAtTrustedMs }

        override suspend fun getAllActiveSessions(): List<WaqfaSessionEntity> =
            getAllActiveSessionsBlocking()

        override fun getAllActiveSessionsBlocking(): List<WaqfaSessionEntity> =
            sessions.filter { it.isActive == 1 }

        override suspend fun markSessionCompleted(id: Long, actualEndMs: Long, action: String) {
            markSessionCompletedBlocking(id, actualEndMs, action)
        }

        override fun markSessionCompletedBlocking(id: Long, actualEndMs: Long, action: String) {
            sessions.replaceAll {
                if (it.id == id && it.isActive == 1) {
                    it.copy(isActive = 0, actualEndAtTrustedMs = actualEndMs, endActionApplied = action)
                } else it
            }
        }

        override suspend fun markActiveSessionsCompletedForPackage(
            packageName: String,
            actualEndMs: Long,
            action: String
        ) {
            sessions.replaceAll {
                if (it.packageName == packageName && it.isActive == 1) {
                    it.copy(isActive = 0, actualEndAtTrustedMs = actualEndMs, endActionApplied = action)
                } else it
            }
        }

        override suspend fun markAllActiveSessionsCompleted(actualEndMs: Long, action: String) {
            sessions.replaceAll {
                if (it.isActive == 1) {
                    it.copy(isActive = 0, actualEndAtTrustedMs = actualEndMs, endActionApplied = action)
                } else it
            }
        }

        override suspend fun updatePlannedEnd(id: Long, newPlannedEndMs: Long, newDurationMinutes: Int) {
            sessions.replaceAll {
                if (it.id == id && it.isActive == 1) {
                    it.copy(plannedEndAtTrustedMs = newPlannedEndMs, durationMinutes = newDurationMinutes)
                } else it
            }
        }

        override fun getRecentSessions(limit: Int): Flow<List<WaqfaSessionEntity>> =
            flowOf(sessions.sortedByDescending { it.startedAtTrustedMs }.take(limit))

        override fun getAllSessionsFlow(): Flow<List<WaqfaSessionEntity>> =
            flowOf(sessions.sortedByDescending { it.startedAtTrustedMs })

        override suspend fun getTotalSessionCount(): Int = sessions.size

        override suspend fun deleteSessionsOlderThan(cutoffTimeMs: Long): Int {
            val before = sessions.size
            sessions.removeAll { it.startedAtTrustedMs < cutoffTimeMs && it.isActive == 0 }
            return before - sessions.size
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private class TestContext : ContextWrapper(null) {
        val startedIntents = mutableListOf<Intent>()
        private val prefsByName = mutableMapOf<String, InMemorySharedPreferences>()

        override fun getApplicationContext(): Context = this

        override fun getPackageName(): String = "com.drmohammed.antiporn"

        override fun getSystemService(name: String): Any? = null

        override fun getPackageManager(): PackageManager? = null

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            return prefsByName.getOrPut(name ?: "default") { InMemorySharedPreferences() }
        }

        override fun startActivity(intent: Intent?) {
            if (intent != null) {
                startedIntents.add(intent)
            }
        }
    }

    @org.junit.Before
    fun setUpTrustedTime() {
        TrustedTimeProvider.elapsedRealtimeProvider = { 100_000L }
        TrustedTimeProvider.wallTimeProvider = { 1_700_000_000_000L }
        TrustedTimeProvider.resetForTesting()
        CurfewAppResolver.elapsedRealtimeProvider = { 100_000L }
        CurfewAppResolver.invalidateCache()
    }

    @org.junit.After
    fun tearDownTrustedTime() {
        TrustedTimeProvider.resetForTesting()
        CurfewAppResolver.elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
        CurfewAppResolver.invalidateCache()
    }

    @Test
    fun `open session exit grace constant is 60 seconds`() {
        assertEquals(60_000L, WaqfaSessionManager.OPEN_SESSION_EXIT_GRACE_MS)
    }

    @Test
    fun `timed session stays active when foreground changes to another app or launcher`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val targetPkg = "com.google.android.youtube"

        manager.startSession(
            packageName = targetPkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Study",
            durationMinutes = 15
        )

        manager.onForegroundPackageChanged("com.other.app")
        delay(3_000L)
        assertTrue(manager.hasActiveValidSessionBlocking(targetPkg))

        manager.onForegroundPackageChanged("com.sec.android.app.launcher")
        delay(300L)
        assertTrue(manager.hasActiveValidSessionBlocking(targetPkg))
        assertNotNull(dao.getActiveSessionBlocking(targetPkg))
    }

    @Test
    fun `open session remains valid past 2_5s and cancels grace timer when returning to target`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val targetPkg = "com.google.android.youtube"

        manager.startSession(
            packageName = targetPkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Open study",
            durationMinutes = 0
        )

        manager.onForegroundPackageChanged("com.other.app")
        delay(3_000L)
        assertTrue(manager.hasActiveValidSessionBlocking(targetPkg))

        // Return to target before 60 seconds elapse -> grace job cancelled
        manager.onForegroundPackageChanged(targetPkg)
        delay(200L)
        assertTrue(manager.hasActiveValidSessionBlocking(targetPkg))
        assertNotNull(dao.getActiveSessionBlocking(targetPkg))
    }

    @Test
    fun `executeTimeout does not kick to home screen when target is not in foreground`() = runBlocking {
        val context = TestContext()
        val session = WaqfaSession(
            id = 1L,
            sessionId = "uuid-timeout-bg",
            packageName = "com.google.android.youtube",
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Study",
            durationMinutes = 10,
            startedAtTrustedMs = 1_000_000L,
            plannedEndAtTrustedMs = 1_600_000L,
            isActive = true
        )

        WaqfaReactionExecutor.executeTimeout(
            context = context,
            session = session,
            reactionType = WaqfaTimeoutReactionType.EXIT_ONLY,
            cooldownMinutes = 3,
            isTargetInForeground = false
        )
        assertTrue(context.startedIntents.isEmpty())
    }

    @Test
    fun `starting session for different app closes previous active session in repository`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.app.a"
        val pkgB = "com.app.b"

        manager.startSession(
            packageName = pkgA,
            appName = "App A",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task A",
            durationMinutes = 10
        )
        assertNotNull(dao.getActiveSessionBlocking(pkgA))

        manager.startSession(
            packageName = pkgB,
            appName = "App B",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task B",
            durationMinutes = 15
        )

        assertNull(dao.getActiveSessionBlocking(pkgA))
        assertFalse(manager.hasActiveValidSessionBlocking(pkgA))
        assertNotNull(dao.getActiveSessionBlocking(pkgB))
        assertTrue(manager.hasActiveValidSessionBlocking(pkgB))
    }
}
