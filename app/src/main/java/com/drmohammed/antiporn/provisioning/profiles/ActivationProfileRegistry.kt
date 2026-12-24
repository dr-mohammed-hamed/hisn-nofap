package com.drmohammed.antiporn.provisioning.profiles

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.provisioning.profiles.specs.DefaultAospProfile
import com.drmohammed.antiporn.provisioning.profiles.specs.HonorHuaweiProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.OplusProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.SamsungProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.TranssionProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.VivoIqooProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.XiaomiProfiles

/**
 * Hierarchical OEM/ROM/Model activation profile resolver.
 * Evaluates registered rules in descending [ProfileMatchPriority.weight] order.
 */
object ActivationProfileRegistry {

    private val builtInRules: List<ProfileRule> = buildList {
        addAll(OplusProfiles.rules)
        addAll(XiaomiProfiles.rules)
        addAll(SamsungProfiles.rules)
        addAll(HonorHuaweiProfiles.rules)
        addAll(VivoIqooProfiles.rules)
        addAll(TranssionProfiles.rules)
        add(DefaultAospProfile.rule)
    }.sortedByDescending { it.priority.weight }

    private data class CachedEntry(
        val fingerprint: DeviceFingerprint,
        val profile: DeviceActivationProfile,
        val collectedWithContext: Boolean
    )

    private val cacheLock = Any()

    @Volatile
    private var cachedEntry: CachedEntry? = null

    @VisibleForTesting
    @Volatile
    internal var testProfileOverride: DeviceActivationProfile? = null

    fun resolve(
        fingerprint: DeviceFingerprint,
        rules: List<ProfileRule> = builtInRules
    ): DeviceActivationProfile {
        val sorted = if (rules === builtInRules) builtInRules else rules.sortedByDescending { it.priority.weight }
        val matched = sorted.firstOrNull { it.matches(fingerprint) } ?: DefaultAospProfile.rule
        return matched.buildProfile(fingerprint)
    }

    private fun getOrCollect(context: Context?): CachedEntry {
        val appCtx = context?.let { runCatching { it.applicationContext }.getOrNull() ?: it }
        val existing = cachedEntry
        if (existing != null && (appCtx == null || existing.collectedWithContext)) {
            return existing
        }
        synchronized(cacheLock) {
            val recheck = cachedEntry
            if (recheck != null && (appCtx == null || recheck.collectedWithContext)) {
                return recheck
            }
            val freshFp = DeviceFingerprintCollector.collect(appCtx)
            return CachedEntry(
                fingerprint = freshFp,
                profile = resolve(freshFp),
                collectedWithContext = appCtx != null
            ).also { cachedEntry = it }
        }
    }

    suspend fun warmProfileAsync(context: Context): DeviceActivationProfile {
        testProfileOverride?.let { return it }
        val appCtx = runCatching { context.applicationContext }.getOrNull() ?: context
        val existing = cachedEntry
        if (existing != null && existing.collectedWithContext) {
            return existing.profile
        }
        val freshFp = DeviceFingerprintCollector.collectAsync(appCtx)
        val resolved = resolve(freshFp)
        synchronized(cacheLock) {
            testProfileOverride?.let { return it }
            val current = cachedEntry
            if (current != null && current.collectedWithContext) {
                return current.profile
            }
            cachedEntry = CachedEntry(
                fingerprint = freshFp,
                profile = resolved,
                collectedWithContext = true
            )
        }
        return resolved
    }

    fun currentFingerprint(context: Context? = null): DeviceFingerprint =
        getOrCollect(context).fingerprint

    fun currentProfile(context: Context? = null): DeviceActivationProfile =
        testProfileOverride ?: getOrCollect(context).profile

    @VisibleForTesting
    internal fun resetForTesting() {
        synchronized(cacheLock) {
            cachedEntry = null
            testProfileOverride = null
        }
    }
}
