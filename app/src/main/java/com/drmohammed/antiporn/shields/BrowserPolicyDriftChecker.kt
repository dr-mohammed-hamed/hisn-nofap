package com.drmohammed.antiporn.shields

import android.os.Bundle

/**
 * Pure helper for detecting drift in core Chromium / managed browser restriction keys
 * and reading typed Bundle values safely without `containsKey()` null/type-mismatch false negatives.
 */
internal object BrowserPolicyDriftChecker {

    @Suppress("DEPRECATION")
    fun Bundle.getTypedInt(key: String): Int? = get(key) as? Int

    @Suppress("DEPRECATION")
    fun Bundle.getTypedBoolean(key: String): Boolean? = get(key) as? Boolean

    fun findCorePolicyDriftKey(
        incognitoModeAvailability: Int?,
        forceGoogleSafeSearch: Boolean?,
        safeSitesFilterBehavior: Int?,
        builtInDnsClientEnabled: Boolean?,
        dnsOverHttpsMode: String?,
        forceYouTubeRestrict: Int?,
        defaultSearchProviderEnabled: Boolean?,
        isIncognitoBlocked: Boolean,
        isForceGoogleSearchEnabled: Boolean,
        isYouTubeRestrictedModeEnabled: Boolean
    ): String? {
        val expectedIncognito = if (isIncognitoBlocked) 1 else 0
        if (incognitoModeAvailability != expectedIncognito) return "IncognitoModeAvailability"
        if (forceGoogleSafeSearch != true) return "ForceGoogleSafeSearch"
        if (safeSitesFilterBehavior != 1) return "SafeSitesFilterBehavior"
        if (builtInDnsClientEnabled != false) return "BuiltInDnsClientEnabled"
        if (dnsOverHttpsMode != "off") return "DnsOverHttpsMode"
        val expectedYtRestrict = if (isYouTubeRestrictedModeEnabled) 2 else 0
        if (forceYouTubeRestrict != expectedYtRestrict) return "ForceYouTubeRestrict"
        if (isForceGoogleSearchEnabled && defaultSearchProviderEnabled != true) {
            return "DefaultSearchProviderEnabled"
        }
        return null
    }

    fun formatRestrictionsSummary(bundle: Bundle?): String {
        if (bundle == null || bundle.isEmpty) return "EMPTY"
        val incognito = bundle.getTypedInt("IncognitoModeAvailability")?.toString() ?: "unset"
        val safeSearch = bundle.getTypedBoolean("ForceGoogleSafeSearch")?.toString() ?: "unset"
        val safeSites = bundle.getTypedInt("SafeSitesFilterBehavior")?.toString() ?: "unset"
        val doh = bundle.getString("DnsOverHttpsMode") ?: "unset"
        val builtInDns = bundle.getTypedBoolean("BuiltInDnsClientEnabled")?.toString() ?: "unset"
        val forceGoogle = bundle.getTypedBoolean("DefaultSearchProviderEnabled")?.toString() ?: "unset"
        val ytRestrict = bundle.getTypedInt("ForceYouTubeRestrict")?.toString() ?: "unset"
        val ytSafety = bundle.getTypedBoolean("ForceYouTubeSafetyMode")?.toString() ?: "unset"
        val blocklistCount = bundle.getStringArray("URLBlocklist")?.size ?: 0
        val allowlistCount = bundle.getStringArray("URLAllowlist")?.size ?: 0
        return "incognito=$incognito, safeSearch=$safeSearch, safeSites=$safeSites, doh=$doh, builtInDns=$builtInDns, defaultSearch=$forceGoogle, ytRestrict=$ytRestrict, ytSafety=$ytSafety, blocklist=$blocklistCount, allowlist=$allowlistCount"
    }
}
