package com.drmohammed.antiporn.ui.accountability

import java.util.Locale

/**
 * Pure, JVM-testable helper for formatting ward device identity with a short,
 * privacy-safe ASCII alphanumeric ID in supervisor headers and destructive action dialogs.
 */
internal object WardIdentityFormatter {

    const val SHORT_ID_LENGTH = 6

    /**
     * Returns up to 6 uppercase ASCII alphanumeric characters derived from [wardId].
     * Never exposes the raw [pairingCode] (kept in the signature for caller compatibility).
     */
    @Suppress("UNUSED_PARAMETER")
    fun shortSafeId(wardId: String?, pairingCode: String? = null): String {
        return wardId
            ?.trim()
            ?.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
            ?.uppercase(Locale.ROOT)
            ?.take(SHORT_ID_LENGTH)
            .orEmpty()
    }

    /**
     * Formats a ward's display identity as `<name> (#<SHORTID>)`, falling back to
     * [fallbackName] when [name] is blank, and omitting the suffix if no safe ID exists.
     */
    fun formatWardIdentity(
        name: String?,
        wardId: String?,
        pairingCode: String? = null,
        fallbackName: String = ""
    ): String {
        val displayName = name?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackName.trim()
        val safeId = shortSafeId(wardId, pairingCode)
        return when {
            displayName.isNotEmpty() && safeId.isNotEmpty() -> "$displayName (#$safeId)"
            displayName.isNotEmpty() -> displayName
            safeId.isNotEmpty() -> "#$safeId"
            else -> ""
        }
    }
}
