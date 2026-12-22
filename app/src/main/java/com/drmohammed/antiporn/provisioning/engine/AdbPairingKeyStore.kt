package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import timber.log.Timber
import java.io.File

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
