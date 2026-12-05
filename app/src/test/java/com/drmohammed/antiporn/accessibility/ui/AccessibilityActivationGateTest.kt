package com.drmohammed.antiporn.accessibility.ui

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AccessibilityActivationGateTest {

    private val dummyContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
    }

    private data class TelemetryEvent(
        val action: String,
        val isSuccess: Boolean,
        val details: String?
    )

    private val recordedEvents = mutableListOf<TelemetryEvent>()
    private var cancelStaleCount = 0

    @Before
    fun setUp() {
        AccessibilityActivationGate.resetForTesting()
        recordedEvents.clear()
        cancelStaleCount = 0
    }

    @After
    fun tearDown() {
        AccessibilityActivationGate.resetForTesting()
    }

    private fun installDeps(
        isCloaked: ((Context) -> Boolean)? = { false },
        isEffectivelyProtected: ((Context) -> Boolean)? = { false },
        resolvePolicy: ((Context) -> DevicePolicyBundle?)? = null,
        isAccessibilityRequired: ((DevicePolicyBundle) -> Boolean)? = null,
        reconcile: ((Context, DevicePolicyBundle) -> AccessibilityReconcileResult)? = null,
        canWriteSecureSettings: ((Context) -> Boolean)? = null,
        clearStandbyState: ((Context) -> Unit)? = null,
        enableSilently: ((Context) -> Boolean)? = null,
        elapsedRealtimeMs: (() -> Long)? = { 10_000L }
    ) {
        AccessibilityActivationGate.deps = AccessibilityActivationGateDeps(
            isCloaked = isCloaked,
            isEffectivelyProtected = isEffectivelyProtected,
            resolvePolicy = resolvePolicy,
            isAccessibilityRequired = isAccessibilityRequired,
            reconcile = reconcile,
            canWriteSecureSettings = canWriteSecureSettings,
            clearStandbyState = clearStandbyState,
            enableSilently = enableSilently,
            cancelStaleNotifications = { cancelStaleCount++ },
            recordTelemetry = { _, action, ok, details ->
                recordedEvents.add(TelemetryEvent(action, ok, details))
            },
            elapsedRealtimeMs = elapsedRealtimeMs
        )
    }

    @Test
    fun returnsCloaked_whenBankingCloakIsActive() {
        var reconcileCalled = false
        installDeps(
            isCloaked = { true },
            isEffectivelyProtected = { false },
            reconcile = { _, _ ->
                reconcileCalled = true
                AccessibilityReconcileResult.AlreadyActive
            }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            policy = DevicePolicyBundle(),
            source = "test_cloaked"
        )

        assertEquals(AccessibilityActivationOutcome.CLOAKED, outcome)
        assertFalse(reconcileCalled)
        assertEquals(0, cancelStaleCount)
        assertTrue(recordedEvents.isEmpty())
    }

    @Test
    fun returnsAlreadyProtected_andCancelsStaleNotifications_whenEffectivelyProtected() {
        var reconcileCalled = false
        var enableSilentlyCalled = false
        installDeps(
            isCloaked = { false },
            isEffectivelyProtected = { true },
            reconcile = { _, _ ->
                reconcileCalled = true
                AccessibilityReconcileResult.EnabledSilently
            },
            enableSilently = {
                enableSilentlyCalled = true
                true
            }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            policy = DevicePolicyBundle(),
            source = "test_protected"
        )

        assertEquals(AccessibilityActivationOutcome.ALREADY_PROTECTED, outcome)
        assertFalse(reconcileCalled)
        assertFalse(enableSilentlyCalled)
        assertEquals(1, cancelStaleCount)
        assertTrue(recordedEvents.isEmpty())
    }

    @Test
    fun policyPath_returnsNotRequired_whenResolvePolicyReturnsNull() {
        var reconcileCalled = false
        installDeps(
            resolvePolicy = { null },
            reconcile = { _, _ ->
                reconcileCalled = true
                AccessibilityReconcileResult.EnabledSilently
            }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            policy = null,
            allowDirectEnableWhenPolicyNotRequired = false,
            source = "test_null_policy"
        )

        assertEquals(AccessibilityActivationOutcome.NOT_REQUIRED, outcome)
        assertFalse(reconcileCalled)
        assertEquals(0, cancelStaleCount)
    }

    @Test
    fun policyPath_returnsNotRequired_whenPolicyDoesNotRequireAccessibility() {
        var reconcileCalled = false
        installDeps(
            isAccessibilityRequired = { false },
            reconcile = { _, _ ->
                reconcileCalled = true
                AccessibilityReconcileResult.EnabledSilently
            }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            policy = DevicePolicyBundle(),
            allowDirectEnableWhenPolicyNotRequired = false,
            source = "test_not_required"
        )

        assertEquals(AccessibilityActivationOutcome.NOT_REQUIRED, outcome)
        assertFalse(reconcileCalled)
        assertEquals(0, cancelStaleCount)
    }

    @Test
    fun policyPath_mapsReconcileAlreadyActive_NotRequired_Disabled_andCloaked() {
        installDeps(
            isAccessibilityRequired = { true },
            reconcile = { _, _ -> AccessibilityReconcileResult.AlreadyActive }
        )
        assertEquals(
            AccessibilityActivationOutcome.ALREADY_PROTECTED,
            AccessibilityActivationGate.ensureActivatedOrRequireManual(dummyContext, DevicePolicyBundle())
        )
        assertEquals(1, cancelStaleCount)

        installDeps(
            isAccessibilityRequired = { true },
            reconcile = { _, _ -> AccessibilityReconcileResult.NotRequiredAlreadyOff }
        )
        assertEquals(
            AccessibilityActivationOutcome.NOT_REQUIRED,
            AccessibilityActivationGate.ensureActivatedOrRequireManual(dummyContext, DevicePolicyBundle())
        )

        installDeps(
            isAccessibilityRequired = { true },
            reconcile = { _, _ -> AccessibilityReconcileResult.DisabledCleanly }
        )
        assertEquals(
            AccessibilityActivationOutcome.NOT_REQUIRED,
            AccessibilityActivationGate.ensureActivatedOrRequireManual(dummyContext, DevicePolicyBundle())
        )

        installDeps(
            isAccessibilityRequired = { true },
            reconcile = { _, _ -> AccessibilityReconcileResult.SkippedCloaked }
        )
        assertEquals(
            AccessibilityActivationOutcome.CLOAKED,
            AccessibilityActivationGate.ensureActivatedOrRequireManual(dummyContext, DevicePolicyBundle())
        )
    }

    @Test
    fun policyPath_returnsEnabledSilently_whenReconcileEnablesSilently() {
        installDeps(
            isAccessibilityRequired = { true },
            reconcile = { _, _ -> AccessibilityReconcileResult.EnabledSilently }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            policy = DevicePolicyBundle(),
            allowDirectEnableWhenPolicyNotRequired = false,
            source = "home_banner_check"
        )

        assertEquals(AccessibilityActivationOutcome.ENABLED_SILENTLY, outcome)
        assertEquals(1, cancelStaleCount)
        assertEquals(1, recordedEvents.size)
        assertEquals("UI_SILENT_A11Y_ACTIVATION", recordedEvents[0].action)
        assertTrue(recordedEvents[0].isSuccess)
    }

    @Test
    fun policyPath_returnsRequiresManualActivation_onlyWhenReconcileNeedsManual() {
        installDeps(
            isAccessibilityRequired = { true },
            canWriteSecureSettings = { false },
            reconcile = { _, _ ->
                AccessibilityReconcileResult.NeedsManualActivation(
                    setOf(AccessibilityRequirementReason.PAGE_SHIELD)
                )
            }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            policy = DevicePolicyBundle(),
            allowDirectEnableWhenPolicyNotRequired = false,
            source = "home_banner_check"
        )

        assertEquals(AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION, outcome)
        assertEquals(0, cancelStaleCount)
        assertEquals(1, recordedEvents.size)
        assertEquals("UI_MANUAL_A11Y_FALLBACK", recordedEvents[0].action)
        assertFalse(recordedEvents[0].isSuccess)
    }

    @Test
    fun directPath_clearsStandby_setsGraceWindow_andEnablesSilently_whenCanWriteSecureSettings() {
        var nowMs = 10_000L
        var standbyCleared = false
        var enabledSilently = false
        installDeps(
            canWriteSecureSettings = { true },
            clearStandbyState = { standbyCleared = true },
            enableSilently = {
                enabledSilently = true
                true
            },
            elapsedRealtimeMs = { nowMs }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            allowDirectEnableWhenPolicyNotRequired = true,
            source = "onboarding_sheet"
        )

        assertEquals(AccessibilityActivationOutcome.ENABLED_SILENTLY, outcome)
        assertTrue(standbyCleared)
        assertTrue(enabledSilently)
        assertEquals(1, cancelStaleCount)
        assertTrue(AccessibilityActivationGate.isWithinDirectEnableGraceWindow())
        nowMs += 60_000L
        assertFalse(AccessibilityActivationGate.isWithinDirectEnableGraceWindow())
        assertEquals(1, recordedEvents.size)
        assertEquals("UI_SILENT_A11Y_ACTIVATION", recordedEvents[0].action)
        assertTrue(recordedEvents[0].isSuccess)
    }

    @Test
    fun directPath_returnsRequiresManual_whenCanWriteSecureSettingsIsFalse() {
        var standbyCleared = false
        var enabledSilently = false
        installDeps(
            canWriteSecureSettings = { false },
            clearStandbyState = { standbyCleared = true },
            enableSilently = {
                enabledSilently = true
                true
            }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            allowDirectEnableWhenPolicyNotRequired = true,
            source = "onboarding_sheet"
        )

        assertEquals(AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION, outcome)
        assertFalse(standbyCleared)
        assertFalse(enabledSilently)
        assertFalse(AccessibilityActivationGate.isWithinDirectEnableGraceWindow())
        assertEquals(0, cancelStaleCount)
        assertEquals(1, recordedEvents.size)
        assertEquals("UI_MANUAL_A11Y_FALLBACK", recordedEvents[0].action)
        assertFalse(recordedEvents[0].isSuccess)
    }

    @Test
    fun directPath_resetsGraceWindow_andReturnsRequiresManual_whenDirectSilentEnableFails() {
        var standbyCleared = false
        installDeps(
            canWriteSecureSettings = { true },
            clearStandbyState = { standbyCleared = true },
            enableSilently = { false }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            allowDirectEnableWhenPolicyNotRequired = true,
            source = "page_shield_engine_card"
        )

        assertEquals(AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION, outcome)
        assertTrue(standbyCleared)
        assertFalse(AccessibilityActivationGate.isWithinDirectEnableGraceWindow())
        assertEquals(0, cancelStaleCount)
        assertEquals(1, recordedEvents.size)
        assertEquals("UI_MANUAL_A11Y_FALLBACK", recordedEvents[0].action)
        assertFalse(recordedEvents[0].isSuccess)
    }

    @Test
    fun unexpectedException_failsSafeToRequiresManualActivation_andClearsGraceWindow() {
        installDeps(
            canWriteSecureSettings = { true },
            clearStandbyState = {},
            enableSilently = { throw SecurityException("simulated framework failure") }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            allowDirectEnableWhenPolicyNotRequired = true,
            source = "test_exception"
        )

        assertEquals(AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION, outcome)
        assertFalse(AccessibilityActivationGate.isWithinDirectEnableGraceWindow())
    }

    @Test
    fun passiveCheck_suppressesManualFallbackTelemetry_whenRecordFallbackTelemetryIsFalse() {
        installDeps(
            isAccessibilityRequired = { true },
            reconcile = { _, _ -> AccessibilityReconcileResult.NeedsManualActivation(setOf(AccessibilityRequirementReason.PAGE_SHIELD)) },
            canWriteSecureSettings = { false }
        )

        val outcome = AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = dummyContext,
            policy = DevicePolicyBundle.defaultPolicy(),
            allowDirectEnableWhenPolicyNotRequired = false,
            source = "home_banner_check",
            recordFallbackTelemetry = false
        )

        assertEquals(AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION, outcome)
        assertEquals(0, recordedEvents.size)
    }
}
