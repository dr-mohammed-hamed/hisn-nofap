package com.drmohammed.antiporn.telemetry

/**
 * Pure, deterministic Markdown formatter for architectural context, live-state annotations,
 * performance legends, and objective AI diagnosis guidance in exported Black Box reports.
 */
internal object TelemetryReportContextFormatter {

    /**
     * Concise, factual architecture & security-invariants block placed at the top of the report
     * so external reviewers and AI tools distinguish intended anti-bypass design from real bugs.
     */
    fun formatArchitectureContextBlock(): String = buildString {
        appendLine("## 0. System Architecture & Design Invariants (سياق المعمارية ونموذج الحماية)")
        appendLine("- **Purpose & Threat Model:** Open-source (`GPL-3.0`) Android recovery and digital self-control system engineered for voluntary, self-binding anti-bypass protection against relapse — not a casual content filter.")
        appendLine("- **Why Device Owner (DO) + Safety Invariant:** Activated voluntarily by the user to prevent impulsive bypasses (Private DNS tampering, external VPNs, factory reset). **Zero-Lockout Invariant:** Hisn NEVER applies `DISALLOW_DEBUGGING_FEATURES` or `DISALLOW_CONFIG_DEVELOPER_OPTIONS`, preserving USB ADB recovery and clean official teardown.")
        appendLine("- **Zero-Cloud by Default & On-Demand Accessibility:** Solo operation keeps all protection local with zero cloud screen/browsing uploads. `HisnAccessibilityService` runs strictly on demand and unbinds automatically when no A11y-dependent shield is active.")
        appendLine("- **Hybrid DNS + On-Demand VPN:** Primary content filtering is enforced at the OS level via locked Private DNS (`DoT`, 1–3ms drift healing). The local VPN tunnel stays `INACTIVE` by design to save battery unless Curfew Blackhole, Local AdBlock, Full System Filtering, or active Local DNS Resilience Fallback requires it.")
        appendLine()
    }

    /**
     * Annotates the Live VPN State cell with whether `INACTIVE` is expected by current runtime policy.
     */
    fun formatLiveVpnStateCell(
        rawLiveTunnelStateLabel: String,
        isLocalVpnExpectedActive: Boolean
    ): String {
        val normalized = rawLiveTunnelStateLabel.trim()
        if (normalized.contains("ACTIVE (") || !normalized.contains("INACTIVE")) {
            return normalized
        }
        return if (isLocalVpnExpectedActive) {
            "$normalized (UNEXPECTED: policy requires local VPN)"
        } else {
            "$normalized (Expected: Private DNS enforcing; Local VPN runs on demand)"
        }
    }

    /**
     * Formats the live runtime binding state of HisnAccessibilityService, distinguishing
     * expected standby / non-required states from unexpected service termination.
     */
    fun formatLiveAccessibilityState(
        isServiceBound: Boolean,
        isAccessibilityRequired: Boolean = false,
        isStandbyHealthy: Boolean = false
    ): String {
        return when {
            isServiceBound ->
                "[ON] BOUND / ACTIVE (On-Demand feature currently using Accessibility)"
            !isAccessibilityRequired ->
                "[OFF] STOPPED / UNBOUND (Not required by current policy — zero active screen reading)"
            isStandbyHealthy ->
                "[OFF] STOPPED / UNBOUND (On-Demand Standby — zero active screen reading)"
            else ->
                "[OFF] STOPPED / UNBOUND (UNEXPECTED: required by policy, not in healthy standby)"
        }
    }

    /**
     * Concise reading legend displayed above Section 12 performance events.
     */
    fun formatPerformanceSectionLegend(): String =
        "> **Reading Guide:** `OS_MEMORY_PRESSURE` (`[OK]`) is a device-wide Android `onTrimMemory` signal from other apps while Hisn's own heap is lightweight (`javaHeap < ${PerformanceBlackBoxMonitor.APP_HIGH_JAVA_HEAP_MB}MB`, `nativeHeap < ${PerformanceBlackBoxMonitor.APP_HIGH_NATIVE_HEAP_MB}MB`). True app memory alerts log as `MEMORY_PRESSURE` (`[FAIL]`). `UI_JANK_BURST` (`severity=MILD`, peak `< ${PerformanceBlackBoxMonitor.SEVERE_JANK_FRAME_THRESHOLD_MS}ms`) reflects brief frame drops; `severity=SEVERE` (`>= ${PerformanceBlackBoxMonitor.SEVERE_JANK_FRAME_THRESHOLD_MS}ms`) and `UI_FROZEN_FRAME` (`>= ${PerformanceBlackBoxMonitor.FROZEN_FRAME_THRESHOLD_MS}ms`) indicate real UI stalls."

    /**
     * Objective, non-promotional diagnosis rubric for Section 13.
     */
    fun formatAiDiagnosisInstructions(): String = """
Please analyze the telemetry and black-box log above objectively and provide an actionable diagnosis:
1. **Separate Design Behavior from Real Defects:** Do NOT flag intended anti-bypass design choices as vulnerabilities or bugs when operating as configured:
   - Voluntary Device Owner restrictions (note that USB ADB / Developer Options are never restricted by policy).
   - `Live VPN Service: [OFF] INACTIVE (Expected...)` when Private DNS (`family.cloudflare-dns.com` or configured DoT host) is active and no VPN-dependent feature is currently requiring the local tunnel.
   - `Accessibility Service Live State: [OFF] STOPPED / UNBOUND` when marked `Not required by current policy` or `On-Demand Standby`.
   - `OS_MEMORY_PRESSURE` (`scope=OS_WIDE_LOW_RAM`) when Hisn's own `javaHeap` is small on a low-RAM device.
2. **Highlight Genuine Issues Clearly:** Flag real operational failures that require attention: `ANR` / `CRASH` exits (Section 4), `UI_FROZEN_FRAME`, `UI_JANK_BURST` (`severity=SEVERE`), `MEMORY_PRESSURE` (`scope=APP_HIGH_HEAP`), `A11Y_SLOW_EVENT` / `A11Y_EVENT_STORM`, any shield reporting `NEEDS_ENFORCEMENT` or `DISABLED` unexpectedly (Section 3), unexpected `INACTIVE` VPN when policy requires it, unexpected `UNBOUND` Accessibility when required by policy, or repeated DPM `[FAIL]` errors (Section 7).
3. **Curfew & Alarm Timing:** Verify if the scheduled curfew start/end matches observed behavior and identify any alarm skips or drift.
4. **Cloud Sync & Monotonic Guards:** Check for rejected stale policies, UID mismatches, or missing acknowledgments.
5. **Network & Time Integrity:** Inspect network transitions (`NET_UNVALIDATED`, `NET_CAPTIVE_PORTAL`, `NET_LOST`) and SNTP sync/drift events for connectivity blocks or time tampering.
6. **Actionable Recommendations:** Give the user a clear verdict on whether their device has real issues or is healthy, plus concrete engineering fixes for any genuine defects found.
""".trimIndent()
}
