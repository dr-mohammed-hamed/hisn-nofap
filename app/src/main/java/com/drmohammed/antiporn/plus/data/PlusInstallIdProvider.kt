package com.drmohammed.antiporn.plus.data

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import com.drmohammed.antiporn.telemetry.SafeDpmGateway

/**
 * Provides the exact same anonymous install identifier used by `AssistantApiClient`
 * so entitlement tokens issued by `hisn-plus-worker` verify identically in `ai-assistant-worker`.
 * Also tracks first Device Owner activation timestamp for Gift Vault age eligibility.
 */
class PlusInstallIdProvider(
    context: Context
) {
    private val appContext: Context = context.applicationContext

    @VisibleForTesting
    internal var nowMsProvider: () -> Long = {
        TrustedTimeProvider.currentTimeMillis(appContext)
    }

    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getOrCreateInstallId(): String =
        OtaChannelManager.getOrCreateAnonymousInstallId(appContext)

    fun getFirstDeviceOwnerActivatedAtMs(): Long =
        prefs.getLong(KEY_FIRST_DO_ACTIVATED_AT_MS, 0L)

    fun recordDeviceOwnerActivatedIfNeeded() {
        if (!SafeDpmGateway.isDeviceOwner(appContext)) return
        synchronized(this) {
            val existing = prefs.getLong(KEY_FIRST_DO_ACTIVATED_AT_MS, 0L)
            if (existing > 0L) return
            val now = nowMsProvider()
            if (now > 0L) {
                prefs.edit().putLong(KEY_FIRST_DO_ACTIVATED_AT_MS, now).apply()
            }
        }
    }

    fun computeDeviceOwnerAgeDays(): Int {
        val isDo = SafeDpmGateway.isDeviceOwner(appContext)
        if (!isDo) return 0
        val now = nowMsProvider()
        val existing = synchronized(this) {
            val stored = prefs.getLong(KEY_FIRST_DO_ACTIVATED_AT_MS, 0L)
            if (stored <= 0L && now > 0L) {
                prefs.edit().putLong(KEY_FIRST_DO_ACTIVATED_AT_MS, now).apply()
            }
            stored
        }
        if (existing <= 0L) return 0
        val elapsedMs = (now - existing).coerceAtLeast(0L)
        return (elapsedMs / DAY_MS).toInt()
    }

    companion object {
        private const val PREFS_NAME = "hisn_plus_meta_prefs"
        private const val KEY_FIRST_DO_ACTIVATED_AT_MS = "first_do_activated_at_ms"
        private const val DAY_MS = 86_400_000L
    }
}
