package com.drmohammed.antiporn.ai.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class InferenceBitmapPoolTest {

    @Test
    fun copyRgbaToArgb_respectsPaddedRowStrideAndPixelStride() {
        val width = 4
        val height = 3
        val pixelStride = 4
        val rowStride = width * pixelStride + 12 // padded rowStride > width * pixelStride
        val buf = ByteBuffer.allocateDirect(rowStride * height)

        for (y in 0 until height) {
            val rowStart = y * rowStride
            for (x in 0 until width) {
                val pos = rowStart + x * pixelStride
                buf.put(pos, (x * 10 + 1).toByte())
                buf.put(pos + 1, (y * 20 + 2).toByte())
                buf.put(pos + 2, (x + y + 3).toByte())
                buf.put(pos + 3, 255.toByte())
            }
        }
        buf.rewind()

        val outPixels = IntArray(width * height)
        val rowBytes = ByteArray(rowStride)
        InferenceBitmapPool.copyRgbaToArgb(
            buffer = buf,
            outPixels = outPixels,
            rowBytes = rowBytes,
            offsetX = 0,
            offsetY = 0,
            width = width,
            height = height,
            pixelStride = pixelStride,
            rowStride = rowStride
        )

        // Verify bottom-right pixel across padded rows.
        val idx = (height - 1) * width + (width - 1)
        val argb = outPixels[idx]
        assertEquals(255, (argb ushr 24) and 0xFF)
        assertEquals((width - 1) * 10 + 1, (argb ushr 16) and 0xFF)
        assertEquals((height - 1) * 20 + 2, (argb ushr 8) and 0xFF)
        assertEquals((width - 1) + (height - 1) + 3, argb and 0xFF)
    }

    @Test
    fun ownedSnapshot_singleReleaseIsIdempotentAndWorkerIsolationTracksMultipleWorkers() {
        val releaseCalls = AtomicInteger(0)
        val snapshot = InferenceBitmapPool.OwnedSnapshot(
            bitmap = null,
            width = 416,
            height = 924,
            workerId = 1L,
            onRelease = { releaseCalls.incrementAndGet() }
        )
        assertFalse(snapshot.isReleased())
        snapshot.release()
        snapshot.release()
        assertTrue(snapshot.isReleased())
        assertEquals(1, releaseCalls.get())

        val pool = InferenceBitmapPool()
        pool.markWorkerIsolated(1L)
        pool.markWorkerIsolated(3L)
        assertTrue(pool.isWorkerIsolated(1L))
        assertFalse(pool.isWorkerIsolated(2L))
        assertTrue(pool.isWorkerIsolated(3L))
        pool.recycleAll()
        assertTrue("recycleAll must preserve isolatedWorkerIds", pool.isWorkerIsolated(1L))
        assertTrue("recycleAll must preserve isolatedWorkerIds", pool.isWorkerIsolated(3L))
    }

    @Test
    fun acquireOwnedSnapshotFromBuffer_rejectsInvalidPixelStrideDimensionsAndRowStride() {
        val pool = InferenceBitmapPool()
        val buf = ByteBuffer.allocateDirect(64)

        assertNull(pool.acquireOwnedSnapshotFromBuffer(buf, width = 4, height = 4, rowStride = 16, pixelStride = 0, workerId = 1L))
        assertNull(pool.acquireOwnedSnapshotFromBuffer(buf, width = 4, height = 4, rowStride = 16, pixelStride = 2, workerId = 1L))
        assertNull(pool.acquireOwnedSnapshotFromBuffer(buf, width = 4, height = 4, rowStride = 20, pixelStride = 5, workerId = 1L))
        assertNull(pool.acquireOwnedSnapshotFromBuffer(buf, width = 4, height = 4, rowStride = 12, pixelStride = 4, workerId = 1L))
        assertNull(
            pool.acquireOwnedSnapshotFromBuffer(
                buf,
                width = InferenceBitmapPool.MAX_SNAPSHOT_DIM + 1,
                height = 4,
                rowStride = (InferenceBitmapPool.MAX_SNAPSHOT_DIM + 1) * 4,
                pixelStride = 4,
                workerId = 1L
            )
        )
    }

    @Test
    fun recycleAll_incrementsEpochPreservesIsolatedWorkersAndPreventsStaleEpochRePool() {
        val pool = InferenceBitmapPool()
        val epochBeforeRecycle = pool.currentPoolEpoch()
        pool.markWorkerIsolated(10L)

        pool.recycleAll()

        assertEquals(epochBeforeRecycle + 1L, pool.currentPoolEpoch())
        assertTrue(pool.isWorkerIsolated(10L))

        val staleHealthyDisposition = pool.releaseSnapshotBitmap(
            bitmap = null,
            workerId = 20L,
            snapshotEpoch = epochBeforeRecycle
        )
        assertEquals(
            InferenceBitmapPool.SnapshotReleaseDisposition.RECYCLE_STALE_OR_FULL,
            staleHealthyDisposition
        )
        assertEquals(0, pool.pooledSlotCount())

        val staleIsolatedDisposition = pool.releaseSnapshotBitmap(
            bitmap = null,
            workerId = 10L,
            snapshotEpoch = epochBeforeRecycle
        )
        assertEquals(
            InferenceBitmapPool.SnapshotReleaseDisposition.ABANDON_ISOLATED,
            staleIsolatedDisposition
        )

        val currentHealthyDisposition = pool.releaseSnapshotBitmap(
            bitmap = null,
            workerId = 20L,
            snapshotEpoch = pool.currentPoolEpoch()
        )
        assertEquals(
            InferenceBitmapPool.SnapshotReleaseDisposition.RETURN_TO_POOL,
            currentHealthyDisposition
        )
    }
}
