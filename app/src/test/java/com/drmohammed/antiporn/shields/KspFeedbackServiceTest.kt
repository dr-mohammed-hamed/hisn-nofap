package com.drmohammed.antiporn.shields

import androidx.enterprise.feedback.KeyedAppState
import androidx.enterprise.feedback.ReceivedKeyedAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KspFeedbackServiceTest {

    @Test
    fun processStates_filtersNonKspPackagesAndMapsSeverities() {
        val kspError = ReceivedKeyedAppState.builder()
            .setPackageName(SamsungGalaxyStoreHelper.KSP_PACKAGE)
            .setTimestamp(1000L)
            .setKey("doAppMgmt")
            .setSeverity(KeyedAppState.SEVERITY_ERROR)
            .setMessage("Failed")
            .setData("code=13005")
            .build()

        val kspInfo = ReceivedKeyedAppState.builder()
            .setPackageName(SamsungGalaxyStoreHelper.KSP_PACKAGE)
            .setTimestamp(1001L)
            .setKey("profileName")
            .setSeverity(KeyedAppState.SEVERITY_INFO)
            .setMessage("Applied")
            .setData(null)
            .build()

        val otherApp = ReceivedKeyedAppState.builder()
            .setPackageName("com.example.other")
            .setTimestamp(1002L)
            .setKey("ignored")
            .setSeverity(KeyedAppState.SEVERITY_ERROR)
            .setMessage("Should be ignored")
            .setData(null)
            .build()

        val recorded = mutableListOf<Pair<Boolean, String>>()
        val count = KspFeedbackService.processStates(
            states = listOf(otherApp, kspError, kspInfo),
            requestSync = true
        ) { isError, formatted ->
            recorded.add(isError to formatted)
        }

        assertEquals(2, count)
        assertEquals(2, recorded.size)
        assertTrue(recorded[0].first)
        assertTrue(recorded[0].second.contains("severity=ERROR"))
        assertTrue(recorded[0].second.contains("code=13005"))
        assertFalse(recorded[1].first)
        assertTrue(recorded[1].second.contains("severity=INFO"))
    }

    @Test
    fun processStates_capsBatchSizeToMaxStatesPerBatch() {
        val states = (1..40).map { idx ->
            ReceivedKeyedAppState.builder()
                .setPackageName(SamsungGalaxyStoreHelper.KSP_PACKAGE)
                .setTimestamp(1000L + idx)
                .setKey("key_$idx")
                .setSeverity(KeyedAppState.SEVERITY_INFO)
                .setMessage("msg_$idx")
                .setData(null)
                .build()
        }

        val recorded = mutableListOf<Pair<Boolean, String>>()
        val count = KspFeedbackService.processStates(
            states = states,
            requestSync = false
        ) { isError, formatted ->
            recorded.add(isError to formatted)
        }

        assertEquals(KspFeedbackService.MAX_STATES_PER_BATCH, count)
        assertEquals(KspFeedbackService.MAX_STATES_PER_BATCH, recorded.size)
    }

    @Test
    fun processStates_returnsZeroWhenNoKspStatesPresent() {
        val otherApp = ReceivedKeyedAppState.builder()
            .setPackageName("com.example.other")
            .setTimestamp(1000L)
            .setKey("ignored")
            .setSeverity(KeyedAppState.SEVERITY_INFO)
            .setMessage(null)
            .setData(null)
            .build()

        val recorded = mutableListOf<Pair<Boolean, String>>()
        val count = KspFeedbackService.processStates(
            states = listOf(otherApp),
            requestSync = false
        ) { isError, formatted ->
            recorded.add(isError to formatted)
        }

        assertEquals(0, count)
        assertTrue(recorded.isEmpty())
    }
}
