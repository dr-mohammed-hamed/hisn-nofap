package com.drmohammed.antiporn.core.freeze

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import org.json.JSONObject
import timber.log.Timber

/**
 * Unified persistent store for temporary app freeze leases across all shields
 * (Waqfa, PageShield, WordShield). Uses [TrustedTimeProvider] epoch timestamps so
 * leases survive device reboots and wall-clock tampering.
 *
 * Seamlessly migrates legacy entries from `waqfa_cooldown_prefs` and
 * `pageshield_freeze_prefs` on first access.
 */
object FreezeLeaseStore {

    private const val TAG = "AntiPorn_FreezeStore"
    private const val PREFS_NAME = "hisn_freeze_lease_prefs"
    private const val KEY_PREFIX_LEASE = "lease_"
    private const val KEY_LEGACY_MIGRATED = "legacy_migrated_v1"

    private const val LEGACY_WAQFA_PREFS = "waqfa_cooldown_prefs"
    private const val LEGACY_PAGESHIELD_PREFS = "pageshield_freeze_prefs"
    private const val LEGACY_PREFIX_FROZEN = "frozen_"

    const val SHIELD_WAQFA = "waqfa"
    const val SHIELD_PAGE_SHIELD = "page_shield"
    const val SHIELD_WORD_SHIELD = "word_shield"
    const val SHIELD_HIDDEN_BROWSER = "hidden_browser_shield"
    const val SHIELD_APP_TIMER = "app_timer"
    const val SHIELD_APP_SCHEDULE = "app_schedule"
    const val SHIELD_SESSION_LIMIT = "session_limit"

    data class FreezeLease(
        val packageName: String,
        val ownerShieldId: String,
        val appName: String,
        val freezeStartEpochMs: Long,
        val freezeEndEpochMs: Long,
        val durationMinutes: Int
    ) {
        fun isExpired(nowEpochMs: Long): Boolean = nowEpochMs >= freezeEndEpochMs

        fun remainingMs(nowEpochMs: Long): Long = maxOf(0L, freezeEndEpochMs - nowEpochMs)
    }

    @Volatile
    private var migratedInMemory = false

    private fun getPrefs(context: Context): SharedPreferences {
        val appCtx = context.applicationContext ?: context
        return appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun leaseKey(ownerShieldId: String, packageName: String): String =
        "${KEY_PREFIX_LEASE}${ownerShieldId}_$packageName"

    @VisibleForTesting
    internal fun resetMigrationFlagForTesting() {
        migratedInMemory = false
    }

    @Synchronized
    private fun ensureMigrated(context: Context) {
        if (migratedInMemory) return
        val prefs = getPrefs(context)
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED, false)) {
            migratedInMemory = true
            return
        }

        val appCtx = context.applicationContext ?: context
        val editor = prefs.edit()
        var migratedCount = 0

        migratedCount += migrateLegacyStore(
            legacyPrefs = appCtx.getSharedPreferences(LEGACY_WAQFA_PREFS, Context.MODE_PRIVATE),
            ownerShieldId = SHIELD_WAQFA,
            startKey = "freezeStartWallMs",
            endKey = "freezeEndWallMs",
            durationKey = "cooldownMinutes",
            targetEditor = editor
        )

        migratedCount += migrateLegacyStore(
            legacyPrefs = appCtx.getSharedPreferences(LEGACY_PAGESHIELD_PREFS, Context.MODE_PRIVATE),
            ownerShieldId = SHIELD_PAGE_SHIELD,
            startKey = "freezeStartEpochMs",
            endKey = "freezeEndEpochMs",
            durationKey = "durationMinutes",
            targetEditor = editor
        )

        editor.putBoolean(KEY_LEGACY_MIGRATED, true).apply()
        migratedInMemory = true
        if (migratedCount > 0) {
            Timber.tag(TAG).i("Migrated %d legacy freeze records into FreezeLeaseStore", migratedCount)
        }
    }

    private fun migrateLegacyStore(
        legacyPrefs: SharedPreferences,
        ownerShieldId: String,
        startKey: String,
        endKey: String,
        durationKey: String,
        targetEditor: SharedPreferences.Editor
    ): Int {
        var count = 0
        val legacyEditor = legacyPrefs.edit()
        val keysToRemove = mutableListOf<String>()
        for ((key, value) in legacyPrefs.all) {
            if (!key.startsWith(LEGACY_PREFIX_FROZEN) || value !is String) continue
            try {
                val json = JSONObject(value)
                val pkg = json.getString("packageName")
                val lease = FreezeLease(
                    packageName = pkg,
                    ownerShieldId = ownerShieldId,
                    appName = json.optString("appName", pkg),
                    freezeStartEpochMs = json.getLong(startKey),
                    freezeEndEpochMs = json.getLong(endKey),
                    durationMinutes = json.optInt(durationKey, 5)
                )
                targetEditor.putString(leaseKey(ownerShieldId, pkg), toJson(lease).toString())
                keysToRemove.add(key)
                count++
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed migrating legacy freeze key=%s for shield=%s", key, ownerShieldId)
            }
        }
        if (keysToRemove.isNotEmpty()) {
            keysToRemove.forEach { legacyEditor.remove(it) }
            legacyEditor.apply()
        }
        return count
    }

    @Synchronized
    fun upsertLease(context: Context, lease: FreezeLease) {
        ensureMigrated(context)
        getPrefs(context).edit()
            .putString(leaseKey(lease.ownerShieldId, lease.packageName), toJson(lease).toString())
            .apply()
        Timber.tag(TAG).i(
            "Upserted freeze lease shield=%s pkg=%s until=%d (%d min)",
            lease.ownerShieldId,
            lease.packageName,
            lease.freezeEndEpochMs,
            lease.durationMinutes
        )
    }

    @Synchronized
    fun removeLease(context: Context, ownerShieldId: String, packageName: String): FreezeLease? {
        ensureMigrated(context)
        val existing = getLease(context, ownerShieldId, packageName)
        getPrefs(context).edit()
            .remove(leaseKey(ownerShieldId, packageName))
            .apply()
        if (existing != null) {
            Timber.tag(TAG).i("Removed freeze lease shield=%s pkg=%s", ownerShieldId, packageName)
        }
        return existing
    }

    @Synchronized
    fun getLease(context: Context, ownerShieldId: String, packageName: String): FreezeLease? {
        ensureMigrated(context)
        val raw = getPrefs(context).getString(leaseKey(ownerShieldId, packageName), null) ?: return null
        return parseJson(raw)
    }

    @Synchronized
    fun getLeasesForPackage(context: Context, packageName: String): List<FreezeLease> {
        ensureMigrated(context)
        return getAllLeases(context).filter { it.packageName == packageName }
    }

    @Synchronized
    fun getEarliestLeaseForPackage(context: Context, packageName: String): FreezeLease? {
        return getLeasesForPackage(context, packageName).minByOrNull { it.freezeEndEpochMs }
    }

    @Synchronized
    fun getAllLeases(context: Context): List<FreezeLease> {
        ensureMigrated(context)
        val prefs = getPrefs(context)
        val list = mutableListOf<FreezeLease>()
        for ((key, value) in prefs.all) {
            if (key.startsWith(KEY_PREFIX_LEASE) && value is String) {
                parseJson(value)?.let { list.add(it) }
            }
        }
        return list
    }

    @Synchronized
    fun getActiveLeases(
        context: Context,
        nowEpochMs: Long = TrustedTimeProvider.currentTimeMillis(context)
    ): List<FreezeLease> = getAllLeases(context).filter { !it.isExpired(nowEpochMs) }

    @Synchronized
    fun removeAllLeasesForPackage(context: Context, packageName: String): List<FreezeLease> {
        ensureMigrated(context)
        val existing = getLeasesForPackage(context, packageName)
        if (existing.isEmpty()) return emptyList()
        val editor = getPrefs(context).edit()
        for (lease in existing) {
            editor.remove(leaseKey(lease.ownerShieldId, packageName))
        }
        editor.apply()
        Timber.tag(TAG).i("Removed %d freeze leases for package=%s", existing.size, packageName)
        return existing
    }

    @Synchronized
    fun isPackageFrozen(
        context: Context,
        packageName: String,
        nowEpochMs: Long = TrustedTimeProvider.currentTimeMillis(context)
    ): Boolean {
        return getLeasesForPackage(context, packageName).any { !it.isExpired(nowEpochMs) }
    }

    @Synchronized
    fun isPackageFrozenByShield(
        context: Context,
        ownerShieldId: String,
        packageName: String,
        nowEpochMs: Long = TrustedTimeProvider.currentTimeMillis(context)
    ): Boolean {
        val lease = getLease(context, ownerShieldId, packageName) ?: return false
        return !lease.isExpired(nowEpochMs)
    }

    @Synchronized
    fun clearAll(context: Context) {
        val prefs = getPrefs(context)
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith(KEY_PREFIX_LEASE)) {
                editor.remove(key)
            }
        }
        editor.apply()
        Timber.tag(TAG).i("Cleared all freeze leases")
    }

    private fun toJson(lease: FreezeLease): JSONObject = JSONObject().apply {
        put("packageName", lease.packageName)
        put("ownerShieldId", lease.ownerShieldId)
        put("appName", lease.appName)
        put("freezeStartEpochMs", lease.freezeStartEpochMs)
        put("freezeEndEpochMs", lease.freezeEndEpochMs)
        put("durationMinutes", lease.durationMinutes)
    }

    private fun parseJson(raw: String): FreezeLease? {
        return try {
            val json = JSONObject(raw)
            val pkg = json.getString("packageName")
            FreezeLease(
                packageName = pkg,
                ownerShieldId = json.getString("ownerShieldId"),
                appName = json.optString("appName", pkg),
                freezeStartEpochMs = json.getLong("freezeStartEpochMs"),
                freezeEndEpochMs = json.getLong("freezeEndEpochMs"),
                durationMinutes = json.optInt("durationMinutes", 5)
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error parsing freeze lease json")
            null
        }
    }
}
