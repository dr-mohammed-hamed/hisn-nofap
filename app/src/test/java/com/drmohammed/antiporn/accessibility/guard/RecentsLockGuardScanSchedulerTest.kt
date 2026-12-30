package com.drmohammed.antiporn.accessibility.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecentsLockGuardScanSchedulerTest {

    private var fakeNowMs: Long = 1_000L
    private lateinit var scheduler: RecentsLockGuardScanScheduler
    private lateinit var queued: MutableList<Runnable>

    @Before
    fun setUp() {
        fakeNowMs = 1_000L
        queued = mutableListOf()
        scheduler = RecentsLockGuardScanScheduler(
            clockMs = { fakeNowMs },
            lowDebounceMs = 300L,
            trailingContentDebounceMs = 180L
        )
        scheduler.executorOverride = { queued.add(it) }
    }

    @Test
    fun lowPriority_neverPreemptsPendingHighOrMediumScan_andFiresTrailingDirtySlot() {
        var highRuns = 0
        var lowRuns = 0
        var lowSawValidGen = false

        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 0L) { _, _ -> highRuns++ })
        val genAfterHigh = scheduler.currentGeneration()
        assertEquals(GuardScanPriority.HIGH, scheduler.pendingPriority())

        assertFalse(
            scheduler.schedule(GuardScanPriority.LOW, 300L) { expectedGen, _ ->
                lowRuns++
                lowSawValidGen = expectedGen == scheduler.currentGeneration()
            }
        )
        assertEquals(1, queued.size)
        assertEquals(genAfterHigh, scheduler.currentGeneration())
        assertTrue(scheduler.hasDirtyContentScan())

        // Run HIGH scan -> trailing dirty LOW scan must be enqueued cleanly with fresh generation
        queued.removeAt(0).run()
        assertEquals(1, highRuns)
        assertEquals(0, lowRuns)
        assertFalse(scheduler.hasDirtyContentScan())
        assertEquals(1, queued.size)
        assertEquals(GuardScanPriority.LOW, scheduler.pendingPriority())
        assertTrue(scheduler.currentGeneration() > genAfterHigh)

        queued.removeAt(0).run()
        assertEquals(1, lowRuns)
        assertTrue(lowSawValidGen)
        assertFalse(scheduler.hasPendingScan())
    }

    @Test
    fun dirtySlot_isSuppressedWhenActiveScanReacts() {
        var lowRuns = 0

        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 0L) { _, suppressTrailing ->
            suppressTrailing()
        })
        assertFalse(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> lowRuns++ })
        assertTrue(scheduler.hasDirtyContentScan())

        queued.removeAt(0).run()
        assertEquals(0, lowRuns)
        assertFalse(scheduler.hasDirtyContentScan())
        assertTrue(queued.isEmpty())
        assertFalse(scheduler.hasPendingScan())
    }

    @Test
    fun lowPriority_arrivingDuringActiveScan_parksAndFiresTrailingScan() {
        var lowRuns = 0

        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 0L) { _, _ ->
            // Arrive mid-execution while inFlightCount == 1 and pendingRunnable == null
            assertFalse(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> lowRuns++ })
            assertTrue(scheduler.hasDirtyContentScan())
        })
        queued.removeAt(0).run()

        assertEquals(0, lowRuns)
        assertEquals(1, queued.size)
        assertEquals(GuardScanPriority.LOW, scheduler.pendingPriority())

        queued.removeAt(0).run()
        assertEquals(1, lowRuns)
    }

    @Test
    fun invalidateAll_clearsDirtySlotAndBumpsGeneration() {
        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 0L) { _, _ -> })
        assertFalse(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> })
        val genBefore = scheduler.currentGeneration()

        val genAfter = scheduler.invalidateAll(resetLowDebounce = true)
        assertTrue(genAfter > genBefore)
        assertFalse(scheduler.hasPendingScan())
        assertFalse(scheduler.hasDirtyContentScan())
        assertNull(scheduler.pendingPriority())

        // Stale runnable must not trigger trailing dirty scan
        queued.removeAt(0).run()
        assertTrue(queued.isEmpty())
    }

    @Test
    fun mediumPriority_doesNotPreemptPendingOrInFlightVerificationScan() {
        var verifyRan = false
        var mediumRan = false

        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 180L, isVerification = true) { _, _ ->
            // MEDIUM arriving while verification is in flight must also be rejected
            assertFalse(scheduler.schedule(GuardScanPriority.MEDIUM, 120L) { _, _ -> mediumRan = true })
            verifyRan = true
        })
        val genVerify = scheduler.currentGeneration()

        assertFalse(scheduler.schedule(GuardScanPriority.MEDIUM, 200L) { _, _ -> mediumRan = true })
        assertEquals(genVerify, scheduler.currentGeneration())
        assertEquals(1, queued.size)

        queued.removeAt(0).run()
        assertTrue(verifyRan)
        assertFalse(mediumRan)
    }

    @Test
    fun mediumPriority_preemptsLow_butNeverPreemptsPendingOrInFlightHighClickScan() {
        assertTrue(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> })
        val genLow = scheduler.currentGeneration()
        assertTrue(scheduler.schedule(GuardScanPriority.MEDIUM, 200L) { _, _ -> })
        assertTrue(scheduler.currentGeneration() > genLow)
        assertEquals(GuardScanPriority.MEDIUM, scheduler.pendingPriority())
        queued.removeAt(0).run()
        queued.removeAt(0).run()

        // Pending HIGH click scan must NOT be preempted by MEDIUM (onCapabilitiesSynced / scroll)
        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 0L, isVerification = false) { _, _ ->
            assertFalse(scheduler.schedule(GuardScanPriority.MEDIUM, 120L) { _, _ -> })
        })
        val genHigh = scheduler.currentGeneration()
        assertFalse(scheduler.schedule(GuardScanPriority.MEDIUM, 200L) { _, _ -> })
        assertEquals(genHigh, scheduler.currentGeneration())
        assertEquals(GuardScanPriority.HIGH, scheduler.pendingPriority())
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
    }

    @Test
    fun nonVerificationHigh_neverPreemptsPendingOrInFlightVerificationScan() {
        var verifyRan = false
        var strayHighRan = false

        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 180L, isVerification = true) { _, _ ->
            assertFalse(scheduler.schedule(GuardScanPriority.HIGH, 0L, isVerification = false) { _, _ -> strayHighRan = true })
            verifyRan = true
        })
        val genVerify = scheduler.currentGeneration()

        assertFalse(scheduler.schedule(GuardScanPriority.HIGH, 0L, isVerification = false) { _, _ -> strayHighRan = true })
        assertEquals(genVerify, scheduler.currentGeneration())
        assertEquals(1, queued.size)

        queued.removeAt(0).run()
        assertTrue(verifyRan)
        assertFalse(strayHighRan)
    }

    @Test
    fun trailingDirtySlot_isNotResurrectedWhenInvalidatedMidExecution() {
        var lowRuns = 0
        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 0L) { _, _ ->
            assertFalse(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> lowRuns++ })
            // Invalidate while active task is still running -> trailing LOW must NOT resurrect in finally
            scheduler.invalidateAll(resetLowDebounce = true)
        })
        queued.removeAt(0).run()

        assertEquals(0, lowRuns)
        assertTrue(queued.isEmpty())
        assertFalse(scheduler.hasPendingScan())
        assertFalse(scheduler.hasDirtyContentScan())
    }

    @Test
    fun allowPreemptVerification_letsSecurityScreenTransitionRun() {
        var securityRan = false
        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 180L, isVerification = true) { _, _ -> })
        assertTrue(
            scheduler.schedule(
                GuardScanPriority.HIGH,
                0L,
                isVerification = false,
                allowPreemptVerification = true
            ) { _, _ -> securityRan = true }
        )
        assertEquals(2, queued.size)
        // Stale verification runnable must no-op cleanly
        queued.removeAt(0).run()
        queued.removeAt(0).run()
        assertTrue(securityRan)
    }

    @Test
    fun executorOverrideThrowing_clearsPendingState() {
        scheduler.executorOverride = { throw IllegalStateException("boom") }
        var threw = false
        try {
            scheduler.schedule(GuardScanPriority.HIGH, 0L) { _, _ -> }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(scheduler.hasPendingScan())
        assertNull(scheduler.pendingPriority())
    }

    @Test
    fun lowPriority_debouncesRapidEnqueuesWhenIdle_andHighPreemptsLow() {
        assertTrue(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> })
        queued.removeAt(0).run()

        fakeNowMs += 100L
        assertFalse(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> })
        assertTrue(queued.isEmpty())

        fakeNowMs += 250L
        assertTrue(scheduler.schedule(GuardScanPriority.LOW, 300L) { _, _ -> })
        val genLow = scheduler.currentGeneration()
        assertTrue(scheduler.schedule(GuardScanPriority.HIGH, 0L) { _, _ -> })
        assertTrue(scheduler.currentGeneration() > genLow)
        assertEquals(GuardScanPriority.HIGH, scheduler.pendingPriority())
    }
}
