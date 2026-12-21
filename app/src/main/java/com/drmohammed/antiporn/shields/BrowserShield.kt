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
    private const val DEFAULT_SEARCH_PROVIDER_NAME = "Google"
    private const val DEFAULT_SEARCH_PROVIDER_SEARCH_URL =
        "https://www.google.com/search?q={searchTerms}&safe=active"
    private const val DEFAULT_SEARCH_PROVIDER_SUGGEST_URL =
        "https://www.google.com/complete/search?output=chrome&q={searchTerms}"
    internal const val MAX_WORD_SHIELD_CHROMIUM_DOMAINS = 200

    override val id: String = "browser"
    override val titleResId: Int = R.string.card_browser_title

    private data class BrowserRestrictionsCacheKey(
        val policyVersion: Long,
        val isIncognitoBlocked: Boolean,
        val isYouTubeRestrictedModeEnabled: Boolean,
        val isForceGoogleSearchEnabled: Boolean,
        val browserFilterMode: Int,
        val isTelegramWebBlocked: Boolean,
        val customBlockedUrls: Set<String>,
        val customAllowedUrls: Set<String>,
        val wordShieldBlockedDomains: Set<String>,
        val targetPackages: List<String>,
        val isBlockExternalVpnEnabled: Boolean
    )

    private val restrictionsLock = Any()

    @Volatile
    private var lastAppliedCacheKey: BrowserRestrictionsCacheKey? = null

    fun invalidateRestrictionsCache() {
        synchronized(restrictionsLock) {
            lastAppliedCacheKey = null
        }
    }

    val TARGET_BROWSER_PACKAGES: List<String> get() = AppPolicyRegistry.getTargetBrowserPackages()

    @androidx.annotation.VisibleForTesting
    internal fun buildBrowserRestrictionsEntries(
        policy: DevicePolicyBundle,
        precomputedWordShieldDomains: List<String>? = null
    ): Map<String, Any> {
        val (blocklist, allowlist) = resolveUrlFilterLists(policy, precomputedWordShieldDomains)
        return linkedMapOf<String, Any>().apply {
            put("IncognitoModeAvailability", if (policy.isIncognitoBlocked) 1 else 0)
            put("InPrivateModeAvailability", if (policy.isIncognitoBlocked) 1 else 0)
            put("ForceGoogleSafeSearch", true)
            if (policy.isForceGoogleSearchEnabled) {
                put("DefaultSearchProviderEnabled", true)
                put("DefaultSearchProviderName", DEFAULT_SEARCH_PROVIDER_NAME)
                put("DefaultSearchProviderSearchURL", DEFAULT_SEARCH_PROVIDER_SEARCH_URL)
                put("DefaultSearchProviderSuggestURL", DEFAULT_SEARCH_PROVIDER_SUGGEST_URL)
            }
            // IMPORTANT: When isForceGoogleSearchEnabled is false, intentionally OMIT all
            // DefaultSearchProvider* keys. Setting DefaultSearchProviderEnabled=false in Chromium
            // disables omnibox search completely instead of restoring user choice.
            put("ForceYouTubeSafetyMode", policy.isYouTubeRestrictedModeEnabled)
            put("ForceYouTubeRestrict", if (policy.isYouTubeRestrictedModeEnabled) 2 else 0)
            put("SafeSitesFilterBehavior", 1)
            put("BrowserGuestModeEnabled", false)
            put("BuiltInDnsClientEnabled", false)
            put("DnsOverHttpsMode", "off")
            put("SSLErrorOverrideAllowed", false)
            if (policy.isBlockExternalVpnEnabled || policy.browserFilterMode != DevicePolicyBundle.BROWSER_FILTER_OFF) {
                put("ExtensionInstallBlocklist", arrayOf("*"))
            }
            put("URLBlocklist", blocklist)
            put("URLBlacklist", blocklist)
            put("URLAllowlist", allowlist)
            put("URLWhitelist", allowlist)
        }
    }

    fun buildBrowserRestrictionsBundle(
        policy: DevicePolicyBundle,
        precomputedWordShieldDomains: List<String>? = null
    ): Bundle {
        return Bundle().apply {
            for ((key, value) in buildBrowserRestrictionsEntries(policy, precomputedWordShieldDomains)) {
                when (value) {
                    is Int -> putInt(key, value)
                    is Boolean -> putBoolean(key, value)
                    is String -> putString(key, value)
                    is Array<*> -> @Suppress("UNCHECKED_CAST") putStringArray(key, value as Array<String>)
                }
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun extractExplicitDomainsFromWordShield(policy: DevicePolicyBundle): List<String> {
        if (!policy.wordShieldConfig.isEffectivelyActive()) return emptyList()
        val result = LinkedHashSet<String>()
        for (raw in policy.wordShieldConfig.blockedWords) {
            if (result.size >= MAX_WORD_SHIELD_CHROMIUM_DOMAINS) break
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) continue
            if (trimmed.contains('*') || trimmed.contains('#') || !trimmed.contains('.')) continue

            val sanitized = BrowserUrlSanitizer.sanitize(trimmed) ?: continue
            if (sanitized.contains('*')) continue

            val hostPart = sanitized.substringBefore('/').substringBefore('?').substringBefore(':')
            val labels = hostPart.split('.')
            if (labels.size < 2) continue
            val tld = labels.last()
            if (tld.length < 2 || tld.none { it.isLetter() }) continue
            if (labels.all { label -> label.all { it.isDigit() } }) continue
            if (labels.all { it.length == 1 }) continue

            result.add(sanitized)
        }
        return result.toList()
    }

    @androidx.annotation.VisibleForTesting
    internal fun resolveUrlFilterLists(
        policy: DevicePolicyBundle,
        precomputedWordShieldDomains: List<String>? = null
    ): Pair<Array<String>, Array<String>> {
        if (policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY) {
            val rawAllowed = policy.customAllowedUrls.map { BrowserUrlSanitizer.cleanForChromiumAllowlist(it) }
            val fullAllowlist = (rawAllowed +
                    BrowserUrlSanitizer.CAPTIVE_PORTAL_EXEMPTIONS +
                    BrowserUrlSanitizer.EDUCATIONAL_ALLOWLIST_RULES +
                    BrowserUrlSanitizer.TECHNICAL_HELPER_EXEMPTIONS
            ).distinct()
            return arrayOf("*", "chrome://flags*") to fullAllowlist.toTypedArray()
        }
        val webProxyBlocked = com.drmohammed.antiporn.core.network.dns.WebProxyBypassRegistry.CHROMIUM_URL_BLOCKLIST_ENTRIES
        val telegramBlocked = if (policy.isTelegramWebBlocked) {
            com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS
        } else {
            emptySet()
        }
        val wordShieldDomains = precomputedWordShieldDomains ?: extractExplicitDomainsFromWordShield(policy)
        val alwaysBlocked = (webProxyBlocked + telegramBlocked + wordShieldDomains).distinct()

        return when (policy.browserFilterMode) {
            DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST ->
                (policy.customBlockedUrls + alwaysBlocked).distinct().toTypedArray() to emptyArray()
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
    ): Boolean = synchronized(restrictionsLock) {
        val targetPackages = if (context != null) {
            resolveInstalledTargetBrowsers(context.packageManager)
        } else {
            TARGET_BROWSER_PACKAGES
        }
        val wordShieldDomains = if (policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY) {
            emptyList()
        } else {
            extractExplicitDomainsFromWordShield(policy)
        }
        val cacheKey = BrowserRestrictionsCacheKey(
            policyVersion = policy.version,
            isIncognitoBlocked = policy.isIncognitoBlocked,
            isYouTubeRestrictedModeEnabled = policy.isYouTubeRestrictedModeEnabled,
            isForceGoogleSearchEnabled = policy.isForceGoogleSearchEnabled,
            browserFilterMode = policy.browserFilterMode,
            isTelegramWebBlocked = policy.isTelegramWebBlocked,
            customBlockedUrls = policy.customBlockedUrls,
            customAllowedUrls = policy.customAllowedUrls,
            wordShieldBlockedDomains = wordShieldDomains.toSet(),
            targetPackages = targetPackages,
            isBlockExternalVpnEnabled = policy.isBlockExternalVpnEnabled
        )
        if (lastAppliedCacheKey == cacheKey) {
            Log.d(TAG, "Skipping setApplicationRestrictions; bundle unchanged (policyVersion=${policy.version}, targets=${targetPackages.size})")
            return@synchronized true
        }

        val bundle = buildBrowserRestrictionsBundle(policy, wordShieldDomains)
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
        if (targetPackages.isNotEmpty() && appliedCount == targetPackages.size) {
            lastAppliedCacheKey = cacheKey
        } else {
            lastAppliedCacheKey = null
        }
        Log.i(TAG, "Applied browser restrictions to $appliedCount/${targetPackages.size} packages")
        return@synchronized appliedCount > 0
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
        val policy = try {
            PolicyRepository.getInstance(context.applicationContext).getCurrentPolicy()
        } catch (e: Exception) {
            null
        }
        val isIncognitoBlocked = policy?.isIncognitoBlocked ?: true
        val isForceGoogleSearchEnabled = policy?.isForceGoogleSearchEnabled ?: true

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
                        invalidateRestrictionsCache()
                        return false
                    }
                    if (isForceGoogleSearchEnabled &&
                        restrictions?.getBoolean("DefaultSearchProviderEnabled", false) != true
                    ) {
                        Log.w(TAG, "Installed browser $pkg DefaultSearchProviderEnabled does not match expected (true)!")
                        invalidateRestrictionsCache()
                        return false
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Could not check restrictions for $pkg: ${e.message}")
                    invalidateRestrictionsCache()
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
