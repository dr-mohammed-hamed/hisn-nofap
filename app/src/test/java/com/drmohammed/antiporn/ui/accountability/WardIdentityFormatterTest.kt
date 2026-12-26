package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import org.junit.Assert.assertEquals
import org.junit.Test

class WardIdentityFormatterTest {

    @Test
    fun shortSafeId_neverExposesPairingCodeAndUsesAsciiUppercaseFromWardId() {
        assertEquals("UID123", WardIdentityFormatter.shortSafeId("uid_12345678", "ab-12 cd!99"))
        assertEquals("UID123", WardIdentityFormatter.shortSafeId("uid_12345678", "SECRET"))
    }

    @Test
    fun shortSafeId_fallsBackGracefullyWhenPairingCodeBlankOrLocked() {
        assertEquals("UID987", WardIdentityFormatter.shortSafeId("uid_987654", ""))
        assertEquals("UID987", WardIdentityFormatter.shortSafeId("uid_987654", AccountabilityRepository.CODE_LOCKED))
    }

    @Test
    fun shortSafeId_filtersOutNonAsciiCharacters() {
        assertEquals("AB12", WardIdentityFormatter.shortSafeId("أب_ab-١٢12", null))
    }

    @Test
    fun formatWardIdentity_formatsNameAndShortId() {
        assertEquals(
            "أحمد (#UID999)",
            WardIdentityFormatter.formatWardIdentity("أحمد", "uid_999", "ab12cd")
        )
    }

    @Test
    fun formatWardIdentity_usesFallbackWhenNameBlank() {
        assertEquals(
            "Ward (#XYZ123)",
            WardIdentityFormatter.formatWardIdentity("   ", "xyz-12345", null, fallbackName = "Ward")
        )
    }

    @Test
    fun formatWardIdentity_omitsParensWhenNoSafeIdAvailable() {
        assertEquals(
            "أحمد",
            WardIdentityFormatter.formatWardIdentity("أحمد", "---", "")
        )
    }
}
