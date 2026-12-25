package com.drmohammed.antiporn.notification.manager

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale

/**
 * Applies lock-screen redaction to Android notifications so private details
 * are hidden while the device is locked, displaying only a neutral public placeholder.
 */
object NotificationPrivacyHelper {

    fun applyLockScreenPrivacy(
        context: Context,
        builder: NotificationCompat.Builder,
        channelId: String,
        @DrawableRes smallIconRes: Int = R.drawable.ic_stat_hisn,
        alreadyLocalized: Boolean = false
    ): NotificationCompat.Builder {
        if (channelId.isBlank() || smallIconRes == 0) {
            return builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        }
        val localizedCtx = if (alreadyLocalized) context else context.withAppLocale()
        val publicNotification = NotificationCompat.Builder(localizedCtx, channelId)
            .setSmallIcon(smallIconRes)
            .setContentTitle(localizedCtx.getString(R.string.notif_lockscreen_public_title))
            .setContentText(localizedCtx.getString(R.string.notif_lockscreen_public_body))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return builder
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
    }
}
