package com.drmohammed.antiporn.provisioning.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

class AdbLoopbackPortProberTest {

    @Test
    fun probeOpenCandidatePorts_wirelessAdbDisabled_returnsEmpty() = runBlocking {
        val ctx = FakeProvisioningContext()
        var openerCalls = 0
        val result = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            wirelessAdbEnabledChecker = { false },
            lastPortProvider = { 41111 },
            portOpener = { _, _ -> openerCalls++; true },
            portRange = 40000..40020
        )
        assertTrue(result.isEmpty())
        assertEquals(0, openerCalls)
    }

    @Test
    fun probeOpenCandidatePorts_lastPortFirstAndExcludedPortSkipped() = runBlocking {
        val ctx = FakeProvisioningContext()
        val probed = mutableListOf<Int>()
        val result = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            excludedPorts = setOf(40002),
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 40005 },
            portOpener = { port, _ ->
                synchronized(probed) { probed += port }
                port == 40005 || port == 40002 || port == 40003
            },
            clockMs = { System.nanoTime() / 1_000_000L },
            portRange = 40001..40006,
            maxConcurrency = 1
        )
        assertEquals(40005, probed.first())
        assertEquals(40005, result.first())
        assertTrue(result.contains(40003))
        assertTrue(40002 !in result && 40002 !in probed)
    }

    @Test
    fun probeOpenCandidatePorts_capsConcurrencyAtMax() = runBlocking {
        val ctx = FakeProvisioningContext()
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)

        AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 0 },
            portOpener = { _, _ ->
                val now = inFlight.incrementAndGet()
                peak.accumulateAndGet(now, ::maxOf)
                delay(15L)
                inFlight.decrementAndGet()
                false
            },
            clockMs = { System.nanoTime() / 1_000_000L },
            portRange = 40000..40220,
            maxConcurrency = 128
        )

        assertTrue("Peak concurrency (${peak.get()}) must be <= ${AdbLoopbackPortProber.MAX_CONCURRENCY}", peak.get() <= AdbLoopbackPortProber.MAX_CONCURRENCY)
        assertTrue("Expected concurrent probes", peak.get() > 1)
    }

    @Test
    fun probeOpenCandidatePorts_emfileStopsScanAndPreservesDiscoveredPorts() = runBlocking {
        val ctx = FakeProvisioningContext()
        val calls = AtomicInteger(0)
        val result = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 40000 },
            portOpener = { port, _ ->
                calls.incrementAndGet()
                when {
                    port == 40000 -> true
                    port == 40001 -> true
                    port == 40002 -> throw IOException("socket failed: EMFILE (Too many open files)")
                    else -> false
                }
            },
            clockMs = { System.nanoTime() / 1_000_000L },
            portRange = 40001..40050,
            maxConcurrency = 1
        )
        assertEquals(listOf(40000, 40001), result)
        assertEquals("Scan must stop immediately on EMFILE", 3, calls.get())
    }

    @Test
    fun probeOpenCandidatePorts_budgetReservesDpmTimeAndAllowsQuickLastPortAboveOneSecond() = runBlocking {
        val ctx = FakeProvisioningContext()
        assertEquals(0L, AdbLoopbackPortProber.resolveProbeBudgetMs(AdbLoopbackPortProber.MIN_RESERVE_FOR_DPM_MS))
        assertEquals(0L, AdbLoopbackPortProber.resolveProbeBudgetMs(2_000L))
        assertEquals(3_000L, AdbLoopbackPortProber.resolveProbeBudgetMs(AdbLoopbackPortProber.MIN_RESERVE_FOR_DPM_MS + 3_000L))

        val probedLowBudget = mutableListOf<Int>()
        val quickRes = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            remainingBudgetMs = 2_000L,
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 45555 },
            portOpener = { port, _ ->
                probedLowBudget += port
                port == 45555
            },
            clockMs = { System.nanoTime() / 1_000_000L },
            portRange = 40000..40020
        )
        assertEquals(listOf(45555), quickRes)
        assertEquals(listOf(45555), probedLowBudget)

        var tooLowCalls = 0
        val tooLowRes = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            remainingBudgetMs = 900L,
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 45555 },
            portOpener = { _, _ -> tooLowCalls++; true },
            portRange = 40000..40020
        )
        assertTrue(tooLowRes.isEmpty())
        assertEquals(0, tooLowCalls)

        assertEquals(
            4_500L,
            AdbLoopbackPortProber.resolveProbeBudgetMs(remainingBudgetMs = 8_000L, maxScanDurationMs = 6_000L, reserveBudgetMs = 3_500L)
        )

        var zeroMaxCalls = 0
        val zeroMaxRes = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            remainingBudgetMs = 5_000L,
            maxScanDurationMs = 0L,
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 45555 },
            portOpener = { _, _ -> zeroMaxCalls++; true },
            portRange = 40000..40020
        )
        assertTrue(zeroMaxRes.isEmpty())
        assertEquals(0, zeroMaxCalls)
    }

    @Test
    fun probeOpenCandidatePorts_securityExceptionStopsScan() = runBlocking {
        val ctx = FakeProvisioningContext()
        val calls = AtomicInteger(0)
        val result = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 0 },
            portOpener = { _, _ ->
                calls.incrementAndGet()
                throw SecurityException("socket blocked by OEM")
            },
            clockMs = { System.nanoTime() / 1_000_000L },
            portRange = 40001..40020,
            maxConcurrency = 1
        )
        assertTrue(result.isEmpty())
        assertEquals(1, calls.get())
    }

    @Test
    fun probeOpenCandidatePorts_consecutiveSocketTimeoutsStopEarlyAndPreserveDiscoveredPorts() = runBlocking {
        val ctx = FakeProvisioningContext()
        val calls = AtomicInteger(0)
        val result = AdbLoopbackPortProber.probeOpenCandidatePorts(
            context = ctx,
            wirelessAdbEnabledChecker = { true },
            lastPortProvider = { 40000 },
            portOpener = { port, _ ->
                calls.incrementAndGet()
                when {
                    port == 40000 -> true
                    port == 40001 -> true
                    port == 40002 -> false // non-timeout closed resets streak
                    else -> throw SocketTimeoutException("connect timed out")
                }
            },
            clockMs = { System.nanoTime() / 1_000_000L },
            portRange = 40001..40200,
            maxConcurrency = 1
        )
        assertEquals(listOf(40000, 40001), result)
        assertEquals(
            "Scan must stop right after MAX_CONSECUTIVE_TIMEOUTS consecutive timeouts",
            3 + AdbLoopbackPortProber.MAX_CONSECUTIVE_TIMEOUTS,
            calls.get()
        )
    }
}
