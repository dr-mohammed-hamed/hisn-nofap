package com.drmohammed.antiporn.telemetry

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.drmohammed.antiporn.R
import org.json.JSONObject
import java.io.File

/**
 * Handles crash dump storage retrieval and diagnostic report export/sharing/clipboard delivery.
 */
internal object TelemetryExportHandler {

    private const val TAG = "AntiPorn_AiReporter"

    fun getLatestCrashDump(context: Context): String? {
        return try {
            val file = File(context.filesDir, GlobalCrashHandler.DUMP_FILE_TXT)
            if (file.exists() && file.length() > 0) {
                file.readText(Charsets.UTF_8)
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error reading latest crash dump", e)
            null
        }
    }

    fun clearLatestCrashDump(context: Context): Boolean {
        return try {
            val file = File(context.filesDir, GlobalCrashHandler.DUMP_FILE_TXT)
            val jsonFile = File(context.filesDir, GlobalCrashHandler.DUMP_FILE_JSON)
            val deletedTxt = if (file.exists()) file.delete() else true
            val deletedJson = if (jsonFile.exists()) jsonFile.delete() else true
            deletedTxt && deletedJson
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing latest crash dump", e)
            false
        }
    }

    /**
     * Deletes persisted crash dump files if they originated from an older app versionCode,
     * preventing stale crashes from previous releases from appearing in diagnostic reports.
     */
    fun clearStaleCrashDumpIfVersionUpgraded(context: Context): Boolean {
        return try {
            val jsonFile = File(context.filesDir, GlobalCrashHandler.DUMP_FILE_JSON)
            val txtFile = File(context.filesDir, GlobalCrashHandler.DUMP_FILE_TXT)
            if (!jsonFile.exists() && !txtFile.exists()) {
                return false
            }

            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val currentVersionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
            val crashVersionCode = readCrashDumpVersionCode(jsonFile, txtFile)

            if (crashVersionCode > 0L && crashVersionCode < currentVersionCode) {
                Log.i(
                    TAG,
                    "Clearing stale crash dump from versionCode=$crashVersionCode (current=$currentVersionCode)"
                )
                clearLatestCrashDump(context)
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error checking stale crash dump version", e)
            false
        }
    }

    private fun readCrashDumpVersionCode(jsonFile: File, txtFile: File): Long {
        if (jsonFile.exists() && jsonFile.length() > 0L) {
            val json = JSONObject(jsonFile.readText(Charsets.UTF_8))
            val versionCode = json.optLong("appVersionCode", -1L)
            if (versionCode > 0L) return versionCode
        }
        if (txtFile.exists() && txtFile.length() > 0L) {
            val match = CRASH_TXT_VERSION_CODE_REGEX.find(txtFile.readText(Charsets.UTF_8))
            val parsed = match?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (parsed != null && parsed > 0L) return parsed
        }
        return -1L
    }

    private val CRASH_TXT_VERSION_CODE_REGEX = Regex(
        """^App Version:\s+.*\((\d+)\)\s*$""",
        RegexOption.MULTILINE
    )

    fun exportReportToFile(context: Context, reportText: String): File {
        val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
        try {
            reportsDir.listFiles()?.filter {
                it.name.startsWith("AntiPorn_Diagnostic_Report") && it.isFile
            }?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed cleaning previous diagnostic report cache", e)
        }

        val reportFile = File(reportsDir, "AntiPorn_Diagnostic_Report.txt")
        reportFile.writeText(reportText, Charsets.UTF_8)
        return reportFile
    }

    fun createShareFileIntent(context: Context, reportFile: File): Intent {
        val authority = "${context.packageName}.fileprovider"
        val contentUri: Uri = FileProvider.getUriForFile(context, authority, reportFile)

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.telemetry_share_subject))
            clipData = ClipData.newRawUri("AntiPorn Diagnostic Report", contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        return Intent.createChooser(shareIntent, context.getString(R.string.share_telemetry_chooser_title)).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun copyReportToClipboard(context: Context, reportText: String): Boolean {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return false
            val clip = ClipData.newPlainText("AntiPorn Telemetry Report", reportText)
            clipboard.setPrimaryClip(clip)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed copying telemetry report to clipboard", e)
            false
        }
    }
}
