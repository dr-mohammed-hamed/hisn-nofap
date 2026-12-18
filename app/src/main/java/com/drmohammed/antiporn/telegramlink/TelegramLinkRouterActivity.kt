package com.drmohammed.antiporn.telegramlink

import android.app.Activity
import android.os.Bundle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.PolicyRepository
import timber.log.Timber

/**
 * Lightweight, translucent router activity that is dynamically enabled ONLY when
 * Telegram Web is blocked and an allowed Telegram client is installed.
 *
 * Converts incoming `https://t.me/...` (and `telegram.me` / `telegram.dog`) intents
 * into `tg://` deep links and hands them off to HisnGram first.
 */
class TelegramLinkRouterActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val rawUrl = intent?.dataString ?: return
            val policy = PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
            if (!TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy)) return
            if (TelegramLinkPolicyEvaluator.isHostExplicitlyAllowed(rawUrl, policy)) return
            val tgUri = TelegramDeepLinkConverter.toTelegramDeepLink(rawUrl) ?: return

            val launchIntent = TelegramClientResolver.buildLaunchIntent(
                context = applicationContext,
                tgUriString = tgUri,
                policy = policy,
                chooserTitle = getString(R.string.telegram_link_chooser_title)
            ) ?: return

            runCatching {
                startActivity(launchIntent)
            }.onFailure { t ->
                Timber.tag(TAG).w(t, "Failed launching resolved Telegram client")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed routing Telegram link")
        } finally {
            finish()
        }
    }

    private companion object {
        const val TAG = "AntiPorn_TgLinkRouter"
    }
}
