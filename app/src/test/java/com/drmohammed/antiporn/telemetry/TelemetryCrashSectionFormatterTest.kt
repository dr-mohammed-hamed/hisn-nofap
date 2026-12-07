package com.drmohammed.antiporn.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [TelemetryEnvironmentMapper] trace/exit helpers and [TelemetryCrashSectionFormatter].
 */
class TelemetryCrashSectionFormatterTest {

    @Test
    fun testReadBoundedTraceExcerpt_utf8TextIsTrimmedAndCapped() {
        val longText = "  " + "A".repeat(2500) + "  "
        val excerpt = TelemetryEnvironmentMapper.readBoundedTraceExcerpt(longText.byteInputStream())
        assertNotNull(excerpt)
        assertEquals(1800, excerpt?.length)
        assertTrue(excerpt?.all { it == 'A' } == true)
    }

    @Test
    fun testReadBoundedTraceExcerpt_binaryTombstoneExtractsPrintableRuns() {
        val header = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x00, 0x00)
        val payload = header + "libspake2.so".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07) +
            "SIGSEGV".toByteArray(Charsets.ISO_8859_1) +
            ByteArray(30) { 0x00 }
        val excerpt = TelemetryEnvironmentMapper.readBoundedTraceExcerpt(payload.inputStream())
        assertNotNull(excerpt)
        assertTrue(excerpt?.startsWith("[binary_trace:") == true)
        assertTrue(excerpt?.contains("libspake2.so") == true)
        assertTrue(excerpt?.contains("SIGSEGV") == true)
        assertFalse(excerpt?.contains('\u0000') == true)
    }

    @Test
    fun testProcessExitRecord_isFatalCrashOrAnrClassification() {
        val fatalCodes = listOf(2, 4, 5, 6, 7)
        for (code in fatalCodes) {
            val rec = ProcessExitRecord(
                timestampMs = 1000L,
                reasonCode = code,
                reasonLabel = TelemetryEnvironmentMapper.formatExitReasonLabel(code),
                status = 0,
                importance = 100,
                pssMb = 32L,
                description = null
            )
            assertTrue("Reason code $code should be fatal", rec.isFatalCrashOrAnr)
        }

        val nonFatalCodes = listOf(3, 10)
        for (code in nonFatalCodes) {
            val rec = ProcessExitRecord(
                timestampMs = 1000L,
                reasonCode = code,
                reasonLabel = TelemetryEnvironmentMapper.formatExitReasonLabel(code),
                status = 0,
                importance = 100,
                pssMb = 32L,
                description = null
            )
            assertFalse("Reason code $code should not be fatal", rec.isFatalCrashOrAnr)
        }
    }

    @Test
    fun testCrashSectionFormatter_emptyAllSourcesPrintsNoCrash() {
        val sb = StringBuilder()
        TelemetryCrashSectionFormatter.appendCrashIncidentSection(
            sb = sb,
            latestCrashDump = null,
            roomCrashEvents = emptyList(),
            detailedExits = emptyList(),
            sanitizeCodeBlock = { it },
            redactText = { it },
            sanitizeCell = { it }
        )
        val out = sb.toString()
        assertTrue(out.contains("## 4. Latest Crash Incident"))
        assertTrue(out.contains("[OK] **No fatal crashes recorded on this device.**"))
    }

    @Test
    fun testCrashSectionFormatter_nativeExitShownWhenDumpMissing() {
        val sb = StringBuilder()
        val exit = ProcessExitRecord(
            timestampMs = 1730577600000L,
            reasonCode = 5,
            reasonLabel = "CRASH_NATIVE",
            status = 11,
            importance = 100,
            pssMb = 64L,
            description = "Native crash in libspake2.so",
            traceExcerpt = "[binary_trace:128B] libspake2.so | SIGSEGV"
        )
        TelemetryCrashSectionFormatter.appendCrashIncidentSection(
            sb = sb,
            latestCrashDump = null,
            roomCrashEvents = emptyList(),
            detailedExits = listOf(exit),
            sanitizeCodeBlock = { it },
            redactText = { it },
            sanitizeCell = { it }
        )
        val out = sb.toString()
        assertFalse(out.contains("No fatal crashes recorded"))
        assertTrue(out.contains("### OS Fatal Process Exits (ApplicationExitInfo)"))
        assertTrue(out.contains("CRASH_NATIVE"))
        assertTrue(out.contains("SIGSEGV(11)"))
        assertTrue(out.contains("libspake2.so"))
    }

    @Test
    fun testCrashSectionFormatter_roomCrashFallbackWhenDumpMissing() {
        val sb = StringBuilder()
        val event = DiagnosticEventDto(
            id = 10L,
            timestamp = 1730577600000L,
            tag = BlackBoxRecorder.TAG_CRASH,
            actionName = "UNCAUGHT_EXCEPTION",
            executionTimeMs = 0L,
            isSuccess = false,
            errorDetails = "IllegalStateException: Boom",
            contextMetadata = "thread=main"
        )
        TelemetryCrashSectionFormatter.appendCrashIncidentSection(
            sb = sb,
            latestCrashDump = null,
            roomCrashEvents = listOf(event),
            detailedExits = emptyList(),
            sanitizeCodeBlock = { it },
            redactText = { it },
            sanitizeCell = { it }
        )
        val out = sb.toString()
        assertFalse(out.contains("No fatal crashes recorded"))
        assertTrue(out.contains("latest_crash_dump.txt not found"))
        assertTrue(out.contains("UNCAUGHT_EXCEPTION"))
        assertTrue(out.contains("IllegalStateException: Boom"))
    }

    @Test
    fun testCrashSectionFormatter_installAndUptimeFormatting() {
        val tz = java.util.TimeZone.getTimeZone("UTC")
        val shortUptime = TelemetryCrashSectionFormatter.formatInstallAndUptimeLine(
            firstInstallMs = 1730577600000L,
            lastUpdateMs = 1730577600000L,
            uptimeMs = 24_000L,
            tz = tz
        )
        assertTrue(shortUptime.contains("uptime=24s"))
        assertTrue(shortUptime.contains("installed=2024-"))

        val longUptime = TelemetryCrashSectionFormatter.formatInstallAndUptimeLine(
            firstInstallMs = 1730577600000L,
            lastUpdateMs = 1730577600000L,
            uptimeMs = 3_665_000L,
            tz = tz
        )
        assertTrue(longUptime.contains("uptime=1h 1m"))

        val minutesUptime = TelemetryCrashSectionFormatter.formatInstallAndUptimeLine(
            firstInstallMs = 0L,
            lastUpdateMs = -1L,
            uptimeMs = 125_000L,
            tz = tz
        )
        assertTrue(minutesUptime.contains("installed=unknown"))
        assertTrue(minutesUptime.contains("updated=unknown"))
        assertTrue(minutesUptime.contains("uptime=2m 5s"))

        val unknownUptime = TelemetryCrashSectionFormatter.formatInstallAndUptimeLine(
            firstInstallMs = 1730577600000L,
            lastUpdateMs = 1730577600000L,
            uptimeMs = -5L,
            tz = tz
        )
        assertTrue(unknownUptime.contains("uptime=unknown"))
    }

    @Test
    fun testReadBoundedTraceExcerpt_edgeCases() {
        assertEquals(null, TelemetryEnvironmentMapper.readBoundedTraceExcerpt(null))
        assertEquals(null, TelemetryEnvironmentMapper.readBoundedTraceExcerpt(ByteArray(0).inputStream()))
        assertEquals(null, TelemetryEnvironmentMapper.readBoundedTraceExcerpt("   \n\t  ".byteInputStream()))

        val pureBinary = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)
        assertEquals(
            "[binary_trace:8B]",
            TelemetryEnvironmentMapper.readBoundedTraceExcerpt(pureBinary.inputStream())
        )

        val oversized = "X".repeat(5000).byteInputStream()
        val excerpt = TelemetryEnvironmentMapper.readBoundedTraceExcerpt(oversized)
        assertNotNull(excerpt)
        assertEquals(1800, excerpt?.length)
    }

    @Test
    fun testCrashSectionFormatter_signalLabels() {
        assertEquals("0", TelemetryCrashSectionFormatter.formatSignalLabel(0))
        assertEquals("SIGTRAP(5)", TelemetryCrashSectionFormatter.formatSignalLabel(5))
        assertEquals("SIGABRT(6)", TelemetryCrashSectionFormatter.formatSignalLabel(6))
        assertEquals("SIGKILL(9)", TelemetryCrashSectionFormatter.formatSignalLabel(9))
        assertEquals("SIGSEGV(11)", TelemetryCrashSectionFormatter.formatSignalLabel(11))
        assertEquals("42", TelemetryCrashSectionFormatter.formatSignalLabel(42))
    }

    @Test
    fun testCrashSectionFormatter_crashReadErrorAndRedaction() {
        val sbErr = StringBuilder()
        TelemetryCrashSectionFormatter.appendCrashIncidentSection(
            sb = sbErr,
            latestCrashDump = null,
            roomCrashEvents = emptyList(),
            crashReadError = true,
            detailedExits = listOf(
                ProcessExitRecord(
                    timestampMs = 1000L,
                    reasonCode = 10,
                    reasonLabel = "USER_REQUESTED",
                    status = 0,
                    importance = 100,
                    pssMb = 10L,
                    description = "user closed"
                )
            ),
            sanitizeCodeBlock = { it },
            redactText = { it },
            sanitizeCell = { it }
        )
        val outErr = sbErr.toString()
        assertFalse(outErr.contains("No fatal crashes recorded"))
        assertTrue(outErr.contains("READ_ERROR querying crash events"))

        val sbRedacted = StringBuilder()
        TelemetryCrashSectionFormatter.appendCrashIncidentSection(
            sb = sbRedacted,
            latestCrashDump = "secret@email.com",
            roomCrashEvents = emptyList(),
            crashReadError = false,
            detailedExits = emptyList(),
            sanitizeCodeBlock = { "[CODE:$it]" },
            redactText = { it.replace("secret@email.com", "[REDACTED]") },
            sanitizeCell = { "[CELL:$it]" }
        )
        assertTrue(sbRedacted.toString().contains("[CODE:[REDACTED]]"))
    }
}
