package com.drmohammed.antiporn.ui.accountability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayStoreAppMetadataFetcherTest {

    @Test
    fun parseOpenGraphMetadata_extractsTitleAndStripsEnglishSuffix() {
        val html = """
            <html><head>
            <meta property="og:title" content="Telegram - Apps on Google Play">
            <meta property="og:image" content="https://play-lh.googleusercontent.com/abc123">
            </head></html>
        """.trimIndent()

        val result = PlayStoreAppMetadataFetcher.parseOpenGraphMetadata("org.telegram.messenger", html)
        assertEquals("org.telegram.messenger", result.packageName)
        assertEquals("Telegram", result.appName)
        assertEquals("https://play-lh.googleusercontent.com/abc123", result.iconUrl)
    }

    @Test
    fun parseOpenGraphMetadata_stripsArabicSuffixAndSupportsAltAttributeOrder() {
        val html = """
            <html><head>
            <meta content="تيليجرام - التطبيقات على Google Play" property="og:title">
            <meta content="https://play-lh.googleusercontent.com/xyz789" property="og:image">
            </head></html>
        """.trimIndent()

        val result = PlayStoreAppMetadataFetcher.parseOpenGraphMetadata("org.telegram.messenger", html)
        assertEquals("تيليجرام", result.appName)
        assertEquals("https://play-lh.googleusercontent.com/xyz789", result.iconUrl)
    }

    @Test
    fun parseOpenGraphMetadata_ignoresNonHttpsImageUrl() {
        val html = """
            <html><head>
            <meta property="og:title" content="Example - Apps on Google Play">
            <meta property="og:image" content="http://insecure.example.com/icon.png">
            </head></html>
        """.trimIndent()

        val result = PlayStoreAppMetadataFetcher.parseOpenGraphMetadata("com.example.app", html)
        assertEquals("Example", result.appName)
        assertNull(result.iconUrl)
    }

    @Test
    fun parseOpenGraphMetadata_decodesBasicHtmlEntities() {
        val html = """
            <html><head>
            <meta property="og:title" content="Tom &amp; Jerry&#39;s Game - Apps on Google Play">
            <meta property="og:image" content="https://play-lh.googleusercontent.com/icon?w=128&amp;h=128">
            </head></html>
        """.trimIndent()

        val result = PlayStoreAppMetadataFetcher.parseOpenGraphMetadata("com.example.game", html)
        assertEquals("Tom & Jerry's Game", result.appName)
        assertEquals("https://play-lh.googleusercontent.com/icon?w=128&h=128", result.iconUrl)
    }

    @Test
    fun parseOpenGraphMetadata_rejectsUntrustedHttpsImageHost() {
        val html = """
            <html><head>
            <meta property="og:title" content="Example - Apps on Google Play">
            <meta property="og:image" content="https://evil.example.com/icon.png">
            </head></html>
        """.trimIndent()

        val result = PlayStoreAppMetadataFetcher.parseOpenGraphMetadata("com.example.app", html)
        assertEquals("Example", result.appName)
        assertNull(result.iconUrl)
    }
}
