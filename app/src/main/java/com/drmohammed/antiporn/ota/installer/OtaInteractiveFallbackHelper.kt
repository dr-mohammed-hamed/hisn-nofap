package com.drmohammed.antiporn.ota.installer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

/**
 * Builds a safe FileProvider ACTION_VIEW install Intent as a fallback when OEM
 * package installers (MIUI / ColorOS) reject silent Device Owner PackageInstaller sessions.
 */
object OtaInteractiveFallbackHelper {

    private const val TAG = "AntiPorn_OtaFallback"
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    fun shouldOfferInteractiveFallback(status: Int): Boolean {
        return status == PackageInstaller.STATUS_FAILURE ||
            status == PackageInstaller.STATUS_FAILURE_BLOCKED ||
            status == PackageInstaller.STATUS_FAILURE_ABORTED
    }

    fun buildInteractiveInstallIntent(context: Context, apkFile: File): Intent? {
        if (!apkFile.exists() || !apkFile.isFile || apkFile.length() <= 0L) {
            return null
        }
        return try {
            val authority = "${context.packageName}.fileprovider"
            val contentUri = FileProvider.getUriForFile(context, authority, apkFile)
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating FileProvider install intent for ${apkFile.absolutePath}", e)
            null
        }
    }

    fun deleteStagedApkQuietly(apkPath: String?) {
        if (apkPath.isNullOrBlank()) return
        try {
            val file = File(apkPath)
            if (file.exists() && file.isFile) {
                file.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed deleting staged APK at $apkPath: ${e.message}")
        }
    }
}
