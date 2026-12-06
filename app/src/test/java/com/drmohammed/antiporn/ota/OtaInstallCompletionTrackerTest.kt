package com.drmohammed.antiporn.ota

import com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaInstallCompletionTrackerTest {

    @Test
    fun shouldEmitCompletion_myPackageReplaced_requiresMatchingPendingTarget() {
        assertFalse(
            OtaInstallCompletionTracker.shouldEmitCompletion(
                source = OtaInstallCompletionTracker.SOURCE_MY_PACKAGE_REPLACED,
                installedVersionCode = 51L,
                pendingTargetCode = -1L,
                lastCompletedCode = -1L
            )
        )
        assertFalse(
            OtaInstallCompletionTracker.shouldEmitCompletion(
                source = OtaInstallCompletionTracker.SOURCE_MY_PACKAGE_REPLACED,
                installedVersionCode = 50L,
                pendingTargetCode = 51L,
                lastCompletedCode = -1L
            )
        )
        assertTrue(
            OtaInstallCompletionTracker.shouldEmitCompletion(
                source = OtaInstallCompletionTracker.SOURCE_MY_PACKAGE_REPLACED,
                installedVersionCode = 51L,
                pendingTargetCode = 51L,
                lastCompletedCode = 50L
            )
        )
        assertTrue(
            OtaInstallCompletionTracker.shouldEmitCompletion(
                source = OtaInstallCompletionTracker.SOURCE_APP_STARTUP,
                installedVersionCode = 52L,
                pendingTargetCode = 51L,
                lastCompletedCode = 50L
            )
        )
    }

    @Test
    fun shouldEmitCompletion_preventsDuplicateForSameVersionCode() {
        assertFalse(
            OtaInstallCompletionTracker.shouldEmitCompletion(
                source = OtaInstallCompletionTracker.SOURCE_INSTALL_RECEIVER,
                installedVersionCode = 51L,
                pendingTargetCode = 51L,
                lastCompletedCode = 51L
            )
        )
        assertFalse(
            OtaInstallCompletionTracker.shouldEmitCompletion(
                source = OtaInstallCompletionTracker.SOURCE_MY_PACKAGE_REPLACED,
                installedVersionCode = 51L,
                pendingTargetCode = 51L,
                lastCompletedCode = 51L
            )
        )
        assertTrue(
            OtaInstallCompletionTracker.shouldEmitCompletion(
                source = OtaInstallCompletionTracker.SOURCE_INSTALL_RECEIVER,
                installedVersionCode = 51L,
                pendingTargetCode = -1L,
                lastCompletedCode = -1L
            )
        )
    }

    @Test
    fun staleFailureDedupKeys_includesDownloadAndInstallKeysForBothCodes() {
        val keys = OtaInstallCompletionTracker.staleFailureDedupKeys(
            installedVersionCode = 52L,
            pendingTargetCode = 51L
        )
        assertEquals(
            listOf(
                "ota_download_failed_52",
                "ota_install_failed_52",
                "ota_download_failed_51",
                "ota_install_failed_51",
                "ota_install_status_fail_1",
                "ota_install_status_fail_2",
                "ota_install_status_fail_3",
                "ota_install_status_fail_4",
                "ota_install_status_fail_5",
                "ota_install_status_fail_6",
                "ota_install_status_fail_7"
            ),
            keys
        )
    }

    @Test
    fun formatVersionLtr_wrapsPrereleaseVersionWithLriAndPdi() {
        val formatted = OtaInstallCompletionTracker.formatVersionLtr("1.99.6-beta.1")
        assertEquals("\u20661.99.6-beta.1\u2069", formatted)
        assertEquals("", OtaInstallCompletionTracker.formatVersionLtr("   "))
    }

    @Test
    fun formatVersionLtr_isIdempotentWhenAlreadyWrapped() {
        val once = OtaInstallCompletionTracker.formatVersionLtr("1.99.6-beta.1")
        val twice = OtaInstallCompletionTracker.formatVersionLtr(once)
        assertEquals(once, twice)
    }
}
