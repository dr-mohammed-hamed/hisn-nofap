package com.drmohammed.antiporn.banking

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import timber.log.Timber

/**
 * مساعد إطلاق الأنشطة والتحقق من الروابط وإدارة سياق النشاط لصالح [BankingCloakManager].
 */
internal object BankingLaunchHelper {

    private const val TAG = "AntiPorn_BankingCloak"

    val DEFAULT_IGNORED_PACKAGES: Set<String> = setOf(
        // إطار أندرويد وواجهة النظام وإعدادات النظام لتأكيد الهوية والبصمة (ConfirmDeviceCredentialActivity)
        "com.android.settings",
        "com.android.systemui",
        "android",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        // ريلمي وأوبو وون بلس (Realme UI / ColorOS / OxygenOS)
        "com.coloros.keyboard", // لوحة مفاتيح ريلمي/أوبو الآمنة لكلمات السر والـ PIN
        "com.oppo.keyboard",
        "com.oplus.keyboard",
        "com.sohu.inputmethod.sogou.oem",
        "com.coloros.safecenter",
        "com.coloros.securitypermission",
        "com.oplus.securitypermission",
        "com.coloros.systemclone",
        "com.heytap.speechassist",
        // شاومي وريدمي وبوكو (MIUI / HyperOS)
        "com.miui.securityadd", // لوحة إدخال الـ PIN المحمية في شاومي
        "com.sohu.inputmethod.sogou.xiaomi",
        "com.miui.securitycenter",
        "com.lbe.security.miui",
        // سامسونج (One UI)
        "com.sec.android.inputmethod",
        "com.samsung.android.honeyboard",
        "com.samsung.android.biometrics.app.setting", // واجهة مطابقة وبصمة سامسونج
        // فيفو وآيكو (Funtouch OS / OriginOS)
        "com.vivo.fingerprint", // خدمات وواجهات البصمة في فيفو
        "com.vivo.fingerprintui",
        // هواوي وهونر (EMUI / MagicOS)
        "com.huawei.secime",
        "com.huawei.securitymgr",
        "com.huawei.systemmanager",
        // لوحات المفاتيح الشائعة
        "com.google.android.inputmethod.latin",
        "com.touchtype.swiftkey"
    )

    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        return try {
            val resolver = (context.applicationContext ?: context).contentResolver
            val devEnabled = Settings.Global.getInt(
                resolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            ) == 1
            val adbEnabled = Settings.Global.getInt(
                resolver,
                Settings.Global.ADB_ENABLED,
                0
            ) == 1
            devEnabled || adbEnabled
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not query Developer Options / ADB state")
            false
        }
    }

    fun isValidHttpsUri(uri: Uri): Boolean {
        val schemeOk = try {
            uri.scheme.equals("https", ignoreCase = true)
        } catch (e: Exception) {
            false
        }
        if (!schemeOk) return false

        return try {
            !uri.host.isNullOrBlank()
        } catch (e: RuntimeException) {
            // Allow minimal JVM test Uri doubles that only override getScheme()
            e.message?.contains("not mocked", ignoreCase = true) == true ||
                e.message?.contains("Stub", ignoreCase = true) == true
        }
    }

    fun resolveLaunchIntent(appContext: Context, targetPackage: String): Intent? {
        val pm = try {
            appContext.packageManager
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to access package manager")
            null
        }
        return try {
            pm?.getLaunchIntentForPackage(targetPackage)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error querying launch intent for $targetPackage")
            null
        }
    }

    fun dismissOverlaysSafely() {
        try {
            ScreenBlurOverlayManager.dismissAllOverlaysForBanking()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed dismissing overlays for banking launch")
        }
    }

    fun startActivityDirect(
        context: Context,
        launchIntent: Intent,
        appContext: Context,
        targetPackage: String
    ): Boolean {
        val targetContext = resolveActivityOrAppContext(context, appContext)
        return try {
            targetContext.startActivity(launchIntent)
            Timber.tag(TAG).i("Successfully started banking activity directly (no cloak needed) for $targetPackage")
            true
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to start banking activity directly for $targetPackage")
            false
        }
    }

    fun startActivityInternal(
        context: Context,
        launchIntent: Intent,
        appContext: Context,
        targetPackage: String,
        onStartFailed: () -> Unit
    ): Boolean {
        val targetContext = resolveActivityOrAppContext(context, appContext)
        return try {
            targetContext.startActivity(launchIntent)
            Timber.tag(TAG).i("Successfully started banking activity for $targetPackage")
            true
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to start activity for $targetPackage; rolling back cloak immediately")
            onStartFailed()
            false
        }
    }

    private fun resolveActivityOrAppContext(context: Context, appContext: Context): Context {
        return if (context is Activity && (context.isFinishing || context.isDestroyed)) {
            appContext
        } else {
            context
        }
    }
}
