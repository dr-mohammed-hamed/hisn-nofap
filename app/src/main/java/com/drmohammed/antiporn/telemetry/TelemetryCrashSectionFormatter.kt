package com.drmohammed.antiporn.telemetry

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object TelemetryCrashSectionFormatter {

    fun formatInstallAndUptimeLine(
        firstInstallMs: Long,
        lastUpdateMs: Long,
        uptimeMs: Long,
        tz: TimeZone = TimeZone.getDefault()
    ): String {
        val installedStr = formatTimestamp(firstInstallMs, tz)
        val updatedStr = formatTimestamp(lastUpdateMs, tz)
        val uptimeStr = formatUptime(uptimeMs)
        return "installed=$installedStr, updated=$updatedStr, uptime=$uptimeStr"
    }

    fun formatSignalLabel(status: Int): String = when (status) {
        0 -> "0"
        5 -> "SIGTRAP(5)"
        6 -> "SIGABRT(6)"
        9 -> "SIGKILL(9)"
        11 -> "SIGSEGV(11)"
        else -> status.toString()
    }

    fun appendCrashIncidentSection(
        sb: StringBuilder,
        latestCrashDump: String?,
        roomCrashEvents: List<DiagnosticEventDto>,
        crashReadError: Boolean = false,
        detailedExits: List<ProcessExitRecord>,
        sanitizeCodeBlock: (String) -> String,
        redactText: (String) -> String,
        sanitizeCell: (String) -> String
    ) {
        sb.appendLine("## 4. Latest Crash Incident")

        val hasDump = !latestCrashDump.isNullOrBlank()
        val hasRoomCrash = roomCrashEvents.isNotEmpty()
        val fatalExits = detailedExits.filter { it.isFatalCrashOrAnr }

        if (hasDump) {
            sb.appendLine("```text")
            sb.appendLine(sanitizeCodeBlock(redactText(latestCrashDump.orEmpty())))
            sb.appendLine("```")
        } else if (hasRoomCrash) {
            sb.appendLine("[WARN] latest_crash_dump.txt not found; showing latest Room CRASH event(s):")
            sb.appendLine()
            sb.appendLine("| Timestamp | Action | Error / Details |")
            sb.appendLine("| :--- | :--- | :--- |")
            for (event in roomCrashEvents.take(2)) {
                val timeStr = sanitizeCell(event.formattedTime())
                val actionStr = sanitizeCell(event.actionName)
                val rawDetails = listOfNotNull(
                    event.errorDetails?.takeIf { it.isNotBlank() },
                    event.contextMetadata?.takeIf { it.isNotBlank() }
                ).joinToString(" | ").ifBlank { "-" }
                val cleanDetails = sanitizeCell(redactText(rawDetails))
                sb.appendLine("| `$timeStr` | `$actionStr` | $cleanDetails |")
            }
        }

        if (fatalExits.isNotEmpty()) {
            if (hasDump || hasRoomCrash) {
                sb.appendLine()
            }
            sb.appendLine("### OS Fatal Process Exits (ApplicationExitInfo)")
            sb.appendLine("| Timestamp | Reason | Signal/Status | Importance | PSS | Description |")
            sb.appendLine("| :--- | :--- | :---: | :---: | :---: | :--- |")
            val tz = TimeZone.getDefault()
            for (exit in fatalExits) {
                val ts = sanitizeCell(formatTimestamp(exit.timestampMs, tz))
                val reason = sanitizeCell(exit.reasonLabel)
                val sig = sanitizeCell(formatSignalLabel(exit.status))
                val desc = sanitizeCell(redactText(exit.description?.ifBlank { "-" } ?: "-"))
                sb.appendLine("| `$ts` | `$reason` | `$sig` | `${exit.importance}` | `${exit.pssMb}MB` | $desc |")
            }
            for (exit in fatalExits) {
                val excerpt = exit.traceExcerpt?.takeIf { it.isNotBlank() } ?: continue
                sb.appendLine()
                sb.appendLine("**Trace Excerpt (`${sanitizeCell(exit.reasonLabel)}`, ${sanitizeCell(formatSignalLabel(exit.status))}):**")
                sb.appendLine("```text")
                sb.appendLine(sanitizeCodeBlock(redactText(excerpt)))
                sb.appendLine("```")
            }
        }

        if (crashReadError && !hasRoomCrash) {
            sb.appendLine("[WARN] *READ_ERROR querying crash events from SQLite.*")
        } else if (!hasDump && !hasRoomCrash && fatalExits.isEmpty()) {
            sb.appendLine("[OK] **No fatal crashes recorded on this device.**")
        }
        sb.appendLine()
    }

    private fun formatTimestamp(timestampMs: Long, tz: TimeZone): String {
        if (timestampMs <= 0L) return "unknown"
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = tz
        }
        return sdf.format(Date(timestampMs))
    }

    private fun formatUptime(uptimeMs: Long): String {
        if (uptimeMs < 0L) return "unknown"
        val totalSec = uptimeMs / 1000L
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return when {
            hours > 0L -> "${hours}h ${minutes}m"
            minutes > 0L -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }
}
