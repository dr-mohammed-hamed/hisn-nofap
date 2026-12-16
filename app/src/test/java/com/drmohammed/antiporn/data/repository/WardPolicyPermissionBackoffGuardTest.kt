package com.drmohammed.antiporn.data.repository

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WardPolicyPermissionBackoffGuardTest {

    @Before
    fun setUp() {
        clearWardPolicyBackoff()
    }

    @After
    fun tearDown() {
        clearWardPolicyBackoff()
    }

    @Test
    fun backoff_escalatesThrough30s2m10m30mCap() {
        var nowMs = 1_000_000L
        val guard = WardPolicyPermissionBackoffGuard(elapsedRealtimeMs = { nowMs })
        val wardUid = "ward-1"

        assertFalse(guard.shouldSkip(wardUid))

        // 1st failure -> 30s
        assertEquals(30_000L, guard.recordPermissionDenied(wardUid))
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 29_999L
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 1L
        assertFalse(guard.shouldSkip(wardUid))

        // 2nd failure -> 2m
        assertEquals(120_000L, guard.recordPermissionDenied(wardUid))
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 119_999L
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 1L
        assertFalse(guard.shouldSkip(wardUid))

        // 3rd failure -> 10m
        assertEquals(600_000L, guard.recordPermissionDenied(wardUid))
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 599_999L
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 1L
        assertFalse(guard.shouldSkip(wardUid))

        // 4th failure -> 30m cap
        assertEquals(1_800_000L, guard.recordPermissionDenied(wardUid))
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 1_799_999L
        assertTrue(guard.shouldSkip(wardUid))
        nowMs += 1L
        assertFalse(guard.shouldSkip(wardUid))

        // 5th failure -> remains capped at 30m
        assertEquals(1_800_000L, guard.recordPermissionDenied(wardUid))
        assertTrue(guard.shouldSkip(wardUid))
    }

    @Test
    fun clear_resetsSingleWardAndAllWards() {
        var nowMs = 500_000L
        val guard = WardPolicyPermissionBackoffGuard(elapsedRealtimeMs = { nowMs })

        guard.recordPermissionDenied("ward-a")
        guard.recordPermissionDenied("ward-a") // now at 2m
        guard.recordPermissionDenied("ward-b") // at 30s
        assertTrue(guard.shouldSkip("ward-a"))
        assertTrue(guard.shouldSkip("ward-b"))

        // Clear only ward-a; ward-b remains backed off
        guard.clear("ward-a")
        assertFalse(guard.shouldSkip("ward-a"))
        assertTrue(guard.shouldSkip("ward-b"))

        // Next failure on ward-a restarts at 30s
        assertEquals(30_000L, guard.recordPermissionDenied("ward-a"))

        // Clear all
        guard.clear()
        assertFalse(guard.shouldSkip("ward-a"))
        assertFalse(guard.shouldSkip("ward-b"))
    }

    @Test
    fun clearWardPolicyBackoff_resetsDefaultInstance() {
        // Verify defaultInstance clear helper works without throwing in JVM tests
        clearWardPolicyBackoff("ward-x")
        clearWardPolicyBackoff()
        assertFalse(WardPolicyPermissionBackoffGuard.shouldSkip("ward-x"))
    }
}
