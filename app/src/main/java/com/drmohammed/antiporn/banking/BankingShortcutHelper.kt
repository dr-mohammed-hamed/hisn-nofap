package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.drmohammed.antiporn.R
import timber.log.Timber

/**
 * مساعد تثبيت اختصارات التطبيقات البنكية الآمنة على الشاشة الرئيسية للهاتف.
 */
object BankingShortcutHelper {

    private const val TAG = "AntiPorn_BankingShortcutHelper"
    const val SHORTCUT_ID_INSTAPAY = "shortcut_instapay_safe"
    private const val SHORTCUT_ID_PREFIX = "shortcut_safe_bank_"
    const val EXTRA_LAUNCH_TOKEN = "com.drmohammed.antiporn.extra.LAUNCH_TOKEN"
    private const val PREFS_NAME = "banking_security_prefs"
    private const val KEY_LAUNCH_TOKEN = "banking_launch_token"
    internal const val KEY_LEGACY_SHORTCUTS_MIGRATED_V1 = "legacy_shortcuts_migrated_v1"

    @Synchronized
    fun getOrCreateLaunchToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var token = prefs.getString(KEY_LAUNCH_TOKEN, null)
        if (token.isNullOrBlank()) {
            token = java.util.UUID.randomUUID().toString()
            prefs.edit().putString(KEY_LAUNCH_TOKEN, token).apply()
        }
        return token
    }

    fun isValidLaunchToken(context: Context, candidateToken: String?): Boolean {
        if (candidateToken.isNullOrBlank()) return false
        val validToken = getOrCreateLaunchToken(context)
        return java.security.MessageDigest.isEqual(
            candidateToken.toByteArray(Charsets.UTF_8),
            validToken.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * One-time, idempotent migration (API 25+) for legacy pinned banking shortcuts created before
     * per-install launch tokens were enforced. Preserves each shortcut's exact original ID
     * (including [SHORTCUT_ID_INSTAPAY] and `shortcut_safe_bank_*`) and updates its Intent to
     * carry [EXTRA_LAUNCH_TOKEN] and [SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME].
     */
    @Synchronized
    fun migrateLegacyPinnedShortcuts(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val appContext = context.applicationContext ?: context
        val prefs = try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to access prefs for legacy pinned shortcut migration")
            return
        }
        if (prefs.getBoolean(KEY_LEGACY_SHORTCUTS_MIGRATED_V1, false)) return

        try {
            val pinned = ShortcutManagerCompat.getShortcuts(
                appContext,
                ShortcutManagerCompat.FLAG_MATCH_PINNED
            )
            val launchToken = getOrCreateLaunchToken(appContext)
            val launcherClassName = SafeBankingLauncherActivity::class.java.name
            val toUpdate = mutableListOf<ShortcutInfoCompat>()

            for (shortcut in pinned) {
                val existingIntent = shortcut.intent
                val targetClass = existingIntent.component?.className
                val targetsLauncher = targetClass == launcherClassName ||
                    targetClass?.endsWith(".banking.SafeBankingLauncherActivity") == true ||
                    shortcut.id == SHORTCUT_ID_INSTAPAY ||
                    shortcut.id.startsWith(SHORTCUT_ID_PREFIX)
                if (!targetsLauncher) continue

                val existingPkg = existingIntent.getStringExtra(SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME)
                val resolvedPkg = resolveLegacyShortcutTargetPackage(shortcut.id, existingPkg) ?: continue
                val existingToken = existingIntent.getStringExtra(EXTRA_LAUNCH_TOKEN)
                if (existingPkg == resolvedPkg && isValidLaunchToken(appContext, existingToken)) {
                    continue
                }

                val updatedIntent = Intent(appContext, SafeBankingLauncherActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    putExtra(SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME, resolvedPkg)
                    putExtra(EXTRA_LAUNCH_TOKEN, launchToken)
                }

                val shortLabel = shortcut.shortLabel.takeIf { it.isNotBlank() } ?: resolvedPkg
                val builder = ShortcutInfoCompat.Builder(appContext, shortcut.id)
                    .setShortLabel(shortLabel)
                    .setIcon(createIconSafely(appContext, resolvedPkg))
                    .setIntent(updatedIntent)
                shortcut.longLabel?.takeIf { it.isNotBlank() }?.let { builder.setLongLabel(it) }
                toUpdate.add(builder.build())
            }

            val updatedOk = if (toUpdate.isNotEmpty()) {
                ShortcutManagerCompat.updateShortcuts(appContext, toUpdate)
            } else {
                true
            }
            if (updatedOk) {
                prefs.edit().putBoolean(KEY_LEGACY_SHORTCUTS_MIGRATED_V1, true).apply()
                Timber.tag(TAG).i("Legacy pinned banking shortcut migration completed (updated=%d)", toUpdate.size)
            } else {
                Timber.tag(TAG).w("ShortcutManagerCompat.updateShortcuts returned false; will retry migration later")
            }
        } catch (e: Throwable) {
            Timber.tag(TAG).w(e, "Legacy pinned banking shortcut migration failed; will retry later")
        }
    }

    @VisibleForTesting
    internal fun resolveLegacyShortcutTargetPackage(shortcutId: String, existingExtraPackage: String?): String? {
        if (!existingExtraPackage.isNullOrBlank() && BankingAppRegistry.isAllowed(existingExtraPackage)) {
            return existingExtraPackage
        }
        if (shortcutId == SHORTCUT_ID_INSTAPAY) {
            return BankingCloakManager.INSTAPAY_PACKAGE
        }
        if (shortcutId.startsWith(SHORTCUT_ID_PREFIX)) {
            val suffix = shortcutId.removePrefix(SHORTCUT_ID_PREFIX)
            return BankingAppRegistry.ALLOWED_BANKING_PACKAGES.firstOrNull { pkg ->
                pkg.replace(".", "_") == suffix
            }
        }
        return null
    }

    /**
     * تثبيت اختصار إنستاباي الآمن على الشاشة الرئيسية (للتوافق القديم).
     */
    fun pinInstaPayShortcut(context: Context): Boolean {
        return pinBankingShortcut(context, BankingCloakManager.INSTAPAY_PACKAGE)
    }

    /**
     * تثبيت اختصار آمن لأي تطبيق بنكي معتمد على الشاشة الرئيسية (Pinned Shortcut).
     *
     * @param context سياق التطبيق
     * @param targetPackage حزمة التطبيق البنكي المعتمد
     * @param customLabel اسم مخصص للتطبيق، أو يتم جلبه تلقائياً من النظام
     * @return true إذا تم إرسال طلب التثبيت بنجاح، false خلاف ذلك.
     */
    fun pinBankingShortcut(context: Context, targetPackage: String, customLabel: String? = null): Boolean {
        val appContext = context.applicationContext ?: context

        if (!BankingAppRegistry.isAllowed(targetPackage)) {
            Timber.tag(TAG).e("Refusing to pin shortcut for non-whitelisted package: $targetPackage")
            return false
        }

        val pm = appContext.packageManager
        val launchIntent = try {
            pm.getLaunchIntentForPackage(targetPackage)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error checking if banking app is installed: $targetPackage")
            null
        }

        if (launchIntent == null) {
            showToastOnMain(appContext, R.string.banking_app_not_installed)
            return false
        }

        val isSupported = try {
            ShortcutManagerCompat.isRequestPinShortcutSupported(appContext)
        } catch (e: Throwable) {
            Timber.tag(TAG).w(e, "Error checking pin shortcut support")
            false
        }

        if (!isSupported) {
            showToastOnMain(appContext, R.string.shortcut_not_supported)
            return false
        }

        val appLabel = customLabel ?: try {
            val appInfo = pm.getApplicationInfo(targetPackage, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            targetPackage
        }

        val icon = createIconSafely(appContext, targetPackage)

        val targetIntent = Intent(appContext, SafeBankingLauncherActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME, targetPackage)
            putExtra(EXTRA_LAUNCH_TOKEN, getOrCreateLaunchToken(appContext))
        }

        val shortcutId = SHORTCUT_ID_PREFIX + targetPackage.replace(".", "_")

        val longLabel = try {
            appContext.getString(R.string.banking_shortcut_custom_long_label_format, appLabel)
        } catch (e: Exception) {
            appLabel
        }

        val shortcutInfo = ShortcutInfoCompat.Builder(appContext, shortcutId)
            .setShortLabel(appLabel)
            .setLongLabel(longLabel)
            .setIcon(icon)
            .setIntent(targetIntent)
            .build()

        try {
            ShortcutManagerCompat.requestPinShortcut(appContext, shortcutInfo, null)
        } catch (e: Throwable) {
            Timber.tag(TAG).w(e, "Error requesting pin shortcut for $targetPackage")
        }

        showToastOnMain(appContext, R.string.shortcut_pin_success)

        return true
    }

    private fun showToastOnMain(appContext: Context, @StringRes resId: Int) {
        val showAction = Runnable {
            try {
                Toast.makeText(appContext, resId, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Toast failed")
            }
        }
        val mainLooper = try {
            Looper.getMainLooper()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Main Looper unavailable")
            null
        }
        if (mainLooper == null) {
            showAction.run()
        } else if (Looper.myLooper() == mainLooper) {
            showAction.run()
        } else {
            Handler(mainLooper).post(showAction)
        }
    }

    /**
     * تحويل آمن لأيقونة التطبيق البنكي إلى IconCompat مع تفادي انهيارات AdaptiveIconDrawable.
     */
    private fun createIconSafely(context: Context, targetPackage: String): IconCompat {
        return try {
            val drawable = context.packageManager.getApplicationIcon(targetPackage)
            val width = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else 108
            val height = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else 108
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            IconCompat.createWithBitmap(bitmap)
        } catch (e: Throwable) {
            Timber.tag(TAG).w(e, "Could not extract banking app icon for $targetPackage, using fallback")
            try {
                IconCompat.createWithResource(context, R.drawable.ic_bank)
            } catch (e2: Throwable) {
                IconCompat.createWithResource(context, R.mipmap.ic_launcher)
            }
        }
    }

    /**
     * التحقق مما إذا كان تطبيق إنستاباي مثبتاً على الهاتف.
     */
    fun isInstaPayInstalled(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return try {
            appContext.packageManager.getLaunchIntentForPackage(BankingCloakManager.INSTAPAY_PACKAGE) != null
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error checking if InstaPay is installed")
            false
        }
    }
}
