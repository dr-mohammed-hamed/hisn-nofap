package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.ContextWrapper
import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositeSelfControlAccessGateTest {

    @Test
    fun canAccessReturnsFalseWhenAnyLockEnabledAndTrueWhenAllDisabled() {
        val prefs = GateTestSharedPreferences()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { 1000L },
            defaultPhraseProvider = { "default phrase long enough for test" },
            trustedTimeProvider = { 1000L }
        )
        val store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 1000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 1000L }
        )
        val gate = CompositeSelfControlAccessGate(store)
        val context = ContextWrapper(null)

        assertTrue(gate.canAccess(context))
        store.setLockEnabled(SelfControlLockType.CHARGER, true)
        assertFalse(gate.canAccess(context))
        store.setLockEnabled(SelfControlLockType.CHARGER, false)
        assertTrue(gate.canAccess(context))
    }

    @Test
    fun verifiedAccessWindowAllowsAccessWhileLockEnabledUntilRevokedOrExpired() {
        var nowElapsed = 10_000L
        val prefs = GateTestSharedPreferences()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { nowElapsed },
            defaultPhraseProvider = { "default phrase long enough for test" },
            trustedTimeProvider = { 1000L }
        )
        val store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 1000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { nowElapsed }
        )
        val gate = CompositeSelfControlAccessGate(store)
        val context = ContextWrapper(null)

        store.setLockEnabled(SelfControlLockType.CHARGER, true)
        assertFalse(gate.canAccess(context))

        store.grantVerifiedAccessWindow(durationMs = 60_000L)
        assertTrue(gate.canAccess(context))

        nowElapsed += 60_001L
        assertFalse(gate.canAccess(context))

        store.grantVerifiedAccessWindow(durationMs = 60_000L)
        assertTrue(gate.canAccess(context))
        store.revokeVerifiedAccessWindow()
        assertFalse(gate.canAccess(context))
    }

    @Test
    fun canAccessSectionAllowsGrantedSectionAndDeniesUnrelatedSections() {
        val prefs = GateTestSharedPreferences()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { 10_000L },
            defaultPhraseProvider = { "default phrase long enough for test" },
            trustedTimeProvider = { 1000L }
        )
        val store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 1000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 10_000L }
        )
        val gate = CompositeSelfControlAccessGate(store)
        val context = ContextWrapper(null)

        store.setLockEnabled(SelfControlLockType.CHARGER, true)
        assertFalse(gate.canAccessSection(context, com.drmohammed.antiporn.ui.control.gate.SelfControlSection.FORTRESSES))

        store.grantVerifiedAccessWindow(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.PAGE_SHIELD)
        assertTrue(gate.canAccessSection(context, com.drmohammed.antiporn.ui.control.gate.SelfControlSection.PAGE_SHIELD))
        assertTrue(gate.canAccessSection(context, com.drmohammed.antiporn.ui.control.gate.SelfControlSection.HIDDEN_BROWSER_SHIELD))
        assertFalse(gate.canAccessSection(context, com.drmohammed.antiporn.ui.control.gate.SelfControlSection.CURFEW))
        assertFalse(gate.canAccessSection(context, com.drmohammed.antiporn.ui.control.gate.SelfControlSection.APP_MANAGER))
    }
}
