package com.drmohammed.antiporn.provisioning.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import com.drmohammed.antiporn.R
import timber.log.Timber

/**
 * Stateless helper for developer-options inspection and safe settings intent fallback launches.
 * Pre-activation danger acknowledgments are owned exclusively by [DangerPrivateSpaceDialogFragment].
 */
internal object ProvisioningDangerDialogHelper {

    private const val TAG = "AntiPorn_DangerDlg"

    internal fun isDevOptionsEnabled(context: Context): Boolean = try {
        val resolver = context.contentResolver ?: return false
        Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading DEVELOPMENT_SETTINGS_ENABLED")
        false
    }

    internal fun startSettingsWithFallback(context: Context, candidates: List<Intent>) {
        for (intent in candidates) {
            try {
                context.startActivity(intent)
                return
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Settings launch attempt failed for ${intent.action}")
            }
        }
        Toast.makeText(context, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
    }
}
