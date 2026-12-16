package com.drmohammed.antiporn.core.network

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import timber.log.Timber

/**
 * Safe, crash-proof router for Android Data Saver, Xiaomi/HyperOS hidden Data Saver &
 * Security Firewall screens, VPN settings, and Application Details fallback.
 *
 * Every candidate [Intent] is resolved via [PackageManager] and verified to be exported
 * before launching, with [Throwable] catching around `startActivity` to guard against
 * OEM `SecurityException` and `ActivityNotFoundException`.
 */
object OemNetworkSettingsRouter {

    private const val TAG = "AntiPorn_OemSettings"
    private const val ACTION_DATA_SAVER_SETTINGS = "android.settings.DATA_SAVER_SETTINGS"
    private const val MIUI_FIREWALL_PACKAGE = "com.miui.securitycenter"
    private const val LEGACY_MIUI_FIREWALL_PACKAGE = "com.miui.networkassistant"
    private const val MIUI_FIREWALL_ACTIVITY = "com.miui.networkassistant.ui.activity.FirewallActivity"
    private const val MIUI_NETWORK_ASSISTANT_ACTIVITY = "com.miui.networkassistant.ui.NetworkAssistantActivity"
    private const val ACTION_MIUI_FIREWALL = "miui.intent.action.NETWORKASSISTANT_FIREWALL"

    internal data class ResolvedActivityInfo(
        val packageName: String,
        val className: String,
        val exported: Boolean,
        val permission: String? = null
    )

    internal data class SettingsTarget(
        val action: String? = null,
        val dataUri: String? = null,
        val componentPackage: String? = null,
        val componentClass: String? = null
    ) {
        fun key(): String = action ?: componentClass.orEmpty()

        fun toIntent(): Intent = Intent().apply {
            if (action != null) setAction(action)
            if (dataUri != null) data = Uri.parse(dataUri)
            if (componentPackage != null && componentClass != null) {
                component = ComponentName(componentPackage, componentClass)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    @VisibleForTesting
    @Volatile
    internal var activityResolver: (Context, Intent) -> ResolvedActivityInfo? = ::defaultActivityResolver

    @VisibleForTesting
    @Volatile
    internal var intentLauncher: (Context, Intent) -> Unit = { ctx, intent ->
        ctx.startActivity(intent)
    }

    @VisibleForTesting
    @Volatile
    internal var targetResolver: (Context, SettingsTarget) -> ResolvedActivityInfo? = { ctx, target ->
        activityResolver(ctx, target.toIntent())
    }

    @VisibleForTesting
    @Volatile
    internal var targetLauncher: (Context, SettingsTarget) -> Unit = { ctx, target ->
        intentLauncher(ctx, target.toIntent())
    }

    @VisibleForTesting
    @Volatile
    internal var manufacturerProvider: () -> String = { Build.MANUFACTURER.orEmpty() }

    @VisibleForTesting
    @Volatile
    internal var sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }

    fun isXiaomiOrHyperOs(manufacturer: String = manufacturerProvider()): Boolean {
        return manufacturer.equals("Xiaomi", ignoreCase = true) ||
            manufacturer.equals("Redmi", ignoreCase = true) ||
            manufacturer.equals("POCO", ignoreCase = true)
    }

    fun openDataSaverOrAppSettings(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val pkg = appCtx.packageName

        val candidates = mutableListOf<SettingsTarget>()
        if (isXiaomiOrHyperOs()) {
            candidates += SettingsTarget(
                componentPackage = "com.android.settings",
                componentClass = "com.android.settings.Settings\$DataSaverSummaryActivity"
            )
            candidates += SettingsTarget(action = ACTION_DATA_SAVER_SETTINGS)
            if (sdkIntProvider() >= Build.VERSION_CODES.N) {
                candidates += SettingsTarget(
                    action = Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS,
                    dataUri = "package:$pkg"
                )
            }
        } else {
            if (sdkIntProvider() >= Build.VERSION_CODES.N) {
                candidates += SettingsTarget(
                    action = Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS,
                    dataUri = "package:$pkg"
                )
            }
            candidates += SettingsTarget(action = ACTION_DATA_SAVER_SETTINGS)
        }
        candidates += buildAppDetailsTarget(pkg)

        return launchFirstResolvedExported(context, candidates)
    }

    fun openOemFirewallOrAppSettings(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val pkg = appCtx.packageName

        val candidates = mutableListOf<SettingsTarget>()
        if (isXiaomiOrHyperOs()) {
            candidates += SettingsTarget(
                componentPackage = MIUI_FIREWALL_PACKAGE,
                componentClass = MIUI_FIREWALL_ACTIVITY
            )
            candidates += SettingsTarget(
                componentPackage = MIUI_FIREWALL_PACKAGE,
                componentClass = MIUI_NETWORK_ASSISTANT_ACTIVITY
            )
            candidates += SettingsTarget(
                componentPackage = LEGACY_MIUI_FIREWALL_PACKAGE,
                componentClass = MIUI_FIREWALL_ACTIVITY
            )
            candidates += SettingsTarget(action = ACTION_MIUI_FIREWALL)
            candidates += SettingsTarget(
                componentPackage = "com.android.settings",
                componentClass = "com.android.settings.Settings\$DataSaverSummaryActivity"
            )
        }
        if (sdkIntProvider() >= Build.VERSION_CODES.N) {
            candidates += SettingsTarget(
                action = Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS,
                dataUri = "package:$pkg"
            )
        }
        candidates += SettingsTarget(action = ACTION_DATA_SAVER_SETTINGS)
        candidates += buildAppDetailsTarget(pkg)

        return launchFirstResolvedExported(context, candidates)
    }

    fun openVpnSettings(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val candidates = listOf(
            SettingsTarget(action = Settings.ACTION_VPN_SETTINGS),
            buildAppDetailsTarget(appCtx.packageName)
        )
        return launchFirstResolvedExported(context, candidates)
    }

    fun openAppDetailsSettings(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return launchFirstResolvedExported(context, listOf(buildAppDetailsTarget(appCtx.packageName)))
    }

    private fun buildAppDetailsTarget(packageName: String): SettingsTarget =
        SettingsTarget(
            action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            dataUri = "package:$packageName"
        )

    private fun launchFirstResolvedExported(context: Context, candidates: List<SettingsTarget>): Boolean {
        for (target in candidates) {
            val resolved = try {
                targetResolver(context, target)
            } catch (t: Throwable) {
                Timber.tag(TAG).d(t, "Failed resolving settings target %s", target.key())
                null
            } ?: continue
            if (!resolved.exported || !resolved.permission.isNullOrBlank()) {
                Timber.tag(TAG).d(
                    "Skipping inaccessible settings target %s/%s (exported=%s, permission=%s)",
                    resolved.packageName,
                    resolved.className,
                    resolved.exported,
                    resolved.permission
                )
                continue
            }
            try {
                targetLauncher(context, target)
                return true
            } catch (t: Throwable) {
                Timber.tag(TAG).w(
                    t,
                    "Failed launching settings target %s/%s",
                    resolved.packageName,
                    resolved.className
                )
            }
        }
        return false
    }

    private fun defaultActivityResolver(ctx: Context, intent: Intent): ResolvedActivityInfo? {
        return try {
            val flags = if (intent.component != null) 0 else PackageManager.MATCH_DEFAULT_ONLY
            val resolveInfo = ctx.packageManager?.resolveActivity(intent, flags)
            val activityInfo = resolveInfo?.activityInfo
            if (activityInfo != null) {
                ResolvedActivityInfo(
                    packageName = activityInfo.packageName.orEmpty(),
                    className = activityInfo.name.orEmpty(),
                    exported = activityInfo.exported,
                    permission = activityInfo.permission
                )
            } else {
                null
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).d(t, "Failed resolving activity for intent=%s", intent.action ?: intent.component)
            null
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        activityResolver = ::defaultActivityResolver
        intentLauncher = { ctx, intent ->
            ctx.startActivity(intent)
        }
        targetResolver = { ctx, target ->
            activityResolver(ctx, target.toIntent())
        }
        targetLauncher = { ctx, target ->
            intentLauncher(ctx, target.toIntent())
        }
        manufacturerProvider = { Build.MANUFACTURER.orEmpty() }
        sdkIntProvider = { Build.VERSION.SDK_INT }
    }
}
