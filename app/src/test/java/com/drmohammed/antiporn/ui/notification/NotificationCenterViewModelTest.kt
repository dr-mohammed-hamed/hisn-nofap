package com.drmohammed.antiporn.ui.notification

import com.drmohammed.antiporn.data.local.db.dao.InAppNotificationDao
import com.drmohammed.antiporn.data.local.db.entity.InAppNotificationEntity
import com.drmohammed.antiporn.notification.model.InAppNotification
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class NotificationCenterViewModelTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private lateinit var testScope: CoroutineScope
    private lateinit var fakeDao: FakeDao
    private lateinit var repository: NotificationRepository

    @Before
    fun setUp() {
        testScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        fakeDao = FakeDao()
        repository = NotificationRepository(fakeDao, testScope)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    private fun utcTime(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long {
        return Calendar.getInstance(utc).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun testBuildGroupedFeed_bucketsIntoTodayYesterdayEarlier() {
        val nowMs = utcTime(2026, Calendar.DECEMBER, 22, 15, 0)
        val todayItem = InAppNotification(
            id = 1L,
            category = NotificationCategory.APPROVALS,
            title = "Today",
            message = "Today msg",
            timestamp = utcTime(2026, Calendar.DECEMBER, 22, 9, 0)
        )
        val yesterdayItem = InAppNotification(
            id = 2L,
            category = NotificationCategory.GUARDIAN,
            title = "Yesterday",
            message = "Yesterday msg",
            timestamp = utcTime(2026, Calendar.DECEMBER, 21, 20, 0)
        )
        val earlierItem = InAppNotification(
            id = 3L,
            category = NotificationCategory.SYSTEM,
            title = "Earlier",
            message = "Earlier msg",
            timestamp = utcTime(2026, Calendar.DECEMBER, 18, 12, 0)
        )

        val feed = NotificationCenterViewModel.buildGroupedFeed(
            items = listOf(todayItem, yesterdayItem, earlierItem),
            nowMs = nowMs,
            timeZone = utc
        )

        assertEquals(6, feed.size)
        assertEquals(NotificationFeedItem.SectionHeader(NotificationTimeBucket.TODAY), feed[0])
        assertEquals(NotificationFeedItem.Entry(todayItem), feed[1])
        assertEquals(NotificationFeedItem.SectionHeader(NotificationTimeBucket.YESTERDAY), feed[2])
        assertEquals(NotificationFeedItem.Entry(yesterdayItem), feed[3])
        assertEquals(NotificationFeedItem.SectionHeader(NotificationTimeBucket.EARLIER), feed[4])
        assertEquals(NotificationFeedItem.Entry(earlierItem), feed[5])
    }

    @Test
    fun testBuildGroupedFeed_omitsEmptyBuckets() {
        val nowMs = utcTime(2026, Calendar.DECEMBER, 22, 15, 0)
        val earlierItem = InAppNotification(
            id = 3L,
            category = NotificationCategory.SYSTEM,
            title = "Earlier",
            message = "Earlier msg",
            timestamp = utcTime(2026, Calendar.DECEMBER, 18, 12, 0)
        )

        val feed = NotificationCenterViewModel.buildGroupedFeed(
            items = listOf(earlierItem),
            nowMs = nowMs,
            timeZone = utc
        )

        assertEquals(2, feed.size)
        assertEquals(NotificationFeedItem.SectionHeader(NotificationTimeBucket.EARLIER), feed[0])
        assertEquals(NotificationFeedItem.Entry(earlierItem), feed[1])
    }

    @Test
    fun testUnreadOnlyFilter_returnsOnlyUnreadEntries() = runBlocking {
        repository.saveNotification(
            InAppNotification(
                category = NotificationCategory.APPROVALS,
                title = "Unread 1",
                message = "m1",
                timestamp = 2_000L,
                isRead = false
            )
        )
        repository.saveNotification(
            InAppNotification(
                category = NotificationCategory.APPROVALS,
                title = "Read 1",
                message = "m2",
                timestamp = 1_000L,
                isRead = true
            )
        )

        val viewModel = NotificationCenterViewModel(repository, testScope)
        viewModel.setUnreadOnly(true)

        val filtered = viewModel.notifications.first { it.size == 1 }
        assertEquals(1, filtered.size)
        assertEquals("Unread 1", filtered[0].title)
        assertFalse(filtered[0].isRead)
    }

    @Test
    fun testClearFilters_resetsCategoryAndUnreadOnly() {
        val viewModel = NotificationCenterViewModel(repository, testScope)
        viewModel.setCategoryFilter(NotificationCategory.CURFEW)
        viewModel.setUnreadOnly(true)

        viewModel.clearFilters()

        assertNull(viewModel.selectedCategory.value)
        assertFalse(viewModel.unreadOnly.value)
    }

    @Test
    fun testRestoreNotification_rePersistsDeletedNotification() = runBlocking {
        val original = InAppNotification(
            dedupKey = "restore_test_key",
            category = NotificationCategory.GUARDIAN,
            title = "Important",
            message = "Keep me",
            timestamp = 5_000L,
            isRead = false,
            importance = 2
        )
        val insertedId = repository.saveNotification(original)
        val saved = original.copy(id = insertedId)
        assertTrue(repository.deleteNotification(insertedId))
        assertEquals(0, fakeDao.getTotalCount())

        val viewModel = NotificationCenterViewModel(repository, testScope)
        viewModel.restoreNotification(saved)

        withTimeout(2_000L) {
            repository.notificationsFlow.first { it.isNotEmpty() }
        }

        assertEquals(1, fakeDao.getTotalCount())
        val restored = fakeDao.getByDedupKey("restore_test_key")
        assertEquals("Important", restored?.title)
    }

    @Test
    fun testRestoreNotification_doesNotOverwriteNewerWithSameDedupKey() = runBlocking {
        val original = InAppNotification(
            dedupKey = "shared_dedup",
            category = NotificationCategory.GUARDIAN,
            title = "Old Alert",
            message = "Old body",
            timestamp = 1_000L,
            isRead = true,
            importance = 2
        )
        val newer = original.copy(
            title = "New Alert",
            message = "New body",
            timestamp = 9_000L,
            isRead = false,
            importance = 3
        )
        repository.saveNotification(newer)
        assertEquals(-1L, repository.restoreNotification(original))
        val current = fakeDao.getByDedupKey("shared_dedup")
        assertEquals("New Alert", current?.title)
        assertEquals(9_000L, current?.timestamp)
        assertFalse(current?.isRead == true)
    }

    private class FakeDao : InAppNotificationDao {
        private val store = mutableListOf<InAppNotificationEntity>()
        private var nextId = 1L
        private val allFlow = MutableStateFlow<List<InAppNotificationEntity>>(emptyList())
        private val unreadFlow = MutableStateFlow(0)
        private val importantUnreadFlow = MutableStateFlow(0)

        private fun emit() {
            val snapshot = store.sortedByDescending { it.timestamp }
            allFlow.value = snapshot
            unreadFlow.value = snapshot.count { !it.isRead }
            importantUnreadFlow.value = snapshot.count { !it.isRead && it.importance >= 2 }
        }

        override fun observeAllNotifications(limit: Int): Flow<List<InAppNotificationEntity>> = allFlow
        override fun observeUnreadCount(): Flow<Int> = unreadFlow
        override suspend fun getImportantUnreadCount(): Int = store.count { !it.isRead && it.importance >= 2 }
        override fun observeImportantUnreadCount(): Flow<Int> = importantUnreadFlow
        override suspend fun deleteByDedupKeyPrefixPattern(prefixPattern: String): Int {
            val rawPrefix = prefixPattern
                .removeSuffix("%")
                .replace("\\_", "_")
                .replace("\\%", "%")
                .replace("\\\\", "\\")
            val before = store.size
            store.removeAll { it.dedupKey?.startsWith(rawPrefix) == true }
            val removed = before - store.size
            if (removed > 0) emit()
            return removed
        }
        override suspend fun getAllNotifications(limit: Int): List<InAppNotificationEntity> =
            store.sortedByDescending { it.timestamp }.take(limit)
        override suspend fun getUnreadCount(): Int = store.count { !it.isRead }
        override suspend fun insertOrReplace(notification: InAppNotificationEntity): Long {
            val id = if (notification.id > 0L) notification.id else nextId++
            store.removeAll { it.id == id }
            store.add(notification.copy(id = id))
            emit()
            return id
        }
        override suspend fun getByDedupKey(dedupKey: String): InAppNotificationEntity? =
            store.firstOrNull { it.dedupKey == dedupKey }
        override fun getByDedupKeyBlocking(dedupKey: String): InAppNotificationEntity? =
            store.firstOrNull { it.dedupKey == dedupKey }
        override suspend fun markAsRead(id: Long): Int {
            val idx = store.indexOfFirst { it.id == id && !it.isRead }
            if (idx < 0) return 0
            store[idx] = store[idx].copy(isRead = true)
            emit()
            return 1
        }
        override suspend fun markAllAsRead(): Int {
            var count = 0
            for (i in store.indices) {
                if (!store[i].isRead) {
                    store[i] = store[i].copy(isRead = true)
                    count++
                }
            }
            emit()
            return count
        }
        override suspend fun deleteById(id: Long): Int {
            val removed = store.removeAll { it.id == id }
            emit()
            return if (removed) 1 else 0
        }
        override suspend fun clearAll(): Int {
            val count = store.size
            store.clear()
            emit()
            return count
        }
        override suspend fun deleteOlderThan(olderThanMs: Long): Int = 0
        override suspend fun deleteOldest(count: Int): Int = 0
        override suspend fun pruneOldNotifications(maxKeep: Int, olderThanMs: Long): Int = 0
        override suspend fun getTotalCount(): Int = store.size
    }
}
