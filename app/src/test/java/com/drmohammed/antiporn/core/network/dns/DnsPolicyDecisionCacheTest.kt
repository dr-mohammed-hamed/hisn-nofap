package com.drmohammed.antiporn.core.network.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DnsPolicyDecisionCacheTest {

    @Test
    fun getReturnsCachedActionOnMatchingGenerationAndBinaryCount() {
        val cache = DnsPolicyDecisionCache(maxEntries = 4)
        var policyGen = 1L
        var binaryCount = 100

        assertTrue(
            cache.putIfGenerationMatches(
                normalizedQName = "example.com",
                action = DnsPolicyEvaluator.PolicyAction.Pass,
                expectedPolicyGeneration = policyGen,
                expectedBinaryEntriesCount = binaryCount,
                currentPolicyGenerationProvider = { policyGen },
                currentBinaryEntriesCountProvider = { binaryCount }
            )
        )
        assertSame(
            DnsPolicyEvaluator.PolicyAction.Pass,
            cache.get("example.com", expectedPolicyGeneration = 1L, expectedBinaryEntriesCount = 100)
        )

        assertTrue(
            cache.putIfGenerationMatches(
                normalizedQName = "blocked.example",
                action = DnsPolicyEvaluator.PolicyAction.BlockCustom,
                expectedPolicyGeneration = policyGen,
                expectedBinaryEntriesCount = binaryCount,
                currentPolicyGenerationProvider = { policyGen },
                currentBinaryEntriesCountProvider = { binaryCount }
            )
        )
        assertSame(
            DnsPolicyEvaluator.PolicyAction.BlockCustom,
            cache.get("blocked.example", expectedPolicyGeneration = 1L, expectedBinaryEntriesCount = 100)
        )
    }

    @Test
    fun policyGenerationBumpImmediatelyInvalidatesStalePassDecision() {
        val cache = DnsPolicyDecisionCache(maxEntries = 8)
        var policyGen = 5L
        val binaryCount = 500

        assertTrue(
            cache.putIfGenerationMatches(
                normalizedQName = "social.example.com",
                action = DnsPolicyEvaluator.PolicyAction.Pass,
                expectedPolicyGeneration = 5L,
                expectedBinaryEntriesCount = binaryCount,
                currentPolicyGenerationProvider = { policyGen },
                currentBinaryEntriesCountProvider = { binaryCount }
            )
        )
        assertSame(
            DnsPolicyEvaluator.PolicyAction.Pass,
            cache.get("social.example.com", expectedPolicyGeneration = 5L, expectedBinaryEntriesCount = binaryCount)
        )

        policyGen = 6L
        assertNull(
            "Policy generation change must invalidate stale Pass entry immediately",
            cache.get("social.example.com", expectedPolicyGeneration = 6L, expectedBinaryEntriesCount = binaryCount)
        )
        assertEquals(0, cache.size())

        // Stale in-flight writer with old generation must be rejected
        assertFalse(
            cache.putIfGenerationMatches(
                normalizedQName = "social.example.com",
                action = DnsPolicyEvaluator.PolicyAction.Pass,
                expectedPolicyGeneration = 5L,
                expectedBinaryEntriesCount = binaryCount,
                currentPolicyGenerationProvider = { policyGen },
                currentBinaryEntriesCountProvider = { binaryCount }
            )
        )
        assertEquals(0, cache.size())
    }

    @Test
    fun binaryFilterEntriesCountChangeImmediatelyInvalidatesPreInitPass() {
        val cache = DnsPolicyDecisionCache(maxEntries = 8)
        val policyGen = 1L
        var binaryCount = 0

        assertTrue(
            cache.putIfGenerationMatches(
                normalizedQName = "adult-in-bin.example",
                action = DnsPolicyEvaluator.PolicyAction.Pass,
                expectedPolicyGeneration = policyGen,
                expectedBinaryEntriesCount = 0,
                currentPolicyGenerationProvider = { policyGen },
                currentBinaryEntriesCountProvider = { binaryCount }
            )
        )
        assertSame(
            DnsPolicyEvaluator.PolicyAction.Pass,
            cache.get("adult-in-bin.example", expectedPolicyGeneration = policyGen, expectedBinaryEntriesCount = 0)
        )

        // BinaryDomainFilter finishes memory-mapping
        binaryCount = 120_000
        assertNull(
            "Pre-init Pass must be invalidated once BinaryDomainFilter loads",
            cache.get("adult-in-bin.example", expectedPolicyGeneration = policyGen, expectedBinaryEntriesCount = binaryCount)
        )
        assertEquals(0, cache.size())

        // Writer finishing with stale pre-init binary count must be rejected
        assertFalse(
            cache.putIfGenerationMatches(
                normalizedQName = "adult-in-bin.example",
                action = DnsPolicyEvaluator.PolicyAction.Pass,
                expectedPolicyGeneration = policyGen,
                expectedBinaryEntriesCount = 0,
                currentPolicyGenerationProvider = { policyGen },
                currentBinaryEntriesCountProvider = { binaryCount }
            )
        )
        assertEquals(0, cache.size())
    }

    @Test
    fun boundedLruEvictsLeastRecentlyUsedAndClearResetsCache() {
        val cache = DnsPolicyDecisionCache(maxEntries = 2)
        val gen = 1L
        val count = 10

        cache.putIfGenerationMatches("a.example", DnsPolicyEvaluator.PolicyAction.Pass, gen, count, { gen }, { count })
        cache.putIfGenerationMatches("b.example", DnsPolicyEvaluator.PolicyAction.BlockAds, gen, count, { gen }, { count })
        // Touch a.example so b.example becomes the least recently used
        assertSame(DnsPolicyEvaluator.PolicyAction.Pass, cache.get("a.example", gen, count))

        cache.putIfGenerationMatches("c.example", DnsPolicyEvaluator.PolicyAction.BlockPorn, gen, count, { gen }, { count })

        assertEquals(2, cache.size())
        assertSame(DnsPolicyEvaluator.PolicyAction.Pass, cache.get("a.example", gen, count))
        assertNull("Least recently used entry must be evicted", cache.get("b.example", gen, count))
        assertSame(DnsPolicyEvaluator.PolicyAction.BlockPorn, cache.get("c.example", gen, count))

        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache.get("a.example", gen, count))
    }

    @Test
    fun concurrentReadsWritesAndGenerationBumpsNeverThrowOrServeStalePass() {
        data class GenState(
            val policyGen: Long,
            val binaryCount: Int,
            val binaryLoadGen: Long,
            val isBlocked: Boolean
        )

        val cache = DnsPolicyDecisionCache(maxEntries = 32)
        val stateRef = AtomicReference(GenState(policyGen = 1L, binaryCount = 10, binaryLoadGen = 1L, isBlocked = false))
        val failure = AtomicReference<Throwable?>(null)
        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(6)
        val pool = Executors.newFixedThreadPool(6)

        try {
            // Mutator alternates between Pass and BlockPorn generations with monotonic policyGen & loadGen
            pool.execute {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (step in 2L..250L) {
                        val nextBlocked = (step % 2L) == 0L
                        stateRef.set(
                            GenState(
                                policyGen = step,
                                binaryCount = 10,
                                binaryLoadGen = step,
                                isBlocked = nextBlocked
                            )
                        )
                        Thread.yield()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }

            // Concurrent readers & writers under the shared generation tuple
            repeat(5) { workerIdx ->
                pool.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        repeat(1_000) { iter ->
                            val s = stateRef.get()
                            val domain = "host-${iter % 16}.example"
                            val expectedAction = if (s.isBlocked) {
                                DnsPolicyEvaluator.PolicyAction.BlockPorn
                            } else {
                                DnsPolicyEvaluator.PolicyAction.Pass
                            }
                            val cached = cache.get(domain, s.policyGen, s.binaryCount, s.binaryLoadGen)
                            if (cached != null && cached !== expectedAction) {
                                throw AssertionError(
                                    "Worker $workerIdx observed stale $cached instead of $expectedAction for $s"
                                )
                            }
                            cache.putIfGenerationMatches(
                                normalizedQName = domain,
                                action = expectedAction,
                                expectedPolicyGeneration = s.policyGen,
                                expectedBinaryEntriesCount = s.binaryCount,
                                currentPolicyGenerationProvider = { stateRef.get().policyGen },
                                currentBinaryEntriesCountProvider = { stateRef.get().binaryCount },
                                expectedBinaryLoadGeneration = s.binaryLoadGen,
                                currentBinaryLoadGenerationProvider = { stateRef.get().binaryLoadGen }
                            )
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue("Concurrent stress test timed out", doneLatch.await(15, TimeUnit.SECONDS))
            val err = failure.get()
            if (err != null) {
                throw err
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sameEntryCountBinaryDomainFilterReloadInvalidatesStalePass() {
        val fileA = createSinglePornEntryBinaryFilter("alpha-blocked.example")
        val fileB = createSinglePornEntryBinaryFilter("beta-blocked.example")
        val cache = DnsPolicyDecisionCache(maxEntries = 8)
        val policyGen = 1L

        try {
            assertTrue(BinaryDomainFilter.initForTesting(fileA))
            val countA = BinaryDomainFilter.getLoadedEntriesCount()
            val genA = BinaryDomainFilter.getLoadGeneration()
            assertEquals(1, countA)
            assertEquals(
                BinaryDomainFilter.FilterResult.NONE,
                BinaryDomainFilter.checkDomainWithSubdomains("beta-blocked.example")
            )

            assertTrue(
                cache.putIfGenerationMatches(
                    normalizedQName = "beta-blocked.example",
                    action = DnsPolicyEvaluator.PolicyAction.Pass,
                    expectedPolicyGeneration = policyGen,
                    expectedBinaryEntriesCount = countA,
                    currentPolicyGenerationProvider = { policyGen },
                    currentBinaryEntriesCountProvider = { BinaryDomainFilter.getLoadedEntriesCount() },
                    expectedBinaryLoadGeneration = genA,
                    currentBinaryLoadGenerationProvider = { BinaryDomainFilter.getLoadGeneration() }
                )
            )
            assertSame(
                DnsPolicyEvaluator.PolicyAction.Pass,
                cache.get("beta-blocked.example", policyGen, countA, genA)
            )

            // Reload with a different filter that still has the exact same entry count (1)
            assertTrue(BinaryDomainFilter.initForTesting(fileB))
            val countB = BinaryDomainFilter.getLoadedEntriesCount()
            val genB = BinaryDomainFilter.getLoadGeneration()
            assertEquals("Entry count must stay identical to exercise loadGeneration fence", countA, countB)
            assertTrue("loadGeneration must strictly increment on reload", genB > genA)
            assertEquals(
                BinaryDomainFilter.FilterResult.BLOCKED_PORN,
                BinaryDomainFilter.checkDomainWithSubdomains("beta-blocked.example")
            )

            assertNull(
                "Same-entry-count BinaryDomainFilter reload must invalidate stale Pass decision",
                cache.get("beta-blocked.example", policyGen, countB, genB)
            )
            assertEquals(0, cache.size())

            // Stale writer carrying the pre-reload loadGeneration must be rejected
            assertFalse(
                cache.putIfGenerationMatches(
                    normalizedQName = "beta-blocked.example",
                    action = DnsPolicyEvaluator.PolicyAction.Pass,
                    expectedPolicyGeneration = policyGen,
                    expectedBinaryEntriesCount = countA,
                    currentPolicyGenerationProvider = { policyGen },
                    currentBinaryEntriesCountProvider = { BinaryDomainFilter.getLoadedEntriesCount() },
                    expectedBinaryLoadGeneration = genA,
                    currentBinaryLoadGenerationProvider = { BinaryDomainFilter.getLoadGeneration() }
                )
            )
            assertEquals(0, cache.size())
        } finally {
            BinaryDomainFilter.resetForTesting()
            fileA.delete()
            fileB.delete()
        }
    }

    private fun createSinglePornEntryBinaryFilter(domain: String): File {
        val searchKey = BinaryDomainFilter.fnv1a64(domain) and -2L
        val taggedEntry = searchKey or 1L
        val bucket = ((searchKey ushr 56) and 0xFF).toInt()
        val buf = ByteBuffer.allocate(1040 + 8).order(ByteOrder.BIG_ENDIAN)
        buf.put('H'.code.toByte())
        buf.put('I'.code.toByte())
        buf.put('S'.code.toByte())
        buf.put('N'.code.toByte())
        buf.putInt(1) // version
        buf.putInt(1) // total entries
        for (i in 0..256) {
            buf.putInt(if (i <= bucket) 0 else 1)
        }
        buf.putLong(taggedEntry)
        val tmp = File.createTempFile("hisn_filter_test_", ".bin")
        tmp.writeBytes(buf.array())
        return tmp
    }
}
