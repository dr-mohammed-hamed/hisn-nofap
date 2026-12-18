package com.drmohammed.antiporn.ui.common

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.net.toUri
import com.drmohammed.antiporn.R
import timber.log.Timber

/**
 * Safely opens Hisn's official Telegram community channel (https://t.me/hisn_org),
 * falling back to clipboard copy + Toast if no handler app is available.
 */
object CommunityLinkOpener {

    private const val TAG = "AntiPorn_CommunityLink"
    const val TELEGRAM_COMMUNITY_URL = "https://t.me/hisn_org"

    fun openTelegramCommunity(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, TELEGRAM_COMMUNITY_URL.toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Timber.tag(TAG).w(e, "No activity available to open Telegram community URL; copying link.")
            copyLinkFallback(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed launching Telegram community URL; copying link.")
            copyLinkFallback(context)
        }
    }

    private fun copyLinkFallback(context: Context) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Hisn Telegram", TELEGRAM_COMMUNITY_URL))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed copying Telegram URL to clipboard")
        }
        Toast.makeText(context, R.string.toast_telegram_link_copied, Toast.LENGTH_LONG).show()
    }
}
