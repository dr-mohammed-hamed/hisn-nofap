package com.drmohammed.antiporn.telemetry

import java.io.File
import java.io.FileOutputStream

/**
 * Lightweight, zero-dependency startup crash-loop detector persisted in a plain text file.
 * Safe to run at the very first line of Application.onCreate() before Koin, Room, or SharedPreferences.
 */
object CrashLoopGuard {

    private const val GUARD_FILE_NAME = "hisn_boot_guard.txt"
    internal const val CRASH_WINDOW_MS = 30_000L
    internal const val CRASH_LOOP_THRESHOLD = 2

    data class StartupCheckResult(
        val consecutiveFailedStarts: Int,
        val isCrashLoopDetected: Boolean
    )

    /**
     * Records a new startup attempt. If [CRASH_LOOP_THRESHOLD] or more unrecovered startups
     * occurred within [CRASH_WINDOW_MS], returns [StartupCheckResult.isCrashLoopDetected] = true.
     */
    @Synchronized
    fun recordStartupAttempt(
        filesDir: File,
        nowMs: Long = System.currentTimeMillis()
    ): StartupCheckResult {
        val guardFile = File(filesDir, GUARD_FILE_NAME)
        val (prevCount, prevTimestamp) = readState(guardFile)
        val withinWindow = prevTimestamp > 0L && (nowMs - prevTimestamp) in 0L..CRASH_WINDOW_MS
        val newCount = if (withinWindow) prevCount + 1 else 1
        writeState(guardFile, newCount, nowMs)
        return StartupCheckResult(
            consecutiveFailedStarts = newCount,
            isCrashLoopDetected = newCount >= CRASH_LOOP_THRESHOLD + 1
        )
    }

    /**
     * Marks the app startup as healthy once MainActivity has stabilized, resetting the counter.
     */
    @Synchronized
    fun markStartupHealthy(filesDir: File) {
        val guardFile = File(filesDir, GUARD_FILE_NAME)
        runCatching {
            if (guardFile.exists()) {
                guardFile.delete()
            }
        }
    }

    /**
     * Reads current consecutive startup attempt count without mutating state.
     */
    @Synchronized
    fun readAttemptCount(filesDir: File): Int {
        return readState(File(filesDir, GUARD_FILE_NAME)).first
    }

    private fun readState(file: File): Pair<Int, Long> {
        return runCatching {
            if (!file.exists() || !file.isFile) return 0 to 0L
            val parts = file.readText(Charsets.UTF_8).trim().split(",")
            val count = parts.getOrNull(0)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val ts = parts.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            count to ts
        }.getOrDefault(0 to 0L)
    }

    private fun writeState(file: File, count: Int, timestampMs: Long) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmpFile = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write("$count,$timestampMs".toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
        }
    }
}
