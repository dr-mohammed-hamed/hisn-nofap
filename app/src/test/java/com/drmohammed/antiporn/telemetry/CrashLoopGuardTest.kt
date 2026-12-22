package com.drmohammed.antiporn.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CrashLoopGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun firstAndSecondStartupsDoNotTriggerLoop() {
        val dir = tempFolder.newFolder("loop1")
        val first = CrashLoopGuard.recordStartupAttempt(dir, nowMs = 1_000L)
        assertEquals(1, first.consecutiveFailedStarts)
        assertFalse(first.isCrashLoopDetected)

        val second = CrashLoopGuard.recordStartupAttempt(dir, nowMs = 5_000L)
        assertEquals(2, second.consecutiveFailedStarts)
        assertFalse(second.isCrashLoopDetected)

        val third = CrashLoopGuard.recordStartupAttempt(dir, nowMs = 10_000L)
        assertEquals(3, third.consecutiveFailedStarts)
        assertTrue(third.isCrashLoopDetected)
    }

    @Test
    fun expiredWindowResetsCounter() {
        val dir = tempFolder.newFolder("loop2")
        CrashLoopGuard.recordStartupAttempt(dir, nowMs = 1_000L)
        CrashLoopGuard.recordStartupAttempt(dir, nowMs = 5_000L)

        val reset = CrashLoopGuard.recordStartupAttempt(dir, nowMs = 40_000L)
        assertEquals(1, reset.consecutiveFailedStarts)
        assertFalse(reset.isCrashLoopDetected)
    }

    @Test
    fun markStartupHealthyClearsGuardFile() {
        val dir = tempFolder.newFolder("loop3")
        CrashLoopGuard.recordStartupAttempt(dir, nowMs = 1_000L)
        CrashLoopGuard.recordStartupAttempt(dir, nowMs = 2_000L)
        assertEquals(2, CrashLoopGuard.readAttemptCount(dir))

        CrashLoopGuard.markStartupHealthy(dir)
        assertEquals(0, CrashLoopGuard.readAttemptCount(dir))

        val next = CrashLoopGuard.recordStartupAttempt(dir, nowMs = 3_000L)
        assertEquals(1, next.consecutiveFailedStarts)
        assertFalse(next.isCrashLoopDetected)
    }

    @Test
    fun corruptedGuardFileIsHandledSafely() {
        val dir = tempFolder.newFolder("loop4")
        File(dir, "hisn_boot_guard.txt").writeText("garbage\ncontent", Charsets.UTF_8)

        val result = CrashLoopGuard.recordStartupAttempt(dir, nowMs = 10_000L)
        assertEquals(1, result.consecutiveFailedStarts)
        assertFalse(result.isCrashLoopDetected)
    }
}
