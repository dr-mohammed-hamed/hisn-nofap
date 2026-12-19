package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.PACKAGE_NAME_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.combinedOutput
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import timber.log.Timber

internal sealed class ExistingOwnerCheckResult {
    data object None : ExistingOwnerCheckResult()
    data object SelfOwner : ExistingOwnerCheckResult()
    data class OtherOwner(val packageName: String, val appLabel: String) : ExistingOwnerCheckResult()
}

/**
 * Detects an already-registered Device Owner across API 30-36 via {@code dumpsys device_policy}
 * and, on API 34+, falls back to {@code dpm list-owners} if dumpsys omits the owner block.
 */
internal object AdbExistingOwnerInspector {

    private const val TAG = "AntiPorn_OwnerCheck"
    internal const val HISN_PACKAGE_NAME = "com.drmohammed.antiporn"
    private const val MIN_SDK_FOR_DPM_LIST_OWNERS = 34

    private val DEVICE_OWNER_HEADER_REGEX = Regex("^Device Owner(?:\\s*\\(User\\s*0\\))?:\\s*(.*)$", RegexOption.IGNORE_CASE)
    private val ADMIN_COMPONENT_INFO_REGEX = Regex("(?:admin\\s*=\\s*)?ComponentInfo\\{([^/\\s}]+)/[^}\\s]+\\}")
    private val ADMIN_SHORT_REGEX = Regex("admin\\s*=\\s*([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")
    private val PACKAGE_LINE_REGEX = Regex("^package\\s*=\\s*(\\S+)", RegexOption.IGNORE_CASE)
    private val DEVICE_OWNER_ROLE_REGEX = Regex("\\bDeviceOwner\\b|\\bDevice Owner\\b", RegexOption.IGNORE_CASE)

    suspend fun inspectOtherDeviceOwner(
        context: Context,
        sdkVersion: Int,
        shellExecutor: suspend (String) -> ShellResult
    ): ExistingOwnerCheckResult {
        val appContext = context.applicationContext ?: context
        var detectedPackage = try {
            val dumpsysRes = shellExecutor("dumpsys device_policy")
            if (!dumpsysRes.isSuccess) {
                Timber.tag(TAG).w("dumpsys device_policy exited with code ${dumpsysRes.exitCode}")
            }
            parseDeviceOwnerFromDumpsys(dumpsysRes.combinedOutput())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "dumpsys device_policy check failed")
            null
        }

        if (detectedPackage == null && sdkVersion >= MIN_SDK_FOR_DPM_LIST_OWNERS) {
            detectedPackage = try {
                val listOwnersRes = shellExecutor("dpm list-owners")
                if (!listOwnersRes.isSuccess) {
                    Timber.tag(TAG).w("dpm list-owners exited with code ${listOwnersRes.exitCode}")
                }
                parseDeviceOwnerFromListOwners(listOwnersRes.combinedOutput())
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "dpm list-owners fallback check failed")
                null
            }
        }

        if (detectedPackage == null) {
            return ExistingOwnerCheckResult.None
        }
        if (detectedPackage == appContext.packageName || detectedPackage == HISN_PACKAGE_NAME) {
            Timber.tag(TAG).i("Detected existing Device Owner is Hisn itself ($detectedPackage)")
            BlackBoxRecorder.recordPairing(
                appContext,
                "ADB_EXISTING_OWNER_CHECK",
                isSuccess = true,
                details = "result=SELF_OWNER, pkg=$detectedPackage"
            )
            return ExistingOwnerCheckResult.SelfOwner
        }

        val appLabel = resolveAppLabel(appContext.packageManager, detectedPackage)
        Timber.tag(TAG).w("Detected conflicting Device Owner: $appLabel ($detectedPackage)")
        BlackBoxRecorder.recordPairing(
            appContext,
            "ADB_EXISTING_OWNER_CHECK",
            isSuccess = false,
            details = "result=OTHER_OWNER, pkg=$detectedPackage, label=$appLabel"
        )
        return ExistingOwnerCheckResult.OtherOwner(detectedPackage, appLabel)
    }

    @VisibleForTesting
    internal fun parseDeviceOwnerFromDumpsys(output: String): String? {
        if (output.isBlank()) return null
        var inSection = false
        var headerIndent = -1

        for (rawLine in output.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)

            if (!inSection) {
                val headerMatch = DEVICE_OWNER_HEADER_REGEX.matchEntire(trimmed) ?: continue
                val trailing = headerMatch.groupValues[1].trim()
                if (trailing.equals("null", ignoreCase = true) || trailing.equals("none", ignoreCase = true)) {
                    return null
                }
                extractPackageFromOwnerLine(trailing)?.let { return it }
                inSection = true
                headerIndent = indent
                continue
            }

            if (indent <= headerIndent) {
                break
            }
            if (trimmed.startsWith("Profile Owner", ignoreCase = true)) {
                break
            }
            extractPackageFromOwnerLine(trimmed)?.let { return it }
        }
        return null
    }

    @VisibleForTesting
    internal fun parseDeviceOwnerFromListOwners(output: String): String? {
        if (output.isBlank()) return null
        for (rawLine in output.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            if (!DEVICE_OWNER_ROLE_REGEX.containsMatchIn(trimmed)) continue
            extractPackageFromOwnerLine(trimmed)?.let { return it }
        }
        return null
    }

    private fun extractPackageFromOwnerLine(line: String): String? {
        if (line.isBlank()) return null
        val componentMatch = ADMIN_COMPONENT_INFO_REGEX.find(line)?.groupValues?.get(1)?.trim()
        if (componentMatch != null && PACKAGE_NAME_REGEX.matches(componentMatch)) return componentMatch

        val shortMatch = ADMIN_SHORT_REGEX.find(line)?.groupValues?.get(1)?.trim()
        if (shortMatch != null && PACKAGE_NAME_REGEX.matches(shortMatch)) return shortMatch

        val packageMatch = PACKAGE_LINE_REGEX.matchEntire(line)?.groupValues?.get(1)?.trim()
        if (packageMatch != null && PACKAGE_NAME_REGEX.matches(packageMatch)) return packageMatch

        return null
    }

    private fun resolveAppLabel(pm: PackageManager?, packageName: String): String {
        if (pm == null) return packageName
        val appInfo = runCatching { pm.getApplicationInfo(packageName, 0) }
            .onFailure { e ->
                if (e !is PackageManager.NameNotFoundException) {
                    Timber.tag(TAG).w(e, "Failed querying app info for $packageName")
                }
            }
            .getOrNull()
            ?: runCatching {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }.onFailure { e ->
                if (e !is PackageManager.NameNotFoundException) {
                    Timber.tag(TAG).w(e, "Failed querying uninstalled app info for $packageName")
                }
            }.getOrNull()
        val label = appInfo?.let { info ->
            runCatching { pm.getApplicationLabel(info).toString().trim() }
                .onFailure { e -> Timber.tag(TAG).w(e, "Failed reading app label for $packageName") }
                .getOrNull()
        }
        return if (!label.isNullOrBlank()) label else packageName
    }
}
