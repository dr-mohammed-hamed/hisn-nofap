package com.drmohammed.antiporn.core.freeze

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import timber.log.Timber

/**
 * 5-Gate safety policy determining whether a package rejected by
 * `DevicePolicyManager.setPackagesSuspended()` may safely fall back to
 * `DevicePolicyManager.setApplicationHidden(true)`.
 *
 * Guarantees zero false positives on non-listed apps and critical OS roles.
 */
object PackageFreezeFallbackPolicy {

    private const val TAG = "AntiPorn_FreezePolicy"

    /**
     * Explicit, minimal registry of packages allowed to fall back to `setApplicationHidden(true)`
     * ONLY after Android explicitly rejects `setPackagesSuspended(true)`.
     *
     * Currently scoped strictly to Google Play Store (`com.android.vending`), which Android 10
     * protects as `mRequiredVerifierPackage`. Additional packages can be added here cleanly later.
     */
    val ELIGIBLE_FALLBACK_PACKAGES: Set<String> = setOf(
        CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE
    )

    private const val FAIL_CLOSED_SENTINEL = "*"

    private val defaultEssentialImmunePackagesProvider: (Context) -> Set<String> = { context ->
        try {
            CurfewAppResolver.resolveEssentialImmunePackages(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving essential immune packages; failing closed")
            setOf(FAIL_CLOSED_SENTINEL)
        }
    }

    private val defaultActiveDeviceAdminsProvider: (Context) -> Set<String> = { context ->
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            val admins = dpm?.activeAdmins
            if (dpm == null || admins == null) {
                Timber.tag(TAG).w("Active device admins unavailable; failing closed")
                setOf(FAIL_CLOSED_SENTINEL)
            } else {
                admins.mapNotNull { it?.packageName }.toSet()
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed querying active device admins; failing closed")
            setOf(FAIL_CLOSED_SENTINEL)
        }
    }

    private val defaultSystemRolePackagesProvider: (Context) -> Set<String> = { context ->
        collectCriticalSystemRolePackages(context)
    }

    @VisibleForTesting
    internal var extraEligiblePackagesForTest: Set<String>? = null

    @VisibleForTesting
    internal var essentialImmunePackagesProvider: (Context) -> Set<String> = defaultEssentialImmunePackagesProvider

    @VisibleForTesting
    internal var activeDeviceAdminsProvider: (Context) -> Set<String> = defaultActiveDeviceAdminsProvider

    @VisibleForTesting
    internal var systemRolePackagesProvider: (Context) -> Set<String> = defaultSystemRolePackagesProvider

    @VisibleForTesting
    internal fun resetForTest() {
        extraEligiblePackagesForTest = null
        essentialImmunePackagesProvider = defaultEssentialImmunePackagesProvider
        activeDeviceAdminsProvider = defaultActiveDeviceAdminsProvider
        systemRolePackagesProvider = defaultSystemRolePackagesProvider
    }

    fun isInEligibleRegistry(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val registry = extraEligiblePackagesForTest ?: ELIGIBLE_FALLBACK_PACKAGES
        return registry.any { it.equals(packageName, ignoreCase = true) }
    }

    /**
     * Evaluates Gates 3 & 4 (safety role blocklist + explicit registry check).
     * Gates 1, 2, and 5 are enforced directly inside [PackageFreezeEngine].
     */
    fun isEligibleForHideFallback(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false

        // Gate 4: Explicit registry gate (strictly scoped to prevent false positives)
        if (!isInEligibleRegistry(packageName)) {
            return false
        }

        // Gate 3a: Self-protection & static immunity
        val selfPkg = context.packageName
        if (!selfPkg.isNullOrBlank() && packageName.equals(selfPkg, ignoreCase = true)) {
            return false
        }
        if (AppPolicyRegistry.isImmune(packageName)) {
            return false
        }

        // Gate 3b: Runtime essential roles (launcher, IME, dialer, SMS, camera, contacts, clock)
        val essentialImmune = essentialImmunePackagesProvider(context)
        if (FAIL_CLOSED_SENTINEL in essentialImmune ||
            essentialImmune.any { it.equals(packageName, ignoreCase = true) }
        ) {
            return false
        }

        // Gate 3c: Active device admins (fail closed if unreadable)
        val activeAdmins = activeDeviceAdminsProvider(context)
        if (FAIL_CLOSED_SENTINEL in activeAdmins ||
            activeAdmins.any { it.equals(packageName, ignoreCase = true) }
        ) {
            return false
        }

        // Gate 3d: Package installer / uninstaller / permission controller / home handlers
        val systemRoles = systemRolePackagesProvider(context)
        if (FAIL_CLOSED_SENTINEL in systemRoles ||
            systemRoles.any { it.equals(packageName, ignoreCase = true) }
        ) {
            return false
        }

        return true
    }

    private fun collectCriticalSystemRolePackages(context: Context): Set<String> {
        val roles = mutableSetOf<String>()
        val pm = context.packageManager ?: run {
            Timber.tag(TAG).w("PackageManager unavailable while collecting system roles; failing closed")
            return setOf(FAIL_CLOSED_SENTINEL)
        }

        val criticalIntents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            Intent(Intent.ACTION_INSTALL_PACKAGE),
            Intent(Intent.ACTION_UNINSTALL_PACKAGE),
            Intent("android.intent.action.MANAGE_PERMISSIONS")
        )
        for (intent in criticalIntents) {
            try {
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                }
                resolved.mapNotNull { it.activityInfo?.packageName?.takeIf { pkg -> pkg.isNotBlank() } }
                    .let { roles.addAll(it) }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed querying critical system role for action=%s; failing closed", intent.action)
                return setOf(FAIL_CLOSED_SENTINEL)
            }
        }

        return roles
    }
}
