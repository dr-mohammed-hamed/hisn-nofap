package com.drmohammed.antiporn.notification.router

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGateDeps
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationActionRouterTest {

    @Test
    fun `parseApprovalsHubPayload parses lock unlock payload with ward and targetId`() {
        val target = NotificationActionRouter.parseApprovalsHubPayload("lock|ward-42|setting:incognito")
        assertEquals("ward-42", target.wardId)
        assertEquals("setting:incognito", target.targetLockId)
        assertNull(target.targetPackage)
    }

    @Test
    fun `parseApprovalsHubPayload preserves pipes inside lock targetId`() {
        val target = NotificationActionRouter.parseApprovalsHubPayload("lock|ward-42|app:limit|daily")
        assertEquals("ward-42", target.wardId)
        assertEquals("app:limit|daily", target.targetLockId)
        assertNull(target.targetPackage)
    }

    @Test
    fun `parseApprovalsHubPayload preserves legacy ward and package payload`() {
        val target = NotificationActionRouter.parseApprovalsHubPayload("ward-42|com.example.app")
        assertEquals("ward-42", target.wardId)
        assertEquals("com.example.app", target.targetPackage)
        assertNull(target.targetLockId)
    }

    @Test
    fun `parseApprovalsHubPayload handles ward-only and blank payloads`() {
        val wardOnly = NotificationActionRouter.parseApprovalsHubPayload("ward-42")
        assertEquals("ward-42", wardOnly.wardId)
        assertNull(wardOnly.targetPackage)
        assertNull(wardOnly.targetLockId)

        val empty = NotificationActionRouter.parseApprovalsHubPayload("   ")
        assertNull(empty.wardId)
        assertNull(empty.targetPackage)
        assertNull(empty.targetLockId)

        val nullPayload = NotificationActionRouter.parseApprovalsHubPayload(null)
        assertNull(nullPayload.wardId)
        assertNull(nullPayload.targetPackage)
        assertNull(nullPayload.targetLockId)
    }

    @Test
    fun `resolveAccessibilityNotificationAction delegates to AccessibilityActivationGate`() {
        val dummyContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
        try {
            AccessibilityActivationGate.deps = AccessibilityActivationGateDeps(
                isCloaked = { false },
                isEffectivelyProtected = { false },
                resolvePolicy = { DevicePolicyBundle.defaultPolicy() },
                isAccessibilityRequired = { true },
                reconcile = { _, _ -> AccessibilityReconcileResult.EnabledSilently },
                cancelStaleNotifications = { }
            )
            assertEquals(
                AccessibilityActivationOutcome.ENABLED_SILENTLY,
                NotificationActionRouter.resolveAccessibilityNotificationAction(dummyContext)
            )

            AccessibilityActivationGate.deps = AccessibilityActivationGateDeps(
                isCloaked = { false },
                isEffectivelyProtected = { false },
                resolvePolicy = { DevicePolicyBundle.defaultPolicy() },
                isAccessibilityRequired = { true },
                reconcile = { _, _ ->
                    AccessibilityReconcileResult.NeedsManualActivation(
                        setOf(AccessibilityRequirementReason.PAGE_SHIELD)
                    )
                },
                canWriteSecureSettings = { false },
                cancelStaleNotifications = { },
                recordTelemetry = { _, _, _, _ -> }
            )
            assertEquals(
                AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION,
                NotificationActionRouter.resolveAccessibilityNotificationAction(dummyContext)
            )
        } finally {
            AccessibilityActivationGate.resetForTesting()
        }
    }

    @Test
    fun `shouldLaunchOnboarding requires both eligibility and non-blank token`() {
        assertEquals(true, NotificationActionRouter.shouldLaunchOnboarding(true, "tok-123"))
        assertEquals(false, NotificationActionRouter.shouldLaunchOnboarding(true, null))
        assertEquals(false, NotificationActionRouter.shouldLaunchOnboarding(true, "   "))
        assertEquals(false, NotificationActionRouter.shouldLaunchOnboarding(false, "tok-123"))
    }

    @Test
    fun `open accessibility action deduplicates concurrent taps and releases in finally`() {
        val dummyContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
        var resolverCalls = 0
        var fallbackCalls = 0
        val dispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        try {
            NotificationActionRouter.openA11yActionInFlight.set(false)
            NotificationActionRouter.openA11yDispatcherOverride = dispatcher
            NotificationActionRouter.openA11yMainDispatcherOverride = dispatcher
            NotificationActionRouter.openA11ySettingsFallbackOverride = { fallbackCalls++ }

            // 1. Hold first tap in flight, assert second rapid tap is dropped.
            NotificationActionRouter.resolveA11yActionOverride = {
                resolverCalls++
                AccessibilityActivationOutcome.ALREADY_PROTECTED
            }
            NotificationActionRouter.openA11yDispatcherOverride = kotlinx.coroutines.Dispatchers.Default
            val gate = java.util.concurrent.CountDownLatch(1)
            val entered = java.util.concurrent.CountDownLatch(1)
            NotificationActionRouter.resolveA11yActionOverride = {
                resolverCalls++
                entered.countDown()
                gate.await(2, java.util.concurrent.TimeUnit.SECONDS)
                AccessibilityActivationOutcome.ALREADY_PROTECTED
            }
            NotificationActionRouter.route(
                dummyContext,
                com.drmohammed.antiporn.notification.model.NotificationActionType.OPEN_ACCESSIBILITY_SETTINGS,
                null
            )
            org.junit.Assert.assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            // Second tap while first is in flight must be ignored.
            NotificationActionRouter.route(
                dummyContext,
                com.drmohammed.antiporn.notification.model.NotificationActionType.OPEN_ACCESSIBILITY_SETTINGS,
                null
            )
            assertEquals(1, resolverCalls)
            gate.countDown()
            // Wait briefly for finally block to release flag.
            val deadline = System.currentTimeMillis() + 2_000L
            while (NotificationActionRouter.openA11yActionInFlight.get() && System.currentTimeMillis() < deadline) {
                Thread.yield()
            }
            org.junit.Assert.assertFalse(NotificationActionRouter.openA11yActionInFlight.get())

            // 2. Throw inside resolver -> finally still releases flag and fallback runs.
            NotificationActionRouter.openA11yDispatcherOverride = dispatcher
            NotificationActionRouter.resolveA11yActionOverride = {
                resolverCalls++
                throw IllegalStateException("boom")
            }
            NotificationActionRouter.route(
                dummyContext,
                com.drmohammed.antiporn.notification.model.NotificationActionType.OPEN_ACCESSIBILITY_SETTINGS,
                null
            )
            assertEquals(2, resolverCalls)
            assertEquals(1, fallbackCalls)
            org.junit.Assert.assertFalse(NotificationActionRouter.openA11yActionInFlight.get())
            // Next tap after exception succeeds.
            NotificationActionRouter.resolveA11yActionOverride = {
                resolverCalls++
                AccessibilityActivationOutcome.ALREADY_PROTECTED
            }
            NotificationActionRouter.route(
                dummyContext,
                com.drmohammed.antiporn.notification.model.NotificationActionType.OPEN_ACCESSIBILITY_SETTINGS,
                null
            )
            assertEquals(3, resolverCalls)
            org.junit.Assert.assertFalse(NotificationActionRouter.openA11yActionInFlight.get())
        } finally {
            NotificationActionRouter.openA11yActionInFlight.set(false)
            NotificationActionRouter.resolveA11yActionOverride = null
            NotificationActionRouter.openA11yDispatcherOverride = null
            NotificationActionRouter.openA11yMainDispatcherOverride = null
            NotificationActionRouter.openA11ySettingsFallbackOverride = null
        }
    }
}
