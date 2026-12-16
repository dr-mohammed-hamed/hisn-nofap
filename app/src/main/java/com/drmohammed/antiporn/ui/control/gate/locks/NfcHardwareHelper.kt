package com.drmohammed.antiporn.ui.control.gate.locks

import android.content.Context
import android.nfc.NfcAdapter
import java.util.Locale

object NfcHardwareHelper {
    private val HEX_UID_REGEX = Regex("^[0-9a-f]{8,}$")

    fun isNfcSupported(context: Context): Boolean =
        NfcAdapter.getDefaultAdapter(context.applicationContext) != null

    fun isNfcEnabled(context: Context): Boolean =
        NfcAdapter.getDefaultAdapter(context.applicationContext)?.isEnabled == true

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { String.format(Locale.ROOT, "%02x", it) }

    fun isValidUidHex(uidHex: String): Boolean {
        val normalized = uidHex.trim().lowercase(Locale.ROOT)
        return HEX_UID_REGEX.matches(normalized) && normalized.any { it != '0' }
    }

    /** ISO 14443-A 4-byte UIDs starting with 0x08 are random per-tap UIDs and will cause lockout. */
    fun isRandomFourByteUid(uidBytes: ByteArray): Boolean =
        uidBytes.size == 4 && uidBytes[0] == 0x08.toByte()
}
