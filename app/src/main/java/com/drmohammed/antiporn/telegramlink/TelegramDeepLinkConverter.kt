package com.drmohammed.antiporn.telegramlink

import java.net.URI
import java.util.Locale

/**
 * Pure Kotlin converter that transforms navigable Telegram web links
 * (`t.me`, `telegram.me`, `telegram.dog`) into `tg://` deep links.
 *
 * Strictly rejects `web.telegram.org`, `telegram.org`, and all unrelated domains.
 */
object TelegramDeepLinkConverter {

    val REDIRECTABLE_HOSTS: Set<String> = setOf(
        "t.me",
        "www.t.me",
        "telegram.me",
        "www.telegram.me",
        "telegram.dog",
        "www.telegram.dog"
    )

    private val USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,64}$")
    private val SAFE_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val SAFE_RESOLVE_QUERY_KEYS = setOf(
        "start",
        "startgroup",
        "startapp",
        "comment",
        "thread",
        "single"
    )
    private val PRIVATE_POST_QUERY_KEYS = setOf("thread", "comment")

    fun toTelegramDeepLink(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val normalized = normalizeScheme(trimmed) ?: return null
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host !in REDIRECTABLE_HOSTS) return null

        val segments = uri.rawPath
            .orEmpty()
            .split('/')
            .filter { it.isNotBlank() }
        if (segments.isEmpty()) return null

        val first = segments[0]
        val second = segments.getOrNull(1)
        val third = segments.getOrNull(2)
        val rawQuery = uri.rawQuery

        return when {
            first.startsWith("+") -> {
                val invite = first.removePrefix("+")
                if (SAFE_TOKEN_REGEX.matches(invite)) "tg://join?invite=$invite" else null
            }
            first.equals("joinchat", ignoreCase = true) -> {
                if (second != null && SAFE_TOKEN_REGEX.matches(second)) "tg://join?invite=$second" else null
            }
            first.equals("s", ignoreCase = true) -> {
                if (second == null || !USERNAME_REGEX.matches(second)) return null
                val postSuffix = third?.toLongOrNull()?.let { "&post=$it" }.orEmpty()
                val extraQuery = filterQueryParams(rawQuery, SAFE_RESOLVE_QUERY_KEYS)
                "tg://resolve?domain=$second$postSuffix$extraQuery"
            }
            first.equals("c", ignoreCase = true) -> {
                val channelId = second?.toLongOrNull() ?: return null
                val postId = third?.toLongOrNull() ?: return null
                val extraQuery = filterQueryParams(rawQuery, PRIVATE_POST_QUERY_KEYS)
                "tg://privatepost?channel=$channelId&post=$postId$extraQuery"
            }
            first.equals("addstickers", ignoreCase = true) -> {
                if (second != null && SAFE_TOKEN_REGEX.matches(second)) "tg://addstickers?set=$second" else null
            }
            first.equals("addemoji", ignoreCase = true) -> {
                if (second != null && SAFE_TOKEN_REGEX.matches(second)) "tg://addemoji?set=$second" else null
            }
            first.equals("addlist", ignoreCase = true) -> {
                if (second != null && SAFE_TOKEN_REGEX.matches(second)) "tg://addlist?slug=$second" else null
            }
            first.equals("addtheme", ignoreCase = true) -> {
                if (second != null && SAFE_TOKEN_REGEX.matches(second)) "tg://addtheme?slug=$second" else null
            }
            first.equals("boost", ignoreCase = true) -> {
                if (second != null && USERNAME_REGEX.matches(second)) "tg://boost?domain=$second" else null
            }
            first.equals("proxy", ignoreCase = true) -> {
                if (!rawQuery.isNullOrBlank()) "tg://proxy?$rawQuery" else null
            }
            first.equals("socks", ignoreCase = true) -> {
                if (!rawQuery.isNullOrBlank()) "tg://socks?$rawQuery" else null
            }
            first.equals("share", ignoreCase = true) -> {
                if (second.equals("url", ignoreCase = true) && !rawQuery.isNullOrBlank()) {
                    "tg://msg_url?$rawQuery"
                } else {
                    null
                }
            }
            USERNAME_REGEX.matches(first) -> {
                val postSuffix = second?.toLongOrNull()?.let { "&post=$it" }.orEmpty()
                val extraQuery = filterQueryParams(rawQuery, SAFE_RESOLVE_QUERY_KEYS)
                "tg://resolve?domain=$first$postSuffix$extraQuery"
            }
            else -> null
        }
    }

    private fun normalizeScheme(input: String): String? {
        val lower = input.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return input
        }
        if ("://" in input) return null

        val matchesHost = REDIRECTABLE_HOSTS.any { host ->
            lower == host || lower.startsWith("$host/")
        }
        return if (matchesHost) "https://$input" else null
    }

    private fun filterQueryParams(rawQuery: String?, allowedKeys: Set<String>): String {
        if (rawQuery.isNullOrBlank()) return ""
        val kept = rawQuery.split('&').filter { pair ->
            val key = pair.substringBefore('=').lowercase(Locale.ROOT)
            key in allowedKeys && pair.isNotBlank()
        }
        return if (kept.isEmpty()) "" else "&${kept.joinToString("&")}"
    }
}
