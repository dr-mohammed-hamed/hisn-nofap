package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.settings.SafeSecureSettingsGateway
import timber.log.Timber

/**
 * Synchronous crash/reboot recovery guard for temporary {@code user_setup_complete=0} toggles.
 * Persists a sentinel synchronously before shell bypass and clears it only once
 * {@code user_setup_complete} is confirmed {@code 1} (or successfully written to {@code 1}).
 */
internal object SetupStateRecoveryGuard {

    private const val TAG = "AntiPorn_SetupGuard"
    internal const val PREFS_NAME = "hisn_setup_bypass_guard"
    internal const val KEY_SETUP_FLAG_PENDING = "setup_flag_pending"
    internal const val SETTING_USER_SETUP_COMPLETE = "user_setup_complete"
    private val stateLock = Any()

    private fun resolveDeviceProtectedContext(context: Context): Context? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        return runCatching { context.createDeviceProtectedStorageContext() }
            .onFailure { t -> Timber.tag(TAG).d(t, "Device-protected storage context unavailable") }
            .getOrNull()
    }

    fun markPending(context: Context): Boolean = synchronized(stateLock) {
        val appContext = context.applicationContext ?: context
        val committed = runCatching {
            val result = appContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SETUP_FLAG_PENDING, true)
                .commit()
            if (!result) {
                Timber.tag(TAG).w("Failed committing setup_flag_pending=true")
            }
            result
        }.getOrElse { t ->
            Timber.tag(TAG).w(t, "Error persisting setup_flag_pending=true")
            false
        }
        if (committed) {
            resolveDeviceProtectedContext(appContext)?.let { deContext ->
                runCatching {
                    deContext
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_SETUP_FLAG_PENDING, true)
                        .commit()
                }.onFailure { t ->
                    Timber.tag(TAG).w(t, "Error mirroring setup_flag_pending=true to device-protected storage")
                }
            }
        }
        return committed
    }

    fun clearPending(context: Context) = synchronized(stateLock) {
        val appContext = context.applicationContext ?: context
        runCatching {
            val committed = appContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SETUP_FLAG_PENDING, false)
                .commit()
            if (!committed) {
                Timber.tag(TAG).w("Failed committing setup_flag_pending=false")
            }
        }.onFailure { t ->
            Timber.tag(TAG).w(t, "Error clearing setup_flag_pending")
        }
        resolveDeviceProtectedContext(appContext)?.let { deContext ->
            runCatching {
                deContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SETUP_FLAG_PENDING, false)
                    .commit()
            }.onFailure { t ->
                Timber.tag(TAG).w(t, "Error clearing setup_flag_pending in device-protected storage")
            }
        }
    }

    fun isPending(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return runCatching {
            appContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_SETUP_FLAG_PENDING, false)
        }.getOrElse { t ->
            Timber.tag(TAG).w(t, "Error reading setup_flag_pending")
            false
        }
    }

    fun isPendingDirectBoot(
        context: Context,
        deviceProtectedContextProvider: (Context) -> Context? = ::resolveDeviceProtectedContext
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val deContext = runCatching { deviceProtectedContextProvider(appContext) }
            .onFailure { t -> Timber.tag(TAG).w(t, "Error resolving device-protected storage context") }
            .getOrNull()
            ?: return false
        return runCatching {
            deContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_SETUP_FLAG_PENDING, false)
        }.getOrElse { t ->
            Timber.tag(TAG).w(t, "Error reading setup_flag_pending from device-protected storage")
            false
        }
    }

    fun repairOnLockedBootIfPending(
        context: Context,
        userSetupReader: (Context) -> Int = { ctx ->
            Settings.Secure.getInt(ctx.contentResolver, SETTING_USER_SETUP_COMPLETE, 1)
        },
        userSetupWriter: (Context, Int) -> Boolean = { ctx, value ->
            SafeSecureSettingsGateway.putSecureIntIfChanged(ctx, SETTING_USER_SETUP_COMPLETE, value)
        },
        isPendingDirectBootChecker: (Context) -> Boolean = { ctx ->
            isPendingDirectBoot(ctx)
        }
    ): Boolean = synchronized(stateLock) {
        val appContext = context.applicationContext ?: context
        if (!isPendingDirectBootChecker(appContext)) {
            return false
        }

        val setupComplete = runCatching { userSetupReader(appContext) }
            .onFailure { t -> Timber.tag(TAG).w(t, "Failed reading user_setup_complete during locked boot") }
            .getOrNull()
        if (setupComplete == 1) {
            Timber.tag(TAG).i("user_setup_complete is already 1 during locked boot; retaining sentinel until unlock")
            return false
        }

        Timber.tag(TAG).w("Repairing stuck user_setup_complete during locked boot (setupComplete=%s)", setupComplete)
        // Never clear the pending sentinel while locked; wait until ACTION_USER_UNLOCKED / ACTION_BOOT_COMPLETED confirms.
        return runCatching { userSetupWriter(appContext, 1) }
            .onFailure { t -> Timber.tag(TAG).w(t, "Failed writing user_setup_complete=1 during locked boot") }
            .getOrDefault(false)
    }

    fun repairIfStuck(
        context: Context,
        userSetupReader: (Context) -> Int = { ctx ->
            Settings.Secure.getInt(ctx.contentResolver, SETTING_USER_SETUP_COMPLETE, 1)
        },
        deviceProvisionedReader: (Context) -> Int = { ctx ->
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVICE_PROVISIONED, 1)
        },
        userSetupWriter: (Context, Int) -> Boolean = { ctx, value ->
            SafeSecureSettingsGateway.putSecureIntIfChanged(ctx, SETTING_USER_SETUP_COMPLETE, value)
        },
        isUserUnlockedChecker: (Context) -> Boolean = { ctx ->
            isUserUnlocked(ctx)
        }
    ): Boolean = synchronized(stateLock) {
        val appContext = context.applicationContext ?: context
        if (!isUserUnlockedChecker(appContext)) {
            Timber.tag(TAG).w("User storage is locked; deferring setup state recovery without clearing sentinel")
            return false
        }

        val pending = isPending(appContext) || isPendingDirectBoot(appContext)
        val setupComplete = runCatching { userSetupReader(appContext) }
            .onFailure { t -> Timber.tag(TAG).w(t, "Failed reading user_setup_complete") }
            .getOrNull()

        if (setupComplete == 1) {
            if (pending) {
                clearPending(appContext)
                Timber.tag(TAG).i("Confirmed user_setup_complete=1; cleared pending sentinel")
            }
            return false
        }

        val provisioned = if (!pending) {
            runCatching { deviceProvisionedReader(appContext) }
                .onFailure { t -> Timber.tag(TAG).w(t, "Failed reading device_provisioned") }
                .getOrNull()
        } else {
            null
        }

        val shouldRepair = pending || (setupComplete == 0 && provisioned == 1)
        if (!shouldRepair) {
            return false
        }

        Timber.tag(TAG).w(
            "Repairing stuck user_setup_complete (pending=%s, setupComplete=%s, provisioned=%s)",
            pending,
            setupComplete,
            provisioned
        )
        val written = runCatching { userSetupWriter(appContext, 1) }
            .onFailure { t -> Timber.tag(TAG).w(t, "Failed writing user_setup_complete=1") }
            .getOrDefault(false)

        val verified = runCatching { userSetupReader(appContext) }
            .onFailure { t -> Timber.tag(TAG).w(t, "Failed verifying user_setup_complete=1") }
            .getOrNull()
        val confirmed = verified == 1 || (verified == null && written)
        if (confirmed && pending) {
            clearPending(appContext)
            Timber.tag(TAG).i("Repaired user_setup_complete=1 and cleared pending sentinel")
        } else if (!confirmed) {
            Timber.tag(TAG).w("Could not confirm user_setup_complete=1; retaining pending sentinel")
        }
        return confirmed
    }

    @VisibleForTesting
    internal fun isUserUnlocked(context: Context): Boolean = try {
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        userManager?.isUserUnlocked ?: false
    } catch (t: Throwable) {
        Timber.tag(TAG).w(t, "Failed checking UserManager.isUserUnlocked; treating user as locked")
        false
    }
}
