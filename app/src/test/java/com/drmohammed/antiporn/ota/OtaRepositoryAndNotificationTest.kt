package com.drmohammed.antiporn.ota

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import com.drmohammed.antiporn.ota.notification.OtaNotificationManager
import com.drmohammed.antiporn.ota.repository.OtaRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OtaRepositoryAndNotificationTest {

    @Test
    fun testNotificationChannelId() {
        assertEquals("antiporn_ota_updates", OtaNotificationManager.CHANNEL_ID)
    }

    @Test
    fun testOtaUpdateState_instances() {
        val idle = OtaUpdateState.Idle
        assertEquals(OtaUpdateState.Idle, idle)

        val checking = OtaUpdateState.Checking
        assertEquals(OtaUpdateState.Checking, checking)

        val noUpdate = OtaUpdateState.NoUpdateAvailable(10L, "1.2.0")
        assertEquals(10L, noUpdate.currentVersionCode)
        assertEquals("1.2.0", noUpdate.currentVersionName)

        val info = OtaVersionInfo(
            versionCode = 11L,
            versionName = "1.2.1",
            minSupportedVersion = 5L,
            apkFileName = "app-release.apk",
            downloadUrl = "https://example.com/app.apk",
            fileSizeBytes = 50_000_000L
        )

        val updateAvailable = OtaUpdateState.UpdateAvailable(info)
        assertEquals(11L, updateAvailable.info.versionCode)

        val downloading = OtaUpdateState.Downloading(50, 25_000_000L, 50_000_000L)
        assertEquals(50, downloading.progressPercent)
        assertEquals(25_000_000L, downloading.downloadedBytes)

        val verifying = OtaUpdateState.Verifying
        assertEquals(OtaUpdateState.Verifying, verifying)

        val dummyFile = File("test.apk")
        val ready = OtaUpdateState.ReadyToInstall(dummyFile, info)
        assertEquals(dummyFile, ready.apkFile)

        val installing = OtaUpdateState.Installing
        assertEquals(OtaUpdateState.Installing, installing)

        val pendingIntent = Intent("com.example.TEST_ACTION")
        val pendingUserAction = OtaUpdateState.PendingUserAction(pendingIntent, "1.99.4", true)
        assertEquals(pendingIntent, pendingUserAction.actionIntent)
        assertEquals("1.99.4", pendingUserAction.versionName)
        assertTrue(pendingUserAction.isFallbackAfterFailure)

        val error = OtaUpdateState.Error("Failed", IllegalStateException("Disk full"))
        assertEquals("Failed", error.message)
        assertTrue(error.cause is IllegalStateException)
    }

    @Test
    fun testOtaVersionInfo_isNewerThan() {
        val info = OtaVersionInfo(
            versionCode = 15L,
            versionName = "1.5.0",
            minSupportedVersion = 10L,
            apkFileName = "release.apk",
            downloadUrl = "https://example.com/release.apk",
            fileSizeBytes = 12345L
        )

        assertTrue(info.isNewerThan(14L))
        assertFalse(info.isNewerThan(15L))
        assertFalse(info.isNewerThan(16L))

        assertTrue(info.isMandatoryFor(9L))
        assertFalse(info.isMandatoryFor(10L))
        assertFalse(info.isMandatoryFor(12L))
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testPurgeOtaCache_cleansObsoleteApksAndTmpFiles() {
        val cacheDir = tempFolder.newFolder("cache")
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }

        val apk20 = File(otaDir, "antiporn_update_20.apk").apply { writeText("dummy apk 20") }
        val apk21 = File(otaDir, "antiporn_update_21.apk").apply { writeText("dummy apk 21") }
        val tmpFile = File(otaDir, "antiporn_update_22.apk.tmp").apply { writeText("dummy tmp") }
        val notesFile = File(otaDir, "notes.txt").apply { writeText("keep me") }

        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = cacheDir
        }

        val otaRepo = OtaRepository(fakeContext)
        val deletedCount = otaRepo.purgeOtaCache(fakeContext)

        assertEquals(3, deletedCount)
        assertFalse(apk20.exists())
        assertFalse(apk21.exists())
        assertFalse(tmpFile.exists())
        assertTrue(notesFile.exists())
    }

    @Test
    fun testPurgeOtaCache_withExcludeVersionCode_preservesTargetApk() {
        val cacheDir = tempFolder.newFolder("cache_exclude")
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }

        val apk20 = File(otaDir, "antiporn_update_20.apk").apply { writeText("dummy apk 20") }
        val apk21 = File(otaDir, "antiporn_update_21.apk").apply { writeText("dummy apk 21") }
        val tmp21 = File(otaDir, "antiporn_update_21.apk.tmp").apply { writeText("dummy tmp 21") }
        val tmpFile = File(otaDir, "download.tmp").apply { writeText("dummy tmp") }

        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = cacheDir
        }

        val otaRepo = OtaRepository(fakeContext)
        val deletedCount = otaRepo.purgeOtaCache(fakeContext, excludeVersionCode = 21L)

        assertEquals(2, deletedCount)
        assertFalse(apk20.exists())
        assertTrue(apk21.exists())
        assertTrue(tmp21.exists())
        assertFalse(tmpFile.exists())
    }

    @Test
    fun testPurgeOtaCache_whenOtaDirDoesNotExist_returnsZero() {
        val emptyCacheDir = tempFolder.newFolder("empty_cache")
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = emptyCacheDir
        }

        val otaRepo = OtaRepository(fakeContext)
        val deletedCount = otaRepo.purgeOtaCache(fakeContext)

        assertEquals(0, deletedCount)
    }

    @Test
    fun testSelectLatestVersion_prefersNewerStableOverOlderBeta() {
        val stable = OtaVersionInfo(43L, "1.99.3", 1L, "stable.apk", "https://example.com/s.apk", 100L)
        val beta = OtaVersionInfo(42L, "1.99.3-beta.2", 1L, "beta.apk", "https://example.com/b.apk", 100L)

        val selected = OtaRepository.selectLatestVersion(Result.success(stable), Result.success(beta))
        assertTrue(selected.isSuccess)
        assertEquals(43L, selected.getOrThrow().versionCode)
        assertEquals("1.99.3", selected.getOrThrow().versionName)
    }

    @Test
    fun testSelectLatestVersion_prefersNewerBetaOverOlderStable() {
        val stable = OtaVersionInfo(43L, "1.99.3", 1L, "stable.apk", "https://example.com/s.apk", 100L)
        val beta = OtaVersionInfo(44L, "1.99.4-beta.1", 1L, "beta.apk", "https://example.com/b.apk", 100L)

        val selected = OtaRepository.selectLatestVersion(Result.success(stable), Result.success(beta))
        assertTrue(selected.isSuccess)
        assertEquals(44L, selected.getOrThrow().versionCode)
        assertEquals("1.99.4-beta.1", selected.getOrThrow().versionName)
    }

    @Test
    fun testSelectLatestVersion_prefersStableOnEqualVersionCode() {
        val stable = OtaVersionInfo(43L, "1.99.3", 1L, "stable.apk", "https://example.com/s.apk", 100L)
        val beta = OtaVersionInfo(43L, "1.99.3-beta.3", 1L, "beta.apk", "https://example.com/b.apk", 100L)

        val selected = OtaRepository.selectLatestVersion(Result.success(stable), Result.success(beta))
        assertTrue(selected.isSuccess)
        assertEquals("1.99.3", selected.getOrThrow().versionName)
    }

    @Test
    fun testSelectLatestVersion_fallsBackWhenOneChannelFails() {
        val stable = OtaVersionInfo(43L, "1.99.3", 1L, "stable.apk", "https://example.com/s.apk", 100L)
        val beta = OtaVersionInfo(44L, "1.99.4-beta.1", 1L, "beta.apk", "https://example.com/b.apk", 100L)
        val err = Result.failure<OtaVersionInfo>(RuntimeException("Network error"))

        assertEquals(43L, OtaRepository.selectLatestVersion(Result.success(stable), err).getOrThrow().versionCode)
        assertEquals(44L, OtaRepository.selectLatestVersion(err, Result.success(beta)).getOrThrow().versionCode)
        assertTrue(OtaRepository.selectLatestVersion(err, err).isFailure)
    }

    @Test
    fun testCheckForUpdates_doesNotClobberPendingUserAction() {
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val otaRepo = OtaRepository(fakeContext)
        com.drmohammed.antiporn.ota.receiver.OtaInstallReceiver.statusListener?.onPendingUserAction(
            Intent("com.example.CONFIRM"),
            "1.99.5"
        )
        assertTrue(otaRepo.updateState.value is OtaUpdateState.PendingUserAction)

        val result = kotlinx.coroutines.runBlocking { otaRepo.checkForUpdates(fakeContext) }
        assertTrue(result.isSuccess)
        assertTrue(otaRepo.updateState.value is OtaUpdateState.PendingUserAction)
    }

    @Test
    fun testNotificationRepository_deleteByDedupKeys_removesMatchingEntriesOnly() {
        val fakeDao = object : com.drmohammed.antiporn.data.local.db.dao.InAppNotificationDao {
            private val items = mutableListOf<com.drmohammed.antiporn.data.local.db.entity.InAppNotificationEntity>()
            private var nextId = 1L

            override suspend fun insertOrReplace(
                notification: com.drmohammed.antiporn.data.local.db.entity.InAppNotificationEntity
            ): Long {
                val id = if (notification.id > 0L) notification.id else nextId++
                items.removeAll { it.id == id }
                items.add(notification.copy(id = id))
                return id
            }

            override suspend fun getAllNotifications(limit: Int) = items.take(limit)

            override fun observeAllNotifications(limit: Int) =
                kotlinx.coroutines.flow.flowOf(items.take(limit))

            override suspend fun getUnreadCount() = items.count { !it.isRead }

            override fun observeUnreadCount() =
                kotlinx.coroutines.flow.flowOf(items.count { !it.isRead })

            override suspend fun getImportantUnreadCount() =
                items.count { !it.isRead && it.importance >= 2 }

            override fun observeImportantUnreadCount() =
                kotlinx.coroutines.flow.flowOf(items.count { !it.isRead && it.importance >= 2 })

            override suspend fun deleteByDedupKeyPrefixPattern(prefixPattern: String): Int {
                val rawPrefix = prefixPattern
                    .removeSuffix("%")
                    .replace("\\_", "_")
                    .replace("\\%", "%")
                    .replace("\\\\", "\\")
                val before = items.size
                items.removeAll { it.dedupKey?.startsWith(rawPrefix) == true }
                return before - items.size
            }

            override suspend fun getByDedupKey(dedupKey: String) =
                items.firstOrNull { it.dedupKey == dedupKey }

            override fun getByDedupKeyBlocking(dedupKey: String) =
                items.firstOrNull { it.dedupKey == dedupKey }

            override suspend fun markAsRead(id: Long) = 0

            override suspend fun markAllAsRead() = 0

            override suspend fun deleteById(id: Long): Int {
                val removed = items.removeAll { it.id == id }
                return if (removed) 1 else 0
            }

            override suspend fun clearAll(): Int {
                val count = items.size
                items.clear()
                return count
            }

            override suspend fun getTotalCount() = items.size

            override suspend fun deleteOlderThan(olderThanMs: Long) = 0

            override suspend fun deleteOldest(count: Int) = 0
        }

        val repo = com.drmohammed.antiporn.notification.repository.NotificationRepository(
            notificationDao = fakeDao,
            repositoryScope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()
            )
        )

        kotlinx.coroutines.runBlocking {
            fakeDao.insertOrReplace(
                com.drmohammed.antiporn.data.local.db.entity.InAppNotificationEntity(
                    dedupKey = "ota_download_failed_51",
                    category = "ota",
                    title = "Failed",
                    message = "Timeout",
                    timestamp = 1000L
                )
            )
            fakeDao.insertOrReplace(
                com.drmohammed.antiporn.data.local.db.entity.InAppNotificationEntity(
                    dedupKey = "ota_success_1.99.6-beta.1",
                    category = "ota",
                    title = "Success",
                    message = "Updated",
                    timestamp = 2000L
                )
            )

            val deleted = repo.deleteByDedupKeys(
                listOf("ota_download_failed_51", "ota_install_failed_51", " ")
            )

            assertEquals(1, deleted)
            assertFalse(repo.hasNotificationWithDedupKey("ota_download_failed_51"))
            assertTrue(repo.hasNotificationWithDedupKey("ota_success_1.99.6-beta.1"))
        }
    }

    @Test
    fun testShouldPostDownloadFailureToNotificationCenter() {
        assertFalse(
            OtaRepository.shouldPostDownloadFailureToNotificationCenter(
                showNotification = false,
                error = java.net.SocketTimeoutException("timeout")
            )
        )
        assertTrue(
            OtaRepository.shouldPostDownloadFailureToNotificationCenter(
                showNotification = true,
                error = java.net.SocketTimeoutException("timeout")
            )
        )
        assertTrue(
            OtaRepository.shouldPostDownloadFailureToNotificationCenter(
                showNotification = false,
                error = IllegalStateException("corrupt")
            )
        )
    }

    @Test
    fun testOtaInstallCompletionTracker_preOtaVpnStatePersistence() {
        val prefsMap = mutableMapOf<String, Any?>()
        val fakePrefs = object : android.content.SharedPreferences {
            override fun getAll(): MutableMap<String, *> = prefsMap
            override fun getString(key: String?, defValue: String?): String? = prefsMap[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = prefsMap[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = prefsMap[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = prefsMap[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = prefsMap[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = prefsMap.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = apply { if (key != null) prefsMap[key] = value }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = apply { if (key != null) prefsMap[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) prefsMap[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) prefsMap[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) prefsMap[key] = value }
                override fun remove(key: String?) = apply { if (key != null) prefsMap.remove(key) }
                override fun clear() = apply { prefsMap.clear() }
                override fun commit(): Boolean = true
                override fun apply() {}
            }
            override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = fakePrefs
        }

        assertFalse(com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.hasPendingInstall(fakeContext))
        com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.recordPendingInstall(
            fakeContext, 199L, "1.99.9", "/tmp/update.apk", false
        )
        assertTrue(com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.hasPendingInstall(fakeContext))

        com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.savePreOtaVpnState(
            fakeContext, pendingRestore = true, hadAlwaysOn = true, pausedAtMs = 42_000L
        )
        val saved = com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.getPreOtaVpnState(fakeContext)
        assertTrue(saved.pendingRestore)
        assertTrue(saved.hadAlwaysOn)
        assertEquals(42_000L, saved.pausedAtMs)

        com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.clearPreOtaVpnState(fakeContext)
        val cleared = com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.getPreOtaVpnState(fakeContext)
        assertFalse(cleared.pendingRestore)
        assertFalse(cleared.hadAlwaysOn)
        assertEquals(0L, cleared.pausedAtMs)

        com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.clearPendingInstall(fakeContext)
        assertFalse(com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.hasPendingInstall(fakeContext))
    }

    @Test
    fun testOtaRepository_backgroundCheckCooldownGate() {
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        var nowMs = 50_000L
        val repo = OtaRepository(fakeContext).apply {
            elapsedClockMs = { nowMs }
        }

        // Before any failure, background checks are not in cooldown.
        assertFalse(repo.isBackgroundCheckInCooldown(isBackground = true))

        // Record a failed check at t = 50_000ms.
        repo.lastFailedCheckElapsedMs = 50_000L

        // Within 10_000ms cooldown: background check is suppressed, foreground check bypasses.
        nowMs = 59_999L
        assertTrue(repo.isBackgroundCheckInCooldown(isBackground = true))
        assertFalse(repo.isBackgroundCheckInCooldown(isBackground = false))

        // Once 10_000ms has elapsed: background check resumes.
        nowMs = 60_000L
        assertFalse(repo.isBackgroundCheckInCooldown(isBackground = true))
    }

    @Test
    fun testVerificationFailureStore_quarantineRespects12hAndInvalidatesOnVersionOrHashChange() {
        val cooldown = com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.DEFAULT_COOLDOWN_MS
        val record = com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.FailureRecord(
            versionCode = 68L,
            expectedSha256 = "abc123",
            reason = "UNTRUSTED_SIGNER_CERT",
            failedAtMs = 1_000_000L
        )

        assertTrue(
            com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.isQuarantined(
                record = record,
                targetVersionCode = 68L,
                targetSha256 = "ABC123",
                nowMs = 1_000_000L + cooldown - 1L
            )
        )
        assertFalse(
            com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.isQuarantined(
                record = record,
                targetVersionCode = 68L,
                targetSha256 = "abc123",
                nowMs = 1_000_000L + cooldown
            )
        )
        assertFalse(
            com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.isQuarantined(
                record = record,
                targetVersionCode = 69L,
                targetSha256 = "abc123",
                nowMs = 1_000_000L + 5_000L
            )
        )
        assertFalse(
            com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.isQuarantined(
                record = record,
                targetVersionCode = 68L,
                targetSha256 = "differenthash",
                nowMs = 1_000_000L + 5_000L
            )
        )
        // Minor backward clock rollback should keep quarantine active instead of failing open
        assertTrue(
            com.drmohammed.antiporn.ota.repository.OtaVerificationFailureStore.isQuarantined(
                record = record,
                targetVersionCode = 68L,
                targetSha256 = "abc123",
                nowMs = 1_000_000L - 60_000L
            )
        )
    }

    @Test
    fun testOtaUpdateWorker_shouldRetryOnlyTransientIoAndCorruptionErrors() {
        assertTrue(com.drmohammed.antiporn.work.OtaUpdateWorker.shouldRetryFailure(java.io.IOException("reset")))
        assertTrue(com.drmohammed.antiporn.work.OtaUpdateWorker.shouldRetryFailure(java.net.SocketTimeoutException("timeout")))
        assertTrue(
            com.drmohammed.antiporn.work.OtaUpdateWorker.shouldRetryFailure(
                RuntimeException("wrapped", java.io.IOException("reset"))
            )
        )
        assertTrue(
            com.drmohammed.antiporn.work.OtaUpdateWorker.shouldRetryFailure(
                IllegalStateException("APK integrity check failed (SHA256_MISMATCH)")
            )
        )
        assertFalse(
            com.drmohammed.antiporn.work.OtaUpdateWorker.shouldRetryFailure(
                java.io.IOException("APK download failed (HTTP 404: Not Found)")
            )
        )
        assertFalse(
            com.drmohammed.antiporn.work.OtaUpdateWorker.shouldRetryFailure(
                IllegalStateException("APK integrity check failed (UNTRUSTED_SIGNER_CERT)")
            )
        )
        assertFalse(com.drmohammed.antiporn.work.OtaUpdateWorker.shouldRetryFailure(null))
    }
}
