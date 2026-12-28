package com.drmohammed.antiporn.core.freeze

import android.content.Context
import androidx.annotation.VisibleForTesting
import timber.log.Timber

/**
 * Tracks packages automatically hidden by [PackageFreezeEngine] as a fallback when
 * Android rejects `DevicePolicyManager.setPackagesSuspended()` for an eligible package.
 *
 * Strictly isolates fallback-hidden packages from apps manually hidden by the user in
 * System Apps Manager so unfreezing never alters manually hidden system applications.
 */
object FallbackHiddenPackageStore {

    private const val TAG = "AntiPorn_FallbackHide"
    private const val PREFS_NAME = "hisn_fallback_hidden_packages"
    private const val KEY_PACKAGES = "fallback_hidden_set"

    private val lock = Any()

    @Volatile
    private var cachedPackages: Set<String>? = null

    @VisibleForTesting
    @Volatile
    internal var backingSetOverride: MutableSet<String>? = null

    fun contains(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return getAll(context).any { it.equals(packageName, ignoreCase = true) }
    }

    fun getAll(context: Context): Set<String> {
        backingSetOverride?.let { override ->
            return synchronized(lock) { override.toSet() }
        }
        cachedPackages?.let { return it }
        return synchronized(lock) {
            cachedPackages ?: readAllLocked(context).also { cachedPackages = it }
        }
    }

    fun add(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return synchronized(lock) {
            val current = readAllLocked(context).toMutableSet()
            if (current.any { it.equals(packageName, ignoreCase = true) }) {
                cachedPackages = current.toSet()
                return@synchronized true
            }
            current.add(packageName)
            writeAllLocked(context, current)
        }
    }

    fun remove(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return synchronized(lock) {
            val current = readAllLocked(context).toMutableSet()
            val removed = current.removeAll { it.equals(packageName, ignoreCase = true) }
            if (removed) {
                writeAllLocked(context, current)
            } else {
                cachedPackages = current.toSet()
                true
            }
        }
    }

    @VisibleForTesting
    internal fun clear(context: Context) {
        synchronized(lock) {
            writeAllLocked(context, emptySet())
        }
    }

    @VisibleForTesting
    internal fun resetCacheForTest() {
        synchronized(lock) {
            cachedPackages = null
        }
    }

    private fun readAllLocked(context: Context): Set<String> {
        backingSetOverride?.let { return it.toSet() }
        return try {
            val appContext = context.applicationContext ?: context
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getStringSet(KEY_PACKAGES, emptySet())?.toSet().orEmpty()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading fallback hidden package store")
            emptySet()
        }
    }

    private fun writeAllLocked(context: Context, packages: Set<String>): Boolean {
        backingSetOverride?.let { override ->
            override.clear()
            override.addAll(packages)
            return true
        }
        return try {
            val appContext = context.applicationContext ?: context
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val committed = prefs.edit().apply {
                if (packages.isEmpty()) {
                    remove(KEY_PACKAGES)
                } else {
                    putStringSet(KEY_PACKAGES, HashSet(packages))
                }
            }.commit()
            if (committed) {
                cachedPackages = packages.toSet()
            } else {
                Timber.tag(TAG).w("SharedPreferences commit returned false for fallback hidden store")
            }
            committed
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed writing fallback hidden package store")
            false
        }
    }
}
