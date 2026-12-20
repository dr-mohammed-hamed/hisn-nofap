package com.drmohammed.antiporn.accessibility.control

import android.os.Build
import com.drmohammed.antiporn.provisioning.engine.FakeProvisioningContext
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SilentActivationEligibilityTest {

    private lateinit var context: FakeProvisioningContext

    @Before
    fun setUp() {
        context = FakeProvisioningContext()
        SilentActivationEligibility.resetForTesting()
    }

    @After
    fun tearDown() {
        SilentActivationEligibility.resetForTesting()
    }

    @Test
    fun isEligible_returnsTrue_whenApi30PlusDeviceOwnerWithoutWssAndNoTeardown() {
        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.R },
            isDeviceOwner = { true },
            canWriteSecureSettings = { false },
            isTeardownInProgress = { false }
        )

        assertTrue(SilentActivationEligibility.isEligible(context))
    }

    @Test
    fun isEligible_returnsFalse_whenSdkBelowApi30() {
        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.Q },
            isDeviceOwner = { true },
            canWriteSecureSettings = { false },
            isTeardownInProgress = { false }
        )

        assertFalse(SilentActivationEligibility.isEligible(context))
    }

    @Test
    fun isEligible_returnsFalse_whenNotDeviceOwner() {
        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.TIRAMISU },
            isDeviceOwner = { false },
            canWriteSecureSettings = { false },
            isTeardownInProgress = { false }
        )

        assertFalse(SilentActivationEligibility.isEligible(context))
    }

    @Test
    fun isEligible_returnsFalse_whenWriteSecureSettingsAlreadyGranted() {
        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.TIRAMISU },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            isTeardownInProgress = { false }
        )

        assertFalse(SilentActivationEligibility.isEligible(context))
    }

    @Test
    fun isEligible_returnsFalse_whenTeardownInProgress() {
        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.TIRAMISU },
            isDeviceOwner = { true },
            canWriteSecureSettings = { false },
            isTeardownInProgress = { true }
        )

        assertFalse(SilentActivationEligibility.isEligible(context))
    }

    @Test
    fun isEligible_failsClosedWhenChecksThrow() {
        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.TIRAMISU },
            isDeviceOwner = { true },
            canWriteSecureSettings = { throw SecurityException("check failed") },
            isTeardownInProgress = { false }
        )
        assertFalse(SilentActivationEligibility.isEligible(context))

        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.TIRAMISU },
            isDeviceOwner = { throw IllegalStateException("dpm failed") },
            canWriteSecureSettings = { false },
            isTeardownInProgress = { false }
        )
        assertFalse(SilentActivationEligibility.isEligible(context))

        SilentActivationEligibility.deps = SilentActivationEligibilityDeps(
            sdkInt = { Build.VERSION_CODES.TIRAMISU },
            isDeviceOwner = { true },
            canWriteSecureSettings = { false },
            isTeardownInProgress = { throw RuntimeException("guard failed") }
        )
        assertFalse(SilentActivationEligibility.isEligible(context))
    }
}
