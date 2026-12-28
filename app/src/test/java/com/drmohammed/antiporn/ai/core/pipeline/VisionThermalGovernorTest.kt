package com.drmohammed.antiporn.ai.core.pipeline

import android.os.PowerManager
import com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor.ThermalTier
import org.junit.Assert.assertEquals
import org.junit.Test

class VisionThermalGovernorTest {

    @Test
    fun testEvaluateStatus_mapsThermalAndPowerSaveTiersCorrectly() {
        val normal = VisionThermalGovernor.evaluateStatus(PowerManager.THERMAL_STATUS_NONE, isPowerSaveMode = false)
        assertEquals(ThermalTier.NORMAL, normal.tier)
        assertEquals(1.0f, normal.intervalMultiplier, 0.001f)
        assertEquals(2, normal.maxCropsPerFrame)

        val light = VisionThermalGovernor.evaluateStatus(PowerManager.THERMAL_STATUS_LIGHT, isPowerSaveMode = false)
        assertEquals(ThermalTier.NORMAL, light.tier)

        val moderate = VisionThermalGovernor.evaluateStatus(PowerManager.THERMAL_STATUS_MODERATE, isPowerSaveMode = false)
        assertEquals(ThermalTier.WARM_OR_POWER_SAVE, moderate.tier)
        assertEquals(1.5f, moderate.intervalMultiplier, 0.001f)
        assertEquals(1, moderate.maxCropsPerFrame)

        val powerSave = VisionThermalGovernor.evaluateStatus(PowerManager.THERMAL_STATUS_NONE, isPowerSaveMode = true)
        assertEquals(ThermalTier.WARM_OR_POWER_SAVE, powerSave.tier)
        assertEquals(1.5f, powerSave.intervalMultiplier, 0.001f)
        assertEquals(1, powerSave.maxCropsPerFrame)

        val severe = VisionThermalGovernor.evaluateStatus(PowerManager.THERMAL_STATUS_SEVERE, isPowerSaveMode = false)
        assertEquals(ThermalTier.HOT_THROTTLED, severe.tier)
        assertEquals(2.5f, severe.intervalMultiplier, 0.001f)
        assertEquals(1, severe.maxCropsPerFrame)
        assertEquals(true, severe.dropOptionalSweepStages)
        assertEquals(true, severe.isCoverageDegraded)
        assertEquals(false, normal.dropOptionalSweepStages)
        assertEquals(false, normal.isCoverageDegraded)
        assertEquals(false, moderate.dropOptionalSweepStages)
        assertEquals(false, moderate.isCoverageDegraded)

        val critical = VisionThermalGovernor.evaluateStatus(PowerManager.THERMAL_STATUS_CRITICAL, isPowerSaveMode = true)
        assertEquals(ThermalTier.HOT_THROTTLED, critical.tier)
        assertEquals(true, critical.dropOptionalSweepStages)
        assertEquals(true, critical.isCoverageDegraded)
    }
}
