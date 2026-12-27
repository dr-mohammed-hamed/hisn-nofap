package com.drmohammed.antiporn.ui.control.gate.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldToConfirmControllerTest {

    @Test
    fun pressStartTickComplete_firesConfirmCallbackOnce() {
        var confirmCount = 0
        val controller = HoldToConfirmController(onConfirm = { confirmCount++ })

        assertTrue(controller.onPressStart())
        assertEquals(HoldToConfirmController.State.HOLDING, controller.state)

        controller.onTick(0.5f)
        assertEquals(0.5f, controller.progress, 0.001f)

        assertTrue(controller.onComplete())
        assertEquals(HoldToConfirmController.State.CONFIRMED, controller.state)
        assertEquals(1, confirmCount)

        // Calling onComplete again does not re-fire
        assertFalse(controller.onComplete())
        assertEquals(1, confirmCount)

        controller.resetAfterConfirm()
        assertEquals(HoldToConfirmController.State.IDLE, controller.state)
        assertEquals(0f, controller.progress, 0.001f)
    }

    @Test
    fun cancelBeforeComplete_doesNotFireConfirmCallback() {
        var confirmCount = 0
        val controller = HoldToConfirmController(onConfirm = { confirmCount++ })

        assertTrue(controller.onPressStart())
        controller.onTick(0.75f)
        assertTrue(controller.onCancelBeforeComplete())
        assertEquals(HoldToConfirmController.State.IDLE, controller.state)
        assertEquals(0f, controller.progress, 0.001f)
        assertFalse(controller.onComplete())
        assertEquals(0, confirmCount)
    }

    @Test
    fun setEnabledFalse_abortsActiveHold() {
        var confirmCount = 0
        val controller = HoldToConfirmController(onConfirm = { confirmCount++ })

        assertTrue(controller.onPressStart())
        controller.onTick(0.4f)
        controller.setEnabled(false)

        assertEquals(HoldToConfirmController.State.DISABLED, controller.state)
        assertEquals(0f, controller.progress, 0.001f)
        assertFalse(controller.onPressStart())
        assertFalse(controller.onComplete())
        assertEquals(0, confirmCount)
    }

    @Test
    fun repeatedPressStartWhileHolding_isIgnored() {
        val controller = HoldToConfirmController()
        assertTrue(controller.onPressStart())
        controller.onTick(0.6f)
        assertFalse(controller.onPressStart())
        assertEquals(0.6f, controller.progress, 0.001f)
    }
}
