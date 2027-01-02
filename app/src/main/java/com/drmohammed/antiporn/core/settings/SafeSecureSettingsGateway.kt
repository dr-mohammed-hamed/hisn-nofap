package com.drmohammed.antiporn.core.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import timber.log.Timber

/**
 * Single Source of Truth (SSOT) gateway for checking `WRITE_SECURE_SETTINGS` and performing
 * safe, check-before-write updates to `Settings.Secure` and `Settings.Global`.
 *
 * Use [putGlobalStringDirect] only when the caller explicitly handles [SecurityException]
 * (e.g., atomic DPM restriction unlock/write/relock in `PrivateDnsSettingsBridge`).
 */
object SafeSecureSettingsGateway {

    private const val TAG = "AntiPorn_SecSettings"

    @VisibleForTesting
    @Volatile
    internal var canWriteSecureSettingsOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var secureStringReader: ((Context, String) -> String?)? = null

    @VisibleForTesting
    @Volatile
    internal var secureStringWriter: ((Context, String, String) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var secureIntReader: ((Context, String) -> Int?)? = null

    @VisibleForTesting
    @Volatile
    internal var secureIntWriter: ((Context, String, Int) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var globalStringReader: ((Context, String) -> String?)? = null

    @VisibleForTesting
    @Volatile
    internal var globalStringWriter: ((Context, String, String) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var globalIntReader: ((Context, String) -> Int?)? = null

    @VisibleForTesting
    @Volatile
    internal var globalIntWriter: ((Context, String, Int) -> Boolean)? = null

    /**
     * Checks whether the app currently holds `WRITE_SECURE_SETTINGS`.
     */
    fun canWriteSecureSettings(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        canWriteSecureSettingsOverride?.let { return it(appContext) }
        return try {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not check WRITE_SECURE_SETTINGS permission")
            false
        }
    }

    /**
     * Reads `Settings.Secure[key]` honoring test overrides when installed.
     */
    fun getSecureString(context: Context, key: String): String? {
        val appContext = context.applicationContext ?: context
        return try {
            readSecureString(appContext, key)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException reading Settings.Secure key=%s", key)
            null
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading Settings.Secure key=%s", key)
            null
        }
    }

    /**
     * Reads `Settings.Secure[key]` as an `Int`, honoring test overrides when installed.
     */
    fun getSecureInt(context: Context, key: String, defaultValue: Int): Int {
        val appContext = context.applicationContext ?: context
        return try {
            readSecureInt(appContext, key) ?: defaultValue
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException reading Settings.Secure int key=%s", key)
            defaultValue
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading Settings.Secure int key=%s", key)
            defaultValue
        }
    }

    /**
     * Writes [value] to `Settings.Secure[key]` only if the current value differs.
     * Returns `true` if the value already matches or the write succeeded.
     */
    fun putSecureStringIfChanged(context: Context, key: String, value: String): Boolean {
        val appContext = context.applicationContext ?: context
        if (!canWriteSecureSettings(appContext)) {
            Timber.tag(TAG).d("putSecureStringIfChanged skipped for key=%s: WRITE_SECURE_SETTINGS denied", key)
            return false
        }
        return try {
            val current = readSecureString(appContext, key)
            if (current == value) return true
            writeSecureString(appContext, key, value)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException writing Settings.Secure key=%s", key)
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed writing Settings.Secure key=%s", key)
            false
        }
    }

    /**
     * Writes [value] to `Settings.Secure[key]` only if the current value differs.
     * Returns `true` if the value already matches or the write succeeded.
     */
    fun putSecureIntIfChanged(context: Context, key: String, value: Int): Boolean {
        val appContext = context.applicationContext ?: context
        if (!canWriteSecureSettings(appContext)) {
            Timber.tag(TAG).d("putSecureIntIfChanged skipped for key=%s: WRITE_SECURE_SETTINGS denied", key)
            return false
        }
        return try {
            val current = readSecureInt(appContext, key)
            if (current == value) return true
            writeSecureInt(appContext, key, value)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException writing Settings.Secure int key=%s", key)
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed writing Settings.Secure int key=%s", key)
            false
        }
    }

    /**
     * Writes [value] to `Settings.Global[key]` only if the current value differs.
     * Returns `true` if the value already matches or the write succeeded.
     */
    fun putGlobalStringIfChanged(context: Context, key: String, value: String): Boolean {
        val appContext = context.applicationContext ?: context
        if (!canWriteSecureSettings(appContext)) {
            Timber.tag(TAG).d("putGlobalStringIfChanged skipped for key=%s: WRITE_SECURE_SETTINGS denied", key)
            return false
        }
        return try {
            val current = readGlobalString(appContext, key)
            if (current == value) return true
            writeGlobalString(appContext, key, value)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException writing Settings.Global key=%s", key)
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed writing Settings.Global key=%s", key)
            false
        }
    }

    /**
     * Writes [value] to `Settings.Global[key]` only if the current value differs.
     * Returns `true` if the value already matches or the write succeeded.
     */
    fun putGlobalIntIfChanged(context: Context, key: String, value: Int): Boolean {
        val appContext = context.applicationContext ?: context
        if (!canWriteSecureSettings(appContext)) {
            Timber.tag(TAG).d("putGlobalIntIfChanged skipped for key=%s: WRITE_SECURE_SETTINGS denied", key)
            return false
        }
        return try {
            val current = readGlobalInt(appContext, key)
            if (current == value) return true
            writeGlobalInt(appContext, key, value)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "SecurityException writing Settings.Global int key=%s", key)
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed writing Settings.Global int key=%s", key)
            false
        }
    }

    /**
     * Writes [value] directly to `Settings.Global[key]` after verifying `WRITE_SECURE_SETTINGS`,
     * intentionally propagating [SecurityException] so callers such as
     * `PrivateDnsSettingsBridge.executeWithDnsRestrictionUnlock` can catch and handle it.
     */
    fun putGlobalStringDirect(context: Context, key: String, value: String): Boolean {
        val appContext = context.applicationContext ?: context
        if (!canWriteSecureSettings(appContext)) {
            Timber.tag(TAG).d("putGlobalStringDirect skipped for key=%s: WRITE_SECURE_SETTINGS denied", key)
            return false
        }
        return writeGlobalString(appContext, key, value)
    }

    private fun readSecureString(appContext: Context, key: String): String? {
        secureStringReader?.let { return it(appContext, key) }
        val resolver = appContext.contentResolver ?: return null
        return Settings.Secure.getString(resolver, key)
    }

    private fun writeSecureString(appContext: Context, key: String, value: String): Boolean {
        secureStringWriter?.let { return it(appContext, key, value) }
        val resolver = appContext.contentResolver ?: return false
        return Settings.Secure.putString(resolver, key, value)
    }

    private fun readSecureInt(appContext: Context, key: String): Int? {
        secureIntReader?.let { return it(appContext, key) }
        val resolver = appContext.contentResolver ?: return null
        return try {
            Settings.Secure.getInt(resolver, key)
        } catch (_: Settings.SettingNotFoundException) {
            null
        }
    }

    private fun writeSecureInt(appContext: Context, key: String, value: Int): Boolean {
        secureIntWriter?.let { return it(appContext, key, value) }
        val resolver = appContext.contentResolver ?: return false
        return Settings.Secure.putInt(resolver, key, value)
    }

    private fun readGlobalString(appContext: Context, key: String): String? {
        globalStringReader?.let { return it(appContext, key) }
        val resolver = appContext.contentResolver ?: return null
        return Settings.Global.getString(resolver, key)
    }

    private fun writeGlobalString(appContext: Context, key: String, value: String): Boolean {
        globalStringWriter?.let { return it(appContext, key, value) }
        val resolver = appContext.contentResolver ?: return false
        return Settings.Global.putString(resolver, key, value)
    }

    private fun readGlobalInt(appContext: Context, key: String): Int? {
        globalIntReader?.let { return it(appContext, key) }
        val resolver = appContext.contentResolver ?: return null
        return try {
            Settings.Global.getInt(resolver, key)
        } catch (_: Settings.SettingNotFoundException) {
            null
        }
    }

    private fun writeGlobalInt(appContext: Context, key: String, value: Int): Boolean {
        globalIntWriter?.let { return it(appContext, key, value) }
        val resolver = appContext.contentResolver ?: return false
        return Settings.Global.putInt(resolver, key, value)
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        canWriteSecureSettingsOverride = null
        secureStringReader = null
        secureStringWriter = null
        secureIntReader = null
        secureIntWriter = null
        globalStringReader = null
        globalStringWriter = null
        globalIntReader = null
        globalIntWriter = null
    }
}
