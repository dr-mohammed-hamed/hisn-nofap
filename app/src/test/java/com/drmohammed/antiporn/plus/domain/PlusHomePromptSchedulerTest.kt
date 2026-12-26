package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.data.PlusKeyValueStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class PlusHomePromptSchedulerTest {

    private class FakeKeyValueStore : PlusKeyValueStore {
        private val map = mutableMapOf<String, Any?>()
        override fun getString(key: String): String? = map[key] as? String
        override fun putString(key: String, value: String?) { map[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            map[key] as? Boolean ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun getLong(key: String, defaultValue: Long): Long =
            map[key] as? Long ?: defaultValue
        override fun putLong(key: String, value: Long) { map[key] = value }
    }

    private val cairoTz: TimeZone = TimeZone.getTimeZone("Africa/Cairo")

    private fun timeAt(year: Int, monthZeroBased: Int, day: Int, hour: Int = 12): Long {
        return Calendar.getInstance(cairoTz).apply {
            set(year, monthZeroBased, day, hour, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun `hidden before 24 hours after Device Owner activation`() {
        val activatedAt = timeAt(2026, Calendar.DECEMBER, 20, 12)
        val now = activatedAt + PlusHomePromptScheduler.INITIAL_DELAY_MS - 1_000L
        val state = PlusHomePromptScheduler.evaluate(
            isDeviceOwner = true,
            isPlusActive = false,
            hasPendingRequest = false,
            firstDoActivatedAtMs = activatedAt,
            nowMs = now,
            timeZone = cairoTz,
            initialDismissed = false,
            lastDismissedFridayKey = null
        )
        assertEquals(HomePlusPromptState.HIDDEN, state)
    }

    @Test
    fun `shows initial prompt at or after 24 hours when not dismissed`() {
        val activatedAt = timeAt(2026, Calendar.DECEMBER, 20, 12)
        val now = activatedAt + PlusHomePromptScheduler.INITIAL_DELAY_MS
        val state = PlusHomePromptScheduler.evaluate(
            isDeviceOwner = true,
            isPlusActive = false,
            hasPendingRequest = false,
            firstDoActivatedAtMs = activatedAt,
            nowMs = now,
            timeZone = cairoTz,
            initialDismissed = false,
            lastDismissedFridayKey = null
        )
        assertEquals(HomePlusPromptState.SHOW_INITIAL, state)
    }

    @Test
    fun `initial dismissed on non-Friday stays hidden`() {
        // 2026-12-22 is Tuesday
        val activatedAt = timeAt(2026, Calendar.DECEMBER, 20, 12)
        val tuesday = timeAt(2026, Calendar.DECEMBER, 22, 12)
        val state = PlusHomePromptScheduler.evaluate(
            isDeviceOwner = true,
            isPlusActive = false,
            hasPendingRequest = false,
            firstDoActivatedAtMs = activatedAt,
            nowMs = tuesday,
            timeZone = cairoTz,
            initialDismissed = true,
            lastDismissedFridayKey = null
        )
        assertEquals(HomePlusPromptState.HIDDEN, state)
    }

    @Test
    fun `dismissing initial prompt on a Friday does not double-show same Friday`() = runBlocking {
        // 2026-12-25 is Friday
        val activatedAt = timeAt(2026, Calendar.DECEMBER, 24, 10)
        val friday = timeAt(2026, Calendar.DECEMBER, 25, 12)
        var currentNow = friday
        val store = FakeKeyValueStore()
        val scheduler = PlusHomePromptScheduler(
            kvStore = store,
            firstDoActivatedAtMsProvider = { activatedAt },
            nowMsProvider = { currentNow },
            timeZoneProvider = { cairoTz }
        )

        assertEquals(
            HomePlusPromptState.SHOW_INITIAL,
            scheduler.evaluateCurrent(isDeviceOwner = true, isPlusActive = false, hasPendingRequest = false)
        )

        scheduler.dismissCurrentPrompt()

        // Same Friday later -> HIDDEN
        currentNow = timeAt(2026, Calendar.DECEMBER, 25, 18)
        assertEquals(
            HomePlusPromptState.HIDDEN,
            scheduler.evaluateCurrent(isDeviceOwner = true, isPlusActive = false, hasPendingRequest = false)
        )

        // Next Friday (2027-01-01) -> SHOW_FRIDAY
        currentNow = timeAt(2027, Calendar.JANUARY, 1, 12)
        assertEquals(
            HomePlusPromptState.SHOW_FRIDAY,
            scheduler.evaluateCurrent(isDeviceOwner = true, isPlusActive = false, hasPendingRequest = false)
        )

        // Dismiss next Friday -> HIDDEN
        scheduler.dismissCurrentPrompt()
        assertEquals(
            HomePlusPromptState.HIDDEN,
            scheduler.evaluateCurrent(isDeviceOwner = true, isPlusActive = false, hasPendingRequest = false)
        )
    }

    @Test
    fun `hidden when not Device Owner, Plus active, or pending request`() {
        val activatedAt = timeAt(2026, Calendar.DECEMBER, 20, 12)
        val friday = timeAt(2026, Calendar.DECEMBER, 25, 12)

        assertEquals(
            HomePlusPromptState.HIDDEN,
            PlusHomePromptScheduler.evaluate(
                isDeviceOwner = false, isPlusActive = false, hasPendingRequest = false,
                firstDoActivatedAtMs = activatedAt, nowMs = friday, timeZone = cairoTz,
                initialDismissed = false, lastDismissedFridayKey = null
            )
        )
        assertEquals(
            HomePlusPromptState.HIDDEN,
            PlusHomePromptScheduler.evaluate(
                isDeviceOwner = true, isPlusActive = true, hasPendingRequest = false,
                firstDoActivatedAtMs = activatedAt, nowMs = friday, timeZone = cairoTz,
                initialDismissed = false, lastDismissedFridayKey = null
            )
        )
        assertEquals(
            HomePlusPromptState.HIDDEN,
            PlusHomePromptScheduler.evaluate(
                isDeviceOwner = true, isPlusActive = false, hasPendingRequest = true,
                firstDoActivatedAtMs = activatedAt, nowMs = friday, timeZone = cairoTz,
                initialDismissed = false, lastDismissedFridayKey = null
            )
        )
    }

    @Test
    fun `hidden on invalid timestamps or clock rollback and dismiss returns commit result`() = runBlocking {
        val activatedAt = timeAt(2026, Calendar.DECEMBER, 20, 12)
        assertEquals(
            HomePlusPromptState.HIDDEN,
            PlusHomePromptScheduler.evaluate(
                isDeviceOwner = true, isPlusActive = false, hasPendingRequest = false,
                firstDoActivatedAtMs = 0L, nowMs = activatedAt + PlusHomePromptScheduler.INITIAL_DELAY_MS,
                timeZone = cairoTz, initialDismissed = false, lastDismissedFridayKey = null
            )
        )
        assertEquals(
            HomePlusPromptState.HIDDEN,
            PlusHomePromptScheduler.evaluate(
                isDeviceOwner = true, isPlusActive = false, hasPendingRequest = false,
                firstDoActivatedAtMs = activatedAt, nowMs = 0L,
                timeZone = cairoTz, initialDismissed = false, lastDismissedFridayKey = null
            )
        )
        assertEquals(
            HomePlusPromptState.HIDDEN,
            PlusHomePromptScheduler.evaluate(
                isDeviceOwner = true, isPlusActive = false, hasPendingRequest = false,
                firstDoActivatedAtMs = activatedAt, nowMs = activatedAt - 86_400_000L,
                timeZone = cairoTz, initialDismissed = false, lastDismissedFridayKey = null
            )
        )

        val failingStore = object : PlusKeyValueStore {
            override fun getString(key: String): String? = null
            override fun putString(key: String, value: String?) {}
            override fun getBoolean(key: String, defaultValue: Boolean): Boolean = defaultValue
            override fun putBoolean(key: String, value: Boolean) {}
            override fun getLong(key: String, defaultValue: Long): Long = defaultValue
            override fun putLong(key: String, value: Long) {}
            override fun commitBatch(entries: Map<String, Any?>): Boolean = false
        }
        val scheduler = PlusHomePromptScheduler(
            kvStore = failingStore,
            firstDoActivatedAtMsProvider = { activatedAt },
            nowMsProvider = { activatedAt + PlusHomePromptScheduler.INITIAL_DELAY_MS },
            timeZoneProvider = { cairoTz }
        )
        assertEquals(false, scheduler.dismissCurrentPrompt())
    }
}
