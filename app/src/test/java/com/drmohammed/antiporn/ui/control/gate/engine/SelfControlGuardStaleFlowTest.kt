package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.locks.MotivationalParagraphDialog
import com.drmohammed.antiporn.ui.control.gate.locks.NfcTagScanBottomSheet
import com.drmohammed.antiporn.ui.control.gate.locks.SecretCodeUnlockDialog
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.QrScannerBottomSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.TimeZone

class SelfControlGuardStaleFlowTest {

    private lateinit var store: SelfControlLockStore
    private lateinit var guard: SelfControlGuard

    @Before
    fun setUp() {
        val prefs = GateTestSharedPreferences()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { 10_000L },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { 1_000_000_000L }
        )
        store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 1_000_000_000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 10_000L }
        )
        val evaluator = CompositeLockEvaluator(
            lockStore = store,
            chargerProvider = object : ChargerStatusProvider {
                override fun isCharging(): Boolean = false
            },
            trustedTimeProvider = { 1_000_000_000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 10_000L },
            timeZoneProvider = { TimeZone.getTimeZone("UTC") }
        )
        guard = SelfControlGuard(store, evaluator)
    }

    @Test
    fun dialogTagForMatchesEveryInteractiveLockAndChooseMode() {
        val chooseFlow = SelfControlGuard.PendingFlow(
            requestKey = "qr_nav_web",
            section = SelfControlSection.WEB_FILTER,
            locks = listOf(SelfControlLockType.QR_CODE, SelfControlLockType.RANDOM_SECRET_CODE),
            index = -1
        )
        assertEquals("${GateChooseLockDialogFragment.TAG}_qr_nav_web", guard.dialogTagFor(chooseFlow))

        val qrFlow = chooseFlow.copy(locks = listOf(SelfControlLockType.QR_CODE), index = 0)
        assertEquals("${QrScannerBottomSheet.TAG}_qr_nav_web_0", guard.dialogTagFor(qrFlow))

        val paraFlow = chooseFlow.copy(locks = listOf(SelfControlLockType.MOTIVATIONAL_PARAGRAPH), index = 0)
        assertEquals("${MotivationalParagraphDialog.TAG}_qr_nav_web_0", guard.dialogTagFor(paraFlow))

        val secretFlow = chooseFlow.copy(locks = listOf(SelfControlLockType.RANDOM_SECRET_CODE), index = 1)
        assertNull(guard.dialogTagFor(secretFlow))

        val secondStepSecret = chooseFlow.copy(
            locks = listOf(SelfControlLockType.QR_CODE, SelfControlLockType.RANDOM_SECRET_CODE),
            index = 1
        )
        assertEquals("${SecretCodeUnlockDialog.TAG}_qr_nav_web_1", guard.dialogTagFor(secondStepSecret))

        val nfcFlow = chooseFlow.copy(locks = listOf(SelfControlLockType.NFC_TAG), index = 0)
        assertEquals("${NfcTagScanBottomSheet.TAG}_qr_nav_web_0", guard.dialogTagFor(nfcFlow))

        val guardianFlow = chooseFlow.copy(locks = emptyList(), index = -3)
        assertEquals("${GuardianApprovalUnlockDialogFragment.TAG}_qr_nav_web", guard.dialogTagFor(guardianFlow))
    }

    @Test
    fun pruneStaleFlowReturnsFalseWhenNoFlowExists() {
        assertFalse(guard.pruneStaleFlowIfDetached("qr_nav_web") { false })
    }

    @Test
    fun pruneStaleFlowRemovesOrphanedFlowWithoutGrantingAccess() {
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)
        val flow = SelfControlGuard.PendingFlow(
            requestKey = "qr_nav_web",
            section = SelfControlSection.WEB_FILTER,
            locks = listOf(SelfControlLockType.QR_CODE),
            index = 0
        )
        val field = SelfControlGuard::class.java.getDeclaredField("pendingFlows")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val map = field.get(guard) as MutableMap<String, SelfControlGuard.PendingFlow>
        map["qr_nav_web"] = flow

        assertFalse(guard.pruneStaleFlowIfDetached("qr_nav_web") { tag ->
            tag == "${QrScannerBottomSheet.TAG}_qr_nav_web_0"
        })
        assertTrue(map.containsKey("qr_nav_web"))

        assertTrue(guard.pruneStaleFlowIfDetached("qr_nav_web") { false })
        assertFalse(map.containsKey("qr_nav_web"))
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))
    }
}
