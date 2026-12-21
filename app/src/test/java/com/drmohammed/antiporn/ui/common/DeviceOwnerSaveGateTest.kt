package com.drmohammed.antiporn.ui.common

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerSaveGateTest {

    @After
    fun tearDown() {
        DeviceOwnerSaveGate.isDeviceOwnerOverride = null
    }

    @Test
    fun isDeviceOwner_usesOverrideWhenProvided() {
        val ctx: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }

        DeviceOwnerSaveGate.isDeviceOwnerOverride = { true }
        assertTrue(DeviceOwnerSaveGate.isDeviceOwner(ctx))

        DeviceOwnerSaveGate.isDeviceOwnerOverride = { false }
        assertFalse(DeviceOwnerSaveGate.isDeviceOwner(ctx))
    }
}
