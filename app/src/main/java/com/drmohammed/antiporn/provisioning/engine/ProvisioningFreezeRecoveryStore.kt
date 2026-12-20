package com.drmohammed.antiporn.provisioning.engine

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Human-readable metadata for a package that remains disabled after a freeze-based promotion attempt.
 */
data class RecoveryPackageInfo(
    val packageName: String,
    val appLabel: String
)

/**
 * Persistent ledger of packages temporarily frozen during Device Owner promotion.
 */
data class FreezeRecoveryLedger(
    val userId: Int,
    val packages: List<String>,
    val recordedAtMs: Long
)

/**
 * Result of reading the persistent freeze recovery ledger without silently masking corruption.
 */
sealed class LedgerReadResult {
    data object Empty : LedgerReadResult()
    data class Loaded(val ledger: FreezeRecoveryLedger) : LedgerReadResult()
    data class Corrupt(val error: Throwable) : LedgerReadResult()
}

/**
 * Tri-state package disabled inspection result so unexpected query errors never trigger
 * destructive ledger pruning.
 */
enum class PackageDisabledState {
    ENABLED,
    DISABLED,
    UNKNOWN
}

/**
 * Synchronous SharedPreferences ledger tracking packages frozen during legacy ADB promotion.
 *
 * Uses [SharedPreferences.Editor.commit] so the ledger survives abrupt process termination,
 * ADB disconnection, or reboot, enabling deterministic healing on the next attempt or wizard launch.
 */
object ProvisioningFreezeRecoveryStore {

    private const val TAG = "AntiPorn_FreezeStore"
    const val PREFS_NAME = "provisioning_freeze_recovery_prefs"
    private const val KEY_LEDGER_JSON = "freeze_recovery_ledger_json"
    private val PACKAGE_NAME_REGEX = AdbShellValidation.PACKAGE_NAME_REGEX

    @VisibleForTesting
    internal var disabledStateCheckerOverride: ((Context, String) -> Boolean)? = null

    @VisibleForTesting
    internal var packageStateCheckerOverride: ((Context, String) -> PackageDisabledState)? = null

    @VisibleForTesting
    internal var appLabelResolverOverride: ((Context, String) -> String)? = null

    @VisibleForTesting
    internal var processUserIdOverride: (() -> Int?)? = null

    private fun getPrefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @VisibleForTesting
    @Synchronized
    internal fun resetForTesting() {
        disabledStateCheckerOverride = null
        packageStateCheckerOverride = null
        appLabelResolverOverride = null
        processUserIdOverride = null
    }

    /**
     * Synchronously persists the list of valid packages about to be frozen for [userId].
     * Clears the ledger if no valid package names remain after regex sanitization.
     *
     * @return `true` only when `commit()` succeeds AND read-back confirms all recorded packages
     *         (or when clearing an empty/invalid ledger commits cleanly).
     */
    @Synchronized
    fun recordPendingFreeze(context: Context, userId: Int, packages: Collection<String>): Boolean {
        val validPackages = packages.distinct().filter { PACKAGE_NAME_REGEX.matches(it) }
        if (userId < 0 || validPackages.isEmpty()) {
            return clearLedger(context)
        }
        val recordedAt = runCatching { TrustedTimeProvider.currentTimeMillis(context) }
            .getOrElse { System.currentTimeMillis() }
        return persistLedger(context, userId, validPackages, recordedAt)
    }

    /**
     * Merges newly frozen packages with any existing pending entries for the same [userId]
     * so previously stranded packages are never dropped across retries.
     * Fails closed (returns `false`) if the existing ledger is corrupt or persistence fails.
     */
    @Synchronized
    fun mergePendingFreeze(context: Context, userId: Int, newPackages: Collection<String>): Boolean {
        val existing = when (val readResult = readPendingLedgerResult(context)) {
            is LedgerReadResult.Empty -> emptyList()
            is LedgerReadResult.Loaded -> if (readResult.ledger.userId == userId) readResult.ledger.packages else emptyList()
            is LedgerReadResult.Corrupt -> {
                Timber.tag(TAG).e(readResult.error, "Refusing to merge freeze ledger over corrupt entry")
                return false
            }
        }
        return recordPendingFreeze(context, userId, existing + newPackages)
    }

    /**
     * Reads and classifies the current freeze recovery ledger without hiding corruption.
     */
    @Synchronized
    fun readPendingLedgerResult(context: Context): LedgerReadResult {
        return try {
            val ledger = getPendingLedgerOrThrow(context)
            if (ledger == null) LedgerReadResult.Empty else LedgerReadResult.Loaded(ledger)
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Freeze recovery ledger is corrupt or unreadable")
            LedgerReadResult.Corrupt(t)
        }
    }

    /**
     * Reads and parses the current freeze recovery ledger, throwing on storage or JSON corruption.
     */
    @Synchronized
    fun getPendingLedgerOrThrow(context: Context): FreezeRecoveryLedger? {
        val raw = getPrefs(context).getString(KEY_LEDGER_JSON, null)
        if (raw.isNullOrBlank()) return null
        val obj = JSONObject(raw)
        val userId = obj.optInt("userId", -1)
        val recordedAtMs = obj.optLong("recordedAtMs", 0L)
        val arr = obj.optJSONArray("packages")
            ?: throw IllegalStateException("Freeze recovery ledger JSON missing 'packages' array")
        val packages = buildList {
            for (i in 0 until arr.length()) {
                if (arr.isNull(i)) continue
                val pkg = arr.optString(i, "").trim()
                if (PACKAGE_NAME_REGEX.matches(pkg)) add(pkg)
            }
        }.distinct()
        return if (userId < 0 || packages.isEmpty()) null else FreezeRecoveryLedger(userId, packages, recordedAtMs)
    }

    /**
     * Reads and parses the current freeze recovery ledger, or null if none is stored or valid.
     */
    @Synchronized
    fun getPendingLedger(context: Context): FreezeRecoveryLedger? {
        return try {
            getPendingLedgerOrThrow(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading freeze recovery ledger")
            null
        }
    }

    /**
     * Synchronously clears any pending freeze recovery ledger.
     *
     * @return `true` only when `commit()` succeeds without exception.
     */
    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun clearLedger(context: Context): Boolean {
        return try {
            val committed = getPrefs(context).edit().remove(KEY_LEDGER_JSON).commit()
            if (!committed) {
                Timber.tag(TAG).e("SharedPreferences.commit() returned false clearing freeze recovery ledger")
            }
            committed
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed clearing freeze recovery ledger")
            false
        }
    }

    /**
     * Inspects all tracked packages in the ledger against [PackageManager], automatically prunes
     * ONLY packages confirmed enabled or uninstalled, preserves `DISABLED` and `UNKNOWN` entries,
     * and returns metadata for any still-disabled/unknown ones.
     */
    @Synchronized
    fun findStillDisabledTrackedPackages(context: Context): List<RecoveryPackageInfo> {
        val appContext = context.applicationContext ?: context
        val ledger = when (val readResult = readPendingLedgerResult(appContext)) {
            is LedgerReadResult.Empty -> return emptyList()
            is LedgerReadResult.Loaded -> readResult.ledger
            is LedgerReadResult.Corrupt -> {
                Timber.tag(TAG).e(readResult.error, "Preserving corrupt freeze recovery ledger during inspection")
                return emptyList()
            }
        }

        val processUserId = processUserIdOverride?.invoke() ?: runCatching {
            SecondaryProfileDetector.extractUserId(Process.myUserHandle())
        }.getOrNull()
        val isCrossUserOrUnavailablePm = disabledStateCheckerOverride == null &&
            packageStateCheckerOverride == null && (
                (processUserId != null && ledger.userId != processUserId) ||
                    (processUserId == null && ledger.userId != 0) ||
                    appContext.packageManager == null
                )
        if (isCrossUserOrUnavailablePm) {
            // Local PackageManager only sees the calling user; preserve cross-user ledger for ADB healing.
            return ledger.packages.map { pkg ->
                val label = appLabelResolverOverride?.invoke(appContext, pkg) ?: pkg
                RecoveryPackageInfo(packageName = pkg, appLabel = label)
            }
        }

        val retained = mutableListOf<String>()
        val confirmedEnabledCount: Int
        var enabledCount = 0
        for (pkg in ledger.packages) {
            when (inspectPackageDisabledState(appContext, pkg)) {
                PackageDisabledState.ENABLED -> enabledCount++
                PackageDisabledState.DISABLED,
                PackageDisabledState.UNKNOWN -> retained.add(pkg)
            }
        }
        confirmedEnabledCount = enabledCount

        if (retained.isEmpty()) {
            clearLedger(appContext)
            return emptyList()
        }
        if (confirmedEnabledCount > 0 && retained.size < ledger.packages.size) {
            persistLedger(appContext, ledger.userId, retained, ledger.recordedAtMs)
        }
        return retained.map { pkg ->
            val label = appLabelResolverOverride?.invoke(appContext, pkg) ?: resolveAppLabel(appContext, pkg)
            RecoveryPackageInfo(packageName = pkg, appLabel = label)
        }
    }

    @SuppressLint("ApplySharedPref")
    private fun persistLedger(context: Context, userId: Int, packages: List<String>, recordedAtMs: Long): Boolean {
        return try {
            val payload = JSONObject().apply {
                put("userId", userId)
                put("recordedAtMs", recordedAtMs)
                put("packages", JSONArray(packages))
            }.toString()
            val committed = getPrefs(context).edit().putString(KEY_LEDGER_JSON, payload).commit()
            if (!committed) {
                Timber.tag(TAG).e("SharedPreferences.commit() returned false persisting freeze recovery ledger")
                return false
            }
            val verified = readPendingLedgerResult(context)
            val ok = verified is LedgerReadResult.Loaded &&
                verified.ledger.userId == userId &&
                verified.ledger.packages.containsAll(packages)
            if (!ok) {
                Timber.tag(TAG).e("Read-back verification failed after persisting freeze recovery ledger")
            }
            ok
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed persisting freeze recovery ledger")
            false
        }
    }

    @VisibleForTesting
    internal fun inspectPackageDisabledState(context: Context, packageName: String): PackageDisabledState {
        packageStateCheckerOverride?.let { return it.invoke(context, packageName) }
        disabledStateCheckerOverride?.let {
            return if (it.invoke(context, packageName)) PackageDisabledState.DISABLED else PackageDisabledState.ENABLED
        }
        val pm = context.packageManager ?: return PackageDisabledState.UNKNOWN
        return try {
            val appInfo = getApplicationInfoOrThrow(pm, packageName)
            val enabledSetting = pm.getApplicationEnabledSetting(packageName)
            val isDisabledSetting =
                enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
                    enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (isDisabledSetting || !appInfo.enabled) {
                PackageDisabledState.DISABLED
            } else {
                PackageDisabledState.ENABLED
            }
        } catch (_: PackageManager.NameNotFoundException) {
            PackageDisabledState.ENABLED
        } catch (_: IllegalArgumentException) {
            PackageDisabledState.ENABLED
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed inspecting disabled state for $packageName; treating as UNKNOWN")
            PackageDisabledState.UNKNOWN
        }
    }

    private fun resolveAppLabel(context: Context, packageName: String): String {
        val pm = context.packageManager ?: return packageName
        return try {
            val appInfo = getApplicationInfoCompat(pm, packageName) ?: return packageName
            val rawLabel: CharSequence? = pm.getApplicationLabel(appInfo)
            rawLabel?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: packageName
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Could not resolve label for $packageName")
            packageName
        }
    }

    private fun getApplicationInfoOrThrow(pm: PackageManager, packageName: String): ApplicationInfo {
        @Suppress("DEPRECATION")
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(packageName, flags)
        }
    }

    private fun getApplicationInfoCompat(pm: PackageManager, packageName: String): ApplicationInfo? = try {
        getApplicationInfoOrThrow(pm, packageName)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
