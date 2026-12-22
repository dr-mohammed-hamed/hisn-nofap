package com.drmohammed.antiporn.ui.notification

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.notification.model.InAppNotification
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.TimeZone

/**
 * ViewModel managing In-App Notification Center UI state, category/unread filtering,
 * temporal grouping, and bulk operations (mark all read, clear all).
 */
class NotificationCenterViewModel(
    private val repository: NotificationRepository,
    private val scopeOverride: CoroutineScope? = null
) : ViewModel() {

    private val actionScope: CoroutineScope
        get() = scopeOverride ?: viewModelScope

    data class NotificationFilter(
        val category: NotificationCategory? = null,
        val unreadOnly: Boolean = false
    )

    private val _filter = MutableStateFlow(NotificationFilter())

    val selectedCategory: StateFlow<NotificationCategory?> = _filter
        .map { it.category }
        .stateIn(
            scope = actionScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    val unreadOnly: StateFlow<Boolean> = _filter
        .map { it.unreadOnly }
        .stateIn(
            scope = actionScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = false
        )

    val unreadCount: StateFlow<Int> = repository.unreadCountFlow

    val availableCategories: StateFlow<Set<NotificationCategory>> = repository.notificationsFlow
        .map { list -> list.map { it.category }.toSet() }
        .stateIn(
            scope = actionScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptySet()
        )

    val notifications: StateFlow<List<InAppNotification>> = combine(
        repository.notificationsFlow,
        _filter
    ) { list, filter ->
        list.filter { item ->
            val categoryMatches = filter.category == null || item.category == filter.category
            val readMatches = !filter.unreadOnly || !item.isRead
            categoryMatches && readMatches
        }
    }.stateIn(
        scope = actionScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val feedItems: StateFlow<List<NotificationFeedItem>> = notifications
        .map { items -> buildGroupedFeed(items, TrustedTimeProvider.currentTimeMillis()) }
        .stateIn(
            scope = actionScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    fun setFilter(category: NotificationCategory? = null, unreadOnly: Boolean = false) {
        _filter.value = NotificationFilter(category = category, unreadOnly = unreadOnly)
    }

    fun setCategoryFilter(category: NotificationCategory?) {
        _filter.value = _filter.value.copy(category = category)
    }

    fun setUnreadOnly(enabled: Boolean) {
        _filter.value = _filter.value.copy(unreadOnly = enabled)
    }

    fun clearFilters() {
        _filter.value = NotificationFilter()
    }

    fun markAsRead(id: Long) {
        actionScope.launch {
            repository.markAsRead(id)
        }
    }

    fun markAllAsRead() {
        actionScope.launch {
            repository.markAllAsRead()
        }
    }

    fun deleteNotification(id: Long, onResult: ((Boolean) -> Unit)? = null) {
        actionScope.launch {
            val deleted = repository.deleteNotification(id)
            onResult?.invoke(deleted)
        }
    }

    fun restoreNotification(notification: InAppNotification) {
        actionScope.launch {
            repository.restoreNotification(notification)
        }
    }

    fun clearAll() {
        actionScope.launch {
            repository.clearAll()
        }
    }

    fun clearAllNotifications() {
        clearAll()
    }

    companion object {
        internal fun buildGroupedFeed(
            items: List<InAppNotification>,
            nowMs: Long,
            timeZone: TimeZone = TimeZone.getDefault()
        ): List<NotificationFeedItem> {
            if (items.isEmpty()) return emptyList()

            val todayStartMs = Calendar.getInstance(timeZone).apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis

            val yesterdayStartMs = Calendar.getInstance(timeZone).apply {
                timeInMillis = todayStartMs
                add(Calendar.DAY_OF_YEAR, -1)
            }.timeInMillis

            val today = mutableListOf<InAppNotification>()
            val yesterday = mutableListOf<InAppNotification>()
            val earlier = mutableListOf<InAppNotification>()

            for (item in items) {
                when {
                    item.timestamp >= todayStartMs -> today.add(item)
                    item.timestamp >= yesterdayStartMs -> yesterday.add(item)
                    else -> earlier.add(item)
                }
            }

            val result = ArrayList<NotificationFeedItem>(items.size + 3)
            if (today.isNotEmpty()) {
                result.add(NotificationFeedItem.SectionHeader(NotificationTimeBucket.TODAY))
                today.forEach { result.add(NotificationFeedItem.Entry(it)) }
            }
            if (yesterday.isNotEmpty()) {
                result.add(NotificationFeedItem.SectionHeader(NotificationTimeBucket.YESTERDAY))
                yesterday.forEach { result.add(NotificationFeedItem.Entry(it)) }
            }
            if (earlier.isNotEmpty()) {
                result.add(NotificationFeedItem.SectionHeader(NotificationTimeBucket.EARLIER))
                earlier.forEach { result.add(NotificationFeedItem.Entry(it)) }
            }
            return result
        }
    }
}
