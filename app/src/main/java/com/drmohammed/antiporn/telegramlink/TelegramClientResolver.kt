package com.drmohammed.antiporn.telegramlink

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import timber.log.Timber

/**
 * Resolves the target Telegram client for `tg://` deep links, prioritizing
 * HisnGram (`org.hisngram.messenger`, `org.hisngram.messenger.web`) over all other
 * installed Telegram clients while excluding browsers, suspended, and blacklisted apps.
 */
object TelegramClientResolver {

    private const val TAG = "AntiPorn_TgClientRes"
    private const val PROBE_TG_URI = "tg://resolve?domain=hisn_org"

    val HISNGRAM_PRIORITY_PACKAGES: List<String> = listOf(
        "org.hisngram.messenger",
        "org.hisngram.messenger.web"
    )

    sealed class ClientResolution {
        data class Direct(val packageName: String, val activityName: String?) : ClientResolution()
        data class MultipleFallback(val candidates: List<ResolvedClient>) : ClientResolution()
        object None : ClientResolution()
    }

    data class ResolvedClient(val packageName: String, val activityName: String?)

    internal fun selectClient(
        candidates: List<ResolvedClient>,
        excludedPackages: Set<String>
    ): ClientResolution {
        val filtered = candidates
            .asSequence()
            .filter { it.packageName.isNotBlank() && it.packageName !in excludedPackages }
            .distinctBy { it.packageName }
            .toList()

        for (priorityPkg in HISNGRAM_PRIORITY_PACKAGES) {
            val match = filtered.firstOrNull { it.packageName == priorityPkg }
            if (match != null) {
                return ClientResolution.Direct(match.packageName, match.activityName)
            }
        }

        return when {
            filtered.isEmpty() -> ClientResolution.None
            filtered.size == 1 -> ClientResolution.Direct(filtered[0].packageName, filtered[0].activityName)
            else -> ClientResolution.MultipleFallback(filtered)
        }
    }

    fun resolveClient(context: Context, policy: DevicePolicyBundle): ClientResolution {
        val pm = runCatching { context.packageManager }.getOrNull() ?: return ClientResolution.None
        val probeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(PROBE_TG_URI))
        val resolveInfos = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    probeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(probeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.onFailure { t ->
            Timber.tag(TAG).w(t, "Failed querying tg:// handlers")
        }.getOrElse { emptyList() }

        val excluded = HashSet<String>().apply {
            runCatching { context.packageName }.getOrNull()?.let { add(it) }
            addAll(InstalledBrowsersCache.getInstalledBrowsers(context))
            addAll(policy.customBlacklistPackages)
        }

        val candidates = resolveInfos.mapNotNull { info ->
            val activityInfo = info.activityInfo ?: return@mapNotNull null
            val pkg = activityInfo.packageName?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val appInfo = activityInfo.applicationInfo
            val isSuspended = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            val isDisabled = appInfo != null && !appInfo.enabled
            if (isSuspended || isDisabled || !activityInfo.enabled || !activityInfo.exported) {
                excluded.add(pkg)
                return@mapNotNull null
            }
            ResolvedClient(pkg, activityInfo.name?.takeIf { it.isNotBlank() })
        }

        return selectClient(candidates, excluded)
    }

    fun hasAvailableClient(context: Context, policy: DevicePolicyBundle): Boolean =
        resolveClient(context, policy) !is ClientResolution.None

    fun buildLaunchIntent(
        context: Context,
        tgUriString: String,
        policy: DevicePolicyBundle,
        chooserTitle: String
    ): Intent? {
        val parsedUri = runCatching { Uri.parse(tgUriString) }.getOrNull() ?: return null
        if (parsedUri.scheme != "tg") return null
        return when (val resolution = resolveClient(context, policy)) {
            is ClientResolution.Direct -> Intent(Intent.ACTION_VIEW, parsedUri).apply {
                setPackage(resolution.packageName)
                resolution.activityName?.let { setClassName(resolution.packageName, it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            is ClientResolution.MultipleFallback -> {
                val targets = resolution.candidates.map { candidate ->
                    Intent(Intent.ACTION_VIEW, parsedUri).apply {
                        setPackage(candidate.packageName)
                        candidate.activityName?.let { setClassName(candidate.packageName, it) }
                    }
                }
                Intent.createChooser(targets.first(), chooserTitle).apply {
                    if (targets.size > 1) {
                        putExtra(Intent.EXTRA_INITIAL_INTENTS, targets.drop(1).toTypedArray())
                    }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            ClientResolution.None -> null
        }
    }
}
