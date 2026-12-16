package com.drmohammed.antiporn.shields

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.contract.ProtectionShield
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.ShieldResult
import com.drmohammed.antiporn.core.model.ShieldStatus
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.core.util.BrowserUrlSanitizer
import com.drmohammed.antiporn.data.repository.PolicyRepository

/**
 * Isolated security shield that disables Incognito / Private browsing and enforces
 * Google SafeSearch, YouTube Restricted Mode, SafeSites filters, and URL filtering on Chromium browsers.
 */
object BrowserShield : ProtectionShield {

    private const val TAG = "AntiPorn_BrowserShield"

    override val id: String = "browser"
    override val titleResId: Int = R.string.card_browser_title

    private data class BrowserRestrictionsCacheKey(
        val policyVersion: Long,
        val isIncognitoBlocked: Boolean,
        val isYouTubeRestrictedModeEnabled: Boolean,
        val browserFilterMode: Int,
        val isTelegramWebBlocked: Boolean,
        val customBlockedUrls: Set<String>,
        val customAllowedUrls: Set<String>,
        val targetPackages: List<String>
    )

    @Volatile
    private var lastAppliedCacheKey: BrowserRestrictionsCacheKey? = null

    fun invalidateRestrictionsCache() {
        lastAppliedCacheKey = null
    }

    val TARGET_BROWSER_PACKAGES: List<String> get() = AppPolicyRegistry.getTargetBrowserPackages()

    fun buildBrowserRestrictionsBundle(policy: DevicePolicyBundle): Bundle {
        return Bundle().apply {
            putInt("IncognitoModeAvailability", if (policy.isIncognitoBlocked) 1 else 0)
            putInt("InPrivateModeAvailability", if (policy.isIncognitoBlocked) 1 else 0)
            putBoolean("ForceGoogleSafeSearch", true)
            putBoolean("ForceYouTubeSafetyMode", policy.isYouTubeRestrictedModeEnabled)
            putInt("ForceYouTubeRestrict", if (policy.isYouTubeRestrictedModeEnabled) 2 else 0)
            putInt("SafeSitesFilterBehavior", 1)
            putBoolean("BrowserGuestModeEnabled", false)
            putBoolean("BuiltInDnsClientEnabled", false)
            putString("DnsOverHttpsMode", "off")

            val (blocklist, allowlist) = resolveUrlFilterLists(policy)
            putStringArray("URLBlocklist", blocklist)
            putStringArray("URLBlacklist", blocklist)
            putStringArray("URLAllowlist", allowlist)
            putStringArray("URLWhitelist", allowlist)
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun resolveUrlFilterLists(policy: DevicePolicyBundle): Pair<Array<String>, Array<String>> {
        val webProxyBlocked = com.drmohammed.antiporn.core.network.dns.WebProxyBypassRegistry.CHROMIUM_URL_BLOCKLIST_ENTRIES
        val telegramBlocked = if (policy.isTelegramWebBlocked) {
            com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS
        } else {
            emptySet()
        }
        val alwaysBlocked = (webProxyBlocked + telegramBlocked).distinct()

        return when (policy.browserFilterMode) {
            DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST ->
                (policy.customBlockedUrls + alwaysBlocked).distinct().toTypedArray() to emptyArray()
            DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY -> {
                val rawAllowed = policy.customAllowedUrls.map { BrowserUrlSanitizer.cleanForChromiumAllowlist(it) }
                val fullAllowlist = (rawAllowed +
                        BrowserUrlSanitizer.CAPTIVE_PORTAL_EXEMPTIONS +
                        BrowserUrlSanitizer.EDUCATIONAL_ALLOWLIST_RULES +
                        BrowserUrlSanitizer.TECHNICAL_HELPER_EXEMPTIONS
                ).distinct()
                arrayOf("*", "chrome://flags*") to fullAllowlist.toTypedArray()
            }
            else ->
                alwaysBlocked.toTypedArray() to emptyArray()
        }
    }

    fun buildBrowserRestrictionsBundle(isIncognitoBlocked: Boolean = true): Bundle {
        val policy = DevicePolicyBundle.defaultPolicy().copy(isIncognitoBlocked = isIncognitoBlocked)
        return buildBrowserRestrictionsBundle(policy)
    }

    private fun resolveInstalledTargetBrowsers(pm: PackageManager): List<String> {
        return try {
            val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
            val installedNames = HashSet<String>(installed.size)
            for (info in installed) {
                info.packageName?.let { installedNames.add(it) }
            }
            val matched = TARGET_BROWSER_PACKAGES.filter { it in installedNames }
            if (matched.isNotEmpty()) matched else TARGET_BROWSER_PACKAGES
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying installed packages for BrowserShield; falling back to full target list", e)
            TARGET_BROWSER_PACKAGES
        }
    }

    fun applyBrowserRestrictions(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        policy: DevicePolicyBundle,
        context: Context? = null
    ): Boolean {
        val targetPackages = if (context != null) {
            resolveInstalledTargetBrowsers(context.packageManager)
        } else {
            TARGET_BROWSER_PACKAGES
        }
        val cacheKey = BrowserRestrictionsCacheKey(
            policyVersion = policy.version,
            isIncognitoBlocked = policy.isIncognitoBlocked,
            isYouTubeRestrictedModeEnabled = policy.isYouTubeRestrictedModeEnabled,
            browserFilterMode = policy.browserFilterMode,
            isTelegramWebBlocked = policy.isTelegramWebBlocked,
            customBlockedUrls = policy.customBlockedUrls,
            customAllowedUrls = policy.customAllowedUrls,
            targetPackages = targetPackages
        )
        if (lastAppliedCacheKey == cacheKey) {
            Log.d(TAG, "Skipping setApplicationRestrictions; bundle unchanged (policyVersion=${policy.version}, targets=${targetPackages.size})")
            return true
        }

        val bundle = buildBrowserRestrictionsBundle(policy)
        var appliedCount = 0
        for (pkg in targetPackages) {
            try {
                dpm.setApplicationRestrictions(admin, pkg, bundle)
                appliedCount++
                Log.d(TAG, "Applied browser restrictions to $pkg (filterMode=${policy.browserFilterMode}, incognitoBlocked=${policy.isIncognitoBlocked})")
            } catch (e: Exception) {
                Log.d(TAG, "Could not apply browser restrictions to $pkg: ${e.message}")
            }
        }
        if (appliedCount > 0) {
            lastAppliedCacheKey = cacheKey
        }
        Log.i(TAG, "Applied browser restrictions to $appliedCount/${targetPackages.size} packages")
        return appliedCount > 0
    }

    fun applyBrowserRestrictions(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        isIncognitoBlocked: Boolean = true
    ): Boolean {
        val policy = DevicePolicyBundle.defaultPolicy().copy(isIncognitoBlocked = isIncognitoBlocked)
        return applyBrowserRestrictions(dpm, admin, policy)
    }

    fun checkBrowserRestrictions(context: Context, dpm: DevicePolicyManager, admin: ComponentName): Boolean {
        val isIncognitoBlocked = try {
            PolicyRepository.getInstance(context.applicationContext).getCurrentPolicy().isIncognitoBlocked
        } catch (e: Exception) {
            true
        }

        val expectedMode = if (isIncognitoBlocked) 1 else 0

        val pm = context.packageManager
        val installedBrowsers = TARGET_BROWSER_PACKAGES.filter { pkg ->
            try {
                pm.getPackageInfo(pkg, 0)
                true
            } catch (e: Exception) {
                false
            }
        }

        if (installedBrowsers.isNotEmpty()) {
            for (pkg in installedBrowsers) {
                try {
                    val restrictions: Bundle? = try {
                        dpm.getApplicationRestrictions(admin, pkg)
                    } catch (e: Exception) {
                        null
                    }
                    val currentMode = restrictions?.getInt("IncognitoModeAvailability", 0) ?: 0
                    if (currentMode != expectedMode) {
                        Log.w(TAG, "Installed browser $pkg Incognito mode ($currentMode) does not match expected ($expectedMode)!")
                        return false
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Could not check restrictions for $pkg: ${e.message}")
                    return false
                }
            }
            return true
        }

        // Fallback when no target browser is installed yet: check if DPM has restrictions recorded
        return checkBrowserRestrictions(dpm, admin, isIncognitoBlocked)
    }

    fun checkBrowserRestrictions(dpm: DevicePolicyManager, admin: ComponentName, isIncognitoBlocked: Boolean = true): Boolean {
        if (!isIncognitoBlocked) {
            return true
        }
        for (pkg in TARGET_BROWSER_PACKAGES) {
            try {
                val restrictions: Bundle? = try {
                    dpm.getApplicationRestrictions(admin, pkg)
                } catch (e: Exception) {
                    null
                }
                if (restrictions?.getInt("IncognitoModeAvailability", 0) == 1) {
                    return true
                }
            } catch (e: Exception) {
                Log.d(TAG, "Could not check restrictions for $pkg: ${e.message}")
            }
        }
        return false
    }

    override fun apply(context: Context, dpm: DevicePolicyManager, admin: ComponentName): ShieldResult {
        if (!ProtectionEngine.isDeviceOwner(context)) {
            return ShieldResult(
                shieldId = id,
                success = false,
                message = context.getString(R.string.toast_not_device_owner)
            )
        }

        return try {
            val policy = PolicyRepository.getInstance(context.applicationContext).getCurrentPolicy()
            val applied = applyBrowserRestrictions(dpm, admin, policy, context)
            ShieldResult(
                shieldId = id,
                success = applied,
                message = if (applied) {
                    context.getString(R.string.shield_browser_success)
                } else {
                    context.getString(R.string.card_browser_unblocked)
                }
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error applying browser restrictions", e)
            ShieldResult(
                shieldId = id,
                success = false,
                message = context.getString(R.string.toast_error_applying, e.localizedMessage ?: "Unknown")
            )
        }
    }

    override fun checkStatus(context: Context, dpm: DevicePolicyManager, admin: ComponentName): ShieldStatus {
        if (!ProtectionEngine.isDeviceOwner(context)) {
            return ShieldStatus.Disabled(context.getString(R.string.card_device_owner_inactive))
        }

        val isRestricted = checkBrowserRestrictions(context, dpm, admin)
        return if (isRestricted) {
            ShieldStatus.Active(context.getString(R.string.card_browser_active))
        } else {
            ShieldStatus.NeedsEnforcement(context.getString(R.string.card_browser_unblocked))
        }
    }
}
