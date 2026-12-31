package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import io.github.rhythmcache.adb.AdbAuth
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.PairingException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * Verifies key-marker integrity, disk-persistence reload matching, and recovery guards
 * (P05, P06, P07).
 */
class AdbPairingKeyLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        ConnectRecoveryStore.nowMsProvider = null
        ConnectRecoveryStore.bootCountProvider = null
        ConnectRecoveryStore.rawReadOverride = null
        ConnectRecoveryStore.rawWriteOverride = null
        ConnectRecoveryStore.rawDeleteOverride = null
        ProvisioningFreezeRecoveryStore.resetForTesting()
    }

    private fun fakeContextWithFilesDir(dir: File): Context {
        val prefs = mutableMapOf<String, FakeSharedPreferences>()
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = dir
            override fun getNoBackupFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int) =
                prefs.getOrPut(name ?: "default") { FakeSharedPreferences() }
        }
    }

    @Test
    fun p05_existingVerifiedKey_contentUnchangedWhenNewPairingFails() = runBlocking {
        val dir = tempFolder.newFolder("existing_key")
        val ctx = fakeContextWithFilesDir(dir)
        val originalKeyBytes = AdbAuth.generateKey().private.encoded
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME).apply { writeBytes(originalKeyBytes) }
        assertTrue(AdbPairingKeyStore.hasVerifiedPairingKey(ctx))

        val outcome = AdbPairingGateway.executePairingPhase(
            pairingPort = 37111,
            pairingCode = "000000",
            keyStore = AdbPairingGateway.productionKeyStore(ctx),
            caller = PairingTransportCaller { _, _, _ ->
                Result.failure(PairingException("Failed to decrypt peer's PeerInfo -- likely wrong pairing code"))
            },
            events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
            eventSink = PairingEventSink { _, _, _, _ -> },
            startTimeMs = 0L,
            nowMs = { 50L },
            localAddressesProvider = { emptySet() }
        )

        assertTrue(outcome is PairingPhaseOutcome.WrongPairingCode)
        assertTrue("Existing key file must survive failed new pairing", keyFile.exists())
        assertTrue("Existing key bytes must stay unchanged", originalKeyBytes.contentEquals(keyFile.readBytes()))
        assertTrue("Existing key must remain verified", AdbPairingKeyStore.hasVerifiedPairingKey(ctx))
    }

    @Test
    fun p05_inMemoryKeyWithSwallowedDiskWrite_isNotVerifiedOrResumableAndDoesNotGenerateReplacement() = runBlocking {
        val dir = tempFolder.newFolder("swallowed_write")
        val ctx = fakeContextWithFilesDir(dir)
        // Simulate FileKeyProvider returning a key in memory while disk file was never persisted.
        var liveKeyProviderInvoked = false
        var resumableReported: Boolean? = null
        val events = mutableListOf<String>()

        val outcome = AdbPairingGateway.executePairingPhase(
            pairingPort = 37111,
            pairingCode = "123456",
            keyStore = AdbPairingGateway.productionKeyStore(ctx),
            caller = PairingTransportCaller { _, _, _ ->
                Result.success(PairingHandshakeProof.Verified)
            },
            events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
            eventSink = PairingEventSink { action, _, _, _ -> events.add(action) },
            startTimeMs = 10L,
            nowMs = { 90L },
            localAddressesProvider = { emptySet() },
            livePrivateKeyBytesProvider = {
                liveKeyProviderInvoked = true
                AdbAuth.generateKey().private.encoded
            },
            onPairingSucceeded = { resumable -> resumableReported = resumable }
        )

        assertEquals(PairingPhaseOutcome.Paired(keyVerified = false, keyResumable = false, pairDurationMs = 80L), outcome)
        assertFalse("Must NOT call liveKeyProvider when key file is absent (no key generation)", liveKeyProviderInvoked)
        assertEquals(false, resumableReported)
        assertFalse("Unpersisted key must not be advertised as verified", AdbPairingKeyStore.hasVerifiedPairingKey(ctx))
        assertTrue("Unverified marker must remain on disk", File(dir, AdbPairingKeyStore.ADB_KEY_UNVERIFIED_MARKER).exists())
        assertEquals(listOf("PAIR_TLS_START", "PAIR_TLS_KEY_PERSIST_FAILED", "PAIR_TLS_SUCCESS"), events)
    }

    @Test
    fun p05_mismatchedDiskKeyAndSimulatedRestart_failsVerificationWithoutReplacing() {
        val dir = tempFolder.newFolder("mismatched_key")
        val ctx = fakeContextWithFilesDir(dir)
        val diskKey = AdbAuth.generateKey().private.encoded
        val handshakeKey = AdbAuth.generateKey().private.encoded
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME).apply { writeBytes(diskKey) }

        assertFalse(
            "Mismatched persisted key must fail verification",
            AdbPairingKeyStore.verifyPersistedKeyMatches(ctx, handshakeKey)
        )
        assertTrue("Verification must not overwrite existing key bytes", diskKey.contentEquals(keyFile.readBytes()))

        // Matching persisted key reloads identically via a brand-new FileKeyProvider (simulated restart).
        assertTrue(AdbPairingKeyStore.verifyPersistedKeyMatches(ctx, diskKey))
        val reloaded = runBlocking { FileKeyProvider(keyFile).getKeyPair().private.encoded }
        assertTrue("Fresh FileKeyProvider must reload the exact saved key", diskKey.contentEquals(reloaded))
        assertTrue(AdbPairingKeyStore.isResumableSavedKey(ctx))
    }

    @Test
    fun p05_unpersistedKeyOnConnectFailure_returnsStorageFailureAndDoesNotSaveConnectRecovery() {
        val dir = tempFolder.newFolder("no_recovery_unpersisted")
        val ctx = fakeContextWithFilesDir(dir)
        val recoveryStorage = mutableMapOf<File, String>()
        ConnectRecoveryStore.nowMsProvider = { 1_000L }
        ConnectRecoveryStore.bootCountProvider = { 5 }
        ConnectRecoveryStore.rawReadOverride = { recoveryStorage[it] }
        ConnectRecoveryStore.rawWriteOverride = { file, payload -> recoveryStorage[file] = payload }
        ConnectRecoveryStore.rawDeleteOverride = { recoveryStorage.remove(it) }

        val classified = AdbConnectSessionController.classifyConnectFailure(
            appContext = ctx,
            lastException = SocketTimeoutException("connect timed out"),
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = false,
            justPairedInCurrentRun = true,
            keyVerifiedForRetry = false
        )
        assertEquals(PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED, classified?.reason)

        DeviceOwnerPromoter.updateConnectRecoveryAfterPromotion(
            appContext = ctx,
            result = classified ?: error("Expected classified failure"),
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            timedOutBeforeConnect = true,
            justPairedInCurrentRun = true,
            keyResumable = false
        )
        assertTrue("No recovery file content must be written", recoveryStorage.isEmpty())
        assertNull(
            "Must NOT persist FIRST/SECOND/MANUAL_REQUIRED without a resumable key",
            ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        )
    }

    @Test
    fun p05_markerClearFailure_preventsConnectRecoverySaveEvenOnTimeout() {
        val dir = tempFolder.newFolder("marker_clear_fail")
        val ctx = fakeContextWithFilesDir(dir)
        val recoveryStorage = mutableMapOf<File, String>()
        ConnectRecoveryStore.nowMsProvider = { 1_000L }
        ConnectRecoveryStore.bootCountProvider = { 5 }
        ConnectRecoveryStore.rawReadOverride = { recoveryStorage[it] }
        ConnectRecoveryStore.rawWriteOverride = { file, payload -> recoveryStorage[file] = payload }
        ConnectRecoveryStore.rawDeleteOverride = { recoveryStorage.remove(it) }
        val timeoutFailure = PromotionResult.Failure(
            message = "timeout",
            reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT
        )
        DeviceOwnerPromoter.updateConnectRecoveryAfterPromotion(
            appContext = ctx,
            result = timeoutFailure,
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            timedOutBeforeConnect = true,
            justPairedInCurrentRun = true,
            keyResumable = false
        )
        assertTrue("No recovery file content must be written when marker clear failed", recoveryStorage.isEmpty())
        assertNull(
            "MANUAL_REQUIRED must never be persisted when unverified marker could not be cleared",
            ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        )
    }

    @Test
    fun p05_failedFirstPairing_cleansPartialKeyAndMarker() = runBlocking {
        val dir = tempFolder.newFolder("first_pair_fail")
        val ctx = fakeContextWithFilesDir(dir)
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME)
        val markerFile = File(dir, AdbPairingKeyStore.ADB_KEY_UNVERIFIED_MARKER)

        var threw = false
        try {
            AdbPairingGateway.executePairingPhase(
                pairingPort = 37111,
                pairingCode = "123456",
                keyStore = AdbPairingGateway.productionKeyStore(ctx),
                caller = PairingTransportCaller { _, _, _ ->
                    keyFile.writeText("partial-key")
                    Result.failure(ConnectException("refused"))
                },
                events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
                eventSink = PairingEventSink { _, _, _, _ -> },
                startTimeMs = 0L,
                nowMs = { 20L },
                localAddressesProvider = { emptySet() }
            )
        } catch (_: ConnectException) {
            threw = true
        }

        assertTrue(threw)
        assertFalse("Partial key file must be cleaned when ledger is empty", keyFile.exists())
        assertFalse("Unverified marker can be removed once key file is gone", markerFile.exists())
        assertFalse(AdbPairingKeyStore.hasVerifiedPairingKey(ctx))
    }

    @Test
    fun p05_tempKeyDirectoryCollisionCannotBeDeleted_keepsUnverifiedMarker() {
        val dir = tempFolder.newFolder("delete_fails_marker_kept")
        val ctx = fakeContextWithFilesDir(dir)
        // Create a non-empty directory named after the key file so File.delete() fails deterministically on JVM/Android.
        val keyDir = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME).apply {
            mkdirs()
            File(this, "blocker").writeText("locked")
        }
        assertTrue(AdbPairingKeyStore.markPairingKeyUnverified(ctx))
        val markerFile = File(dir, AdbPairingKeyStore.ADB_KEY_UNVERIFIED_MARKER)

        AdbPairingKeyStore.deleteAdbPairingKey(ctx, forceEvenIfPendingLedger = false)

        assertTrue("Key path still exists after failed delete", keyDir.exists())
        assertTrue("Unverified marker must stay when key file deletion fails", markerFile.exists())
        assertFalse(AdbPairingKeyStore.hasVerifiedPairingKey(ctx))
    }

    @Test
    fun p05_markUnverifiedFails_stopsBeforeCallingTransport() = runBlocking {
        var transportInvoked = false
        val events = mutableListOf<String>()
        val outcome = AdbPairingGateway.executePairingPhase(
            pairingPort = 37111,
            pairingCode = "123456",
            keyStore = object : PairingKeyStorePort {
                override fun hasVerifiedKey(): Boolean = false
                override fun hasNonEmptyKeyFile(): Boolean = false
                override fun verifyPersistedKeyMatches(expectedPrivateKeyBytes: ByteArray?): Boolean = false
                override fun markUnverified(): Boolean = false
                override fun markVerified(): Boolean = false
                override fun deleteUnverifiedKey() {}
            },
            caller = PairingTransportCaller { _, _, _ ->
                transportInvoked = true
                Result.success(PairingHandshakeProof.Verified)
            },
            events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
            eventSink = PairingEventSink { action, _, _, _ -> events.add(action) },
            startTimeMs = 0L,
            nowMs = { 10L },
            localAddressesProvider = { emptySet() }
        )

        assertEquals(PairingPhaseOutcome.StorageUnavailable, outcome)
        assertFalse("Transport must not run if unverified marker cannot be created", transportInvoked)
        assertTrue(events.isEmpty())
    }

    @Test
    fun p05_handshakeSuccessWithMarkerClearFailure_reportsSeparateEventAndKeyNotResumable() = runBlocking {
        val realKey = AdbAuth.generateKey().private.encoded
        val events = mutableListOf<String>()
        val outcome = AdbPairingGateway.executePairingPhase(
            pairingPort = 37111,
            pairingCode = "123456",
            keyStore = object : PairingKeyStorePort {
                override fun hasVerifiedKey(): Boolean = false
                override fun hasNonEmptyKeyFile(): Boolean = true
                override fun verifyPersistedKeyMatches(expectedPrivateKeyBytes: ByteArray?): Boolean = true
                override fun markUnverified(): Boolean = true
                override fun markVerified(): Boolean = false
                override fun deleteUnverifiedKey() {}
            },
            caller = PairingTransportCaller { _, _, _ ->
                Result.success(PairingHandshakeProof.Verified)
            },
            events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
            eventSink = PairingEventSink { action, _, _, _ -> events.add(action) },
            startTimeMs = 100L,
            nowMs = { 175L },
            localAddressesProvider = { emptySet() },
            livePrivateKeyBytesProvider = { realKey }
        )

        assertEquals(PairingPhaseOutcome.Paired(keyVerified = false, keyResumable = false, pairDurationMs = 75L), outcome)
        assertEquals(
            listOf("PAIR_TLS_START", "PAIR_TLS_KEY_MARKER_FAILED", "PAIR_TLS_SUCCESS"),
            events
        )
    }

    @Test
    fun p06_legacyKeyWithoutMarker_isEligibleForTryConnectWithoutDeletion() {
        val dir = tempFolder.newFolder("legacy_key")
        val ctx = fakeContextWithFilesDir(dir)
        val realKey = AdbAuth.generateKey().private.encoded
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME).apply { writeBytes(realKey) }

        assertTrue("Legacy valid RSA key without marker must stay eligible", AdbPairingKeyStore.hasVerifiedPairingKey(ctx))
        assertTrue("Legacy valid RSA key must be resumable", AdbPairingKeyStore.isResumableSavedKey(ctx))
        assertTrue(keyFile.exists())
    }

    @Test
    fun p31_corruptNonEmptyKeyWithoutMarker_isNotResumableAndNotDeleted() {
        val dir = tempFolder.newFolder("corrupt_key")
        val ctx = fakeContextWithFilesDir(dir)
        val corruptBytes = "not-a-valid-rsa-private-key".toByteArray()
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME).apply { writeBytes(corruptBytes) }

        assertFalse(
            "Corrupt non-empty key file must NOT be advertised as resumable",
            AdbPairingKeyStore.isResumableSavedKey(ctx)
        )
        assertTrue("Read-only check must not delete existing file", keyFile.exists())
        assertTrue("Existing bytes must remain intact", corruptBytes.contentEquals(keyFile.readBytes()))
    }

    @Test
    fun p07_notPairedRightAfterPairing_doesNotDeleteJustPairedKey() {
        val dir = tempFolder.newFolder("just_paired_key")
        val ctx = fakeContextWithFilesDir(dir)
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME).apply { writeText("fresh-key") }

        DeviceOwnerPromoter.handleNotPairedKeyCleanup(ctx, justPairedInCurrentRun = true)

        assertTrue("Just-paired key must not be deleted on key-sync delay", keyFile.exists())
        assertTrue(AdbPairingKeyStore.hasVerifiedPairingKey(ctx))
    }

    @Test
    fun p05_notPairedWithPendingOrCorruptFreezeLedger_marksUnverifiedInsteadOfDeleting() {
        val dir = tempFolder.newFolder("pending_ledger_key")
        val ctx = fakeContextWithFilesDir(dir)
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME).apply { writeText("recovery-key") }
        ProvisioningFreezeRecoveryStore.resetForTesting()
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(ctx, 0, listOf("com.example.app"))

        DeviceOwnerPromoter.handleNotPairedKeyCleanup(ctx, justPairedInCurrentRun = false)
        assertTrue("Key file must remain when freeze recovery ledger is pending", keyFile.exists())
        assertFalse("Key must be marked unverified instead of silently deleted", AdbPairingKeyStore.hasVerifiedPairingKey(ctx))

        // Corrupt ledger case
        AdbPairingKeyStore.markPairingKeyVerified(ctx)
        ProvisioningFreezeRecoveryStore.resetForTesting()
        ctx.getSharedPreferences(ProvisioningFreezeRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("freeze_recovery_ledger_json", "{corrupt").commit()
        DeviceOwnerPromoter.handleNotPairedKeyCleanup(ctx, justPairedInCurrentRun = false)
        assertTrue("Key file must remain when freeze recovery ledger is corrupt", keyFile.exists())
        assertFalse("Key must be marked unverified when ledger is corrupt", AdbPairingKeyStore.hasVerifiedPairingKey(ctx))
    }
}
