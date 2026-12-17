package com.drmohammed.antiporn.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import timber.log.Timber

internal data class ProcessExitRecord(
    val timestampMs: Long,
    val reasonCode: Int,
    val reasonLabel: String,
    val status: Int,
    val importance: Int,
    val pssMb: Long,
    val description: String?,
    val traceExcerpt: String? = null
) {
    val isFatalCrashOrAnr: Boolean
        get() = reasonCode == 2 || // REASON_SIGNALED
            reasonCode == 4 || // REASON_CRASH
            reasonCode == 5 || // REASON_CRASH_NATIVE
            reasonCode == 6 || // REASON_ANR
            reasonCode == 7    // REASON_INITIALIZATION_FAILURE
}

internal data class TelemetryEnvironmentInfo(
    val batteryPercent: Int,
    val availableMemoryMb: Long,
    val totalMemoryMb: Long,
    val isDeviceOwner: Boolean,
    val isAdminActive: Boolean,
    val appVersionName: String,
    val appVersionCode: Long,
    val manufacturer: String,
    val model: String,
    val device: String,
    val sdkInt: Int,
    val androidVersion: String,
    val isIgnoringBatteryOptimizations: Boolean = false,
    val areNotificationsEnabled: Boolean = false,
    val isPostNotificationsGranted: Boolean = false,
    val watchdogFallbackChannelStatus: String = "UNKNOWN",
    val vpnProtectionChannelStatus: String = "UNKNOWN",
    val recentProcessExitReasons: List<String> = emptyList(),
    val firstInstallTimeMs: Long = 0L,
    val lastUpdateTimeMs: Long = 0L,
    val processUptimeMs: Long = -1L,
    val detailedProcessExits: List<ProcessExitRecord> = emptyList()
)

/**
 * Collects sanitized hardware, OS, battery, memory, and Enterprise ownership metadata
 * for diagnostic telemetry reporting.
 */
internal object TelemetryEnvironmentMapper {

    private const val TAG = "AntiPorn_AiReporter"
    private const val MAX_TRACE_BYTES = 4096
    private const val MAX_TRACE_CHARS = 1800

    internal fun readBoundedTraceExcerpt(stream: java.io.InputStream?): String? {
        if (stream == null) return null
        return try {
            stream.use { input ->
                val buffer = ByteArray(MAX_TRACE_BYTES)
                var totalRead = 0
                while (totalRead < buffer.size) {
                    val n = input.read(buffer, totalRead, buffer.size - totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
                if (totalRead <= 0) return null
                val slice = buffer.copyOf(totalRead)
                val nonPrintable = slice.count { b ->
                    val v = b.toInt() and 0xFF
                    v < 0x09 || (v in 0x0E..0x1F) || v == 0x7F
                }
                if (nonPrintable * 5 > totalRead) {
                    val asciiRuns = Regex("""[\x20-\x7E]{6,}""")
                        .findAll(String(slice, Charsets.ISO_8859_1))
                        .map { it.value }
                        .take(20)
                        .joinToString(" | ")
                        .take(MAX_TRACE_CHARS)
                    if (asciiRuns.isNotBlank()) {
                        "[binary_trace:${totalRead}B] $asciiRuns"
                    } else {
                        "[binary_trace:${totalRead}B]"
                    }
                } else {
                    String(slice, Charsets.UTF_8).trim().take(MAX_TRACE_CHARS).ifBlank { null }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading ApplicationExitInfo trace stream")
            null
        }
    }

    private fun queryChannelStatus(context: Context, channelId: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return "N/A(API<26)"
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            val ch = nm?.getNotificationChannel(channelId)
            when {
                ch == null -> "NOT_CREATED"
                ch.importance == android.app.NotificationManager.IMPORTANCE_NONE -> "BLOCKED(IMPORTANCE_NONE)"
                else -> "ACTIVE(importance=${ch.importance})"
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error querying notification channel $channelId")
            "ERROR"
        }
    }

    internal fun formatExitReasonLabel(reasonCode: Int): String = when (reasonCode) {
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "UNKNOWN($reasonCode)"
    }

    fun collect(context: Context): TelemetryEnvironmentInfo {
        val batteryLevel = try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (e: Exception) {
            Log.w(TAG, "Error querying battery level", e)
            -1
        }

        var availMemMb = -1L
        var totalMemMb = -1L
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            availMemMb = memInfo.availMem / (1024 * 1024)
            totalMemMb = memInfo.totalMem / (1024 * 1024)
        } catch (e: Exception) {
            Log.w(TAG, "Error querying memory info", e)
        }

        var verName = "unknown"
        var verCode = -1L
        var firstInstallTimeMs = 0L
        var lastUpdateTimeMs = 0L
        try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            verName = pInfo.versionName ?: "unknown"
            verCode = PackageInfoCompat.getLongVersionCode(pInfo)
            firstInstallTimeMs = pInfo.firstInstallTime
            lastUpdateTimeMs = pInfo.lastUpdateTime
        } catch (e: Exception) {
            Log.w(TAG, "Error querying app version info", e)
        }

        val processUptimeMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()).coerceAtLeast(0L)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error querying process uptime")
                -1L
            }
        } else {
            -1L
        }

        val areNotifsEnabled = try {
            androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error querying areNotificationsEnabled")
            false
        }

        val postNotifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error querying POST_NOTIFICATIONS permission")
                false
            }
        } else {
            true
        }

        val fallbackChannelStatus = queryChannelStatus(
            context,
            com.drmohammed.antiporn.notification.registry.NotificationRegistry.CHANNEL_ID_WATCHDOG_FALLBACK
        )
        val vpnChannelStatus = queryChannelStatus(
            context,
            com.drmohammed.antiporn.notification.registry.NotificationRegistry.CHANNEL_ID_PROTECTION_VPN
        )

        val detailedExits = mutableListOf<ProcessExitRecord>()
        val recentExitReasons = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .orEmpty()
                    .filter { it != null && it.processName == context.packageName }
                    .take(5)
                var fatalTracesRead = 0
                exits.mapNotNull { info ->
                    if (info == null) return@mapNotNull null
                    val label = formatExitReasonLabel(info.reason)
                    val pssMb = info.pss / 1024L
                    val rawDesc = info.description?.replace("\n", " ")
                    val baseRecord = ProcessExitRecord(
                        timestampMs = info.timestamp,
                        reasonCode = info.reason,
                        reasonLabel = label,
                        status = info.status,
                        importance = info.importance,
                        pssMb = pssMb,
                        description = rawDesc?.take(200)
                    )
                    val record = if (baseRecord.isFatalCrashOrAnr && fatalTracesRead < 2) {
                        fatalTracesRead++
                        val traceStream = try {
                            info.traceInputStream
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Error opening ApplicationExitInfo trace stream")
                            null
                        }
                        baseRecord.copy(traceExcerpt = readBoundedTraceExcerpt(traceStream))
                    } else {
                        baseRecord
                    }
                    detailedExits.add(record)
                    val desc = rawDesc?.take(80) ?: "-"
                    "$label(imp=${info.importance},pss=${pssMb}MB,desc=$desc)"
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error querying historical process exit reasons")
                listOf("ERROR")
            }
        } else {
            listOf("N/A(API<30)")
        }

        return TelemetryEnvironmentInfo(
            batteryPercent = batteryLevel,
            availableMemoryMb = availMemMb,
            totalMemoryMb = totalMemMb,
            isDeviceOwner = SafeDpmGateway.isDeviceOwner(context),
            isAdminActive = SafeDpmGateway.isAdminActive(context),
            appVersionName = verName,
            appVersionCode = verCode,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            device = Build.DEVICE,
            sdkInt = Build.VERSION.SDK_INT,
            androidVersion = Build.VERSION.RELEASE,
            isIgnoringBatteryOptimizations = com.drmohammed.antiporn.core.util.BatteryExemptionHelper.isIgnoringBatteryOptimizations(context),
            areNotificationsEnabled = areNotifsEnabled,
            isPostNotificationsGranted = postNotifGranted,
            watchdogFallbackChannelStatus = fallbackChannelStatus,
            vpnProtectionChannelStatus = vpnChannelStatus,
            recentProcessExitReasons = recentExitReasons,
            firstInstallTimeMs = firstInstallTimeMs,
            lastUpdateTimeMs = lastUpdateTimeMs,
            processUptimeMs = processUptimeMs,
            detailedProcessExits = detailedExits
        )
    }
}
