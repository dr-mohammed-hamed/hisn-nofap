package com.drmohammed.antiporn.provisioning.service

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ConnectRecoveryStoreTest {

    @After
    fun tearDown() {
        ConnectRecoveryStore.nowMsProvider = null
        ConnectRecoveryStore.bootCountProvider = null
        ConnectRecoveryStore.rawReadOverride = null
        ConnectRecoveryStore.rawWriteOverride = null
        ConnectRecoveryStore.rawDeleteOverride = null
    }

    private fun installTempFileBackend() {
        ConnectRecoveryStore.rawReadOverride = { file -> if (file.exists()) file.readText() else null }
        ConnectRecoveryStore.rawWriteOverride = { file, text -> file.writeText(text) }
        ConnectRecoveryStore.rawDeleteOverride = { file -> file.delete() }
    }

    private fun tempContext(dir: File): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = dir
    }

    @Test
    fun parsesV3ModeScopedEntriesAndExpiresLegacy2And3FieldEntries() {
        val v3 = ConnectRecoveryStore.parseEntry("SECOND_PENDING|12345|7|SILENT_PERMISSION_UPGRADE")
        assertEquals(
            ConnectRecoveryStore.RecoveryEntry(
                ConnectRecoveryStore.Stage.SECOND_PENDING,
                12345L,
                7,
                WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
            ),
            v3
        )

        val legacy3 = ConnectRecoveryStore.parseEntry("SECOND_PENDING|12345|7")
        assertEquals(
            ConnectRecoveryStore.RecoveryEntry(ConnectRecoveryStore.Stage.SECOND_PENDING, 12345L, 7, null),
            legacy3
        )
        assertFalse(
            "Legacy 3-field untyped entries must expire cleanly",
            ConnectRecoveryStore.isEntryValid(legacy3!!, nowElapsedMs = 100L, currentBootCount = 7)
        )

        val legacy2 = ConnectRecoveryStore.parseEntry("FIRST_PENDING|999999")
        assertEquals(
            ConnectRecoveryStore.RecoveryEntry(ConnectRecoveryStore.Stage.FIRST_PENDING, 999999L, null, null),
            legacy2
        )
        assertFalse(
            "Legacy 2-field wall-clock entries must expire cleanly",
            ConnectRecoveryStore.isEntryValid(legacy2!!, nowElapsedMs = 100L, currentBootCount = 1)
        )

        assertNull(ConnectRecoveryStore.parseEntry("UNKNOWN|123|1|DEVICE_OWNER_PROVISIONING"))
        assertNull(ConnectRecoveryStore.parseEntry("MANUAL_REQUIRED|bad|1|DEVICE_OWNER_PROVISIONING"))
        assertNull(ConnectRecoveryStore.parseEntry("MANUAL_REQUIRED|123|badboot|DEVICE_OWNER_PROVISIONING"))
        assertNull(ConnectRecoveryStore.parseEntry("MANUAL_REQUIRED|123|1|BAD_MODE"))
        assertNull(ConnectRecoveryStore.parseEntry("MANUAL_REQUIRED|123|1|DEVICE_OWNER_PROVISIONING|extra"))
    }

    @Test
    fun validatesMonotonicExpiryAndBootCount() {
        val entry = ConnectRecoveryStore.RecoveryEntry(
            stage = ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
            expiryElapsedMs = 100_000L + ConnectRecoveryStore.VALIDITY_MS,
            bootCount = 5,
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        )
        assertTrue(ConnectRecoveryStore.isEntryValid(entry, nowElapsedMs = 100_000L, currentBootCount = 5))
        assertTrue(ConnectRecoveryStore.isEntryValid(entry, nowElapsedMs = 100_000L + ConnectRecoveryStore.VALIDITY_MS - 1L, currentBootCount = 5))
        // Expired
        assertFalse(ConnectRecoveryStore.isEntryValid(entry, nowElapsedMs = 100_000L + ConnectRecoveryStore.VALIDITY_MS, currentBootCount = 5))
        // Reboot invalidated (bootCount changed)
        assertFalse(ConnectRecoveryStore.isEntryValid(entry, nowElapsedMs = 100_000L, currentBootCount = 6))
        // Negative clock jump / expiry further out than VALIDITY_MS
        assertFalse(ConnectRecoveryStore.isEntryValid(entry, nowElapsedMs = 99_999L, currentBootCount = 5))
    }

    @Test
    fun readAndClearAreStrictlyScopedByFlowMode() {
        val dir = Files.createTempDirectory("connect_recovery_test").toFile()
        try {
            installTempFileBackend()
            val ctx = tempContext(dir)
            ConnectRecoveryStore.nowMsProvider = { 50_000L }
            ConnectRecoveryStore.bootCountProvider = { 3 }

            ConnectRecoveryStore.markManualRequired(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
            assertEquals(
                ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
                ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
            )
            assertTrue(ConnectRecoveryStore.isManualRequired(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE))
            // Other mode does NOT see or clear it.
            assertNull(ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING))
            ConnectRecoveryStore.clear(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
            assertEquals(
                ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
                ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
            )
            // Owning mode clears it cleanly.
            ConnectRecoveryStore.clear(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
            assertNull(ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyUntypedFileIsDeletedOnReadWithoutResumingEitherMode() {
        val dir = Files.createTempDirectory("connect_recovery_legacy").toFile()
        try {
            installTempFileBackend()
            val ctx = tempContext(dir)
            ConnectRecoveryStore.nowMsProvider = { 50_000L }
            ConnectRecoveryStore.bootCountProvider = { 3 }

            val file = File(dir, "connect_recovery_state")
            file.writeText("MANUAL_REQUIRED|${50_000L + 60_000L}|3")
            assertNull(ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING))
            assertFalse("Legacy untyped entry must be deleted on read", file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun updateConnectRecoveryAfterPromotion_silentUpgradeNeverTouchesDeviceOwnerRecovery() {
        val dir = Files.createTempDirectory("connect_recovery_promoter").toFile()
        try {
            installTempFileBackend()
            val ctx = tempContext(dir)
            ConnectRecoveryStore.nowMsProvider = { 50_000L }
            ConnectRecoveryStore.bootCountProvider = { 3 }

            // Seed DO recovery entry, then fail Silent Upgrade with NOT_PAIRED (must NOT clear DO).
            ConnectRecoveryStore.markManualRequired(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
            com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter.updateConnectRecoveryAfterPromotion(
                appContext = ctx,
                result = com.drmohammed.antiporn.provisioning.engine.PromotionResult.Failure(
                    "not paired",
                    reason = com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason.NOT_PAIRED
                ),
                flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                timedOutBeforeConnect = false
            )
            assertEquals(
                ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
                ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
            )

            // Silent Upgrade CONNECT_PORT_TIMEOUT writes ONLY SILENT_PERMISSION_UPGRADE.
            com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter.updateConnectRecoveryAfterPromotion(
                appContext = ctx,
                result = com.drmohammed.antiporn.provisioning.engine.PromotionResult.Failure(
                    "connect timeout",
                    reason = com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason.CONNECT_PORT_TIMEOUT
                ),
                flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                timedOutBeforeConnect = true
            )
            assertEquals(
                ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
                ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
            )
            assertNull(ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun isEntryValid_rejectsAsymmetricBootCount() {
        val entryUnknownBoot = ConnectRecoveryStore.RecoveryEntry(
            stage = ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
            expiryElapsedMs = 20_000L,
            bootCount = -1,
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        )
        assertFalse(ConnectRecoveryStore.isEntryValid(entryUnknownBoot, nowElapsedMs = 10_000L, currentBootCount = 4))

        val entryKnownBoot = entryUnknownBoot.copy(bootCount = 4)
        assertFalse(ConnectRecoveryStore.isEntryValid(entryKnownBoot, nowElapsedMs = 10_000L, currentBootCount = -1))
    }
}
