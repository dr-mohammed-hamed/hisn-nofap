package com.drmohammed.antiporn.appschedule

import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppScheduleConfigCodecTest {

    @Test
    fun `window normalization drops zero-length window and zero-days mask`() {
        val zeroLen = AppScheduleWindow(startMinuteOfDay = 600, endMinuteOfDay = 600)
        assertNull(zeroLen.normalized())

        val zeroDays = AppScheduleWindow(startMinuteOfDay = 600, endMinuteOfDay = 700, daysOfWeekMask = 0)
        assertNull(zeroDays.normalized())

        val valid = AppScheduleWindow(startMinuteOfDay = -5, endMinuteOfDay = 2000, daysOfWeekMask = 0xFF)
        val normalized = valid.normalized()
        assertEquals(0, normalized?.startMinuteOfDay)
        assertEquals(AppScheduleWindow.MAX_MINUTE_OF_DAY, normalized?.endMinuteOfDay)
        assertEquals(AppScheduleWindow.ALL_DAYS_MASK, normalized?.daysOfWeekMask)
    }

    @Test
    fun `config toMap and fromMap roundtrip preserves cross-midnight and multi-window rules`() {
        val ytWindows = listOf(
            AppScheduleWindow(20 * 60, 5 * 60, AppScheduleWindow.ALL_DAYS_MASK, isEnabled = true),
            AppScheduleWindow(12 * 60, 14 * 60, daysOfWeekMask = 0b0011111, isEnabled = false)
        )
        val cfg = AppScheduleConfig(
            isEnabled = true,
            appSchedules = mapOf("com.google.android.youtube" to ytWindows)
        )

        val roundtrip = AppScheduleConfig.fromMap(cfg.toMap())
        assertEquals(cfg.normalized(), roundtrip)
    }

    @Test
    fun `config toJson and fromJson roundtrip preserves guardianLockedSchedules`() {
        val window = AppScheduleWindow(22 * 60, 6 * 60)
        val cfg = AppScheduleConfig(
            isEnabled = true,
            appSchedules = mapOf("com.example.app" to listOf(window)),
            guardianLockedSchedules = mapOf("com.example.app" to listOf(window))
        )

        val roundtrip = AppScheduleConfig.fromJson(cfg.toJson())
        assertEquals(cfg.normalized(), roundtrip)
    }

    @Test
    fun `DevicePolicyBundle without appScheduleConfig key defaults to empty enabled config`() {
        val legacyJson = JSONObject().apply {
            put("version", 3L)
            put("isCurfewEnabled", true)
        }
        val bundle = DevicePolicyBundle.fromJsonOrNull(legacyJson.toString())
        assertTrue(bundle != null)
        assertEquals(AppScheduleConfig(), bundle?.appScheduleConfig)
        assertTrue(bundle?.appScheduleConfig?.isEnabled == true)
        assertTrue(bundle?.appScheduleConfig?.appSchedules?.isEmpty() == true)
    }
}
