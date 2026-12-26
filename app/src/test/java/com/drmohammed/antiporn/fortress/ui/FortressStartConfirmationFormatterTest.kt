package com.drmohammed.antiporn.fortress.ui

import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FortressStartConfirmationFormatterTest {

    private val fakeArabicStrings = object : FortressStartConfirmationFormatter.Strings {
        override fun durationMinutes(minutes: Int) = when (minutes) {
            1 -> "دقيقة واحدة"
            2 -> "دقيقتين"
            in 3..10 -> "$minutes دقائق"
            else -> "$minutes دقيقة"
        }

        override fun durationHours(hours: Int) = when (hours) {
            1 -> "ساعة واحدة"
            2 -> "ساعتين"
            in 3..10 -> "$hours ساعات"
            else -> "$hours ساعة"
        }

        override fun durationHoursAndMinutes(hoursText: String, minutesText: String) =
            "$hoursText و$minutesText"

        override fun emergency(durationText: String, allowedCount: Int) =
            "EMERGENCY:$allowedCount:$durationText"

        override fun blockZero(durationText: String) =
            "BLOCK_ZERO:$durationText"

        override fun blockOne(appName: String, durationText: String) =
            "BLOCK_ONE:$appName:$durationText"

        override fun blockMultiple(count: Int, durationText: String) =
            "BLOCK_MANY:$count:$durationText"

        override fun allowNetCut(allowedCount: Int, durationText: String) =
            "ALLOW_NET_CUT:$allowedCount:$durationText"

        override fun allowNetCutWithBypass(allowedCount: Int, bypassCount: Int, durationText: String) =
            "ALLOW_NET_CUT_BYPASS:$allowedCount:$bypassCount:$durationText"

        override fun allowNoNet(allowedCount: Int, durationText: String) =
            "ALLOW_NO_NET:$allowedCount:$durationText"

        override fun kioskNote() = "KIOSK_NOTE"
    }

    @Test
    fun `block list formats 0, 1, 2, and 5 apps accurately`() {
        val zero = FortressProfile(
            id = "f0",
            durationMinutes = 30,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = emptySet()
        )
        assertEquals(
            "BLOCK_ZERO:30 دقيقة",
            FortressStartConfirmationFormatter.format(zero, { it }, fakeArabicStrings)
        )

        val one = FortressProfile(
            id = "f1",
            durationMinutes = 1,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.example.social")
        )
        assertEquals(
            "BLOCK_ONE:SocialApp:دقيقة واحدة",
            FortressStartConfirmationFormatter.format(one, { "SocialApp" }, fakeArabicStrings)
        )

        val two = FortressProfile(
            id = "f2",
            durationMinutes = 2,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("a", "b")
        )
        assertEquals(
            "BLOCK_MANY:2:دقيقتين",
            FortressStartConfirmationFormatter.format(two, { it }, fakeArabicStrings)
        )

        val five = FortressProfile(
            id = "f5",
            durationMinutes = 90,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("a", "b", "c", "d", "e")
        )
        assertEquals(
            "BLOCK_MANY:5:ساعة واحدة و30 دقيقة",
            FortressStartConfirmationFormatter.format(five, { it }, fakeArabicStrings)
        )
    }

    @Test
    fun `allow list formats internet cut with and without bypass and without internet cut`() {
        val netCutNoBypass = FortressProfile(
            id = "a1",
            durationMinutes = 60,
            appMode = FortressAppMode.ALLOW_LIST,
            isInternetCutEnabled = true,
            allowedPackages = setOf("app1", "app2"),
            vpnBypassPackages = emptySet()
        )
        assertEquals(
            "ALLOW_NET_CUT:2:ساعة واحدة",
            FortressStartConfirmationFormatter.format(netCutNoBypass, { it }, fakeArabicStrings)
        )

        val netCutWithBypass = FortressProfile(
            id = "a2",
            durationMinutes = 120,
            appMode = FortressAppMode.ALLOW_LIST,
            isInternetCutEnabled = true,
            allowedPackages = setOf("app1", "app2", "app3"),
            vpnBypassPackages = setOf("app1")
        )
        assertEquals(
            "ALLOW_NET_CUT_BYPASS:3:1:ساعتين",
            FortressStartConfirmationFormatter.format(netCutWithBypass, { it }, fakeArabicStrings)
        )

        val noNetCut = FortressProfile(
            id = "a3",
            durationMinutes = 15,
            appMode = FortressAppMode.ALLOW_LIST,
            isInternetCutEnabled = false,
            allowedPackages = setOf("app1")
        )
        assertEquals(
            "ALLOW_NO_NET:1:15 دقيقة",
            FortressStartConfirmationFormatter.format(noNetCut, { it }, fakeArabicStrings)
        )
    }

    @Test
    fun `emergency mode and kiosk note append properly`() {
        val emergency = FortressProfile.defaultEmergency().copy(
            durationMinutes = 45,
            allowedPackages = setOf("phone"),
            isKioskModeEnabled = true
        )
        val result = FortressStartConfirmationFormatter.format(emergency, { it }, fakeArabicStrings)
        assertTrue(result.startsWith("EMERGENCY:1:45 دقيقة"))
        assertTrue(result.endsWith("\nKIOSK_NOTE"))

        val nonKiosk = emergency.copy(isKioskModeEnabled = false)
        assertFalse(
            FortressStartConfirmationFormatter.format(nonKiosk, { it }, fakeArabicStrings)
                .contains("KIOSK_NOTE")
        )
    }

    @Test
    fun `allow list and emergency handle zero allowed apps`() {
        val allowNoNetZero = FortressProfile(
            id = "az1",
            durationMinutes = 30,
            appMode = FortressAppMode.ALLOW_LIST,
            isInternetCutEnabled = false,
            allowedPackages = emptySet()
        )
        assertEquals(
            "ALLOW_NO_NET:0:30 دقيقة",
            FortressStartConfirmationFormatter.format(allowNoNetZero, { it }, fakeArabicStrings)
        )

        val allowNetCutZero = allowNoNetZero.copy(isInternetCutEnabled = true)
        assertEquals(
            "ALLOW_NET_CUT:0:30 دقيقة",
            FortressStartConfirmationFormatter.format(allowNetCutZero, { it }, fakeArabicStrings)
        )

        val emergencyZero = FortressProfile.defaultEmergency().copy(
            durationMinutes = 60,
            allowedPackages = emptySet(),
            isKioskModeEnabled = false
        )
        assertEquals(
            "EMERGENCY:0:ساعة واحدة",
            FortressStartConfirmationFormatter.format(emergencyZero, { it }, fakeArabicStrings)
        )
    }
}
