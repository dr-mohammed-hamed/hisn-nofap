package com.drmohammed.antiporn.core.engine

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.drmohammed.antiporn.MainActivity
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Shared PackageManager helpers for inspecting and restoring Hisn's own host package
 * and launcher component state without duplicating API-level guards across healing and diagnostics.
 */
internal object SelfPackageStateInspector {

    private const val TAG = "AntiPorn_SelfPkgState"

    fun isDisabledState(state: Int): Boolean =
        state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED

    fun isSelfFlagSuspended(context: Context, selfPkg: String): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || selfPkg.isBlank()) return false
        return try {
            val pm = context.packageManager ?: return null
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(selfPkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(selfPkg, 0)
            }
            (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).d(t, "Failed reading FLAG_SUSPENDED for %s", selfPkg)
            null
        }
    }

    fun getMainActivityEnabledState(context: Context, selfPkg: String): Int? {
        if (selfPkg.isBlank()) return null
        return try {
            val pm = context.packageManager ?: return null
            pm.getComponentEnabledSetting(ComponentName(selfPkg, MainActivity::class.java.name))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).d(t, "Failed reading MainActivity enabled state for %s", selfPkg)
            null
        }
    }

    fun restoreMainActivityEnabled(context: Context, selfPkg: String): Boolean {
        if (selfPkg.isBlank()) return false
        return try {
            val pm = context.packageManager ?: return false
            pm.setComponentEnabledSetting(
                ComponentName(selfPkg, MainActivity::class.java.name),
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP
            )
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed restoring MainActivity enabled state for %s", selfPkg)
            false
        }
    }

    fun getApplicationEnabledState(context: Context, selfPkg: String): Int? {
        if (selfPkg.isBlank()) return null
        return try {
            val pm = context.packageManager ?: return null
            pm.getApplicationEnabledSetting(selfPkg)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).d(t, "Failed reading application enabled state for %s", selfPkg)
            null
        }
    }

    fun restoreApplicationEnabled(context: Context, selfPkg: String): Boolean {
        if (selfPkg.isBlank()) return false
        return try {
            val pm = context.packageManager ?: return false
            pm.setApplicationEnabledSetting(
                selfPkg,
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP
            )
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed restoring application enabled state for %s", selfPkg)
            false
        }
    }
}
