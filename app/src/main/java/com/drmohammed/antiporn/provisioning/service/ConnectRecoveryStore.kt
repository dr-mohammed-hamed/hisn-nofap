package com.drmohammed.antiporn.provisioning.service

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import java.io.File

/**
 * Stores the pending stage, monotonic expiry (`elapsedRealtime`), boot count, and [WirelessAdbFlowMode]
 * outside Android backup. Legacy 2- and 3-field untyped entries are cleanly expired on read.
 */
object ConnectRecoveryStore {
    internal const val VALIDITY_MS = 15 * 60 * 1000L
    private const val FILE_NAME = "connect_recovery_state"
    private val lock = Any()

    @VisibleForTesting
    internal var nowMsProvider: (() -> Long)? = null

    @VisibleForTesting
    internal var bootCountProvider: ((Context) -> Int)? = null

    @VisibleForTesting
    internal var rawReadOverride: ((File) -> String?)? = null

    @VisibleForTesting
    internal var rawWriteOverride: ((File, String) -> Unit)? = null

    @VisibleForTesting
    internal var rawDeleteOverride: ((File) -> Unit)? = null

    enum class Stage { FIRST_PENDING, SECOND_PENDING, MANUAL_REQUIRED }

    internal data class RecoveryEntry(
        val stage: Stage,
        val expiryElapsedMs: Long,
        val bootCount: Int?,
        val flowMode: WirelessAdbFlowMode?
    )

    private fun currentElapsedMs(): Long = nowMsProvider?.invoke() ?: SystemClock.elapsedRealtime()

    private fun currentBootCount(context: Context): Int {
        val appContext = context.applicationContext ?: context
        bootCountProvider?.let { return it(appContext) }
        return runCatching {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
    }

    fun markAttempt(context: Context, attempt: Int, flowMode: WirelessAdbFlowMode): Boolean {
        require(attempt in 1..2)
        return save(context, if (attempt == 1) Stage.FIRST_PENDING else Stage.SECOND_PENDING, flowMode)
    }

    fun markManualRequired(context: Context, flowMode: WirelessAdbFlowMode): Boolean =
        save(context, Stage.MANUAL_REQUIRED, flowMode)

    private fun save(context: Context, stage: Stage, flowMode: WirelessAdbFlowMode): Boolean = synchronized(lock) {
        val rawFile = File(context.noBackupFilesDir, FILE_NAME)
        val file = AtomicFile(rawFile)
        val now = currentElapsedMs()
        val bootCount = currentBootCount(context)
        val existing = readEntry(rawFile, file)
        val expiry = existing?.takeIf {
            it.flowMode == flowMode && isEntryValid(it, now, bootCount)
        }?.expiryElapsedMs ?: (now + VALIDITY_MS)
        val payload = "${stage.name}|$expiry|$bootCount|${flowMode.name}"
        rawWriteOverride?.let { writer ->
            writer(rawFile, payload)
            return@synchronized true
        }
        var stream: java.io.FileOutputStream? = null
        try {
            stream = file.startWrite()
            stream.write(payload.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
            true
        } catch (e: Exception) {
            stream?.let { file.failWrite(it) }
            timber.log.Timber.w(e, "Unable to persist connection recovery state")
            false
        }
    }

    fun isManualRequired(context: Context, flowMode: WirelessAdbFlowMode): Boolean =
        readStage(context, flowMode) == Stage.MANUAL_REQUIRED

    fun readStage(context: Context, flowMode: WirelessAdbFlowMode): Stage? = synchronized(lock) {
        val rawFile = File(context.noBackupFilesDir, FILE_NAME)
        val file = AtomicFile(rawFile)
        val entry = readEntry(rawFile, file) ?: return@synchronized null
        val now = currentElapsedMs()
        val bootCount = currentBootCount(context)
        if (!isEntryValid(entry, now, bootCount)) {
            deleteFile(rawFile, file)
            null
        } else if (entry.flowMode != flowMode) {
            null
        } else {
            entry.stage
        }
    }

    internal fun isEntryValid(entry: RecoveryEntry, nowElapsedMs: Long, currentBootCount: Int): Boolean {
        val savedBoot = entry.bootCount ?: return false // Legacy wall-clock entries expire cleanly.
        if (entry.flowMode == null) return false // Legacy untyped 3-field entries expire cleanly.
        if ((savedBoot < 0) != (currentBootCount < 0)) return false
        if (currentBootCount >= 0 && savedBoot >= 0 && currentBootCount != savedBoot) return false
        return entry.expiryElapsedMs > nowElapsedMs && entry.expiryElapsedMs <= nowElapsedMs + VALIDITY_MS
    }

    internal fun parseEntry(value: String): RecoveryEntry? {
        val fields = value.trim().split('|')
        return when (fields.size) {
            4 -> {
                val stage = Stage.entries.firstOrNull { it.name == fields[0] } ?: return null
                val expiry = fields[1].toLongOrNull() ?: return null
                val bootCount = fields[2].toIntOrNull() ?: return null
                val flowMode = WirelessAdbFlowMode.entries.firstOrNull { it.name == fields[3] } ?: return null
                RecoveryEntry(stage, expiry, bootCount, flowMode)
            }
            3 -> {
                // Legacy untyped monotonic format: recognized so callers can cleanly expire/delete it.
                val stage = Stage.entries.firstOrNull { it.name == fields[0] } ?: return null
                val expiry = fields[1].toLongOrNull() ?: return null
                val bootCount = fields[2].toIntOrNull() ?: return null
                RecoveryEntry(stage, expiry, bootCount, flowMode = null)
            }
            2 -> {
                // Legacy wall-clock format: recognized so callers can cleanly expire/delete it.
                val stage = Stage.entries.firstOrNull { it.name == fields[0] } ?: return null
                val expiry = fields[1].toLongOrNull() ?: return null
                RecoveryEntry(stage, expiry, bootCount = null, flowMode = null)
            }
            else -> null
        }
    }

    private fun readEntry(rawFile: File, file: AtomicFile): RecoveryEntry? {
        rawReadOverride?.let { reader ->
            val text = reader(rawFile) ?: return null
            return parseEntry(text)
        }
        return try {
            parseEntry(file.openRead().bufferedReader().use { it.readText() })
        } catch (_: java.io.FileNotFoundException) {
            null
        } catch (e: java.io.IOException) {
            timber.log.Timber.w(e, "Cannot read connection recovery state")
            null
        }
    }

    private fun deleteFile(rawFile: File, file: AtomicFile) {
        rawDeleteOverride?.let { deleter ->
            deleter(rawFile)
            return
        }
        file.delete()
    }

    fun clear(context: Context, flowMode: WirelessAdbFlowMode) = synchronized(lock) {
        val rawFile = File(context.noBackupFilesDir, FILE_NAME)
        val file = AtomicFile(rawFile)
        val entry = readEntry(rawFile, file) ?: run {
            deleteFile(rawFile, file)
            return@synchronized
        }
        val now = currentElapsedMs()
        val bootCount = currentBootCount(context)
        if (!isEntryValid(entry, now, bootCount) || entry.flowMode == flowMode) {
            deleteFile(rawFile, file)
        }
    }

    /**
     * Clears only transient auto-discovery resume flags (`FIRST_PENDING` / `SECOND_PENDING`)
     * on explicit user cancellation so a cancelled run does not auto-resume, while preserving
     * an existing `MANUAL_REQUIRED` entry if present.
     */
    fun clearPendingAttemptOnly(context: Context, flowMode: WirelessAdbFlowMode) = synchronized(lock) {
        val rawFile = File(context.noBackupFilesDir, FILE_NAME)
        val file = AtomicFile(rawFile)
        val entry = readEntry(rawFile, file) ?: return@synchronized
        val now = currentElapsedMs()
        val bootCount = currentBootCount(context)
        if (!isEntryValid(entry, now, bootCount)) {
            deleteFile(rawFile, file)
        } else if (entry.flowMode == flowMode &&
            (entry.stage == Stage.FIRST_PENDING || entry.stage == Stage.SECOND_PENDING)
        ) {
            deleteFile(rawFile, file)
        }
    }
}
