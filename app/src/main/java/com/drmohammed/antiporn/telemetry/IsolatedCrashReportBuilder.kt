package com.drmohammed.antiporn.telemetry

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Zero-dependency crash report assembler safe to run inside the isolated `:crash_reporter` process.
 * Never initializes Koin, Room, WorkManager, Firebase, or EncryptedSharedPreferences.
 */
object IsolatedCrashReportBuilder {

    private const val MAX_EXIT_REASONS = 5
    private const val MAX_TRACE_CHARS = 12_000

    data class ExitReasonSummary(
        val timestampIso: String,
        val processName: String,
        val reasonLabel: String,
        val status: Int,
        val description: String,
        val traceExcerpt: String?
    )

    fun buildRedactedReport(
        context: Context,
        recoveryReason: String = "unknown",
        crashLoopAttempts: Int = 0
    ): String {
        val appCtx = context.applicationContext
        val diskDump = readLatestCrashDump(appCtx.filesDir)
        val exitReasons = collectHistoricalExitReasons(appCtx)
        val (verName, verCode) = resolveVersion(appCtx)
        val raw = formatReport(
            generatedIso = formatIso(System.currentTimeMillis()),
            appVersionName = verName,
            appVersionCode = verCode,
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            recoveryReason = recoveryReason,
            crashLoopAttempts = crashLoopAttempts,
            diskDump = diskDump,
            exitReasons = exitReasons
        )
        return TelemetryRedactor.sanitizeForCloudUpload(raw)
    }

    internal fun formatReport(
        generatedIso: String,
        appVersionName: String,
        appVersionCode: Long,
        manufacturer: String,
        model: String,
        androidRelease: String,
        sdkInt: Int,
        recoveryReason: String,
        crashLoopAttempts: Int,
        diskDump: String?,
        exitReasons: List<ExitReasonSummary>
    ): String {
        val sb = StringBuilder(4096)
        sb.appendLine("# Hisn Emergency Crash Recovery Report")
        sb.appendLine("- Generated: $generatedIso")
        sb.appendLine("- App Version: $appVersionName ($appVersionCode)")
        sb.appendLine("- Device: $manufacturer $model (Android $androidRelease, API $sdkInt)")
        sb.appendLine("- Recovery Trigger: $recoveryReason (startup attempts: $crashLoopAttempts)")
        sb.appendLine()
        sb.appendLine("## 1. Latest Uncaught Exception Dump")
        if (!diskDump.isNullOrBlank()) {
            sb.appendLine("```text")
            sb.appendLine(diskDump.trim())
            sb.appendLine("```")
        } else {
            sb.appendLine("_No latest_crash_dump.txt found (possible native crash, early init crash, or OS kill)._")
        }
        sb.appendLine()
        sb.appendLine("## 2. Android System Process Exit History (API 30+)")
        if (exitReasons.isEmpty()) {
            sb.appendLine("_Unavailable (Android < 11 or no recorded exits)._")
        } else {
            exitReasons.forEachIndexed { idx, item ->
                sb.appendLine("### Exit #${idx + 1}: ${item.reasonLabel} (${item.timestampIso})")
                sb.appendLine("- Process: ${item.processName}")
                sb.appendLine("- Status: ${item.status}")
                if (item.description.isNotBlank()) {
                    sb.appendLine("- Description: ${item.description}")
                }
                if (!item.traceExcerpt.isNullOrBlank()) {
                    sb.appendLine("```text")
                    sb.appendLine(item.traceExcerpt)
                    sb.appendLine("```")
                }
            }
        }
        return sb.toString()
    }

    private fun readLatestCrashDump(filesDir: File): String? = runCatching {
        val file = File(filesDir, GlobalCrashHandler.DUMP_FILE_TXT)
        if (file.exists() && file.length() > 0L) file.readText(Charsets.UTF_8) else null
    }.getOrNull()

    private fun collectHistoricalExitReasons(context: Context): List<ExitReasonSummary> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return emptyList()
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_REASONS)
            reasons.map { info ->
                val trace = runCatching {
                    info.traceInputStream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                        val buf = CharArray(MAX_TRACE_CHARS)
                        val read = reader.read(buf)
                        if (read > 0) String(buf, 0, read) else null
                    }
                }.getOrNull()
                ExitReasonSummary(
                    timestampIso = formatIso(info.timestamp),
                    processName = info.processName.orEmpty(),
                    reasonLabel = mapExitReason(info.reason),
                    status = info.status,
                    description = info.description.orEmpty(),
                    traceExcerpt = trace
                )
            }
        }.getOrDefault(emptyList())
    }

    internal fun mapExitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "REASON_CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "REASON_ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "REASON_LOW_MEMORY"
        ApplicationExitInfo.REASON_SIGNALED -> "REASON_SIGNALED"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "REASON_INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "REASON_USER_REQUESTED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "REASON_EXCESSIVE_RESOURCE_USAGE"
        else -> "REASON_OTHER($reason)"
    }

    private fun resolveVersion(context: Context): Pair<String, Long> = runCatching {
        val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        (pInfo.versionName ?: "unknown") to PackageInfoCompat.getLongVersionCode(pInfo)
    }.getOrDefault("unknown" to -1L)

    private fun formatIso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(ms))
}
