package com.drmohammed.antiporn.telegramlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramDeepLinkConverterTest {

    @Test
    fun convertsPublicChannelLink() {
        assertEquals(
            "tg://resolve?domain=hisn_org",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/hisn_org")
        )
    }

    @Test
    fun convertsChannelPostWithQueryParams() {
        assertEquals(
            "tg://resolve?domain=hisn_org&post=42&comment=7",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/hisn_org/42?comment=7")
        )
    }

    @Test
    fun convertsPlusInviteAndJoinchatLinks() {
        assertEquals(
            "tg://join?invite=AbC123",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/+AbC123")
        )
        assertEquals(
            "tg://join?invite=AbC123",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://telegram.me/joinchat/AbC123")
        )
    }

    @Test
    fun convertsWebPreviewBypassLinkToResolve() {
        assertEquals(
            "tg://resolve?domain=hisn_org&post=99",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/s/hisn_org/99")
        )
    }

    @Test
    fun convertsPrivateChannelPostAndStickersAndBoost() {
        assertEquals(
            "tg://privatepost?channel=12345&post=67",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/c/12345/67")
        )
        assertEquals(
            "tg://addstickers?set=pack",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/addstickers/pack")
        )
        assertEquals(
            "tg://boost?domain=hisn_org",
            TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/boost/hisn_org")
        )
    }

    @Test
    fun convertsBareUrlBarTextWithoutScheme() {
        assertEquals(
            "tg://resolve?domain=hisn_org",
            TelegramDeepLinkConverter.toTelegramDeepLink("t.me/hisn_org")
        )
    }

    @Test
    fun rejectsTelegramWebAndNonTelegramDomains() {
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://web.telegram.org/k/"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://webz.telegram.org"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://telegram.org"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://google.com"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/"))
    }

    @Test
    fun rejectsQueryInjectionInPathSegments() {
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/joinchat/abc&domain=evil"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/+abc&domain=evil"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/c/123&evil=1/456"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/addstickers/pack&evil=1"))
        assertNull(TelegramDeepLinkConverter.toTelegramDeepLink("https://t.me/boost/hisn_org&evil=1"))
    }
}
