package com.drmohammed.antiporn.notification

import com.drmohammed.antiporn.data.local.db.dao.InAppNotificationDao
import com.drmohammed.antiporn.data.local.db.entity.InAppNotificationEntity
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.InAppNotification
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InAppNotificationTest {

    @Test
    fun testNotificationCategory_fromKey() {
        assertEquals(NotificationCategory.APPROVALS, NotificationCategory.fromKey("APPROVALS"))
        assertEquals(NotificationCategory.APPROVALS, NotificationCategory.fromKey("approvals"))
        assertEquals(NotificationCategory.GUARDIAN, NotificationCategory.fromKey("GUARDIAN"))
        assertEquals(NotificationCategory.CURFEW, NotificationCategory.fromKey("CURFEW"))
        assertEquals(NotificationCategory.SHIELDS, NotificationCategory.fromKey("SHIELDS"))
        assertEquals(NotificationCategory.AI, NotificationCategory.fromKey("AI"))
        assertEquals(NotificationCategory.OTA, NotificationCategory.fromKey("OTA"))
        assertEquals(NotificationCategory.SYSTEM, NotificationCategory.fromKey("SYSTEM"))
        assertEquals(NotificationCategory.SYSTEM, NotificationCategory.fromKey("UNKNOWN_KEY"))
        assertEquals(NotificationCategory.SYSTEM, NotificationCategory.fromKey(null))
    }

    @Test
    fun testNotificationActionType_fromKey() {
        assertEquals(NotificationActionType.OPEN_SELF_APPROVALS, NotificationActionType.fromKey("OPEN_SELF_APPROVALS"))
        assertEquals(NotificationActionType.OPEN_GUARDIAN_PANEL, NotificationActionType.fromKey("OPEN_GUARDIAN_PANEL"))
        assertEquals(NotificationActionType.OPEN_CURFEW, NotificationActionType.fromKey("OPEN_CURFEW"))
        assertEquals(NotificationActionType.OPEN_OTA, NotificationActionType.fromKey("OPEN_OTA"))
        assertEquals(NotificationActionType.LAUNCH_APP, NotificationActionType.fromKey("LAUNCH_APP"))
        assertEquals(
            NotificationActionType.APPROVE_LOCAL_DNS_FALLBACK,
            NotificationActionType.fromKey("APPROVE_LOCAL_DNS_FALLBACK")
        )
        assertEquals(
            NotificationActionType.OPEN_ACCESSIBILITY_SETTINGS,
            NotificationActionType.fromKey("OPEN_ACCESSIBILITY_SETTINGS")
        )
        assertEquals(
            NotificationActionType.OPEN_USAGE_ACCESS_SETTINGS,
            NotificationActionType.fromKey("OPEN_USAGE_ACCESS_SETTINGS")
        )
        assertEquals(NotificationActionType.NONE, NotificationActionType.fromKey("NONE"))
        assertEquals(NotificationActionType.NONE, NotificationActionType.fromKey("INVALID"))
        assertEquals(NotificationActionType.NONE, NotificationActionType.fromKey(null))
    }

    @Test
    fun testInAppNotification_instantiationAndProperties() {
        val notif = InAppNotification(
            id = 1L,
            dedupKey = "approval_com.test.app_APPROVED",
            category = NotificationCategory.APPROVALS,
            title = "تمت الموافقة على التطبيق",
            message = "وافق المشرف على تشغيل التطبيق.",
            timestamp = 1700000000000L,
            isRead = false,
            actionType = NotificationActionType.LAUNCH_APP,
            actionPayload = "com.test.app",
            importance = 2
        )

        assertEquals(1L, notif.id)
        assertEquals("approval_com.test.app_APPROVED", notif.dedupKey)
        assertEquals(NotificationCategory.APPROVALS, notif.category)
        assertEquals("تمت الموافقة على التطبيق", notif.title)
        assertEquals("وافق المشرف على تشغيل التطبيق.", notif.message)
        assertEquals(1700000000000L, notif.timestamp)
        assertFalse(notif.isRead)
        assertEquals(NotificationActionType.LAUNCH_APP, notif.actionType)
        assertEquals("com.test.app", notif.actionPayload)
        assertEquals(2, notif.importance)

        val updated = notif.copy(isRead = true)
        assertTrue(updated.isRead)
    }

    @Test
    fun testNotificationRegistry_noForegroundServiceIdCollisions() {
        // Assert all foreground service IDs are strictly unique to eliminate crash / overwrite risks
        val fgsIds = listOf(
            NotificationRegistry.FGS_WATCHDOG_ID,
            NotificationRegistry.FGS_CURFEW_VPN_ID,
            NotificationRegistry.FGS_AI_PROJECTION_ID,
            NotificationRegistry.OTA_PROGRESS_ID,
            NotificationRegistry.ADB_PAIRING_ID
        )

        assertEquals("Foreground service notification IDs must all be unique", fgsIds.toSet().size, fgsIds.size)

        assertNotEquals(NotificationRegistry.FGS_CURFEW_VPN_ID, NotificationRegistry.FGS_AI_PROJECTION_ID)
        assertNotEquals(NotificationRegistry.FGS_WATCHDOG_ID, NotificationRegistry.FGS_AI_PROJECTION_ID)
        assertNotEquals(NotificationRegistry.FGS_WATCHDOG_ID, NotificationRegistry.FGS_CURFEW_VPN_ID)
    }

    @Test
    fun testNotificationRegistry_eventNotificationIdsAreUnique() {
        val eventIds = listOf(
            NotificationRegistry.EVENT_WARD_REQUEST_ID,
            NotificationRegistry.EVENT_APPROVAL_DECISION_ID,
            NotificationRegistry.EVENT_BREAKOUT_REQUEST_ID,
            NotificationRegistry.EVENT_CURFEW_PRE_WARNING_ID,
            NotificationRegistry.EVENT_CURFEW_STARTED_ID,
            NotificationRegistry.EVENT_CURFEW_ENDED_ID,
            NotificationRegistry.EVENT_NAP_STARTED_ID,
            NotificationRegistry.EVENT_NAP_ENDED_ID,
            NotificationRegistry.EVENT_SYSTEM_TAMPER_ID,
            NotificationRegistry.EVENT_AI_DETECTION_ID,
            NotificationRegistry.EVENT_OTA_FAILED_ID,
            NotificationRegistry.EVENT_DNS_FALLBACK_CONSENT_ID
        )

        assertEquals("Event notification IDs must all be unique", eventIds.toSet().size, eventIds.size)
    }

    @Test
    fun testNotificationRegistry_channelIdsAreDefined() {
        assertEquals("antiporn_watchdog", NotificationRegistry.CHANNEL_ID_WATCHDOG)
        assertEquals("antiporn_watchdog_fallback_v2", NotificationRegistry.CHANNEL_ID_WATCHDOG_FALLBACK)
        assertEquals("antiporn_curfew_vpn_v2", NotificationRegistry.CHANNEL_ID_PROTECTION_VPN)
        assertNotEquals(NotificationRegistry.LEGACY_CHANNEL_ID_WATCHDOG_FALLBACK, NotificationRegistry.CHANNEL_ID_WATCHDOG_FALLBACK)
        assertNotEquals(NotificationRegistry.LEGACY_CHANNEL_ID_PROTECTION_VPN, NotificationRegistry.CHANNEL_ID_PROTECTION_VPN)
        assertEquals("antiporn_ai_channel", NotificationRegistry.CHANNEL_ID_AI)
        assertEquals("antiporn_protection_events", NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS)
        assertEquals("antiporn_critical_alerts", NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS)
        assertEquals("antiporn_ota_updates", NotificationRegistry.CHANNEL_ID_OTA)
    }

    @Test
    fun testExtraNotificationIdKey_isStable() {
        assertEquals("extra_notification_id", AppNotificationManager.EXTRA_NOTIFICATION_ID)
    }

    @Test
    fun testImportantUnreadCountFlow_excludesRoutineLogs() = runBlocking {
        val store = mutableListOf<InAppNotificationEntity>()
        var nextId = 1L
        val allFlow = MutableStateFlow<List<InAppNotificationEntity>>(emptyList())
        val unreadFlow = MutableStateFlow(0)
        val importantUnreadFlow = MutableStateFlow(0)

        fun emit() {
            val snapshot = store.sortedByDescending { it.timestamp }
            allFlow.value = snapshot
            unreadFlow.value = snapshot.count { !it.isRead }
            importantUnreadFlow.value = snapshot.count { !it.isRead && it.importance >= 2 }
        }

        val fakeDao = object : InAppNotificationDao {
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

        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val repo = NotificationRepository(fakeDao, scope)
            repo.saveNotification(
                InAppNotification(
                    category = NotificationCategory.SHIELDS,
                    title = "Routine log",
                    message = "Quiet update",
                    timestamp = 1_000L,
                    isRead = false,
                    importance = 1
                )
            )
            repo.saveNotification(
                InAppNotification(
                    category = NotificationCategory.APPROVALS,
                    title = "Actionable alert",
                    message = "Pending request",
                    timestamp = 2_000L,
                    isRead = false,
                    importance = 2
                )
            )
            repo.saveNotification(
                InAppNotification(
                    category = NotificationCategory.GUARDIAN,
                    title = "Critical alert",
                    message = "Urgent",
                    timestamp = 3_000L,
                    isRead = false,
                    importance = 3
                )
            )
            repo.saveNotification(
                InAppNotification(
                    category = NotificationCategory.GUARDIAN,
                    title = "Already read critical",
                    message = "Done",
                    timestamp = 4_000L,
                    isRead = true,
                    importance = 3
                )
            )

            assertEquals(3, repo.unreadCountFlow.value)
            assertEquals(2, repo.importantUnreadCountFlow.value)
        } finally {
            scope.cancel()
        }
    }
}
