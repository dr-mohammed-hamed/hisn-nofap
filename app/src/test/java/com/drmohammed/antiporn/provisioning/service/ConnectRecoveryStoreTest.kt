package com.drmohammed.antiporn.provisioning.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectRecoveryStoreTest {
    @Test
    fun parsesOnlyKnownStagesAndNumericExpiry() {
        assertEquals(ConnectRecoveryStore.Stage.SECOND_PENDING to 123L, ConnectRecoveryStore.parseEntry("SECOND_PENDING|123"))
        assertNull(ConnectRecoveryStore.parseEntry("UNKNOWN|123"))
        assertNull(ConnectRecoveryStore.parseEntry("MANUAL_REQUIRED|bad"))
        assertNull(ConnectRecoveryStore.parseEntry("MANUAL_REQUIRED|123|extra"))
    }
}
