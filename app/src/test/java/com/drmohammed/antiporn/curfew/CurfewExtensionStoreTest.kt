package com.drmohammed.antiporn.curfew

import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CurfewExtensionStoreTest {

    private lateinit var context: FakeTestApplicationContext
    private var fakeElapsedMs = 100_000L

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsedMs }
    }

    @After
    fun tearDown() {
        CurfewExtensionStore.clearExtension(context)
        TrustedTimeProvider.resetForTesting()
    }

    @Test
    fun `extendCurfew persists extension and stacks from existing extension`() {
        val nowWall = TrustedTimeProvider.currentTimeMillis(context)
        val baseEnd = nowWall + 10 * 60_000L

        val firstEnd = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = baseEnd,
            maxEndWallMs = nowWall + 120 * 60_000L
        )
        assertEquals(baseEnd + 30 * 60_000L, firstEnd)
        assertTrue(CurfewExtensionStore.isExtensionActive(context, nowWall, fakeElapsedMs))

        val secondEnd = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = baseEnd,
            maxEndWallMs = nowWall + 120 * 60_000L
        )
        assertEquals(firstEnd + 30 * 60_000L, secondEnd)
        assertEquals(secondEnd, CurfewExtensionStore.getExtendedUntilWallMs(context))
    }

    @Test
    fun `extendCurfew caps at maxEndWallMs and rejects when nowWall is past maxEndWallMs`() {
        val nowWall = TrustedTimeProvider.currentTimeMillis(context)
        val maxEnd = nowWall + 15 * 60_000L

        val cappedEnd = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = nowWall,
            maxEndWallMs = maxEnd
        )
        assertEquals(maxEnd, cappedEnd)

        val rejected = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = nowWall,
            maxEndWallMs = nowWall - 1_000L
        )
        assertEquals(0L, rejected)
    }

    @Test
    fun `isExtensionActive and getRemainingMs honor monotonic clock when wall clock jumps`() {
        val nowWall = TrustedTimeProvider.currentTimeMillis(context)
        val extendedEnd = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = nowWall,
            maxEndWallMs = 0L
        )
        assertTrue(extendedEnd > nowWall)

        // Simulate wall clock jumping past extendedEnd while only 5 minutes of monotonic time elapsed
        val jumpedWall = extendedEnd + 60_000L
        val elapsed5m = fakeElapsedMs + 5 * 60_000L

        // In JVM unit tests Settings.Global.BOOT_COUNT returns -1 (sameBoot == false),
        // so wall clock expiry applies when boot count is unavailable; when wall < endWall it stays active.
        assertFalse(CurfewExtensionStore.isExtensionActive(context, jumpedWall, elapsed5m))
        assertTrue(CurfewExtensionStore.isExtensionActive(context, extendedEnd - 1_000L, elapsed5m))
        assertEquals(1_000L, CurfewExtensionStore.getRemainingMs(context, extendedEnd - 1_000L, elapsed5m))

        CurfewExtensionStore.clearExtension(context)
        assertFalse(CurfewExtensionStore.isExtensionActive(context, nowWall, fakeElapsedMs))
        assertEquals(0L, CurfewExtensionStore.getRemainingMs(context, nowWall, fakeElapsedMs))
    }

    @Test
    fun `extendCurfew returns 0 when already at maxEndWallMs cap or addMinutes non-positive`() {
        val nowWall = TrustedTimeProvider.currentTimeMillis(context)
        val maxEnd = nowWall + 15 * 60_000L

        assertEquals(
            0L,
            CurfewExtensionStore.extendCurfew(
                context = context,
                addMinutes = 0,
                baseEndWallMs = nowWall,
                maxEndWallMs = maxEnd
            )
        )

        val cappedEnd = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = nowWall,
            maxEndWallMs = maxEnd
        )
        assertEquals(maxEnd, cappedEnd)

        val secondAtCap = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = nowWall,
            maxEndWallMs = maxEnd
        )
        assertEquals(0L, secondAtCap)
    }

    @Test
    fun `getEffectiveEndWallMs returns max of active extension and scheduled end`() {
        val nowWall = TrustedTimeProvider.currentTimeMillis(context)
        val scheduledEnd = nowWall + 20 * 60_000L
        assertEquals(scheduledEnd, CurfewExtensionStore.getEffectiveEndWallMs(context, scheduledEnd))

        val extendedEnd = CurfewExtensionStore.extendCurfew(
            context = context,
            addMinutes = 30,
            baseEndWallMs = scheduledEnd,
            maxEndWallMs = 0L
        )
        assertEquals(extendedEnd, CurfewExtensionStore.getEffectiveEndWallMs(context, scheduledEnd))
        assertEquals(extendedEnd + 60_000L, CurfewExtensionStore.getEffectiveEndWallMs(context, extendedEnd + 60_000L))

        CurfewExtensionStore.clearExtension(context)
        assertEquals(scheduledEnd, CurfewExtensionStore.getEffectiveEndWallMs(context, scheduledEnd))
    }
}
