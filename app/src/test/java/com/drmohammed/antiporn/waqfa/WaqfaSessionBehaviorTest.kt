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

        override suspend fun updateExtensionState(
            id: Long,
            newPlannedEndMs: Long,
            newDurationMinutes: Int,
            newRemainingActiveMs: Long,
            isExtended: Int
        ) {
            sessions.replaceAll {
                if (it.id == id && it.isActive == 1) {
                    it.copy(
                        plannedEndAtTrustedMs = newPlannedEndMs,
                        durationMinutes = newDurationMinutes,
                        remainingActiveMs = newRemainingActiveMs,
                        isExtended = isExtended
                    )
                } else it
            }
        }

        override suspend fun updateActiveBudgetState(
            id: Long,
            remainingActiveMs: Long,
            pausedAtTrustedMs: Long?,
            plannedEndAtTrustedMs: Long
        ) {
            sessions.replaceAll {
                if (it.id == id && it.isActive == 1) {
                    it.copy(
                        remainingActiveMs = remainingActiveMs,
                        pausedAtTrustedMs = pausedAtTrustedMs,
                        plannedEndAtTrustedMs = plannedEndAtTrustedMs
                    )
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
    fun `starting session for different app preserves previous timed session remaining budget instead of resetting it`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        manager.startSession(
            packageName = pkgA,
            appName = "PUBG",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Break",
            durationMinutes = 10
        )

        // Advance 9 minutes leaving 1 minute remaining for pkgA
        elapsed += 9 * 60_000L
        wall += 9 * 60_000L

        manager.onForegroundPackageChanged(pkgB)
        delay(200L)

        manager.startSession(
            packageName = pkgB,
            appName = "WhatsApp",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Message",
            durationMinutes = 5
        )

        assertNotNull(dao.getActiveSessionBlocking(pkgA))
        assertTrue(manager.hasActiveValidSessionBlocking(pkgA))
        val pausedA = manager.getActiveSession(pkgA)
        assertNotNull(pausedA)
        assertTrue(pausedA?.isPaused == true)
        assertEquals(60_000L, pausedA?.remainingActiveMs)

        val activeB = manager.getActiveSession(pkgB)
        assertNotNull(activeB)
        assertFalse(activeB?.isPaused == true)
        assertEquals(5 * 60_000L, activeB?.remainingActiveMs)

        // Return to pkgA -> pkgA resumes with 1 minute (not reset to 10m) and pkgB pauses
        elapsed += 60_000L
        wall += 60_000L
        manager.onForegroundPackageChanged(pkgA)
        delay(200L)

        val resumedA = manager.getActiveSession(pkgA)
        assertNotNull(resumedA)
        assertFalse(resumedA?.isPaused == true)
        assertEquals(60_000L, resumedA?.remainingActiveMs)

        val pausedB = manager.getActiveSession(pkgB)
        assertNotNull(pausedB)
        assertTrue(pausedB?.isPaused == true)
        assertEquals(4 * 60_000L, pausedB?.remainingActiveMs)
    }

    @Test
    fun `extendActiveSession with packageName extends only targeted session`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        manager.startSession(
            packageName = pkgA,
            appName = "PUBG",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task A",
            durationMinutes = 10
        )
        manager.startSession(
            packageName = pkgB,
            appName = "WhatsApp",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task B",
            durationMinutes = 10
        )

        val extended = manager.extendActiveSession(2, pkgA)
        assertTrue(extended)

        val sessionA = manager.getActiveSession(pkgA)
        val sessionB = manager.getActiveSession(pkgB)
        assertNotNull(sessionA)
        assertNotNull(sessionB)
        assertTrue(sessionA?.isExtended == true)
        assertEquals(12, sessionA?.durationMinutes)
        assertFalse(sessionB?.isExtended == true)
        assertEquals(10, sessionB?.durationMinutes)
    }

    @Test
    fun `cancelActiveSession cancels single package when specified and all packages on teardown`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        manager.startSession(
            packageName = pkgA,
            appName = "PUBG",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task A",
            durationMinutes = 10
        )
        manager.startSession(
            packageName = pkgB,
            appName = "WhatsApp",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task B",
            durationMinutes = 10
        )

        val cancelledB = manager.cancelActiveSession(
            endAction = WaqfaSession.ACTION_USER_EARLY_EXIT,
            expectedPackageName = pkgB
        )
        assertTrue(cancelledB)
        assertNull(manager.getActiveSession(pkgB))
        assertNull(dao.getActiveSessionBlocking(pkgB))
        assertNotNull(manager.getActiveSession(pkgA))
        assertNotNull(dao.getActiveSessionBlocking(pkgA))

        manager.startSession(
            packageName = pkgB,
            appName = "WhatsApp",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task B2",
            durationMinutes = 10
        )

        val cancelledAll = manager.cancelActiveSession(WaqfaSession.ACTION_USER_EARLY_EXIT)
        assertTrue(cancelledAll)
        assertNull(manager.getActiveSession(pkgA))
        assertNull(manager.getActiveSession(pkgB))
        assertNull(dao.getActiveSessionBlocking(pkgA))
        assertNull(dao.getActiveSessionBlocking(pkgB))
    }

    @Test
    fun `onScreenStateChanged pauses all active timed sessions without leaking timers`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        manager.startSession(
            packageName = pkgA,
            appName = "PUBG",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Split A",
            durationMinutes = 10
        )
        manager.startSession(
            packageName = pkgB,
            appName = "WhatsApp",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Split B",
            durationMinutes = 10
        )
        // Mark both as visible in split-screen/floating window so both are actively ticking
        manager.onForegroundPackageChanged(pkgB, visiblePackages = setOf(pkgA, pkgB))
        delay(200L)

        elapsed += 2 * 60_000L
        wall += 2 * 60_000L

        manager.onScreenStateChanged(false)
        delay(200L)

        val sessionA = manager.getActiveSession(pkgA)
        val sessionB = manager.getActiveSession(pkgB)
        assertNotNull(sessionA)
        assertNotNull(sessionB)
        assertTrue(sessionA?.isPaused == true)
        assertTrue(sessionB?.isPaused == true)
        assertEquals(8 * 60_000L, sessionA?.remainingActiveMs)
        assertEquals(8 * 60_000L, sessionB?.remainingActiveMs)
    }

    @Test
    fun `init restores multiple non-expired active sessions from repository`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val now = TrustedTimeProvider.currentTimeMillis(context)
        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        dao.insertSessionBlocking(
            WaqfaSessionEntity(
                sessionUuid = "uuid-restore-a",
                packageName = pkgA,
                appName = "PUBG",
                intentType = WaqfaIntentType.PURPOSEFUL.name,
                reasonOrFeeling = "Restore A",
                durationMinutes = 10,
                startedAtTrustedMs = now - 60_000L,
                plannedEndAtTrustedMs = now + 9 * 60_000L,
                isActive = 1,
                remainingActiveMs = 9 * 60_000L
            )
        )
        dao.insertSessionBlocking(
            WaqfaSessionEntity(
                sessionUuid = "uuid-restore-b",
                packageName = pkgB,
                appName = "WhatsApp",
                intentType = WaqfaIntentType.PURPOSEFUL.name,
                reasonOrFeeling = "Restore B",
                durationMinutes = 5,
                startedAtTrustedMs = now - 30_000L,
                plannedEndAtTrustedMs = now + 4 * 60_000L,
                isActive = 1,
                remainingActiveMs = 4 * 60_000L,
                pausedAtTrustedMs = now - 10_000L
            )
        )

        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        assertTrue(manager.hasActiveValidSessionBlocking(pkgA))
        assertTrue(manager.hasActiveValidSessionBlocking(pkgB))
    }

    @Test
    fun `timed session pauses on app exit and preserves remaining active time on resume`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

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
            durationMinutes = 10
        )

        // Advance 3 minutes while inside target app
        elapsed += 3 * 60_000L
        wall += 3 * 60_000L

        manager.onForegroundPackageChanged("com.other.app")
        delay(200L)

        val paused = manager.getActiveSession()
        assertNotNull(paused)
        assertTrue(paused?.isPaused == true)
        assertEquals(7 * 60_000L, paused?.remainingActiveMs)

        // Advance 10 minutes outside app -> time must NOT drain
        elapsed += 10 * 60_000L
        wall += 10 * 60_000L

        manager.onForegroundPackageChanged(targetPkg)
        delay(200L)

        val resumed = manager.getActiveSession()
        assertNotNull(resumed)
        assertFalse(resumed?.isPaused == true)
        assertEquals(7 * 60_000L, resumed?.remainingActiveMs)
        val expectedNow = TrustedTimeProvider.currentTimeMillis(context)
        assertEquals(expectedNow + 7 * 60_000L, resumed?.plannedEndAtTrustedMs)
    }

    @Test
    fun `timed session pauses on screen off and does not drain while screen is off`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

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
            durationMinutes = 10
        )

        elapsed += 2 * 60_000L
        wall += 2 * 60_000L

        manager.onScreenStateChanged(false)
        delay(200L)

        elapsed += 5 * 60_000L
        wall += 5 * 60_000L

        val session = manager.getActiveSession()
        assertNotNull(session)
        assertTrue(session?.isPaused == true)
        assertEquals(8 * 60_000L, session?.remainingActiveMs)
    }

    @Test
    fun `paused timed session expires after 30 minutes of idle time`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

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
            durationMinutes = 10
        )

        manager.onForegroundPackageChanged("com.other.app")
        delay(200L)

        // Advance 31 minutes while paused
        elapsed += 31 * 60_000L
        wall += 31 * 60_000L

        assertFalse(manager.hasActiveValidSessionBlocking(targetPkg))
    }

    @Test
    fun `extended flag persists across repository reload`() = runBlocking {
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
            durationMinutes = 10
        )

        val extended = manager.extendActiveSession(2)
        assertTrue(extended)
        assertEquals(1, dao.getActiveSessionBlocking(targetPkg)?.isExtended)
    }

    @Test
    fun `timed session does not pause while target remains visible in split-screen visiblePackages`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val pkgA = "com.google.android.youtube"

        manager.startSession(
            packageName = pkgA,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Split screen study",
            durationMinutes = 10
        )

        manager.onForegroundPackageChanged("com.other.app", visiblePackages = setOf("com.other.app", pkgA))
        delay(200L)

        val session = manager.getActiveSession()
        assertNotNull(session)
        assertFalse(session?.isPaused == true)
    }

    @Test
    fun `paused idle expiry constant remains 30 minutes`() {
        assertEquals(30L * 60_000L, WaqfaSession.DEFAULT_PAUSED_IDLE_EXPIRY_MS)
    }

    @Test
    fun `onPausedSessionIdleExpired closes session and clears activeSession after 30 minutes`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val targetPkg = "com.google.android.youtube"

        val started = manager.startSession(
            packageName = targetPkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Study",
            durationMinutes = 10
        )

        manager.onForegroundPackageChanged("com.other.app")
        delay(200L)

        elapsed += 31 * 60_000L
        wall += 31 * 60_000L

        manager.onPausedSessionIdleExpired(targetPkg, started.id)

        assertNull(manager.getActiveSession())
        val stored = dao.sessions.firstOrNull { it.id == started.id }
        assertNotNull(stored)
        assertEquals(0, stored?.isActive)
        assertEquals(WaqfaSession.ACTION_IDLE_EXPIRED, stored?.endActionApplied)
    }

    @Test
    fun `onPausedSessionIdleExpired ignores alarm fired before 30 minutes`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val targetPkg = "com.google.android.youtube"

        val started = manager.startSession(
            packageName = targetPkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Study",
            durationMinutes = 10
        )

        manager.onForegroundPackageChanged("com.other.app")
        delay(200L)

        elapsed += 10 * 60_000L
        wall += 10 * 60_000L

        manager.onPausedSessionIdleExpired(targetPkg, started.id)

        val active = manager.getActiveSession()
        assertNotNull(active)
        assertTrue(active?.isPaused == true)
    }

    @Test
    fun `onPausedSessionIdleExpired ignores alarm when session was resumed`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val targetPkg = "com.google.android.youtube"

        val started = manager.startSession(
            packageName = targetPkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Study",
            durationMinutes = 10
        )

        manager.onForegroundPackageChanged("com.other.app")
        delay(200L)
        manager.onForegroundPackageChanged(targetPkg)
        delay(200L)

        elapsed += 2 * 60_000L
        wall += 2 * 60_000L

        manager.onPausedSessionIdleExpired(targetPkg, started.id)

        val active = manager.getActiveSession()
        assertNotNull(active)
        assertFalse(active?.isPaused == true)
    }

    @Test
    fun `cancelActiveSession with requirePaused ignores resumed or mismatched session`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val targetPkg = "com.google.android.youtube"

        val started = manager.startSession(
            packageName = targetPkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Study",
            durationMinutes = 10
        )

        // Active (unpaused) session should not be cancelled by requirePaused = true
        assertFalse(
            manager.cancelActiveSession(
                endAction = WaqfaSession.ACTION_USER_EARLY_EXIT,
                expectedPackageName = targetPkg,
                expectedSessionId = started.id,
                requirePaused = true
            )
        )
        assertNotNull(manager.getActiveSession())

        // Pause the session
        manager.onForegroundPackageChanged("com.other.app")
        delay(200L)

        // Mismatched sessionId or packageName should not cancel
        assertFalse(
            manager.cancelActiveSession(
                endAction = WaqfaSession.ACTION_USER_EARLY_EXIT,
                expectedPackageName = targetPkg,
                expectedSessionId = started.id + 999L,
                requirePaused = true
            )
        )
        assertFalse(
            manager.cancelActiveSession(
                endAction = WaqfaSession.ACTION_USER_EARLY_EXIT,
                expectedPackageName = "com.other.app",
                expectedSessionId = started.id,
                requirePaused = true
            )
        )
        assertNotNull(manager.getActiveSession())

        // Matching paused session should cancel cleanly
        assertTrue(
            manager.cancelActiveSession(
                endAction = WaqfaSession.ACTION_USER_EARLY_EXIT,
                expectedPackageName = targetPkg,
                expectedSessionId = started.id,
                requirePaused = true
            )
        )
        assertNull(manager.getActiveSession())
    }

    @Test
    fun `extendActiveSession returns false for inactive or blank package without extending another app`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        val sessionA = manager.startSession(
            packageName = pkgA,
            appName = "PUBG",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Task A",
            durationMinutes = 10
        )

        assertFalse(manager.extendActiveSession(2, pkgB))
        assertFalse(manager.extendActiveSession(2, "   "))
        assertFalse(manager.extendActiveSession(2, pkgA, expectedSessionId = sessionA.id + 999L))

        val unchanged = manager.getActiveSession(pkgA)
        assertNotNull(unchanged)
        assertFalse(unchanged?.isExtended == true)
        assertEquals(10, unchanged?.durationMinutes)

        assertTrue(manager.extendActiveSession(2, pkgA, expectedSessionId = sessionA.id))
        assertTrue(manager.getActiveSession(pkgA)?.isExtended == true)
        assertEquals(12, manager.getActiveSession(pkgA)?.durationMinutes)
    }

    @Test
    fun `onSessionTimeout ignores stale sessionId and does not kill replacement session`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val pkg = "com.google.android.youtube"

        val first = manager.startSession(
            packageName = pkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "First",
            durationMinutes = 5
        )
        val second = manager.startSession(
            packageName = pkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Second",
            durationMinutes = 10
        )

        elapsed += 11 * 60_000L
        wall += 11 * 60_000L

        manager.onSessionTimeout(pkg, first.id)

        val stillActive = manager.getActiveSession(pkg)
        assertNotNull(stillActive)
        assertEquals(second.id, stillActive?.id)
    }

    @Test
    fun `onSessionTimeout ignores premature alarm when session was extended`() = runBlocking {
        var elapsed = 100_000L
        var wall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { elapsed }
        TrustedTimeProvider.wallTimeProvider = { wall }
        TrustedTimeProvider.resetForTesting()

        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)
        val pkg = "com.google.android.youtube"

        val started = manager.startSession(
            packageName = pkg,
            appName = "YouTube",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "Study",
            durationMinutes = 5
        )

        elapsed += 4 * 60_000L
        wall += 4 * 60_000L
        assertTrue(manager.extendActiveSession(2, pkg, started.id))

        // Old 5m alarm fires at T+5m, but session is extended to T+7m
        elapsed += 60_000L
        wall += 60_000L
        manager.onSessionTimeout(pkg, started.id)

        val active = manager.getActiveSession(pkg)
        assertNotNull(active)
        assertEquals(started.id, active?.id)
        assertTrue(active?.isExtended == true)
    }

    @Test
    fun `cancelActiveSession with requirePaused and null package cancels only paused sessions`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        manager.startSession(
            packageName = pkgA,
            appName = "PUBG",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "A",
            durationMinutes = 10
        )
        // Pause pkgA by switching to pkgB, then start pkgB (unpaused)
        manager.onForegroundPackageChanged(pkgB)
        delay(200L)
        manager.startSession(
            packageName = pkgB,
            appName = "WhatsApp",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "B",
            durationMinutes = 10
        )

        assertTrue(
            manager.cancelActiveSession(
                endAction = WaqfaSession.ACTION_USER_EARLY_EXIT,
                expectedPackageName = null,
                expectedSessionId = 0L,
                requirePaused = true
            )
        )
        assertNull(manager.getActiveSession(pkgA))
        assertNotNull(manager.getActiveSession(pkgB))
    }

    @Test
    fun `init keeps latest valid session per package and closes expired and duplicate rows asynchronously`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val now = TrustedTimeProvider.currentTimeMillis(context)
        val pkgA = "com.tencent.ig"
        val pkgExpired = "com.expired.app"

        val olderId = dao.insertSessionBlocking(
            WaqfaSessionEntity(
                sessionUuid = "uuid-dup-old",
                packageName = pkgA,
                appName = "PUBG",
                intentType = WaqfaIntentType.PURPOSEFUL.name,
                reasonOrFeeling = "Old",
                durationMinutes = 10,
                startedAtTrustedMs = now - 120_000L,
                plannedEndAtTrustedMs = now + 8 * 60_000L,
                isActive = 1,
                remainingActiveMs = 8 * 60_000L
            )
        )
        val newerId = dao.insertSessionBlocking(
            WaqfaSessionEntity(
                sessionUuid = "uuid-dup-new",
                packageName = pkgA,
                appName = "PUBG",
                intentType = WaqfaIntentType.PURPOSEFUL.name,
                reasonOrFeeling = "New",
                durationMinutes = 10,
                startedAtTrustedMs = now - 30_000L,
                plannedEndAtTrustedMs = now + 9 * 60_000L,
                isActive = 1,
                remainingActiveMs = 9 * 60_000L
            )
        )
        val expiredId = dao.insertSessionBlocking(
            WaqfaSessionEntity(
                sessionUuid = "uuid-expired",
                packageName = pkgExpired,
                appName = "Expired",
                intentType = WaqfaIntentType.PURPOSEFUL.name,
                reasonOrFeeling = "Expired",
                durationMinutes = 5,
                startedAtTrustedMs = now - 10 * 60_000L,
                plannedEndAtTrustedMs = now - 5 * 60_000L,
                isActive = 1,
                remainingActiveMs = 5 * 60_000L
            )
        )

        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        assertEquals(newerId, manager.getActiveSession(pkgA)?.id)
        assertNull(manager.getActiveSession(pkgExpired))

        delay(200L)
        assertEquals(0, dao.sessions.first { it.id == olderId }.isActive)
        assertEquals(0, dao.sessions.first { it.id == expiredId }.isActive)
        assertEquals(1, dao.sessions.first { it.id == newerId }.isActive)
    }

    @Test
    fun `startSession directly pauses non-visible previous timed session without prior foreground event`() = runBlocking {
        val context = TestContext()
        val dao = InMemoryWaqfaDao()
        val repository = WaqfaRepository(dao, context)
        val manager = WaqfaSessionManager(context, repository)

        val pkgA = "com.tencent.ig"
        val pkgB = "com.whatsapp"

        manager.startSession(
            packageName = pkgA,
            appName = "PUBG",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "A",
            durationMinutes = 10
        )
        manager.startSession(
            packageName = pkgB,
            appName = "WhatsApp",
            intentType = WaqfaIntentType.PURPOSEFUL,
            reasonOrFeeling = "B",
            durationMinutes = 5
        )

        assertTrue(manager.getActiveSession(pkgA)?.isPaused == true)
        assertFalse(manager.getActiveSession(pkgB)?.isPaused == true)
    }
}
