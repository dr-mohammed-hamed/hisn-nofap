package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import io.github.rhythmcache.adb.AdbAuth
import timber.log.Timber
import java.io.File
import java.security.MessageDigest

/**
 * Manages the persisted local Wireless ADB pairing key and its verification marker.
 *
 * A key file written before a TLS pairing handshake finishes is marked with
 * [ADB_KEY_UNVERIFIED_MARKER] so [hasVerifiedPairingKey] never advertises an incomplete
 * or failed pairing attempt as ready for fast-path activation.
 */
internal object AdbPairingKeyStore {

    private const val TAG = "AntiPorn_AdbKeyStore"
    internal const val ADB_KEY_FILENAME = "antiporn_adb.key"
    internal const val ADB_KEY_UNVERIFIED_MARKER = "$ADB_KEY_FILENAME.unverified"

    private fun safeFilesDir(context: Context): File? =
        runCatching { (context.applicationContext ?: context).filesDir }.getOrNull()

    fun keyFile(context: Context): File? =
        safeFilesDir(context)?.let { File(it, ADB_KEY_FILENAME) }

    fun hasNonEmptyKeyFile(context: Context): Boolean {
        val file = keyFile(context) ?: return false
        return runCatching { file.isFile && file.length() > 0L }.getOrDefault(false)
    }

    /**
     * Read-only verification that the key file on disk exists, parses as a valid RSA private
     * key reloadable by a fresh `FileKeyProvider`, and matches [expectedPrivateKeyBytes]
     * from the completed handshake. Never generates a key, writes to disk, or logs key bytes.
     */
    fun verifyPersistedKeyMatches(context: Context, expectedPrivateKeyBytes: ByteArray?): Boolean {
        if (expectedPrivateKeyBytes == null || expectedPrivateKeyBytes.isEmpty()) return false
        val file = keyFile(context) ?: return false
        return try {
            if (!file.isFile || file.length() <= 0L) return false
            val diskBytes = file.readBytes()
            val parsed = AdbAuth.parsePrivateKey(diskBytes) ?: return false
            val derived = AdbAuth.deriveKeyPair(parsed)
            val parsedEncoded = parsed.encoded ?: return false
            val derivedPrivateEncoded = derived.private?.encoded ?: return false
            MessageDigest.isEqual(parsedEncoded, expectedPrivateKeyBytes) &&
                MessageDigest.isEqual(derivedPrivateEncoded, expectedPrivateKeyBytes)
        } catch (e: Exception) {
            Timber.tag(TAG).w("Persisted ADB key verification failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Read-only check proving a saved key can be resumed across process restarts:
     * file exists, unverified marker is absent, and bytes parse as a valid RSA key.
     * Never deletes or modifies the key file on transient read errors.
     */
    fun isResumableSavedKey(context: Context): Boolean {
        val filesDir = safeFilesDir(context) ?: return false
        val keyFile = File(filesDir, ADB_KEY_FILENAME)
        val unverifiedMarker = File(filesDir, ADB_KEY_UNVERIFIED_MARKER)
        return try {
            if (!keyFile.isFile || keyFile.length() <= 0L || unverifiedMarker.exists()) return false
            val parsed = AdbAuth.parsePrivateKey(keyFile.readBytes()) ?: return false
            AdbAuth.deriveKeyPair(parsed)
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w("Resumable ADB key check failed: ${e.javaClass.simpleName}")
            false
        }
    }

    fun hasVerifiedPairingKey(context: Context): Boolean {
        val filesDir = safeFilesDir(context) ?: return false
        val keyFile = File(filesDir, ADB_KEY_FILENAME)
        val unverifiedMarker = File(filesDir, ADB_KEY_UNVERIFIED_MARKER)
        return runCatching {
            keyFile.isFile && keyFile.length() > 0L && !unverifiedMarker.exists()
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed inspecting saved ADB pairing key")
        }.getOrDefault(false)
    }

    fun markPairingKeyUnverified(appContext: Context): Boolean {
        val filesDir = safeFilesDir(appContext) ?: return false
        return try {
            val marker = File(filesDir, ADB_KEY_UNVERIFIED_MARKER)
            val ready = marker.exists() || marker.createNewFile()
            if (!ready) {
                Timber.tag(TAG).w("createNewFile returned false for ${marker.name}")
            }
            ready
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed creating unverified ADB pairing key marker")
            false
        }
    }

    fun markPairingKeyVerified(appContext: Context): Boolean {
        val filesDir = safeFilesDir(appContext) ?: return false
        return try {
            val marker = File(filesDir, ADB_KEY_UNVERIFIED_MARKER)
            if (!marker.exists()) return true
            val deleted = marker.delete() || !marker.exists() || marker.delete()
            if (!deleted) {
                Timber.tag(TAG).e("Failed to delete unverified ADB pairing key marker after retry: ${marker.name}")
            }
            deleted
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Exception deleting unverified ADB pairing key marker")
            false
        }
    }

    fun deleteAdbPairingKey(appContext: Context, forceEvenIfPendingLedger: Boolean = false) {
        if (!forceEvenIfPendingLedger &&
            ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext) !is LedgerReadResult.Empty
        ) {
            Timber.tag(TAG).d("Skipping ADB pairing key deletion while freeze recovery ledger is pending or corrupt")
            return
        }
        val filesDir = safeFilesDir(appContext) ?: return
        val keyFile = File(filesDir, ADB_KEY_FILENAME)
        val pubFile = File(filesDir, "$ADB_KEY_FILENAME.pub")
        val unverifiedMarker = File(filesDir, ADB_KEY_UNVERIFIED_MARKER)

        listOf(keyFile, pubFile).forEach { file ->
            try {
                if (file.exists() && !file.delete()) {
                    Timber.tag(TAG).w("Failed to delete ADB pairing key file: ${file.name}")
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Exception deleting ADB pairing key file: ${file.name}")
            }
        }

        // Only remove the unverified marker once the key file itself is gone; otherwise
        // hasVerifiedPairingKey() would flip from false to true for a revoked/failed key.
        val keyStillExists = runCatching { keyFile.exists() }.getOrDefault(true)
        if (!keyStillExists) {
            try {
                if (unverifiedMarker.exists() && !unverifiedMarker.delete()) {
                    Timber.tag(TAG).w("Failed to delete unverified ADB pairing key marker: ${unverifiedMarker.name}")
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Exception deleting unverified ADB pairing key marker: ${unverifiedMarker.name}")
            }
        }
    }
}
