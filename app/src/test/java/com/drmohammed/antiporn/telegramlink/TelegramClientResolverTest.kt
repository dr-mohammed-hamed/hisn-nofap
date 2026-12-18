package com.drmohammed.antiporn.telegramlink

import com.drmohammed.antiporn.telegramlink.TelegramClientResolver.ClientResolution
import com.drmohammed.antiporn.telegramlink.TelegramClientResolver.ResolvedClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramClientResolverTest {

    @Test
    fun prioritizesHisnGramPrimaryOverOfficialTelegramAndForks() {
        val candidates = listOf(
            ResolvedClient("org.telegram.messenger", "org.telegram.ui.LaunchActivity"),
            ResolvedClient("org.hisngram.messenger.web", "org.telegram.ui.LaunchActivity"),
            ResolvedClient("org.hisngram.messenger", "org.telegram.ui.LaunchActivity"),
            ResolvedClient("tw.nekomimi.nekogram", "org.telegram.ui.LaunchActivity")
        )

        val result = TelegramClientResolver.selectClient(candidates, emptySet())
        assertTrue(result is ClientResolution.Direct)
        val direct = result as ClientResolution.Direct
        assertEquals("org.hisngram.messenger", direct.packageName)
        assertEquals("org.telegram.ui.LaunchActivity", direct.activityName)
    }

    @Test
    fun prioritizesHisnGramWebWhenPrimaryNotInstalled() {
        val candidates = listOf(
            ResolvedClient("org.telegram.messenger", "org.telegram.ui.LaunchActivity"),
            ResolvedClient("org.hisngram.messenger.web", "org.telegram.ui.LaunchActivity")
        )

        val result = TelegramClientResolver.selectClient(candidates, emptySet())
        assertTrue(result is ClientResolution.Direct)
        assertEquals("org.hisngram.messenger.web", (result as ClientResolution.Direct).packageName)
    }

    @Test
    fun fallsBackToSingleAllowedTelegramClientWhenHisnGramAbsent() {
        val candidates = listOf(
            ResolvedClient("org.telegram.messenger", "org.telegram.ui.LaunchActivity")
        )

        val result = TelegramClientResolver.selectClient(candidates, emptySet())
        assertTrue(result is ClientResolution.Direct)
        assertEquals("org.telegram.messenger", (result as ClientResolution.Direct).packageName)
    }

    @Test
    fun returnsMultipleFallbackWhenMultipleNonHisnGramClientsExist() {
        val candidates = listOf(
            ResolvedClient("org.telegram.messenger", "org.telegram.ui.LaunchActivity"),
            ResolvedClient("tw.nekomimi.nekogram", "org.telegram.ui.LaunchActivity")
        )

        val result = TelegramClientResolver.selectClient(candidates, emptySet())
        assertTrue(result is ClientResolution.MultipleFallback)
        assertEquals(2, (result as ClientResolution.MultipleFallback).candidates.size)
    }

    @Test
    fun returnsNoneWhenAllClientsExcludedOrSuspended() {
        val candidates = listOf(
            ResolvedClient("org.hisngram.messenger", "org.telegram.ui.LaunchActivity"),
            ResolvedClient("com.android.chrome", "com.google.android.apps.chrome.Main")
        )
        val excluded = setOf("org.hisngram.messenger", "com.android.chrome")

        val result = TelegramClientResolver.selectClient(candidates, excluded)
        assertEquals(ClientResolution.None, result)
    }
}
