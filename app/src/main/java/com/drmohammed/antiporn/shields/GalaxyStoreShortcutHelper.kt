package com.drmohammed.antiporn.shields

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.drmohammed.antiporn.R
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.security.MessageDigest
import java.util.UUID

enum class GalaxyStorePinOutcome {
    REQUESTED,
    NOT_INSTALLED,
    NOT_SUPPORTED,
    FAILED
}

/**
 * Pins a home-screen shortcut for Samsung Galaxy Store routed through [GalaxyStoreLauncherActivity].
 */
object GalaxyStoreShortcutHelper {

    private const val TAG = "GalaxyStoreShortcutHelper"
    const val SHORTCUT_ID = "shortcut_hisn_galaxy_store"
    const val EXTRA_LAUNCH_TOKEN = "com.drmohammed.antiporn.extra.GALAXY_STORE_LAUNCH_TOKEN"
    private const val PREFS_NAME = "galaxy_store_shortcut_prefs"
    private const val KEY_LAUNCH_TOKEN = "galaxy_store_launch_token"
    private const val MAX_ICON_PX = 192
    private const val DEFAULT_ICON_PX = 108

    @Synchronized
    fun getOrCreateLaunchToken(context: Context): String {
        val appContext = context.applicationContext ?: context
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var token = prefs.getString(KEY_LAUNCH_TOKEN, null)
        if (token.isNullOrBlank()) {
            token = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_LAUNCH_TOKEN, token).apply()
        }
        return token
    }

    fun isValidLaunchToken(context: Context, candidateToken: String?): Boolean {
        if (candidateToken.isNullOrBlank()) return false
        val validToken = getOrCreateLaunchToken(context)
        return MessageDigest.isEqual(
            candidateToken.toByteArray(Charsets.UTF_8),
            validToken.toByteArray(Charsets.UTF_8)
        )
    }

    fun pinShortcut(context: Context): GalaxyStorePinOutcome {
        val appContext = context.applicationContext ?: context
        if (!GalaxyStoreLauncher.isGalaxyStorePresent(appContext)) {
            return GalaxyStorePinOutcome.NOT_INSTALLED
        }

        val supported = try {
            ShortcutManagerCompat.isRequestPinShortcutSupported(appContext)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Timber.tag(TAG).w(t, "Failed checking pin shortcut support")
            false
        }
        if (!supported) {
            return GalaxyStorePinOutcome.NOT_SUPPORTED
        }

        return try {
            val label = resolveGalaxyStoreLabel(appContext)
            val icon = createIconSafely(appContext)
            val targetIntent = Intent(appContext, GalaxyStoreLauncherActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(EXTRA_LAUNCH_TOKEN, getOrCreateLaunchToken(appContext))
            }

            val shortcutInfo = ShortcutInfoCompat.Builder(appContext, SHORTCUT_ID)
                .setShortLabel(label)
                .setLongLabel(label)
                .setIcon(icon)
                .setIntent(targetIntent)
                .build()

            val accepted = ShortcutManagerCompat.requestPinShortcut(appContext, shortcutInfo, null)
            if (accepted) GalaxyStorePinOutcome.REQUESTED else GalaxyStorePinOutcome.FAILED
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Timber.tag(TAG).w(t, "Failed pinning Galaxy Store shortcut")
            GalaxyStorePinOutcome.FAILED
        }
    }

    private fun resolveGalaxyStoreLabel(context: Context): String {
        val fallback = context.getString(R.string.title_galaxy_store_card)
        val pm = context.packageManager ?: return fallback
        return try {
            val appInfo = pm.getApplicationInfo(GalaxyStoreLauncher.GALAXY_STORE_PACKAGE, 0)
            pm.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() } ?: fallback
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Could not resolve Galaxy Store label; using fallback")
            fallback
        }
    }

    private fun createIconSafely(context: Context): IconCompat {
        return try {
            val pm = context.packageManager ?: return IconCompat.createWithResource(context, R.mipmap.ic_launcher)
            val drawable = pm.getApplicationIcon(GalaxyStoreLauncher.GALAXY_STORE_PACKAGE)
            val width = (if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else DEFAULT_ICON_PX)
                .coerceIn(1, MAX_ICON_PX)
            val height = (if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else DEFAULT_ICON_PX)
                .coerceIn(1, MAX_ICON_PX)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            IconCompat.createWithBitmap(bitmap)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Timber.tag(TAG).w(t, "Could not extract Galaxy Store icon; falling back to app icon")
            IconCompat.createWithResource(context, R.mipmap.ic_launcher)
        }
    }
}
