package com.drmohammed.antiporn.curfew

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SilentVpnBindingControllerTest {

    @Before
    fun setUp() {
        SilentVpnBindingController.resetForTesting()
        SilentVpnBindingController.intentFactory = { Intent() }
    }

    private class FakeBindContext(
        private val bindResult: Boolean,
        private val throwOnUnbind: Boolean = false,
        private val throwOnBind: RuntimeException? = null
    ) : ContextWrapper(null) {
        var bindCalls = 0
        var unbindCalls = 0
        var getSystemServiceCalls = 0
        var lastConnection: ServiceConnection? = null

        override fun getApplicationContext(): Context = this

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindCalls++
            lastConnection = conn
            throwOnBind?.let { throw it }
            return bindResult
        }

        override fun unbindService(conn: ServiceConnection) {
            unbindCalls++
            if (throwOnUnbind) {
                throw IllegalArgumentException("Service not registered")
            }
        }

        override fun getSystemService(name: String): Any? {
            getSystemServiceCalls++
            return null
        }
    }

    @After
    fun tearDown() {
        SilentVpnBindingController.resetForTesting()
    }

    @Test
    fun unbind_calledMultipleTimesOrWhenServiceNotRegistered_doesNotCrash() {
        val ctx = FakeBindContext(bindResult = true, throwOnUnbind = true)

        // Unbind when not bound -> no-op
        SilentVpnBindingController.unbind(ctx)
        assertEquals(0, ctx.unbindCalls)

        // Bind succeeds, then unbind throws IllegalArgumentException -> swallowed safely
        assertTrue(SilentVpnBindingController.bindIfNeeded(ctx))
        assertEquals(1, ctx.bindCalls)

        SilentVpnBindingController.unbind(ctx)
        assertEquals(1, ctx.unbindCalls)

        // Second unbind -> no-op, no crash
        SilentVpnBindingController.unbind(ctx)
        assertEquals(1, ctx.unbindCalls)
    }

    @Test
    fun demoteFromForegroundSilently_doesNotDemoteWhenBindFails() {
        val failBindContext = FakeBindContext(bindResult = false)
        val service = CurfewBlackholeVpnService()

        // If demoteFromForegroundSilently attempted to demote, it would call getSystemService(NOTIFICATION_SERVICE)
        // or stopForeground(...) (which throws RuntimeException("Stub!") in JVM unit tests).
        service.demoteFromForegroundSilently(failBindContext)

        assertEquals(1, failBindContext.bindCalls)
        assertEquals(0, failBindContext.getSystemServiceCalls)
        assertFalse(SilentVpnBindingController.isBound)
    }

    @Test
    fun bindIfNeeded_isIdempotentAndResetsOnSecurityException() {
        val throwingCtx = FakeBindContext(bindResult = false, throwOnBind = SecurityException("Denied"))
        assertFalse(SilentVpnBindingController.bindIfNeeded(throwingCtx))
        assertFalse(SilentVpnBindingController.isBound)
        assertEquals(1, throwingCtx.bindCalls)

        val okCtx = FakeBindContext(bindResult = true)
        assertTrue(SilentVpnBindingController.bindIfNeeded(okCtx))
        assertTrue(SilentVpnBindingController.bindIfNeeded(okCtx))
        assertEquals(1, okCtx.bindCalls)
    }

    @Test
    fun serviceConnection_callbacksHandleRaceDisconnectDiedAndNullBinding() {
        val ctx = FakeBindContext(bindResult = true)

        // 1. Race: unbind before onServiceConnected arrives -> late callback must not mark isBound
        assertTrue(SilentVpnBindingController.bindIfNeeded(ctx))
        val conn = ctx.lastConnection!!
        SilentVpnBindingController.unbind(ctx)
        conn.onServiceConnected(null, null)
        assertFalse(SilentVpnBindingController.isBound)

        // 2. Normal connect -> disconnect -> bindingDied allows re-bind
        assertTrue(SilentVpnBindingController.bindIfNeeded(ctx))
        conn.onServiceConnected(null, null)
        assertTrue(SilentVpnBindingController.isBound)

        conn.onServiceDisconnected(null)
        assertFalse(SilentVpnBindingController.isBound)

        conn.onBindingDied(null)
        assertFalse(SilentVpnBindingController.isBound)
        assertTrue(SilentVpnBindingController.bindIfNeeded(ctx))
        assertEquals(3, ctx.bindCalls)

        // 3. onNullBinding resets state and allows re-bind
        conn.onNullBinding(null)
        assertFalse(SilentVpnBindingController.isBound)
        assertTrue(SilentVpnBindingController.bindIfNeeded(ctx))
        assertEquals(4, ctx.bindCalls)
    }

    @Test
    fun canRunDnsVpnSilently_returnsFalseWhenKeepAliveEnabled() {
        val ctx = FakeBindContext(bindResult = true)
        assertFalse(
            CurfewVpnStateCoordinator.canRunDnsVpnSilently(
                context = ctx,
                sdkInt = android.os.Build.VERSION_CODES.O,
                isDeviceOwnerProvider = { true },
                isAdminBoundProvider = { true },
                isKeepAliveEnabledProvider = { true }
            )
        )
    }

    @Test
    fun canRunDnsVpnSilently_returnsFalseWhenProcessResilienceGuardRequiresForcedFgs() {
        val ctx = FakeBindContext(bindResult = true)
        assertFalse(
            CurfewVpnStateCoordinator.canRunDnsVpnSilently(
                context = ctx,
                sdkInt = android.os.Build.VERSION_CODES.O,
                isDeviceOwnerProvider = { true },
                isAdminBoundProvider = { true },
                isKeepAliveEnabledProvider = { false },
                requiresForcedFgsProvider = { true }
            )
        )
    }

    @Test
    fun unbind_afterOnServiceConnected_clearsBoundStateAndCallsUnbindService() {
        val ctx = FakeBindContext(bindResult = true)
        assertTrue(SilentVpnBindingController.bindIfNeeded(ctx))
        val conn = ctx.lastConnection ?: throw AssertionError("Expected ServiceConnection")
        conn.onServiceConnected(null, null)
        assertTrue(SilentVpnBindingController.isBound)

        SilentVpnBindingController.unbind(ctx)

        assertFalse(SilentVpnBindingController.isBound)
        assertEquals(1, ctx.unbindCalls)
    }
}
