package com.drmohammed.antiporn.ai.core.pipeline

import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CropDHashCacheTest {

    private fun det(conf: Float) = listOf(
        HalalifyDetection(
            isFemale = true,
            confidence = conf,
            boundingBox = HalalifyDetection.createRectF(0.1f, 0.2f, 0.5f, 0.8f)
        )
    )

    @Test
    fun testComputeDHashFromPixels_horizontalGradientProducesDistinctHash() {
        val w = 90
        val h = 80
        val pixels = IntArray(w * h)
        // Bright on left, dark on right -> all horizontal comparisons left > right -> all 64 bits set (-1L)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val gray = ((w - 1 - x) * 255) / (w - 1)
                pixels[y * w + x] = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
            }
        }
        val hash = CropDHashCache.computeDHashFromPixels(pixels, w, h, 0, 0, w, h)
        assertEquals(-1L, hash)
    }

    @Test
    fun testLookup_matchesWithinHammingDistance4And15PercentAspectRatio() {
        val cache = CropDHashCache()
        val baseHash = 0x0F0F_0F0F_0F0F_0F0FL
        val expected = det(0.91f)
        cache.put(baseHash, cropWidth = 200, cropHeight = 400, detections = expected, nowMs = 1_000L)

        // Exact match
        assertEquals(expected, cache.lookup(baseHash, 200, 400, nowMs = 2_000L))

        // 4-bit flip -> must match
        val fourBitsFlipped = baseHash xor 0x0000_0000_0000_000FL
        assertEquals(4, CropDHashCache.hammingDistance(baseHash, fourBitsFlipped))
        assertEquals(expected, cache.lookup(fourBitsFlipped, 210, 400, nowMs = 2_500L))

        // 5-bit flip -> must NOT match
        val fiveBitsFlipped = baseHash xor 0x0000_0000_0000_001FL
        assertNull(cache.lookup(fiveBitsFlipped, 200, 400, nowMs = 2_500L))

        // Aspect ratio differs by > 15% (200x400 aspect 0.5 vs 300x400 aspect 0.75 -> diff 33%) -> must NOT match
        assertNull(cache.lookup(baseHash, 300, 400, nowMs = 2_500L))
    }

    @Test
    fun testLookup_expiresAfterTtlAndEvictsLeastRecentlyUsedOver32Entries() {
        val cache = CropDHashCache(maxEntries = 32, ttlMs = 8_000L)
        cache.put(1L, 100, 100, det(0.8f), nowMs = 1_000L)

        assertNotNull(cache.lookup(1L, 100, 100, nowMs = 9_000L)) // 8000ms elapsed == still valid
        assertNull(cache.lookup(1L, 100, 100, nowMs = 9_001L)) // > 8000ms expired

        cache.clear()
        // Insert 32 distinct hashes with guaranteed Hamming distance >= 8 from each other
        for (i in 0 until 32) {
            val spreadHash = i.toLong() * 0x0101_0101_0101_0101L
            cache.put(spreadHash, 100, 100, det(0.5f + i * 0.01f), nowMs = 10_000L)
        }
        assertEquals(32, cache.size())

        // Touch entry 0 so entry 1 becomes LRU
        val hash0 = 0L
        assertNotNull(cache.lookup(hash0, 100, 100, nowMs = 10_500L))

        // Insert 33rd entry -> evicts entry 1, keeps entry 0
        val hash32 = 32L * 0x0101_0101_0101_0101L
        cache.put(hash32, 100, 100, det(0.99f), nowMs = 11_000L)
        assertEquals(32, cache.size())
        assertNotNull(cache.lookup(hash0, 100, 100, nowMs = 11_000L))
        val hash1 = 1L * 0x0101_0101_0101_0101L
        assertTrue(cache.lookup(hash1, 100, 100, nowMs = 11_000L) == null)
    }

    @Test
    fun testLookup_isolatesEntriesByCacheContextKey() {
        val cache = CropDHashCache()
        val hash = 0x1234_5678_9ABC_DEF0L
        val expected = det(0.88f)
        val keyA = CropDHashCache.CacheContextKey(
            sceneGenerationId = 1L,
            boundsKey = "0,0,1080,2400",
            sensitivity = "BALANCED",
            captureSource = "CLEAN_WINDOW"
        )
        cache.put(hash, 200, 400, expected, nowMs = 1_000L, contextKey = keyA)

        assertEquals(expected, cache.lookup(hash, 200, 400, nowMs = 1_500L, contextKey = keyA))
        assertNull(cache.lookup(hash, 200, 400, nowMs = 1_500L, contextKey = keyA.copy(sceneGenerationId = 2L)))
        assertNull(cache.lookup(hash, 200, 400, nowMs = 1_500L, contextKey = keyA.copy(boundsKey = "0,100,1080,2400")))
        assertNull(cache.lookup(hash, 200, 400, nowMs = 1_500L, contextKey = keyA.copy(sensitivity = "STRICT")))
        assertNull(cache.lookup(hash, 200, 400, nowMs = 1_500L, contextKey = keyA.copy(captureSource = "MEDIA_PROJECTION")))
    }
}
