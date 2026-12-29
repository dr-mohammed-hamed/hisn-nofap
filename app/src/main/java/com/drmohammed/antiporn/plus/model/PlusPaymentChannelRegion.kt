package com.drmohammed.antiporn.plus.model

import java.util.Locale

/**
 * Logical payment channel region grouping used by the Hisn Plus screen tabs.
 * Pure classification helper with no Android dependencies.
 */
enum class PlusPaymentRegion {
    EGYPT,
    INTERNATIONAL
}

object PlusPaymentChannelRegion {

    private val INTL_ID_MARKERS = setOf("intl", "kofi", "ko-fi", "paypal", "stripe", "global")
    private val ID_TOKEN_DELIMITERS = charArrayOf('_', '-', '.', ' ')

    /**
     * Classifies [channel] as international using token-based ID markers (locale-independent)
     * with fallback to [PlusChannelType]. Note: [PlusChannelType.OTHER] currently defaults
     * to international to match server config conventions.
     */
    fun isInternational(channel: PlusPaymentChannel): Boolean {
        val normalizedId = channel.id.trim().lowercase(Locale.ROOT)
        val tokens = normalizedId.split(*ID_TOKEN_DELIMITERS)
        if (tokens.any { it in INTL_ID_MARKERS } || normalizedId.contains("ko-fi")) return true
        return when (channel.type) {
            PlusChannelType.INSTAPAY,
            PlusChannelType.MOBILE_WALLET -> false
            PlusChannelType.OTHER -> true
        }
    }

    fun regionOf(channel: PlusPaymentChannel): PlusPaymentRegion =
        if (isInternational(channel)) PlusPaymentRegion.INTERNATIONAL else PlusPaymentRegion.EGYPT

    /**
     * Partitions [channels] exhaustively into `(egypt, international)` so no enabled channel is dropped.
     */
    fun partitionByRegion(
        channels: List<PlusPaymentChannel>
    ): Pair<List<PlusPaymentChannel>, List<PlusPaymentChannel>> {
        val egypt = mutableListOf<PlusPaymentChannel>()
        val intl = mutableListOf<PlusPaymentChannel>()
        for (channel in channels) {
            if (isInternational(channel)) intl.add(channel) else egypt.add(channel)
        }
        return egypt to intl
    }

    fun channelsForRegion(
        channels: List<PlusPaymentChannel>,
        region: PlusPaymentRegion
    ): List<PlusPaymentChannel> = when (region) {
        PlusPaymentRegion.EGYPT -> channels.filterNot(::isInternational)
        PlusPaymentRegion.INTERNATIONAL -> channels.filter(::isInternational)
    }

    /**
     * Resolves a valid active region given available [channels].
     * Falls back to the non-empty region if [preferred] has no channels.
     */
    fun resolveActiveRegion(
        channels: List<PlusPaymentChannel>,
        preferred: PlusPaymentRegion
    ): PlusPaymentRegion {
        val (egypt, intl) = partitionByRegion(channels)
        return when {
            preferred == PlusPaymentRegion.INTERNATIONAL && intl.isNotEmpty() -> PlusPaymentRegion.INTERNATIONAL
            preferred == PlusPaymentRegion.EGYPT && egypt.isNotEmpty() -> PlusPaymentRegion.EGYPT
            egypt.isNotEmpty() -> PlusPaymentRegion.EGYPT
            intl.isNotEmpty() -> PlusPaymentRegion.INTERNATIONAL
            else -> preferred
        }
    }
}
