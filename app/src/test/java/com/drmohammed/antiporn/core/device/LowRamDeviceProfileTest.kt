package com.drmohammed.antiporn.core.device

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LowRamDeviceProfileTest {

    @After
    fun tearDown() {
        LowRamDeviceProfile.resetForTesting()
    }

    @Test
    fun evaluatePure_lowRamFlagTrue_returnsTrueForAnyMemory() {
        assertTrue(LowRamDeviceProfile.evaluatePure(isLowRamFlag = true, totalMemBytes = null))
        assertTrue(LowRamDeviceProfile.evaluatePure(isLowRamFlag = true, totalMemBytes = 8L * GIB))
    }

    @Test
    fun evaluatePure_samsungA02Ram_returnsTrue() {
        val samsungA02Bytes = 2892L * MIB
        assertTrue(LowRamDeviceProfile.evaluatePure(isLowRamFlag = false, totalMemBytes = samsungA02Bytes))
    }

    @Test
    fun evaluatePure_exactThreeGibBoundary_returnsTrue() {
        assertTrue(
            LowRamDeviceProfile.evaluatePure(
                isLowRamFlag = false,
                totalMemBytes = LowRamDeviceProfile.LOW_RAM_THRESHOLD_BYTES
            )
        )
    }

    @Test
    fun evaluatePure_fourGib_returnsFalse() {
        assertFalse(LowRamDeviceProfile.evaluatePure(isLowRamFlag = false, totalMemBytes = 4L * GIB))
    }

    @Test
    fun evaluatePure_nullMemoryAndFlagFalse_returnsFalse() {
        assertFalse(LowRamDeviceProfile.evaluatePure(isLowRamFlag = false, totalMemBytes = null))
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val GIB = 1024L * MIB
    }
}
