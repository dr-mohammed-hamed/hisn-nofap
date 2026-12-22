package com.drmohammed.antiporn.ui.notification

import com.drmohammed.antiporn.notification.model.InAppNotification

enum class NotificationTimeBucket {
    TODAY,
    YESTERDAY,
    EARLIER
}

sealed class NotificationFeedItem {
    data class SectionHeader(val bucket: NotificationTimeBucket) : NotificationFeedItem()
    data class Entry(val notification: InAppNotification) : NotificationFeedItem()
}
