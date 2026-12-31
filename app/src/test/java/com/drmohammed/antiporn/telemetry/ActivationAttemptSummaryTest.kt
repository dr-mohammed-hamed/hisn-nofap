package com.drmohammed.antiporn.telemetry

import com.drmohammed.antiporn.provisioning.engine.ActivationBlockReason
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationKind
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationStage
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.DiscoveryStopReason
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 7 regression tests for [ActivationAttemptSummary] covering §10, D01, and D02.
 */
class ActivationAttemptSummaryTest {

    private fun event(
        ts: Long,
        action: String,
        isSuccess: Boolean = true,
        details: String? = null,
        error: String? = null
    ) = DiagnosticEventDto(
        timestamp = ts,
        tag = BlackBoxRecorder.TAG_PAIRING,
        actionName = action,
        executionTimeMs = 0L,
        isSuccess = isSuccess,
        errorDetails = error,
        contextMetadata = details
    )

    @Test
    fun d01_fortyRepeatedDenials_compactedSoLatestProgressContextAndInterruptedStatusStayVisible() {
        val events = mutableListOf(
            event(
                ts = 1_000L,
                action = "WIZARD_OPENED",
                details = "schema=v2, flow=DEVICE_OWNER_PROVISIONING, sdk=37, targetSdk=36, localNetPerm=NOT_REQUIRED"
            ),
            event(
                ts = 2_000L,
                action = "BUTTON_DISABLED_STATE",
                isSuccess = false,
                details = "flow=DEVICE_OWNER_PROVISIONING, reason=MISSING_PAIRING_PORT, owner=NONE"
            ),
            event(
                ts = 3_000L,
                action = "PAIR_SUBMITTED",
                details = "schema=v2, flow=DEVICE_OWNER_PROVISIONING, pairingPortSource=MANUAL, connectPortSource=NONE"
            ),
            event(
                ts = 4_000L,
                action = "PAIR_TLS_START",
                details = "stage=PAIRING"
            )
        )
        // Flood with 40 repeated NSD denial events AFTER the attempt started without a terminal event.
        repeat(40) { idx ->
            events.add(
                event(
                    ts = 5_000L + idx * 100L,
                    action = "MDNS_CHANNEL_STOPPED",
                    isSuccess = false,
                    details = "channel=pairing, reason=PERMISSION_DENIED, code=3, gen=1, flow=DEVICE_OWNER_PROVISIONING"
                )
            )
        }

        val liveState = ActivationOperationState(
            stage = ActivationOperationStage.IDLE,
            pairingDiscoveryStopReason = DiscoveryStopReason.PERMISSION_DENIED,
            connectDiscoveryStopReason = DiscoveryStopReason.NONE,
            blockReason = ActivationBlockReason.NONE
        )

        val summary = ActivationAttemptSummary.summarize(events, liveState)
        assertEquals(40, summary.discoveryDenialCounts["pairing:PERMISSION_DENIED"])
        assertEquals(
            "Attempt without terminal outcome after process/peer drop must never fabricate success or timeout",
            ActivationAttemptSummary.TerminalStatus.INTERRUPTED_BEFORE_OUTCOME,
            summary.terminalStatus
        )
        assertEquals("MANUAL", summary.pairingPortSource)
        assertEquals("NONE", summary.connectPortSource)
        assertEquals("MISSING_PAIRING_PORT (owner=NONE)", summary.lastDisabledReason)
        assertTrue(summary.latestWizardContext.contains("targetSdk=36"))
        assertTrue(summary.latestWizardContext.contains("localNetPerm=NOT_REQUIRED"))
        assertEquals("All 40 denials must collapse into 1 row + 4 milestone rows", 5, summary.compactedTimeline.size)
        assertEquals(40, summary.compactedTimeline.first { it.actionName == "MDNS_CHANNEL_STOPPED" }.repeatCount)

        val md = ActivationAttemptSummary.formatMarkdownSection(summary)
        assertTrue(md.contains("pairing:PERMISSION_DENIED x40"))
        assertTrue(md.contains("INTERRUPTED_BEFORE_OUTCOME"))
        assertTrue(md.contains("MISSING_PAIRING_PORT"))
        assertTrue(md.contains("pairing=MANUAL, connect=NONE"))
    }

    @Test
    fun d01_liveHungOperation_reportsInProgressLockHeldStageAndOwner() {
        val liveState = ActivationOperationState(
            operationId = 19L,
            flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            owner = ActivationOperationOwner.SILENT_UPGRADE_UI,
            kind = ActivationOperationKind.PAIR_AND_SILENT_UPGRADE,
            stage = ActivationOperationStage.CONNECTING,
            isCancellable = true,
            pairingDiscoveryStopReason = DiscoveryStopReason.NONE,
            connectDiscoveryStopReason = DiscoveryStopReason.PERMISSION_DENIED
        )

        val summary = ActivationAttemptSummary.summarize(emptyList(), liveState)
        assertTrue(summary.liveLockHeld)
        assertEquals(ActivationAttemptSummary.TerminalStatus.IN_PROGRESS, summary.terminalStatus)
        assertEquals("CONNECTING", summary.lastStageReached)

        val md = ActivationAttemptSummary.formatMarkdownSection(summary)
        assertTrue(md.contains("opId=19, stage=CONNECTING, lockHeld=true, cancellable=true"))
        assertTrue(md.contains("owner=SILENT_UPGRADE_UI"))
        assertTrue(md.contains("connect=PERMISSION_DENIED"))
    }

    @Test
    fun d02_redactsArabicPersianLatinCodesIpv4Ipv6PortsTokensAndEmailsWhileKeepingSafeReasons() {
        val dirty = "flow=DEVICE_OWNER_PROVISIONING, pairingPortSource=MANUAL, connectPortSource=MDNS, " +
            "reason=PERMISSION_DENIED, code=3, pairingPort=37123, connectPort=41234, " +
            "host=192.168.1.42:41234, v6=[fe80::1a2b]:37123, " +
            "latin=012345, arabic=٠١٢٣٤٥, persian=۰۱۲۳۴۵, grouped=654-321, " +
            "attemptToken=tok-secret-88, serviceName=adb-R58N-phone, privateKey=pk999, " +
            "user@example.com"

        val sanitized = ActivationAttemptSummary.sanitizeActivationDetail(dirty)
        val md = ActivationAttemptSummary.formatMarkdownSection(
            ActivationAttemptSummary.summarize(
                listOf(event(1_000L, "PAIR_SUBMITTED", details = dirty, error = "err 127.0.0.1:5555 ٩٨٧٦٥٤")),
                ActivationOperationState()
            )
        )

        val forbiddenSecrets = listOf(
            "37123", "41234", "5555",
            "192.168.1.42", "127.0.0.1", "fe80::1a2b",
            "012345", "٠١٢٣٤٥", "۰۱۲۳۴۵", "654-321", "٩٨٧٦٥٤",
            "tok-secret-88", "adb-R58N-phone", "pk999", "user@example.com"
        )
        for (secret in forbiddenSecrets) {
            assertFalse("Sanitized detail leaked $secret: $sanitized", sanitized.contains(secret))
            assertFalse("Markdown section leaked $secret", md.contains(secret))
        }

        // Non-sensitive diagnostic fields remain intact and actionable.
        assertTrue(sanitized.contains("pairingPortSource=MANUAL"))
        assertTrue(sanitized.contains("connectPortSource=MDNS"))
        assertTrue(sanitized.contains("reason=PERMISSION_DENIED"))
        assertTrue(sanitized.contains("code=3"))
    }

    @Test
    fun terminalOutcomeEvent_mapsVerifiedPartialAwaitingCancelledAndFailedCleanly() {
        val cases = listOf(
            "VERIFIED_SUCCESS" to ActivationAttemptSummary.TerminalStatus.VERIFIED_SUCCESS,
            "PARTIAL_SUCCESS" to ActivationAttemptSummary.TerminalStatus.PARTIAL_SUCCESS,
            "AWAITING_INPUT" to ActivationAttemptSummary.TerminalStatus.AWAITING_INPUT,
            "CANCELLED" to ActivationAttemptSummary.TerminalStatus.CANCELLED,
            "FAILED" to ActivationAttemptSummary.TerminalStatus.FAILED
        )
        for ((tag, expected) in cases) {
            val ev = event(
                ts = 10_000L,
                action = "ACTIVATION_ATTEMPT_OUTCOME",
                isSuccess = tag == "VERIFIED_SUCCESS" || tag == "PARTIAL_SUCCESS",
                details = "schema=v2, opId=5, flow=DEVICE_OWNER_PROVISIONING, stage=VERIFYING, outcome=$tag, lockReleased=true"
            )
            val summary = ActivationAttemptSummary.summarize(listOf(ev), ActivationOperationState())
            assertEquals("Failed mapping outcome=$tag", expected, summary.terminalStatus)
            assertEquals("op-5", summary.latestAttemptId)
            assertEquals("VERIFYING", summary.lastStageReached)
        }
    }

    @Test
    fun review7_newerAttemptWithoutOutcome_doesNotBorrowOlderOutcomeIdOrPortSourcesInEitherInputOrder() {
        val olderSuccess = event(
            ts = 1_000L,
            action = "ACTIVATION_ATTEMPT_OUTCOME",
            isSuccess = true,
            details = "opId=11, outcome=VERIFIED_SUCCESS, flow=DEVICE_OWNER_PROVISIONING, pairingPortSource=MDNS, connectPortSource=MDNS"
        )
        val newerStart = event(
            ts = 2_000L,
            action = "PAIR_TLS_START",
            isSuccess = true,
            details = "flow=DEVICE_OWNER_PROVISIONING"
        )

        for (events in listOf(listOf(newerStart), listOf(olderSuccess, newerStart), listOf(newerStart, olderSuccess))) {
            val snap = ActivationAttemptSummary.summarize(events, ActivationOperationState())
            assertEquals(
                "Must report INTERRUPTED_BEFORE_OUTCOME for orders=${events.map { it.timestamp }}",
                ActivationAttemptSummary.TerminalStatus.INTERRUPTED_BEFORE_OUTCOME,
                snap.terminalStatus
            )
            assertEquals("Must not borrow op-11 from older attempt", "-", snap.latestAttemptId)
            assertEquals("Must not borrow older pairingPortSource", "UNKNOWN", snap.pairingPortSource)
            assertEquals("Must not borrow older connectPortSource", "UNKNOWN", snap.connectPortSource)
            assertEquals("PAIRING", snap.lastStageReached)
        }

        // With a newer real terminal outcome (PARTIAL_SUCCESS), link its own PAIR_SUBMITTED + PAIR_TLS_START
        // and never promote PARTIAL_SUCCESS to VERIFIED_SUCCESS or borrow op-11 fields.
        val newerSubmitted = event(
            ts = 1_500L,
            action = "PAIR_SUBMITTED",
            isSuccess = true,
            details = "flow=DEVICE_OWNER_PROVISIONING, pairingPortSource=MANUAL, connectPortSource=NONE"
        )
        val newerOutcome = event(
            ts = 2_500L,
            action = "ACTIVATION_ATTEMPT_OUTCOME",
            isSuccess = true,
            details = "opId=12, outcome=PARTIAL_SUCCESS, flow=DEVICE_OWNER_PROVISIONING, stage=VERIFYING"
        )
        val denial = event(
            ts = 3_000L,
            action = "MDNS_CHANNEL_STOPPED",
            isSuccess = false,
            details = "channel=pairing, reason=PERMISSION_DENIED, code=7"
        )
        val withNewerOutcome = ActivationAttemptSummary.summarize(
            listOf(olderSuccess, newerSubmitted, newerStart, newerOutcome, denial),
            ActivationOperationState(stage = ActivationOperationStage.COMPLETED)
        )
        assertEquals(ActivationAttemptSummary.TerminalStatus.PARTIAL_SUCCESS, withNewerOutcome.terminalStatus)
        assertEquals("op-12", withNewerOutcome.latestAttemptId)
        assertEquals("MANUAL", withNewerOutcome.pairingPortSource)
        assertEquals("NONE", withNewerOutcome.connectPortSource)
        assertEquals(1, withNewerOutcome.discoveryDenialCounts["pairing:PERMISSION_DENIED"])

        // With active live state, never borrow older outcome and report IN_PROGRESS with live opId.
        val withLiveState = ActivationAttemptSummary.summarize(
            listOf(olderSuccess, newerStart),
            ActivationOperationState(
                operationId = 20L,
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                owner = ActivationOperationOwner.WIZARD_UI,
                stage = ActivationOperationStage.PAIRING
            )
        )
        assertEquals(ActivationAttemptSummary.TerminalStatus.IN_PROGRESS, withLiveState.terminalStatus)
        assertEquals("op-20", withLiveState.latestAttemptId)
        assertEquals("UNKNOWN", withLiveState.pairingPortSource)
    }

    @Test
    fun review7_unknownOutcomeTag_neverFabricatesVerifiedSuccess() {
        val ev = event(
            ts = 5_000L,
            action = "ACTIVATION_ATTEMPT_OUTCOME",
            isSuccess = true,
            details = "opId=15, outcome=SOMETHING_UNEXPECTED"
        )
        val snap = ActivationAttemptSummary.summarize(listOf(ev), ActivationOperationState())
        assertEquals(ActivationAttemptSummary.TerminalStatus.FAILED, snap.terminalStatus)
    }

    @Test
    fun review7_sanitizeActivationDetail_redactsSpacedAndLocalizedPairingCodesAndKeepsDiagnosticCode() {
        assertEquals("pairingCode=[REDACTED]", ActivationAttemptSummary.sanitizeActivationDetail("pairingCode=012 345"))
        assertEquals("pairingCode=[REDACTED]", ActivationAttemptSummary.sanitizeActivationDetail("pairingCode=٠١٢ ٣٤٥"))
        assertEquals("pairingCode=[REDACTED]", ActivationAttemptSummary.sanitizeActivationDetail("pairingCode=۰۱۲ ۳۴۵"))
        assertEquals("pairingCode=[REDACTED]", ActivationAttemptSummary.sanitizeActivationDetail("pairingCode=012-345"))
        assertEquals("pairingCode=[REDACTED]", ActivationAttemptSummary.sanitizeActivationDetail("pairingCode=012345"))
        assertEquals(
            "pairingCode=[REDACTED], code=7",
            ActivationAttemptSummary.sanitizeActivationDetail("pairingCode=012 345, code=7")
        )
        assertEquals(
            "port=[REDACTED_PORT], code=7",
            ActivationAttemptSummary.sanitizeActivationDetail("port=37123, code=7")
        )

        val md = ActivationAttemptSummary.formatMarkdownSection(
            ActivationAttemptSummary.summarize(
                listOf(
                    event(
                        ts = 1_000L,
                        action = "PAIR_SUBMITTED",
                        details = "pairingCode=012 345, flow=DEVICE_OWNER_PROVISIONING, code=7",
                        error = "pairingCode=٠١٢ ٣٤٥ failed pairingCode=۰۱۲ ۳۴۵"
                    )
                ),
                ActivationOperationState()
            )
        )
        for (secret in listOf("012", "345", "٠١٢", "٣٤٥", "۰۱۲", "۳۴۵")) {
            assertFalse("Report leaked $secret", md.contains(secret))
        }
        assertTrue("Diagnostic NSD error code=7 must be preserved", md.contains("code=7"))
    }

    @Test
    fun finalReview_c6_m5_redactionPreservesDiagnosticsHandlesLegacyPathDualTerminalAndDeduplicatesDenials() {
        // C6: Preserve real diagnostic error formats & durationMs while stripping spaced code=, PEM, IPv6 zone, and bare mDNS names.
        val sample = "FAIL:AdbException:bad_cert, pairing:ACCESS_DENIED, stage:FAILED, code=7, code:12, " +
            "durationMs=120500, ts=2026-12-31 14:22:05, " +
            "code=1234 56, fe80::1a2b%wlan0, adb-R58N-phone._adb-tls-pairing._tcp, " +
            "privateKey=-----BEGIN PRIVATE KEY-----\nMIIEvSecretBody\n-----END PRIVATE KEY-----"
        val clean = ActivationAttemptSummary.sanitizeActivationDetail(sample)

        assertTrue("Must preserve FAIL:AdbException:bad_cert: $clean", clean.contains("FAIL:AdbException:bad_cert"))
        assertTrue("Must preserve pairing:ACCESS_DENIED: $clean", clean.contains("pairing:ACCESS_DENIED"))
        assertTrue("Must preserve stage:FAILED: $clean", clean.contains("stage:FAILED"))
        assertTrue("Must preserve code=7: $clean", clean.contains("code=7"))
        assertTrue("Must preserve code:12: $clean", clean.contains("code:12"))
        assertTrue("Must preserve durationMs=120500: $clean", clean.contains("durationMs=120500"))
        assertTrue("Must preserve ISO date & time: $clean", clean.contains("2026-12-31 14:22:05"))
        for (secret in listOf("1234", "56", "fe80", "wlan0", "adb-R58N-phone", "MIIEvSecretBody")) {
            assertFalse("Sanitized output leaked '$secret': $clean", clean.contains(secret))
        }

        // C6: Legacy §5 TAG_PAIRING export path (AiTelemetryReporter.formatEventDetails) must apply identical redaction.
        val legacyRow = AiTelemetryReporter.formatEventDetails(
            event(ts = 500L, action = "PAIR_SUBMITTED", details = "code=1234 56, pairingPort=37123, host=192.168.1.42:41234, durationMs=120500")
        )
        for (secret in listOf("1234", "56", "37123", "41234", "192.168.1.42")) {
            assertFalse("Legacy §5 row leaked '$secret': $legacyRow", legacyRow.contains(secret))
        }
        assertTrue("Legacy §5 row must keep durationMs=120500: $legacyRow", legacyRow.contains("durationMs=120500"))

        // M5: Dual-terminal (PROMOTION_SUCCESS + ACTIVATION_ATTEMPT_OUTCOME in same ms) keeps PAIR_SUBMITTED port sources,
        // does not mix older attempt, filters accountability events, and deduplicates paired channel denials.
        val events = listOf(
            DiagnosticEventDto(id = 1, timestamp = 1_000L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "PAIR_SUBMITTED", executionTimeMs = 0L, isSuccess = true, contextMetadata = "flow=DEVICE_OWNER_PROVISIONING, pairingPortSource=MDNS, connectPortSource=MDNS"),
            DiagnosticEventDto(id = 2, timestamp = 1_500L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "ACTIVATION_ATTEMPT_OUTCOME", executionTimeMs = 100L, isSuccess = false, contextMetadata = "opId=1, flow=DEVICE_OWNER_PROVISIONING, stage=CONNECTING, outcome=FAILED"),
            DiagnosticEventDto(id = 3, timestamp = 2_000L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "PAIR_SUBMITTED", executionTimeMs = 0L, isSuccess = true, contextMetadata = "flow=DEVICE_OWNER_PROVISIONING, pairingPortSource=MANUAL, connectPortSource=MANUAL"),
            DiagnosticEventDto(id = 4, timestamp = 2_500L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "PROMOTION_SUCCESS", executionTimeMs = 120_500L, isSuccess = true),
            DiagnosticEventDto(id = 5, timestamp = 2_500L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "ACTIVATION_ATTEMPT_OUTCOME", executionTimeMs = 120_500L, isSuccess = true, contextMetadata = "opId=2, flow=DEVICE_OWNER_PROVISIONING, stage=VERIFYING, outcome=VERIFIED_SUCCESS, durationMs=120500"),
            DiagnosticEventDto(id = 6, timestamp = 2_600L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "MDNS_DISCOVERY_START_FAILED", executionTimeMs = 0L, isSuccess = false, contextMetadata = "channel=Pairing, code=7, class=PERMISSION_DENIED"),
            DiagnosticEventDto(id = 7, timestamp = 2_601L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "MDNS_CHANNEL_STOPPED", executionTimeMs = 0L, isSuccess = false, contextMetadata = "channel=pairing, reason=PERMISSION_DENIED, code=7"),
            DiagnosticEventDto(id = 8, timestamp = 2_700L, tag = BlackBoxRecorder.TAG_PAIRING, actionName = "BREAKOUT_REQUEST_FAILED", executionTimeMs = 0L, isSuccess = false, errorDetails = "unrelated accountability event")
        )
        val snap = ActivationAttemptSummary.summarize(events, ActivationOperationState())
        assertEquals(ActivationAttemptSummary.TerminalStatus.VERIFIED_SUCCESS, snap.terminalStatus)
        assertEquals("op-2", snap.latestAttemptId)
        assertEquals("MANUAL", snap.pairingPortSource)
        assertEquals("MANUAL", snap.connectPortSource)
        assertEquals("Paired start-failed + channel-stopped must count once without double-counting", 1, snap.discoveryDenialCounts["pairing:PERMISSION_DENIED"])
        assertFalse("Accountability events must be excluded from §5b timeline", snap.compactedTimeline.any { it.actionName == "BREAKOUT_REQUEST_FAILED" })

        // M5: Missing outcome evidence (even when liveState.stage == COMPLETED) must NEVER fabricate VERIFIED_SUCCESS.
        val noEventCompleted = ActivationAttemptSummary.summarize(
            emptyList(),
            ActivationOperationState(stage = ActivationOperationStage.COMPLETED)
        )
        assertEquals(ActivationAttemptSummary.TerminalStatus.NONE, noEventCompleted.terminalStatus)
        val readErrMd = ActivationAttemptSummary.formatMarkdownSection(noEventCompleted, readError = true)
        assertTrue(readErrMd.contains("READ_ERROR"))
    }
}
