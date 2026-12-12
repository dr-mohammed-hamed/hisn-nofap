package com.drmohammed.antiporn.core.network

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.fortress.model.EffectiveRestrictionProfile
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Detects Android Data Saver / OEM UID firewall restrictions (EACCES), enforces the
 * Anti-Bypass invariant before allowing Local DNS VPN auto-fallback, and posts
 * throttled one-tap notifications to exempt Hisn from background data restrictions.
 */
object DataSaverGuard {

    private const val TAG = "AntiPorn_DataSaverGuard"
    private const val NOTIFICATION_THROTTLE_MS = 5 * 60_000L

    enum class AutoFallbackDecision {
        ALLOW_STANDALONE_PRIVATE_DNS,
        FORBIDDEN_STRICT_CURFEW_OR_FORTRESS,
        FORBIDDEN_CUSTOM_WEBSITE_RULES
    }

    private val lastNotifiedElapsedMs = AtomicLong(-NOTIFICATION_THROTTLE_MS)

    @Volatile
    private var autoFallbackActive: Boolean = false

    fun markAutoFallbackActive(active: Boolean) {
        autoFallbackActive = active
    }

    fun isAutoFallbackSuppressedWhileDataSaverActive(context: Context): Boolean {
        if (!autoFallbackActive) return false
        val appCtx = context.applicationContext ?: context
        if (!isAppBlockedByDataSaver(appCtx)) {
            autoFallbackActive = false
            return false
        }
        if (evaluateAutoFallbackPermission(appCtx) != AutoFallbackDecision.ALLOW_STANDALONE_PRIVATE_DNS) {
            autoFallbackActive = false
            return false
        }
        return true
    }

    @VisibleForTesting
    @Volatile
    internal var restrictStatusOverride: ((Context) -> Int)? = null

    @VisibleForTesting
    @Volatile
    internal var clockMsProvider: () -> Long = {
        try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }
    }

    fun isAppBlockedByDataSaver(context: Context): Boolean {
        restrictStatusOverride?.let { return it(context) == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return try {
            val cm = (context.applicationContext ?: context)
                .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed querying ConnectivityManager.restrictBackgroundStatus")
            false
        }
    }

    /**
     * Returns true when a socket error message indicates Android netd / eBPF UID blocking (EACCES).
     */
    fun isSocketEaccesError(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("EACCES", ignoreCase = true) ||
            message.contains("Permission denied", ignoreCase = true)
    }

    /**
     * Pure Anti-Bypass policy evaluator: Auto-fallback from Local DNS VPN to Standalone Private DNS
     * is ONLY permitted when no strict lock (Curfew, Fortress, or Local-VPN-only Website/Ad Rules) is active.
     */
    fun evaluateAutoFallbackPermission(
        policy: DevicePolicyBundle,
        effectiveProfile: EffectiveRestrictionProfile
    ): AutoFallbackDecision {
        if (effectiveProfile.isBlockActive ||
            effectiveProfile.shouldCutInternet ||
            effectiveProfile.isNightCurfewActive ||
            effectiveProfile.activeFortress != null
        ) {
            return AutoFallbackDecision.FORBIDDEN_STRICT_CURFEW_OR_FORTRESS
        }
        val hasLocalVpnOnlyRules = policy.customBlockedUrls.isNotEmpty() ||
            policy.browserFilterMode != DevicePolicyBundle.BROWSER_FILTER_OFF ||
            policy.isFullSystemFilteringEnabled ||
            policy.isTelegramWebBlocked ||
            policy.isYouTubeRestrictedModeEnabled ||
            com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
                .requiresLocalVpnForAdBlocking(policy.isAdBlockingEnabled, policy.dnsHost)
        if (hasLocalVpnOnlyRules) {
            return AutoFallbackDecision.FORBIDDEN_CUSTOM_WEBSITE_RULES
        }
        return AutoFallbackDecision.ALLOW_STANDALONE_PRIVATE_DNS
    }

    fun evaluateAutoFallbackPermission(context: Context): AutoFallbackDecision {
        return try {
            val appCtx = context.applicationContext ?: context
            val policy = PolicyRepository.getInstance(appCtx).getCurrentPolicy()
            val profile = EffectiveRestrictionResolver.resolve(appCtx, policy = policy)
            evaluateAutoFallbackPermission(policy, profile)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed evaluating auto-fallback policy; failing closed")
            AutoFallbackDecision.FORBIDDEN_STRICT_CURFEW_OR_FORTRESS
        }
    }

    fun buildUnrestrictedDataSettingsIntent(context: Context): Intent {
        val pkg = (context.applicationContext ?: context).packageName
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS).apply {
                data = Uri.parse("package:$pkg")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$pkg")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun openUnrestrictedDataSettings(context: Context): Boolean {
        return try {
            context.startActivity(buildUnrestrictedDataSettingsIntent(context))
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS; falling back to app details")
            try {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${(context.applicationContext ?: context).packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
                true
            } catch (ex: Exception) {
                Timber.tag(TAG).e(ex, "Failed opening app details fallback for Data Saver exemption")
                false
            }
        }
    }

    fun notifyDataSaverBlocking(
        context: Context,
        fellBackToPrivateDns: Boolean,
        forceNotify: Boolean = false
    ) {
        val now = clockMsProvider()
        val prev = lastNotifiedElapsedMs.get()
        if (!forceNotify && (now - prev) < NOTIFICATION_THROTTLE_MS) return
        if (!forceNotify && !lastNotifiedElapsedMs.compareAndSet(prev, now)) return
        if (forceNotify) lastNotifiedElapsedMs.set(now)

        val appCtx = context.applicationContext ?: context
        try {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val localizedCtx = appCtx.withAppLocale()
            val intent = buildUnrestrictedDataSettingsIntent(appCtx)
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                NotificationRegistry.REQUEST_CODE_DATA_SAVER_SETTINGS,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = localizedCtx.getString(R.string.notif_data_saver_blocked_title)
            val body = localizedCtx.getString(
                if (fellBackToPrivateDns) R.string.notif_data_saver_fallback_msg
                else R.string.notif_data_saver_strict_lock_msg
            )
            val notification = NotificationCompat.Builder(appCtx, NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS)
                .setSmallIcon(R.drawable.ic_shield_device_owner)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            nm.notify(NotificationRegistry.EVENT_DATA_SAVER_BLOCKED_ID, notification)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting Data Saver blocked notification")
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        restrictStatusOverride = null
        autoFallbackActive = false
        lastNotifiedElapsedMs.set(-NOTIFICATION_THROTTLE_MS)
        clockMsProvider = {
            try {
                SystemClock.elapsedRealtime()
            } catch (_: RuntimeException) {
                System.nanoTime() / 1_000_000L
            }
        }
    }
}
