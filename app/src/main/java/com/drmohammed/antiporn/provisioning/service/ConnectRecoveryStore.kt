package com.drmohammed.antiporn.provisioning.service

import android.content.Context
import android.util.AtomicFile
import java.io.File

/** Stores only the pending stage and its expiry, outside Android backup. */
object ConnectRecoveryStore {
    private const val VALIDITY_MS = 15 * 60 * 1000L
    private const val FILE_NAME = "connect_recovery_state"
    private val lock = Any()
    enum class Stage { FIRST_PENDING, SECOND_PENDING, MANUAL_REQUIRED }

    fun markAttempt(context: Context, attempt: Int) {
        require(attempt in 1..2)
        save(context, if (attempt == 1) Stage.FIRST_PENDING else Stage.SECOND_PENDING)
    }

    fun markManualRequired(context: Context) = save(context, Stage.MANUAL_REQUIRED)

    private fun save(context: Context, stage: Stage) = synchronized(lock) {
        val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
        val now = System.currentTimeMillis()
        val expiry = readEntry(file)?.second?.takeIf { it > now && it <= now + VALIDITY_MS }
            ?: (now + VALIDITY_MS)
        var stream: java.io.FileOutputStream? = null
        try {
            stream = file.startWrite()
            stream.write("${stage.name}|$expiry".toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (e: Exception) {
            stream?.let { file.failWrite(it) }
            timber.log.Timber.w(e, "Unable to persist connection recovery state")
        }
    }

    fun isManualRequired(context: Context): Boolean = readStage(context) == Stage.MANUAL_REQUIRED

    fun readStage(context: Context): Stage? = synchronized(lock) {
        val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
        val entry = readEntry(file) ?: return@synchronized null
        val now = System.currentTimeMillis()
        if (entry.second <= now || entry.second > now + VALIDITY_MS) {
            file.delete()
            null
        } else entry.first
    }

    internal fun parseEntry(value: String): Pair<Stage, Long>? {
        val fields = value.split('|')
        return if (fields.size != 2) null else {
            val stage = Stage.entries.firstOrNull { it.name == fields[0] }
            val expiry = fields[1].toLongOrNull()
            if (stage == null || expiry == null) null else stage to expiry
        }
    }

    private fun readEntry(file: AtomicFile): Pair<Stage, Long>? = try {
        parseEntry(file.openRead().bufferedReader().use { it.readText() })
    } catch (_: java.io.FileNotFoundException) {
        null
    } catch (e: java.io.IOException) {
        timber.log.Timber.w(e, "Cannot read connection recovery state")
        null
    }

    fun clear(context: Context) = synchronized(lock) {
        AtomicFile(File(context.noBackupFilesDir, FILE_NAME)).delete()
    }
}
