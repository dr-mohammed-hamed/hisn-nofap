package com.drmohammed.antiporn.core.engine

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.policy.AppClassification
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.Locale

enum class HighRiskReason {
    UNRELIABLE_PROFILE_COUNT,
    NON_CLONE_PROFILE_PRESENT,
    UNINSPECTABLE_EMPTY_CLONE,
    RISKY_CLONED_APPS,
    UNKNOWN_UNVERIFIABLE_CLONED_APPS
}

sealed class SecondaryProfileRiskResult {
    data object None : SecondaryProfileRiskResult()
    data class BenignClonesOnly(val appNames: List<String>) : SecondaryProfileRiskResult()
    data class HighRisk(
        val reason: HighRiskReason,
        val riskyAppNames: List<String> = emptyList(),
        val affectedUserIds: List<Int> = emptyList()
    ) : SecondaryProfileRiskResult()
}

/**
 * Fail-closed classifier for secondary Android profiles and Dual Apps.
 *
 * Strictly meant to run off the main thread (`Dispatchers.IO`). Inspects secondary profile
 * packages against User 0's [PackageManager], [AppPolicyRegistry], and browser/VPN heuristics.
 */
object SecondaryProfileRiskClassifier {

    private const val TAG = "AntiPorn_ProfileRisk"
    private const val BROWSER_PROBE_URL = "https://hisn-browser-probe.invalid"
    private const val VPN_SERVICE_ACTION = "android.net.VpnService"

    @VisibleForTesting
    internal enum class ClonedAppInspectionStatus {
        BENIGN,
        RISKY,
        UNKNOWN_UNVERIFIABLE
    }

    @VisibleForTesting
    internal data class ClonedAppSnapshot(
        val packageName: String,
        val displayName: String,
        val status: ClonedAppInspectionStatus
    )

    @VisibleForTesting
    internal data class SecondaryProfileSnapshot(
        val userId: Int,
        val profileType: SecondaryProfileDetector.ProfileType,
        val apps: List<ClonedAppSnapshot>
    )

    private val RISKY_EXACT_OR_PREFIX_PACKAGES = setOf(
        "mark.via",
        "org.lineageos.jelly",
        "acr.browser",
        "com.opera",
        "com.ecosia.android",
        "com.qwant.liberty",
        "com.ghostery.android",
        "com.naver.whale",
        "com.transsion.phoenix",
        "com.cloudflare.onedotonedotonedotone",
        "com.psiphon3",
        "org.getlantern.lantern",
        "com.tunnelbear.android",
        "com.hotspotshield",
        "com.privateinternetaccess.android",
        "org.torproject.android",
        "moe.nb4a",
        "io.nekohasekai.sfa",
        "com.github.kr328.clash",
        "com.github.shadowsocks"
    )

    private val BENIGN_NON_WEB_BROWSER_PREFIXES = setOf(
        "filebrowser",
        "docbrowser",
        "pdfbrowser",
        "mediabrowser",
        "musicbrowser",
        "photobrowser",
        "imagebrowser",
        "fontbrowser",
        "sqlitebrowser",
        "dbbrowser",
        "rootbrowser",
        "zipbrowser"
    )

    private val RISKY_PACKAGE_SEGMENTS = setOf(
        "chromium",
        "firefox",
        "torproject",
        "duckduckgo",
        "puffin",
        "ucmobile",
        "sbrowser",
        "emmx",
        "vivaldi",
        "cromite",
        "bromite",
        "iceraven",
        "waterfox",
        "librewolf",
        "vpn",
        "proxy",
        "socks",
        "shadowsocks",
        "v2ray",
        "xray",
        "wireguard",
        "openvpn",
        "psiphon",
        "orbot",
        "singbox",
        "clash",
        "nekobox",
        "hotspotshield"
    )

    fun classify(
        context: Context,
        preloadedProfiles: List<SecondaryProfileDetector.UnaffiliatedProfileInfo>? = null
    ): SecondaryProfileRiskResult {
        return try {
            val countResult = SecondaryProfileDetector.countSecondaryUsersAndProfiles(context)
            if (!countResult.reliable) {
                return SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNRELIABLE_PROFILE_COUNT)
            }

            val profiles = preloadedProfiles ?: SecondaryProfileDetector.getSecondaryProfiles(context)
            if (profiles.isEmpty()) {
                if (hasExtraLauncherProfile(context) || countResult.count > 0) {
                    return SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNINSPECTABLE_EMPTY_CLONE)
                }
                return SecondaryProfileRiskResult.None
            }

            val pm = context.packageManager
            val snapshots = profiles.map { profile -> buildProfileSnapshot(pm, profile) }
            classifySnapshots(
                countReliable = countResult.reliable,
                totalSecondaryCount = countResult.count,
                profiles = snapshots
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed classifying secondary profile risk; failing closed")
            SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNINSPECTABLE_EMPTY_CLONE)
        }
    }

    @VisibleForTesting
    internal fun classifySnapshots(
        countReliable: Boolean,
        totalSecondaryCount: Int,
        profiles: List<SecondaryProfileSnapshot>
    ): SecondaryProfileRiskResult {
        if (!countReliable) {
            return SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNRELIABLE_PROFILE_COUNT)
        }
        val distinctProfileCount = profiles.map { it.userId }.distinct().size
        if (totalSecondaryCount > distinctProfileCount) {
            return SecondaryProfileRiskResult.HighRisk(
                reason = HighRiskReason.UNINSPECTABLE_EMPTY_CLONE,
                affectedUserIds = profiles.map { it.userId }.distinct()
            )
        }
        if (totalSecondaryCount == 0 && profiles.isEmpty()) {
            return SecondaryProfileRiskResult.None
        }

        val nonCloneProfiles = profiles.filter {
            it.profileType != SecondaryProfileDetector.ProfileType.CLONE_APP
        }
        if (nonCloneProfiles.isNotEmpty()) {
            return SecondaryProfileRiskResult.HighRisk(
                reason = HighRiskReason.NON_CLONE_PROFILE_PRESENT,
                affectedUserIds = nonCloneProfiles.map { it.userId }.distinct()
            )
        }

        val emptyClones = profiles.filter { it.apps.isEmpty() }
        if (emptyClones.isNotEmpty()) {
            return SecondaryProfileRiskResult.HighRisk(
                reason = HighRiskReason.UNINSPECTABLE_EMPTY_CLONE,
                affectedUserIds = emptyClones.map { it.userId }.distinct()
            )
        }

        val riskyUserIds = linkedSetOf<Int>()
        val riskyAppNames = linkedSetOf<String>()
        val unverifiableUserIds = linkedSetOf<Int>()
        val unverifiableAppNames = linkedSetOf<String>()
        val benignAppNames = linkedSetOf<String>()

        for (profile in profiles) {
            for (app in profile.apps) {
                val label = app.displayName.takeIf { it.isNotBlank() } ?: app.packageName
                when (app.status) {
                    ClonedAppInspectionStatus.RISKY -> {
                        riskyUserIds.add(profile.userId)
                        riskyAppNames.add(label)
                    }
                    ClonedAppInspectionStatus.UNKNOWN_UNVERIFIABLE -> {
                        unverifiableUserIds.add(profile.userId)
                        unverifiableAppNames.add(label)
                    }
                    ClonedAppInspectionStatus.BENIGN -> {
                        benignAppNames.add(label)
                    }
                }
            }
        }

        if (riskyAppNames.isNotEmpty()) {
            return SecondaryProfileRiskResult.HighRisk(
                reason = HighRiskReason.RISKY_CLONED_APPS,
                riskyAppNames = riskyAppNames.toList(),
                affectedUserIds = riskyUserIds.toList()
            )
        }
        if (unverifiableAppNames.isNotEmpty()) {
            return SecondaryProfileRiskResult.HighRisk(
                reason = HighRiskReason.UNKNOWN_UNVERIFIABLE_CLONED_APPS,
                riskyAppNames = unverifiableAppNames.toList(),
                affectedUserIds = unverifiableUserIds.toList()
            )
        }
        return SecondaryProfileRiskResult.BenignClonesOnly(appNames = benignAppNames.toList())
    }

    @VisibleForTesting
    internal fun isRiskyPackageHeuristic(packageName: String): Boolean {
        val lower = packageName.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        if (RISKY_EXACT_OR_PREFIX_PACKAGES.any { lower == it || lower.startsWith("$it.") }) {
            return true
        }
        val segments = lower.split('.')
        return segments.any { seg ->
            isRiskyBrowserSegment(seg) || seg in RISKY_PACKAGE_SEGMENTS || seg.endsWith("vpn")
        }
    }

    private fun isRiskyBrowserSegment(segment: String): Boolean {
        if (!segment.contains("browser")) return false
        return BENIGN_NON_WEB_BROWSER_PREFIXES.none { prefix ->
            segment == prefix || segment.startsWith(prefix) || segment.endsWith(prefix)
        }
    }

    private fun buildProfileSnapshot(
        pm: PackageManager?,
        profile: SecondaryProfileDetector.UnaffiliatedProfileInfo
    ): SecondaryProfileSnapshot {
        val alignedNames = profile.clonedAppNames.size == profile.clonedPackageNames.size
        val apps = profile.clonedPackageNames.mapIndexed { index, pkg ->
            val fallbackName = if (alignedNames) {
                profile.clonedAppNames.getOrNull(index)?.takeIf { it.isNotBlank() } ?: pkg
            } else {
                pkg
            }
            val (status, resolvedLabel) = inspectPackageInUserZero(pm, pkg)
            ClonedAppSnapshot(
                packageName = pkg,
                displayName = resolvedLabel?.takeIf { it.isNotBlank() } ?: fallbackName,
                status = status
            )
        }
        return SecondaryProfileSnapshot(
            userId = profile.userId,
            profileType = profile.profileType,
            apps = apps
        )
    }

    private fun inspectPackageInUserZero(
        pm: PackageManager?,
        pkg: String
    ): Pair<ClonedAppInspectionStatus, String?> {
        val classification = AppPolicyRegistry.classify(pkg)
        if (classification == AppClassification.RESTRICTED_BROWSER ||
            classification == AppClassification.PERMANENT_BLACKLIST
        ) {
            return ClonedAppInspectionStatus.RISKY to resolveLabelQuietly(pm, pkg)
        }

        if (isRiskyPackageHeuristic(pkg)) {
            return ClonedAppInspectionStatus.RISKY to resolveLabelQuietly(pm, pkg)
        }

        if (pm == null) {
            return ClonedAppInspectionStatus.UNKNOWN_UNVERIFIABLE to null
        }

        val appInfo = try {
            getApplicationInfoSafe(pm, pkg)
        } catch (e: PackageManager.NameNotFoundException) {
            Timber.tag(TAG).d(e, "Cloned package %s missing in User 0; marking unverifiable", pkg)
            return ClonedAppInspectionStatus.UNKNOWN_UNVERIFIABLE to null
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException inspecting cloned package %s in User 0", pkg)
            return ClonedAppInspectionStatus.UNKNOWN_UNVERIFIABLE to null
        }

        val label = runCatching { pm.getApplicationLabel(appInfo).toString().trim() }
            .onFailure { e -> Timber.tag(TAG).d(e, "Failed resolving label for %s", pkg) }
            .getOrNull()

        return try {
            if (hasBrowsableHttpsHandler(pm, pkg) || hasVpnService(pm, pkg)) {
                ClonedAppInspectionStatus.RISKY to label
            } else {
                ClonedAppInspectionStatus.BENIGN to label
            }
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException querying intents for cloned package %s", pkg)
            ClonedAppInspectionStatus.UNKNOWN_UNVERIFIABLE to label
        }
    }

    private fun hasExtraLauncherProfile(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            ?: return false
        return (launcherApps.profiles?.size ?: 0) > 1
    }

    private fun resolveLabelQuietly(pm: PackageManager?, pkg: String): String? {
        if (pm == null) return null
        return try {
            val info = getApplicationInfoSafe(pm, pkg)
            pm.getApplicationLabel(info).toString().trim()
        } catch (e: Exception) {
            if (e !is PackageManager.NameNotFoundException) {
                Timber.tag(TAG).d(e, "Failed resolving label quietly for %s", pkg)
            }
            null
        }
    }

    private fun getApplicationInfoSafe(pm: PackageManager, pkg: String): ApplicationInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
        }
    }

    private fun hasBrowsableHttpsHandler(pm: PackageManager, pkg: String): Boolean {
        val probeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(BROWSER_PROBE_URL))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .setPackage(pkg)
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                probeIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(probeIntent, PackageManager.MATCH_DISABLED_COMPONENTS)
        }
        return !matches.isNullOrEmpty()
    }

    private fun hasVpnService(pm: PackageManager, pkg: String): Boolean {
        val vpnIntent = Intent(VPN_SERVICE_ACTION).setPackage(pkg)
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(
                vpnIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(vpnIntent, PackageManager.MATCH_DISABLED_COMPONENTS)
        }
        return !matches.isNullOrEmpty()
    }
}
