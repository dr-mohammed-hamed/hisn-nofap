package com.drmohammed.antiporn.telemetry

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolatedCrashReportBuilderTest {

    @Test
    fun formatReportIncludesDiskDumpAndExitReasons() {
        val report = IsolatedCrashReportBuilder.formatReport(
            generatedIso = "2026-01-01T12:00:00.000+0000",
            appVersionName = "1.99.7-beta.7",
            appVersionCode = 67L,
            manufacturer = "Google",
            model = "Pixel 8",
            androidRelease = "15",
            sdkInt = 35,
            recoveryReason = "startup_crash_loop",
            crashLoopAttempts = 3,
            diskDump = "java.lang.IllegalStateException: boom",
            exitReasons = listOf(
                IsolatedCrashReportBuilder.ExitReasonSummary(
                    timestampIso = "2026-01-01T11:59:00.000+0000",
                    processName = "com.drmohammed.antiporn",
                    reasonLabel = "REASON_CRASH_NATIVE",
                    status = 11,
                    description = "SIGSEGV",
                    traceExcerpt = "backtrace #00"
                )
            )
        )

        assertTrue(report.contains("1.99.7-beta.7 (67)"))
        assertTrue(report.contains("startup_crash_loop (startup attempts: 3)"))
        assertTrue(report.contains("java.lang.IllegalStateException: boom"))
        assertTrue(report.contains("REASON_CRASH_NATIVE"))
        assertTrue(report.contains("SIGSEGV"))
        assertTrue(report.contains("backtrace #00"))
    }

    @Test
    fun formatReportHandlesMissingDiskDumpGracefully() {
        val report = IsolatedCrashReportBuilder.formatReport(
            generatedIso = "2026-01-01T12:00:00.000+0000",
            appVersionName = "1.99.7-beta.7",
            appVersionCode = 67L,
            manufacturer = "Samsung",
            model = "SM-S928B",
            androidRelease = "16",
            sdkInt = 36,
            recoveryReason = "uncaught_exception",
            crashLoopAttempts = 0,
            diskDump = null,
            exitReasons = emptyList()
        )

        assertTrue(report.contains("No latest_crash_dump.txt found"))
        assertTrue(report.contains("Unavailable (Android < 11 or no recorded exits)."))
    }

    @Test
    fun redactorStripsEmailFromFormattedReport() {
        val raw = IsolatedCrashReportBuilder.formatReport(
            generatedIso = "2026-01-01T12:00:00.000+0000",
            appVersionName = "1.99.7-beta.7",
            appVersionCode = 67L,
            manufacturer = "Google",
            model = "Pixel 8",
            androidRelease = "15",
            sdkInt = 35,
            recoveryReason = "uncaught_exception",
            crashLoopAttempts = 1,
            diskDump = "Failed for user@example.com during init",
            exitReasons = emptyList()
        )

        val redacted = TelemetryRedactor.sanitizeForCloudUpload(raw)
        assertFalse(redacted.contains("user@example.com"))
    }
}
