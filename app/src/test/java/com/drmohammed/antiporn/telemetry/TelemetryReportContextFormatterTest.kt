package com.drmohammed.antiporn.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryReportContextFormatterTest {

    @Test
    fun architectureContextBlock_containsKeyFactualInvariants() {
        val block = TelemetryReportContextFormatter.formatArchitectureContextBlock()
        assertTrue(block.contains("GPL-3.0"))
        assertTrue(block.contains("DISALLOW_DEBUGGING_FEATURES"))
        assertTrue(block.contains("Zero-Cloud by Default"))
        assertTrue(block.contains("Private DNS"))
    }

    @Test
    fun liveVpnStateCell_annotatesExpectedVsUnexpectedInactiveAndPreservesActive() {
        val expectedInactive = TelemetryReportContextFormatter.formatLiveVpnStateCell(
            rawLiveTunnelStateLabel = "[OFF] INACTIVE",
            isLocalVpnExpectedActive = false
        )
        assertTrue(expectedInactive.contains("INACTIVE"))
        assertTrue(expectedInactive.contains("Expected: Private DNS enforcing"))

        val unexpectedInactive = TelemetryReportContextFormatter.formatLiveVpnStateCell(
            rawLiveTunnelStateLabel = "[OFF] INACTIVE",
            isLocalVpnExpectedActive = true
        )
        assertTrue(unexpectedInactive.contains("INACTIVE"))
        assertTrue(unexpectedInactive.contains("UNEXPECTED"))

        val activeTunnel = TelemetryReportContextFormatter.formatLiveVpnStateCell(
            rawLiveTunnelStateLabel = "[ON] ACTIVE (DNS_FILTERING_ONLY)",
            isLocalVpnExpectedActive = true
        )
        assertEquals("[ON] ACTIVE (DNS_FILTERING_ONLY)", activeTunnel)
        assertFalse(activeTunnel.contains("Expected"))
        assertFalse(activeTunnel.contains("UNEXPECTED"))
    }

    @Test
    fun liveAccessibilityState_formatsBoundStandbyNotRequiredAndUnexpectedClearly() {
        val bound = TelemetryReportContextFormatter.formatLiveAccessibilityState(
            isServiceBound = true,
            isAccessibilityRequired = true,
            isStandbyHealthy = false
        )
        assertTrue(bound.contains("BOUND / ACTIVE"))

        val notRequired = TelemetryReportContextFormatter.formatLiveAccessibilityState(
            isServiceBound = false,
            isAccessibilityRequired = false,
            isStandbyHealthy = false
        )
        assertTrue(notRequired.contains("STOPPED / UNBOUND"))
        assertTrue(notRequired.contains("Not required by current policy"))
        assertTrue(notRequired.contains("zero active screen reading"))

        val standby = TelemetryReportContextFormatter.formatLiveAccessibilityState(
            isServiceBound = false,
            isAccessibilityRequired = true,
            isStandbyHealthy = true
        )
        assertTrue(standby.contains("STOPPED / UNBOUND"))
        assertTrue(standby.contains("On-Demand Standby"))
        assertTrue(standby.contains("zero active screen reading"))

        val unexpected = TelemetryReportContextFormatter.formatLiveAccessibilityState(
            isServiceBound = false,
            isAccessibilityRequired = true,
            isStandbyHealthy = false
        )
        assertTrue(unexpected.contains("STOPPED / UNBOUND"))
        assertTrue(unexpected.contains("UNEXPECTED"))
    }

    @Test
    fun performanceLegendAndInstructions_referenceTrueThresholdsAndDistinguishRealBugs() {
        val legend = TelemetryReportContextFormatter.formatPerformanceSectionLegend()
        assertTrue(legend.contains("OS_MEMORY_PRESSURE"))
        assertTrue(legend.contains("MEMORY_PRESSURE"))
        assertTrue(legend.contains("UI_FROZEN_FRAME"))
        assertTrue(legend.contains("64MB"))
        assertTrue(legend.contains("100ms"))
        assertTrue(legend.contains("700ms"))

        val instructions = TelemetryReportContextFormatter.formatAiDiagnosisInstructions()
        assertTrue(instructions.contains("Separate Design Behavior from Real Defects"))
        assertTrue(instructions.contains("Highlight Genuine Issues Clearly"))
        assertTrue(instructions.contains("UNBOUND"))
    }
}
