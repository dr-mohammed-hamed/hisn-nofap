package com.drmohammed.antiporn.ui.common

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.Toast
import androidx.core.net.toUri
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.util.PlusActionValidator
import timber.log.Timber

/**
 * Safely opens Hisn's official Telegram community channel (or configured support URL),
 * falling back to clipboard copy + [HisnFeedback] / Toast if no handler app is available.
 */
object CommunityLinkOpener {

    private const val TAG = "AntiPorn_CommunityLink"
    const val TELEGRAM_COMMUNITY_URL = "https://t.me/hisn_org"

    fun openTelegramCommunity(
        context: Context,
        anchorView: View? = null,
        url: String? = null
    ) {
        val targetUrl = url?.trim()
            ?.takeIf { it.isNotEmpty() && PlusActionValidator.isSafeHttpsUrl(it) }
            ?: TELEGRAM_COMMUNITY_URL
        val intent = Intent(Intent.ACTION_VIEW, targetUrl.toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Timber.tag(TAG).w(e, "No activity available to open Telegram community URL; copying link.")
            copyLinkFallback(context, anchorView, targetUrl)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed launching Telegram community URL; copying link.")
            copyLinkFallback(context, anchorView, targetUrl)
        }
    }

    private fun copyLinkFallback(context: Context, anchorView: View?, targetUrl: String) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Hisn Telegram", targetUrl))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed copying Telegram URL to clipboard")
        }
        if (anchorView != null) {
            HisnFeedback.show(anchorView, R.string.toast_telegram_link_copied, HisnFeedback.Severity.INFO)
        } else {
            Toast.makeText(context, R.string.toast_telegram_link_copied, Toast.LENGTH_LONG).show()
        }
    }
}
