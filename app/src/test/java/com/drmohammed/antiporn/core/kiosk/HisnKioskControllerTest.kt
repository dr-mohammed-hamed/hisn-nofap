package com.drmohammed.antiporn.core.kiosk

import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HisnKioskControllerTest {

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        prefs = context.getSharedPreferences(HisnKioskController.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        HisnKioskController.resetForTest()
        HisnKioskController.recordEventOverride = { _, _, _, _ -> }
    }

    @After
    fun tearDown() {
        HisnKioskController.resetForTest()
        prefs.edit().clear().commit()
    }

    @Test
    fun enterKiosk_whenGatewaySucceeds_persistsConfigAndUpdatesFlow() {
        var launched = false
        HisnKioskController.gatewayApplyOverride = { _, _ -> true }
        HisnKioskController.launchHostOverride = { _, _ ->
            launched = true
            true
        }

        val config = KioskConfig(
            ownerTag = KioskConfig.OWNER_FORTRESS,
            sessionId = "fortress_emergency",
            title = "Emergency",
            allowedPackages = setOf("com.whatsapp"),
            canEarlyExit = false,
            endElapsedMs = 5_000L,
            endWallMs = 100_000L
        )

        val entered = HisnKioskController.enterKiosk(context, config)
        assertTrue(entered)
        assertTrue(launched)
        assertEquals(config, HisnKioskController.activeConfigFlow.value)
        assertNotNull(prefs.getString(HisnKioskController.KEY_ACTIVE_KIOSK_CONFIG, null))
    }

    @Test
    fun enterKiosk_whenGatewayFails_doesNotPersistOrLaunch() {
        var launched = false
        HisnKioskController.gatewayApplyOverride = { _, _ -> false }
        HisnKioskController.launchHostOverride = { _, _ ->
            launched = true
            true
        }

        val config = KioskConfig(
            ownerTag = KioskConfig.OWNER_FORTRESS,
            sessionId = "fortress_1",
            title = "Focus"
        )

        val entered = HisnKioskController.enterKiosk(context, config)
        assertFalse(entered)
        assertFalse(launched)
        assertNull(HisnKioskController.activeConfigFlow.value)
        assertNull(prefs.getString(HisnKioskController.KEY_ACTIVE_KIOSK_CONFIG, null))
    }

    @Test
    fun enterKiosk_whenHostLaunchFails_recordsFailureAndReturnsFalse() {
        var recordedSuccess: Boolean? = null
        var recordedAction: String? = null
        HisnKioskController.gatewayApplyOverride = { _, _ -> true }
        HisnKioskController.launchHostOverride = { _, _ -> false }
        HisnKioskController.recordEventOverride = { _, action, isSuccess, _ ->
            recordedAction = action
            recordedSuccess = isSuccess
        }

        val entered = HisnKioskController.enterKiosk(
            context,
            KioskConfig(ownerTag = KioskConfig.OWNER_FORTRESS, sessionId = "f1", title = "Focus")
        )
        assertFalse(entered)
        assertEquals("KIOSK_ENTER_HOST_LAUNCH_FAILED", recordedAction)
        assertEquals(false, recordedSuccess)
    }

    @Test
    fun exitKiosk_withMismatchedOwnerTag_keepsActiveConfig() {
        var cleared = false
        HisnKioskController.gatewayApplyOverride = { _, _ -> true }
        HisnKioskController.gatewayClearOverride = {
            cleared = true
            true
        }
        HisnKioskController.launchHostOverride = { _, _ -> true }

        val config = KioskConfig(
            ownerTag = KioskConfig.OWNER_FORTRESS,
            sessionId = "fortress_1",
            title = "Focus"
        )
        HisnKioskController.enterKiosk(context, config)

        HisnKioskController.exitKiosk(context, reason = "other", ownerTagFilter = "curfew")
        assertFalse(cleared)
        assertEquals(config, HisnKioskController.activeConfigFlow.value)
        assertNotNull(prefs.getString(HisnKioskController.KEY_ACTIVE_KIOSK_CONFIG, null))
    }

    @Test
    fun exitKiosk_withMatchingOwnerTag_clearsPrefsFlowAndPolicy() {
        var cleared = false
        HisnKioskController.gatewayApplyOverride = { _, _ -> true }
        HisnKioskController.gatewayClearOverride = {
            cleared = true
            true
        }
        HisnKioskController.launchHostOverride = { _, _ -> true }

        val config = KioskConfig(
            ownerTag = KioskConfig.OWNER_FORTRESS,
            sessionId = "fortress_1",
            title = "Focus"
        )
        HisnKioskController.enterKiosk(context, config)

        HisnKioskController.exitKiosk(
            context,
            reason = "fortress_expired",
            ownerTagFilter = KioskConfig.OWNER_FORTRESS
        )
        assertTrue(cleared)
        assertNull(HisnKioskController.activeConfigFlow.value)
        assertNull(prefs.getString(HisnKioskController.KEY_ACTIVE_KIOSK_CONFIG, null))
    }

    @Test
    fun exitKiosk_whenGatewayClearFails_recordsFailureStatus() {
        var recordedSuccess: Boolean? = null
        HisnKioskController.gatewayApplyOverride = { _, _ -> true }
        HisnKioskController.gatewayClearOverride = { false }
        HisnKioskController.launchHostOverride = { _, _ -> true }
        HisnKioskController.recordEventOverride = { _, action, isSuccess, _ ->
            if (action == "KIOSK_EXITED") recordedSuccess = isSuccess
        }

        HisnKioskController.enterKiosk(
            context,
            KioskConfig(ownerTag = KioskConfig.OWNER_FORTRESS, sessionId = "f1", title = "Focus")
        )
        HisnKioskController.exitKiosk(context, reason = "manual", ownerTagFilter = KioskConfig.OWNER_FORTRESS)
        assertEquals(false, recordedSuccess)
    }

    @Test
    fun kioskConfig_jsonRoundTrip_preservesAllFieldsIncludingKeyguard() {
        val original = KioskConfig(
            ownerTag = KioskConfig.OWNER_FORTRESS,
            sessionId = "study_01",
            title = "Deep Study",
            allowedPackages = setOf("com.xodo.pdf.reader", "com.whatsapp"),
            allowEmergencyDialer = true,
            allowSystemInfo = false,
            allowGlobalActions = true,
            allowKeyguard = false,
            canEarlyExit = true,
            endElapsedMs = 12_345L,
            endWallMs = 987_654L
        )

        val decoded = KioskConfig.fromJsonOrNull(original.toJson())
        assertEquals(original, decoded)
    }

    @Test
    fun kioskConfig_fromJsonOrNull_rejectsJsonNullRequiredFieldsAndNullEntries() {
        val nullOwner = """{"ownerTag":null,"sessionId":"s1","title":"T"}"""
        assertNull(KioskConfig.fromJsonOrNull(nullOwner))

        val nullSession = """{"ownerTag":"fortress","sessionId":null,"title":"T"}"""
        assertNull(KioskConfig.fromJsonOrNull(nullSession))

        val withNullPkg = """{"ownerTag":"fortress","sessionId":"s1","title":null,"allowedPackages":["com.a",null,"null","  "]}"""
        val parsed = KioskConfig.fromJsonOrNull(withNullPkg)
        assertNotNull(parsed)
        assertEquals("", parsed?.title)
        assertEquals(setOf("com.a"), parsed?.allowedPackages)
    }
}
