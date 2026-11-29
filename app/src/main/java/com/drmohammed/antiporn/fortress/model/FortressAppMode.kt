package com.drmohammed.antiporn.fortress.model

/**
 * Defines how a Fortress or Night Curfew targets apps:
 * - [ALLOW_LIST]: Blocks all user apps except those explicitly allowed.
 * - [BLOCK_LIST]: Blocks only the explicitly selected apps (without cutting internet globally).
 */
enum class FortressAppMode(val wireValue: String) {
    ALLOW_LIST("allow_list"),
    BLOCK_LIST("block_list");

    companion object {
        fun fromWire(raw: String?): FortressAppMode {
            return if (raw?.trim()?.equals("block_list", ignoreCase = true) == true) {
                BLOCK_LIST
            } else {
                ALLOW_LIST
            }
        }
    }
}
