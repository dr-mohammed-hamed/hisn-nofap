package com.drmohammed.antiporn.telemetry

import com.drmohammed.antiporn.provisioning.engine.ActivationBlockReason
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationKind
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationStage
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.DiscoveryStopReason
import com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import java.util.Locale

/**
 * Redacts and summarizes Wireless ADB activation events (`TAG_PAIRING`) alongside the live
 * [ActivationOperationState] for [AiTelemetryReporter.generateMarkdownReport] (§10).
 * Keeps the latest attempt isolated from older attempts, compacts denial bursts, and never
 * fabricates success/timeout or promotes `PARTIAL_SUCCESS` to `VERIFIED_SUCCESS`.
 */
object ActivationAttemptSummary {

    private const val MAX_TIMELINE_ROWS = 15

    private const val BIDI_CHARS = """\u200E\u200F\u202A-\u202E\u2066-\u2069\u200B\uFEFF"""
    private val PEM_BLOCK_REGEX = Regex(
        """-----BEGIN [A-Z0-9 ]+-----[\s\S]*?(?:-----END [A-Z0-9 ]+-----|$)"""
    )
    private val MDNS_SERVICE_REGEX = Regex(
        """\badb-[A-Za-z0-9_-]+(?:\._adb-tls-(?:pairing|connect)\._tcp(?:\.local\.?)?)?\b""",
        RegexOption.IGNORE_CASE
    )
    private val IPV4_WITH_OPTIONAL_PORT_REGEX = Regex(
        """\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?\b"""
    )
    private val IPV6_REGEX = Regex(
        """(?<![A-Za-z0-9_])\[?(?:(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{0,4}|[0-9a-fA-F]{0,4}::[0-9a-fA-F:]{0,39})(?:%[A-Za-z0-9._-]+)?\]?(?::\d{1,5})?(?![A-Za-z0-9_])"""
    )
    private val SENSITIVE_PORT_KV_REGEX = Regex(
        """\b(pairingPort|connectPort|remotePort|localPort|adbPort|port)\s*[:=]\s*[0-9\u0660-\u0669\u06F0-\u06F9]{1,5}\b""",
        RegexOption.IGNORE_CASE
    )
    private val PAIRING_CODE_KV_REGEX = Regex(
        """\b(pairingCode|pairing_code|code)\s*[:=]\s*["']?[$BIDI_CHARS \t]*[0-9\u0660-\u0669\u06F0-\u06F9](?:[$BIDI_CHARS \t\u00A0\-\u2013\u2014]*[0-9\u0660-\u0669\u06F0-\u06F9]){3,}["']?""",
        RegexOption.IGNORE_CASE
    )
    private val SENSITIVE_KV_REGEX = Regex(
        """\b(attemptToken|token|privateKey|publicKey|key|cert|certificate|mdnsService|serviceName|peer|peerName|account|accountName|pairingCode|pairing_code|code|uid)\s*[:=]\s*([^\s,;|)]+)""",
        RegexOption.IGNORE_CASE
    )
    private val SIX_PLUS_DIGIT_CODE_REGEX = Regex(
        """[0-9\u0660-\u0669\u06F0-\u06F9](?:[$BIDI_CHARS \-\u2013\u2014]*[0-9\u0660-\u0669\u06F0-\u06F9]){5,}"""
    )
    private val SAFE_NUMERIC_KV_PREFIX_REGEX = Regex(
        """\b(?:durationMs|executionTimeMs|unlockAt|requestedAt|timestamp|opId|elapsedMs|timeoutMs)\s*[:=]\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val ISO_DATE_PREFIX_REGEX = Regex("""^(\d{4}-\d{2}-\d{2})([\sT]+)(.+)$""")
    private val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val KV_EXTRACT_REGEX = Regex("""\b([A-Za-z][A-Za-z0-9_]*)=([^\s,;|)]+)""")

    enum class TerminalStatus {
        NONE, IN_PROGRESS, VERIFIED_SUCCESS, PARTIAL_SUCCESS,
        AWAITING_INPUT, CANCELLED, FAILED, RECOVERY_REQUIRED, INTERRUPTED_BEFORE_OUTCOME
    }

    data class CompactedTimelineRow(
        val timestampFormatted: String,
        val actionName: String,
        val isSuccess: Boolean,
        val repeatCount: Int,
        val sanitizedDetails: String
    )

    data class Snapshot(
        val liveOperationId: Long,
        val liveFlowMode: WirelessAdbFlowMode?,
        val liveOwner: ActivationOperationOwner,
        val liveKind: ActivationOperationKind,
        val liveStage: ActivationOperationStage,
        val liveLockHeld: Boolean,
        val liveCancellable: Boolean,
        val liveBlockReason: ActivationBlockReason,
        val livePairingDiscoveryStop: DiscoveryStopReason,
        val liveConnectDiscoveryStop: DiscoveryStopReason,
        val liveLastOutcomeReason: PromotionFailureReason?,
        val latestFlowMode: String,
        val latestAttemptId: String,
        val lastStageReached: String,
        val terminalStatus: TerminalStatus,
        val lastDisabledReason: String,
        val pairingPortSource: String,
        val connectPortSource: String,
        val latestWizardContext: String,
        val discoveryDenialCounts: Map<String, Int>,
        val compactedTimeline: List<CompactedTimelineRow>
    )

    /**
     * Redacts pairing codes (ASCII/Arabic/Persian, connected or spaced/hyphenated), IPv4/IPv6
     * addresses, raw port numbers, tokens, keys, certificates, service names, UIDs, and emails
     * from activation diagnostics while keeping short diagnostic error codes (e.g. `code=7`).
     */
    fun sanitizeActivationDetail(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var text = PEM_BLOCK_REGEX.replace(raw.trim(), "[REDACTED_KEY]")
        text = TelemetryRedactor.redactEmails(text)
        text = MDNS_SERVICE_REGEX.replace(text, "[REDACTED_SERVICE]")
        text = SENSITIVE_PORT_KV_REGEX.replace(text) { match ->
            "${match.groupValues[1]}=[REDACTED_PORT]"
        }
        text = IPV4_WITH_OPTIONAL_PORT_REGEX.replace(text, "[REDACTED_IP]")
        text = IPV6_REGEX.replace(text) { match ->
            val candidate = match.value
            // Avoid redacting timestamps like 14:22:05 (pure digits with 2 colons and length 8).
            if (candidate.matches(Regex("""\d{2}:\d{2}:\d{2}"""))) candidate else "[REDACTED_IP]"
        }
        text = PAIRING_CODE_KV_REGEX.replace(text) { match ->
            "${match.groupValues[1]}=[REDACTED]"
        }
        text = SENSITIVE_KV_REGEX.replace(text) { match ->
            val key = match.groupValues[1]
            val value = match.groupValues[2]
            if (value.startsWith("[REDACTED") || value.contains("***")) {
                match.value
            } else if (key.equals("code", ignoreCase = true) && value.length <= 3 && value.all { it.isDigit() || it == '-' }) {
                // Preserve short non-sensitive numeric error codes (e.g., NSD error code=3 or code=7).
                match.value
            } else {
                "$key=[REDACTED]"
            }
        }
        text = SIX_PLUS_DIGIT_CODE_REGEX.replace(text) { match ->
            if (ISO_DATE_REGEX.matches(match.value)) {
                match.value
            } else {
                val isoPrefixMatch = ISO_DATE_PREFIX_REGEX.matchEntire(match.value)
                if (isoPrefixMatch != null) {
                    val datePart = isoPrefixMatch.groupValues[1]
                    val sep = isoPrefixMatch.groupValues[2]
                    val tail = isoPrefixMatch.groupValues[3]
                    val tailDigits = tail.count { ch ->
                        ch in '0'..'9' || ch in '\u0660'..'\u0669' || ch in '\u06F0'..'\u06F9'
                    }
                    if (tailDigits >= 6) "$datePart$sep[REDACTED_CODE]" else match.value
                } else {
                    val prefix = text.substring(0, match.range.first)
                    if (SAFE_NUMERIC_KV_PREFIX_REGEX.containsMatchIn(prefix)) {
                        match.value
                    } else {
                        val digitsOnly = match.value.count { ch ->
                            ch in '0'..'9' || ch in '\u0660'..'\u0669' || ch in '\u06F0'..'\u06F9'
                        }
                        if (digitsOnly >= 6) "[REDACTED_CODE]" else match.value
                    }
                }
            }
        }
        return text
    }

    fun summarize(
        pairingEvents: List<DiagnosticEventDto>,
        liveState: ActivationOperationState
    ): Snapshot {
        // Filter out unrelated Guardian/Ward accountability TAG_PAIRING events and normalize
        // newest-first order with deterministic id DESC tie-breaking for same-ms events.
        val newestFirst = pairingEvents
            .filterNot { isAccountabilityEvent(it.actionName) }
            .sortedWith(compareByDescending<DiagnosticEventDto> { it.timestamp }.thenByDescending { it.id })

        // Pass 1: Global/environment counters kept separate from any single attempt.
        // Track channel-level stops vs detailed NSD failures separately so a single denial emitting
        // both MDNS_DISCOVERY_START_FAILED and MDNS_CHANNEL_STOPPED is never double-counted.
        val channelStopCounts = linkedMapOf<String, Int>()
        val detailDenialCounts = linkedMapOf<String, Int>()
        var latestWizardContext = "-"
        var latestDisabledReason = "-"

        for (event in newestFirst) {
            val action = event.actionName
            val safeMeta = sanitizeActivationDetail(event.contextMetadata)
            val kv = parseKeyValues(safeMeta)

            if (isDiscoveryDenialEvent(action)) {
                val key = normalizedDenialBucketKey(action, kv)
                if (isChannelLevelDenialAction(action)) {
                    channelStopCounts[key] = (channelStopCounts[key] ?: 0) + 1
                } else {
                    detailDenialCounts[key] = (detailDenialCounts[key] ?: 0) + 1
                }
            }

            if (latestWizardContext == "-" && action == "WIZARD_OPENED" && safeMeta.isNotEmpty()) {
                latestWizardContext = safeMeta
            }
            if (latestDisabledReason == "-" && action == "BUTTON_DISABLED_STATE") {
                val reason = kv["reason"] ?: "NONE"
                val owner = kv["owner"] ?: "NONE"
                latestDisabledReason = "$reason (owner=$owner)"
            }
        }

        val denialCounts = linkedMapOf<String, Int>()
        val allDenialKeys = linkedSetOf<String>().apply {
            addAll(channelStopCounts.keys)
            addAll(detailDenialCounts.keys)
        }
        for (key in allDenialKeys) {
            denialCounts[key] = maxOf(channelStopCounts[key] ?: 0, detailDenialCounts[key] ?: 0)
        }

        // Pass 2: Isolate ONLY the latest attempt's events so fields and outcomes from older
        // attempts (opId, port sources, flow, terminal status) are never borrowed into a newer one,
        // while allowing same-attempt companion outcome events (e.g. PROMOTION_SUCCESS right before
        // ACTIVATION_ATTEMPT_OUTCOME) without losing PAIR_SUBMITTED port sources.
        var latestFlowMode = liveState.flowMode?.name ?: "UNKNOWN"
        var sliceOpId: String? = if (liveState.isActive && liveState.operationId > 0L) {
            liveState.operationId.toString()
        } else {
            null
        }
        var latestAttemptId = if (sliceOpId != null) "op-$sliceOpId" else "-"
        var pairingPortSource = "UNKNOWN"
        var connectPortSource = "UNKNOWN"
        var lastStageReached = if (liveState.stage != ActivationOperationStage.IDLE) liveState.stage.name else "-"
        var terminalFromEvents: TerminalStatus? = null
        var sawCanonicalOutcome = false
        var sawCompanionOutcome = false
        var sawAttemptStartInSlice = false
        var sawPairSubmittedInSlice = false
        var sliceStarted = liveState.isActive

        for (event in newestFirst) {
            val action = event.actionName
            if (!isAttemptScopedEvent(action)) continue

            val safeMeta = sanitizeActivationDetail(event.contextMetadata)
            val kv = parseKeyValues(safeMeta)
            val eventOpId = kv["opId"]?.takeIf { it != "0" && it.isNotBlank() }
            val terminal = classifyTerminalEvent(action, event.isSuccess, kv)

            if (terminal != null) {
                if (action == "ACTIVATION_ATTEMPT_OUTCOME") {
                    if (sliceStarted || terminalFromEvents != null) break
                    if (eventOpId != null && sliceOpId != null && eventOpId != sliceOpId) break
                    terminalFromEvents = terminal
                    sawCanonicalOutcome = true
                    sliceStarted = true
                    if (sliceOpId == null && eventOpId != null) {
                        sliceOpId = eventOpId
                        latestAttemptId = "op-$eventOpId"
                    }
                    if (latestFlowMode == "UNKNOWN") kv["flow"]?.let { latestFlowMode = it }
                    if (lastStageReached == "-") kv["stage"]?.let { lastStageReached = it }
                    if (pairingPortSource == "UNKNOWN") kv["pairingPortSource"]?.let { pairingPortSource = it }
                    if (connectPortSource == "UNKNOWN") kv["connectPortSource"]?.let { connectPortSource = it }
                    continue
                } else {
                    // Companion outcome emitted inside the lock immediately before ACTIVATION_ATTEMPT_OUTCOME.
                    if (sawAttemptStartInSlice) break
                    if (eventOpId != null && sliceOpId != null && eventOpId != sliceOpId) break
                    if (sawCanonicalOutcome && !sawCompanionOutcome) {
                        sawCompanionOutcome = true
                        continue
                    }
                    if (sliceStarted || terminalFromEvents != null) break
                    terminalFromEvents = terminal
                    sawCompanionOutcome = true
                    sliceStarted = true
                    if (latestFlowMode == "UNKNOWN") kv["flow"]?.let { latestFlowMode = it }
                    if (lastStageReached == "-") kv["stage"]?.let { lastStageReached = it }
                    continue
                }
            }

            if (eventOpId != null && sliceOpId != null && eventOpId != sliceOpId) break
            if (action == "PAIR_SUBMITTED" && sawPairSubmittedInSlice) break

            sliceStarted = true
            if (sliceOpId == null && eventOpId != null) {
                sliceOpId = eventOpId
                latestAttemptId = "op-$eventOpId"
            }
            if (isAttemptStartAction(action)) sawAttemptStartInSlice = true
            if (action == "PAIR_SUBMITTED") sawPairSubmittedInSlice = true
            if (pairingPortSource == "UNKNOWN") kv["pairingPortSource"]?.let { pairingPortSource = it }
            if (connectPortSource == "UNKNOWN") kv["connectPortSource"]?.let { connectPortSource = it }
            if (latestFlowMode == "UNKNOWN") kv["flow"]?.let { latestFlowMode = it }
            if (lastStageReached == "-") {
                lastStageReached = kv["stage"] ?: inferredStageFromAction(action) ?: "-"
            }
        }

        val resolvedTerminal = when {
            liveState.isActive -> TerminalStatus.IN_PROGRESS
            terminalFromEvents != null -> terminalFromEvents
            sawAttemptStartInSlice -> TerminalStatus.INTERRUPTED_BEFORE_OUTCOME
            liveState.stage == ActivationOperationStage.CANCELLED -> TerminalStatus.CANCELLED
            liveState.stage == ActivationOperationStage.FAILED -> TerminalStatus.FAILED
            else -> TerminalStatus.NONE
        }

        val compactedTimeline = compactEvents(newestFirst)

        return Snapshot(
            liveOperationId = liveState.operationId,
            liveFlowMode = liveState.flowMode,
            liveOwner = liveState.owner,
            liveKind = liveState.kind,
            liveStage = liveState.stage,
            liveLockHeld = liveState.isActive,
            liveCancellable = liveState.isCancellable,
            liveBlockReason = liveState.blockReason,
            livePairingDiscoveryStop = liveState.pairingDiscoveryStopReason,
            liveConnectDiscoveryStop = liveState.connectDiscoveryStopReason,
            liveLastOutcomeReason = liveState.lastOutcomeReason,
            latestFlowMode = latestFlowMode,
            latestAttemptId = latestAttemptId,
            lastStageReached = lastStageReached,
            terminalStatus = resolvedTerminal,
            lastDisabledReason = latestDisabledReason,
            pairingPortSource = pairingPortSource,
            connectPortSource = connectPortSource,
            latestWizardContext = latestWizardContext,
            discoveryDenialCounts = denialCounts,
            compactedTimeline = compactedTimeline
        )
    }

    fun formatMarkdownSection(snapshot: Snapshot, readError: Boolean = false): String {
        val sb = StringBuilder()
        sb.appendLine("## 5b. Wireless ADB Activation Summary (ملخص التفعيل اللاسلكي)")
        sb.appendLine("| Diagnostic Field | Value |")
        sb.appendLine("| :--- | :--- |")
        sb.appendLine("| **Live Operation State** | `opId=${snapshot.liveOperationId}, stage=${snapshot.liveStage.name}, lockHeld=${snapshot.liveLockHeld}, cancellable=${snapshot.liveCancellable}` |")
        sb.appendLine("| **Live Owner / Flow / Kind** | `owner=${snapshot.liveOwner.name}, flow=${snapshot.liveFlowMode?.name ?: "NONE"}, kind=${snapshot.liveKind.name}` |")
        sb.appendLine("| **Live Discovery Channels** | `pairing=${snapshot.livePairingDiscoveryStop.name}, connect=${snapshot.liveConnectDiscoveryStop.name}, blockReason=${snapshot.liveBlockReason.name}` |")
        sb.appendLine("| **Latest Attempt / Flow** | `attempt=${cell(snapshot.latestAttemptId)}, flow=${cell(snapshot.latestFlowMode)}` |")
        sb.appendLine("| **Last Stage Reached** | `${cell(snapshot.lastStageReached)}` |")
        sb.appendLine("| **Terminal Status** | `${snapshot.terminalStatus.name}` |")
        sb.appendLine("| **Last Button Disabled Reason** | `${cell(snapshot.lastDisabledReason)}` |")
        sb.appendLine("| **Port Sources (Redacted)** | `pairing=${cell(snapshot.pairingPortSource)}, connect=${cell(snapshot.connectPortSource)}` |")
        if (snapshot.discoveryDenialCounts.isNotEmpty()) {
            val compacted = snapshot.discoveryDenialCounts.entries.joinToString(", ") { (k, v) -> "$k x$v" }
            sb.appendLine("| **Discovery Denial Burst Summary** | `${cell(compacted)}` |")
        }
        if (snapshot.latestWizardContext != "-") {
            sb.appendLine("| **Wizard Open Context** | `${cell(snapshot.latestWizardContext)}` |")
        }
        sb.appendLine()
        if (readError) {
            sb.appendLine("[WARN] *READ_ERROR querying activation telemetry events from SQLite.*")
            sb.appendLine()
        } else if (snapshot.compactedTimeline.isNotEmpty()) {
            sb.appendLine("### Compact Activation Timeline (آخر مراحل التفعيل المختصرة)")
            sb.appendLine("| Timestamp | Action | Count | Status | Sanitized Details |")
            sb.appendLine("| :--- | :--- | :---: | :---: | :--- |")
            for (row in snapshot.compactedTimeline) {
                val statusLabel = if (row.isSuccess) "[OK]" else "[FAIL]"
                val countLabel = if (row.repeatCount > 1) "x${row.repeatCount}" else "1"
                sb.appendLine(
                    "| `${cell(row.timestampFormatted)}` | `${cell(row.actionName)}` | `$countLabel` | $statusLabel | ${cell(row.sanitizedDetails)} |"
                )
            }
            sb.appendLine()
        } else {
            sb.appendLine("[INFO] *No wireless ADB activation events recorded yet.*")
            sb.appendLine()
        }
        return sb.toString()
    }

    private fun compactEvents(newestFirst: List<DiagnosticEventDto>): List<CompactedTimelineRow> {
        val rows = mutableListOf<CompactedTimelineRow>()
        val denialBucketIndex = mutableMapOf<String, Int>()
        for (event in newestFirst) {
            val sanitizedErr = sanitizeActivationDetail(event.errorDetails)
            val sanitizedMeta = sanitizeActivationDetail(event.contextMetadata)
            val combined = when {
                sanitizedErr.isNotEmpty() && sanitizedMeta.isNotEmpty() -> "$sanitizedErr ($sanitizedMeta)"
                sanitizedErr.isNotEmpty() -> sanitizedErr
                sanitizedMeta.isNotEmpty() -> sanitizedMeta
                else -> "-"
            }
            if (isDiscoveryDenialEvent(event.actionName)) {
                val kv = parseKeyValues(sanitizedMeta)
                val bucketKey = "${event.actionName}|${normalizedDenialBucketKey(event.actionName, kv)}"
                val existingIdx = denialBucketIndex[bucketKey]
                if (existingIdx != null) {
                    val prev = rows[existingIdx]
                    rows[existingIdx] = prev.copy(repeatCount = prev.repeatCount + 1)
                    continue
                }
                if (rows.size >= MAX_TIMELINE_ROWS) continue
                denialBucketIndex[bucketKey] = rows.size
            } else if (rows.size >= MAX_TIMELINE_ROWS) {
                continue
            }
            rows.add(CompactedTimelineRow(event.formattedTime(), event.actionName, event.isSuccess, 1, combined))
        }
        return rows
    }

    private fun isAccountabilityEvent(action: String): Boolean =
        action == "CODE_REGISTERED" ||
            action == "PAIR_SUCCESS" ||
            action == "PAIR_FAILED" ||
            action.startsWith("SUPERVISION_") ||
            action.startsWith("WARD_") ||
            action.startsWith("GUARDIAN_") ||
            action.startsWith("BREAKOUT_") ||
            action.startsWith("DEACTIVATION_") ||
            action.startsWith("UNLOCK_REQUEST_")

    private fun isChannelLevelDenialAction(action: String): Boolean =
        action == "MDNS_CHANNEL_STOPPED" ||
            action == "CONNECT_DISCOVERY_DENIED" ||
            action == "MDNS_DISCOVERY_DENIED" ||
            action == "MDNS_CHANNEL_FAILED"

    private fun isDiscoveryDenialEvent(action: String): Boolean =
        isChannelLevelDenialAction(action) ||
            action == "MDNS_DISCOVERY_START_FAILED" ||
            action == "MDNS_CALLBACK_REGISTRATION_FAILED" ||
            action == "MDNS_RESOLVE_PERMISSION_DENIED"

    private fun normalizedDenialBucketKey(action: String, kv: Map<String, String>): String {
        val rawChannel = kv["channel"] ?: if (action == "CONNECT_DISCOVERY_DENIED") "connect" else "unknown"
        val channel = rawChannel.lowercase(Locale.ROOT)
        val reason = kv["reason"]
            ?: kv["class"]
            ?: if (action == "MDNS_RESOLVE_PERMISSION_DENIED" || action == "CONNECT_DISCOVERY_DENIED") {
                "PERMISSION_DENIED"
            } else {
                "UNKNOWN"
            }
        return "$channel:$reason"
    }

    private fun isAttemptScopedEvent(action: String): Boolean =
        isAttemptStartAction(action) ||
            action == "PAIR_TLS_SUCCESS" ||
            action == "SILENT_UPGRADE_PAIR_TLS_SUCCESS" ||
            action == "ACTIVATION_ATTEMPT_OUTCOME" ||
            action == "PROMOTION_SUCCESS" ||
            action == "PROMOTION_SUCCESS_AFTER_TIMEOUT" ||
            action == "PROMOTION_SUCCESS_AFTER_USER_CLEANUP" ||
            action == "SILENT_UPGRADE_SUCCESS" ||
            action == "SILENT_UPGRADE_ADB_SUCCESS" ||
            action == "PROMOTION_PARTIAL_SUCCESS" ||
            action == "PROMOTION_PARTIAL_SUCCESS_AFTER_USER_CLEANUP" ||
            action == "SILENT_UPGRADE_ADB_PARTIAL" ||
            action == "PROMOTION_FAILED" ||
            action == "PROMOTION_FAILURE" ||
            action == "PROMOTION_FAILURE_AFTER_USER_CLEANUP" ||
            action == "PROMOTION_TIMEOUT" ||
            action == "SILENT_UPGRADE_FAILED" ||
            action == "SILENT_UPGRADE_ADB_FAILURE"

    private fun isAttemptStartAction(action: String): Boolean =
        action == "PAIR_SUBMITTED" ||
            action == "PAIR_TLS_START" ||
            action == "SILENT_UPGRADE_PAIR_TLS_START"

    private fun inferredStageFromAction(action: String): String? = when (action) {
        "WIZARD_OPENED" -> "WIZARD_OPENED"
        "PAIR_SUBMITTED" -> "PREPARING"
        "PAIR_TLS_START", "SILENT_UPGRADE_PAIR_TLS_START" -> "PAIRING"
        "PAIR_TLS_SUCCESS", "SILENT_UPGRADE_PAIR_TLS_SUCCESS" -> "CONNECT_DISCOVERY"
        "MDNS_CHANNEL_STOPPED", "MDNS_DISCOVERY_DENIED" -> "DISCOVERY_STOPPED"
        else -> null
    }

    private fun classifyTerminalEvent(
        action: String,
        isSuccess: Boolean,
        kv: Map<String, String>
    ): TerminalStatus? {
        if (action == "ACTIVATION_ATTEMPT_OUTCOME") {
            return when (kv["outcome"]) {
                "VERIFIED_SUCCESS" -> TerminalStatus.VERIFIED_SUCCESS
                "PARTIAL_SUCCESS" -> TerminalStatus.PARTIAL_SUCCESS
                "AWAITING_INPUT" -> TerminalStatus.AWAITING_INPUT
                "CANCELLED" -> TerminalStatus.CANCELLED
                "RECOVERY_REQUIRED" -> TerminalStatus.RECOVERY_REQUIRED
                "FAILED" -> TerminalStatus.FAILED
                else -> TerminalStatus.FAILED
            }
        }
        return when (action) {
            "PROMOTION_SUCCESS",
            "PROMOTION_SUCCESS_AFTER_TIMEOUT",
            "PROMOTION_SUCCESS_AFTER_USER_CLEANUP",
            "SILENT_UPGRADE_SUCCESS",
            "SILENT_UPGRADE_ADB_SUCCESS" ->
                if (isSuccess) TerminalStatus.VERIFIED_SUCCESS else TerminalStatus.FAILED
            "PROMOTION_PARTIAL_SUCCESS",
            "PROMOTION_PARTIAL_SUCCESS_AFTER_USER_CLEANUP",
            "SILENT_UPGRADE_ADB_PARTIAL" -> TerminalStatus.PARTIAL_SUCCESS
            "PROMOTION_FAILED",
            "PROMOTION_FAILURE",
            "PROMOTION_FAILURE_AFTER_USER_CLEANUP",
            "PROMOTION_TIMEOUT",
            "SILENT_UPGRADE_FAILED",
            "SILENT_UPGRADE_ADB_FAILURE" -> TerminalStatus.FAILED
            else -> null
        }
    }

    private fun parseKeyValues(text: String): Map<String, String> {
        if (text.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (match in KV_EXTRACT_REGEX.findAll(text)) {
            result[match.groupValues[1]] = match.groupValues[2]
        }
        return result
    }

    private fun cell(raw: String): String = AiTelemetryReporter.sanitizeMarkdownCell(raw)
}
