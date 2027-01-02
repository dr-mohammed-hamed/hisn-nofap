package com.drmohammed.antiporn.watchdog

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityDriftWatcherTest {

    private val dummyContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
    }

    private data class RecordedA11yEvent(
        val action: String,
        val isSuccess: Boolean,
        val details: String?
    )

    private var simulatedLastConnectedAtMs: Long = -1L

    private fun invokeEvaluate(
        watcher: AccessibilityDriftWatcher,
        teardown: Boolean = false,
        intentionalDisable: Boolean = false,
        cloaked: Boolean = false,
        required: Boolean = true,
        alreadyEnabled: Boolean = false,
        canWriteSecure: Boolean = true,
        enableResult: Boolean = true,
        serviceConnectsAfterHeal: Boolean = true,
        lastServiceConnectedAtMs: () -> Long = { simulatedLastConnectedAtMs },
        onEnable: () -> Unit = {},
        recorded: MutableList<RecordedA11yEvent> = mutableListOf()
    ): Boolean {
        val healed = watcher.evaluateAndHeal(
            appContext = dummyContext,
            isTeardownInProgress = { teardown },
            isIntentionalDisableActive = { intentionalDisable },
            isCloaked = { cloaked },
            isAccessibilityRequired = { required },
            isServiceEnabledInSettings = { alreadyEnabled },
            canWriteSecureSettings = { canWriteSecure },
            lastServiceConnectedAtMs = lastServiceConnectedAtMs,
            enableSilently = {
                onEnable()
                enableResult
            },
            enableSilentlyRebind = {
                onEnable()
                enableResult
            },
            recordA11y = { _, action, ok, details ->
                recorded.add(RecordedA11yEvent(action, ok, details))
            }
        )
        if (healed && serviceConnectsAfterHeal) {
            simulatedLastConnectedAtMs = Long.MAX_VALUE
        }
        return healed
    }

    @Test
    fun evaluateAndHeal_respectsAllPolicyAndSafetyGuards() {
        var enableCalls = 0
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { 10_000L })

        assertFalse(invokeEvaluate(watcher, teardown = true, onEnable = { enableCalls++ }))
        assertFalse(invokeEvaluate(watcher, intentionalDisable = true, onEnable = { enableCalls++ }))
        assertFalse(invokeEvaluate(watcher, cloaked = true, onEnable = { enableCalls++ }))
        assertFalse(invokeEvaluate(watcher, required = false, onEnable = { enableCalls++ }))
        assertFalse(invokeEvaluate(watcher, alreadyEnabled = true, onEnable = { enableCalls++ }))
        assertFalse(invokeEvaluate(watcher, canWriteSecure = false, onEnable = { enableCalls++ }))

        assertEquals(0, enableCalls)
    }

    @Test
    fun evaluateAndHeal_skipsHealingWhenOnDemandStandbyIsActive() {
        var enableCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { 10_000L })

        val result = watcher.evaluateAndHeal(
            appContext = dummyContext,
            isOnDemandStandby = { true },
            enableSilently = {
                enableCalls++
                true
            },
            recordA11y = { _, action, ok, details ->
                recorded.add(RecordedA11yEvent(action, ok, details))
            }
        )

        assertFalse(result)
        assertEquals(0, enableCalls)
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun evaluateAndHeal_successfulHealInvokesEnableSilentlyAndRecordsSuccess() {
        var enableCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { 10_000L })

        val healed = invokeEvaluate(
            watcher = watcher,
            enableResult = true,
            onEnable = { enableCalls++ },
            recorded = recorded
        )

        assertTrue(healed)
        assertEquals(1, enableCalls)
        assertEquals(1, recorded.size)
        assertEquals("A11Y_DRIFT_FAST_HEAL", recorded[0].action)
        assertTrue(recorded[0].isSuccess)
    }

    @Test
    fun evaluateAndHeal_rateLimitsWithin1500msWindow() {
        var now = 10_000L
        var enableCalls = 0
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { now })

        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, enableCalls)

        now += 1_499L
        assertFalse(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, enableCalls)

        now += 1L
        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(2, enableCalls)
    }

    @Test
    fun evaluateAndHeal_enters60sBackoffAfterThreeFailuresWithin30s() {
        var now = 10_000L
        var enableCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { now })

        // Failure 1 at t=10_000
        assertFalse(
            invokeEvaluate(
                watcher = watcher,
                enableResult = false,
                onEnable = { enableCalls++ },
                recorded = recorded
            )
        )
        // Failure 2 at t=11_500
        now += 1_500L
        assertFalse(
            invokeEvaluate(
                watcher = watcher,
                enableResult = false,
                onEnable = { enableCalls++ },
                recorded = recorded
            )
        )
        // Failure 3 at t=13_000 -> triggers backoff
        now += 1_500L
        assertFalse(
            invokeEvaluate(
                watcher = watcher,
                enableResult = false,
                onEnable = { enableCalls++ },
                recorded = recorded
            )
        )

        assertEquals(3, enableCalls)
        assertEquals(
            listOf(
                "A11Y_DRIFT_FAST_HEAL",
                "A11Y_DRIFT_FAST_HEAL",
                "A11Y_DRIFT_FAST_HEAL",
                "A11Y_DRIFT_HEAL_BACKOFF"
            ),
            recorded.map { it.action }
        )
        assertFalse(recorded.last().isSuccess)

        // Suppressed at +59_999ms
        now += 59_999L
        assertFalse(
            invokeEvaluate(
                watcher = watcher,
                enableResult = true,
                onEnable = { enableCalls++ },
                recorded = recorded
            )
        )
        assertEquals(3, enableCalls)

        // Allowed and succeeds at +60_000ms
        now += 1L
        assertTrue(
            invokeEvaluate(
                watcher = watcher,
                enableResult = true,
                onEnable = { enableCalls++ },
                recorded = recorded
            )
        )
        assertEquals(4, enableCalls)
        assertEquals("A11Y_DRIFT_FAST_HEAL", recorded.last().action)
        assertTrue(recorded.last().isSuccess)
    }

    @Test
    fun evaluateAndHeal_prunesExpiredFailuresOutside30sWindow() {
        var now = 10_000L
        var enableCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { now })

        // Failure 1 at t=10_000
        assertFalse(invokeEvaluate(watcher, enableResult = false, onEnable = { enableCalls++ }, recorded = recorded))
        // Failure 2 at t=11_500
        now += 1_500L
        assertFalse(invokeEvaluate(watcher, enableResult = false, onEnable = { enableCalls++ }, recorded = recorded))

        // Failure 3 at +31_000ms after failure 2 (both prior failures expired beyond 30_000ms)
        now += 31_000L
        assertFalse(invokeEvaluate(watcher, enableResult = false, onEnable = { enableCalls++ }, recorded = recorded))

        assertEquals(3, enableCalls)
        assertFalse(recorded.any { it.action == "A11Y_DRIFT_HEAL_BACKOFF" })

        // Next call after rate limit (1500ms) must still execute (not in backoff)
        now += 1_500L
        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }, recorded = recorded))
        assertEquals(4, enableCalls)
    }

    @Test
    fun evaluateAndHeal_rejectsStaleGenerationAndResetsRateLimitAfterUnregister() {
        var now = 10_000L
        var enableCalls = 0
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { now })

        // First heal succeeds at gen 0
        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, enableCalls)

        // Stale gen value is rejected
        assertFalse(
            watcher.evaluateAndHeal(
                appContext = dummyContext,
                gen = -99L,
                isTeardownInProgress = { false },
                isIntentionalDisableActive = { false },
                isCloaked = { false },
                isAccessibilityRequired = { true },
                isServiceEnabledInSettings = { false },
                canWriteSecureSettings = { true },
                enableSilently = {
                    enableCalls++
                    true
                },
                recordA11y = { _, _, _, _ -> }
            )
        )
        assertEquals(1, enableCalls)

        // Unregister advances internal generation lazily without clearing inside healLock;
        // next evaluateAndHeal at same timestamp (within 1500ms) must reset rate-limit and run.
        watcher.unregister(dummyContext)
        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(2, enableCalls)
    }

    @Test
    fun evaluateAndHeal_returnsTrueCleanly_whenNotificationManagerIsNull() {
        val nullNotificationContext: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? = null
        }
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { 10_000L })

        val healed = watcher.evaluateAndHeal(
            appContext = nullNotificationContext,
            isTeardownInProgress = { false },
            isIntentionalDisableActive = { false },
            isCloaked = { false },
            isAccessibilityRequired = { true },
            isServiceEnabledInSettings = { false },
            canWriteSecureSettings = { true },
            enableSilently = { true },
            recordA11y = { _, _, _, _ -> }
        )

        assertTrue(healed)
    }

    @Test
    fun evaluateAndHeal_cancelsStaleNotifications_onlyWhenHealSucceeds() {
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { 10_000L })
        var cancelCalls = 0

        val failedHeal = watcher.evaluateAndHeal(
            appContext = dummyContext,
            isTeardownInProgress = { false },
            isIntentionalDisableActive = { false },
            isCloaked = { false },
            isAccessibilityRequired = { true },
            isServiceEnabledInSettings = { false },
            canWriteSecureSettings = { true },
            enableSilently = { false },
            cancelStaleNotifications = { cancelCalls++ },
            recordA11y = { _, _, _, _ -> }
        )
        assertFalse(failedHeal)
        assertEquals(0, cancelCalls)

        val watcher2 = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { 20_000L })
        val succeededHeal = watcher2.evaluateAndHeal(
            appContext = dummyContext,
            isTeardownInProgress = { false },
            isIntentionalDisableActive = { false },
            isCloaked = { false },
            isAccessibilityRequired = { true },
            isServiceEnabledInSettings = { false },
            canWriteSecureSettings = { true },
            enableSilently = { true },
            cancelStaleNotifications = { cancelCalls++ },
            recordA11y = { _, _, _, _ -> }
        )
        assertTrue(succeededHeal)
        assertEquals(1, cancelCalls)
    }

    @Test
    fun evaluateAndHeal_doubleDisableWithinRateLimitSchedulesSingleCoalescedRetryThatHeals() {
        var now = 10_000L
        var enableCalls = 0
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val watcher = AccessibilityDriftWatcher(
            isActiveGeneration = { true },
            clockMs = { now },
            scheduleRetry = { delayMs, action -> scheduled.add(delayMs to action) }
        )

        // First disable heals immediately at t=10_000
        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, enableCalls)
        assertTrue(scheduled.isEmpty())

        // Second disable at t=10_400 is rate-limited; schedules trailing retry for 1100ms
        now = 10_400L
        assertFalse(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, enableCalls)
        assertEquals(1, scheduled.size)
        assertEquals(1_100L, scheduled[0].first)

        // Third disable at t=10_900 coalesces into the same pending retry (no duplicate scheduled)
        now = 10_900L
        assertFalse(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, enableCalls)
        assertEquals(1, scheduled.size)

        // When the scheduled retry fires at t=11_500, it heals the service
        now = 11_500L
        scheduled[0].second.invoke()
        assertEquals(2, enableCalls)
    }

    @Test
    fun evaluateAndHeal_backoffSchedulesAtMostOnePostBackoffRetry() {
        var now = 10_000L
        var enableCalls = 0
        var enableResult = false
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val watcher = AccessibilityDriftWatcher(
            isActiveGeneration = { true },
            clockMs = { now },
            scheduleRetry = { delayMs, action -> scheduled.add(delayMs to action) }
        )

        // 3 consecutive failures trigger 60s backoff
        assertFalse(invokeEvaluate(watcher, enableResult = enableResult, onEnable = { enableCalls++ }))
        now += 1_500L
        assertFalse(invokeEvaluate(watcher, enableResult = enableResult, onEnable = { enableCalls++ }))
        now += 1_500L
        assertFalse(invokeEvaluate(watcher, enableResult = enableResult, onEnable = { enableCalls++ }))

        assertEquals(3, enableCalls)
        assertEquals(1, scheduled.size)
        assertEquals(AccessibilityDriftWatcher.BACKOFF_DURATION_MS, scheduled[0].first)

        // Additional drift events during backoff do NOT schedule another retry
        now += 10_000L
        assertFalse(invokeEvaluate(watcher, enableResult = enableResult, onEnable = { enableCalls++ }))
        now += 20_000L
        assertFalse(invokeEvaluate(watcher, enableResult = enableResult, onEnable = { enableCalls++ }))
        assertEquals(1, scheduled.size)
        assertEquals(3, enableCalls)

        // Post-backoff retry executes once at expiry; even if it fails, no infinite retry loop is scheduled
        now += 30_000L
        scheduled[0].second.invoke()
        assertEquals(4, enableCalls)
        assertEquals(1, scheduled.size)
    }

    @Test
    fun unregister_cancelsAndInvalidatesPendingRetry() {
        var now = 10_000L
        var enableCalls = 0
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val watcher = AccessibilityDriftWatcher(
            isActiveGeneration = { true },
            clockMs = { now },
            scheduleRetry = { delayMs, action -> scheduled.add(delayMs to action) }
        )

        // First heal succeeds; second call within rate limit schedules trailing retry
        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        now += 300L
        assertFalse(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, enableCalls)
        assertEquals(1, scheduled.size)

        // Unregister invalidates the pending retry so running it later safely no-ops
        watcher.unregister(dummyContext)
        now += 1_200L
        scheduled[0].second.invoke()
        assertEquals(1, enableCalls)
    }

    @Test
    fun evaluateAndHeal_persistentFailuresAfterFirstBackoffCycleDoNotLoopInfinitely() {
        var now = 10_000L
        var enableCalls = 0
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val watcher = AccessibilityDriftWatcher(
            isActiveGeneration = { true },
            clockMs = { now },
            scheduleRetry = { delayMs, action -> scheduled.add(delayMs to action) }
        )

        // First 3 failures enter backoff #1 and schedule 1 auto retry
        repeat(3) {
            assertFalse(invokeEvaluate(watcher, enableResult = false, onEnable = { enableCalls++ }))
            now += 1_500L
        }
        assertEquals(1, scheduled.size)

        // Post-backoff retry fires at expiry and fails; 2 more external events enter backoff #2
        now += AccessibilityDriftWatcher.BACKOFF_DURATION_MS
        scheduled[0].second.invoke()
        now += 1_500L
        assertFalse(invokeEvaluate(watcher, enableResult = false, onEnable = { enableCalls++ }))
        now += 1_500L
        assertFalse(invokeEvaluate(watcher, enableResult = false, onEnable = { enableCalls++ }))

        // Backoff #2 must NOT auto-schedule another retry (no infinite loop)
        assertEquals(6, enableCalls)
        assertEquals(1, scheduled.size)
    }

    @Test
    fun evaluateAndHeal_throwingSchedulerDoesNotWedgePendingRetry() {
        var now = 10_000L
        var shouldThrow = true
        var enableCalls = 0
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val watcher = AccessibilityDriftWatcher(
            isActiveGeneration = { true },
            clockMs = { now },
            scheduleRetry = { delayMs, action ->
                if (shouldThrow) throw IllegalStateException("scheduler boom")
                scheduled.add(delayMs to action)
            }
        )

        assertTrue(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        now += 300L
        assertFalse(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))

        // Because the previous throw rolled back pendingRetryRunnable, a later retry schedules cleanly
        shouldThrow = false
        now += 100L
        assertFalse(invokeEvaluate(watcher, enableResult = true, onEnable = { enableCalls++ }))
        assertEquals(1, scheduled.size)
    }

    @Test
    fun evaluateAndHeal_enters15mBackoffAfterThreeUnboundHealsAndTriggersOneRebindToggle() {
        var now = 10_000L
        var normalEnableCalls = 0
        var rebindEnableCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { now })

        fun runCall(): Boolean = watcher.evaluateAndHeal(
            appContext = dummyContext,
            isTeardownInProgress = { false },
            isIntentionalDisableActive = { false },
            isRebindToggleActive = { false },
            isCloaked = { false },
            isOnDemandStandby = { false },
            isAccessibilityRequired = { true },
            isServiceEnabledInSettings = { false },
            canWriteSecureSettings = { true },
            isServiceConnected = { false },
            lastServiceConnectedAtMs = { -1L },
            enableSilently = {
                normalEnableCalls++
                true
            },
            enableSilentlyRebind = {
                rebindEnableCalls++
                true
            },
            recordA11y = { _, action, ok, details ->
                recorded.add(RecordedA11yEvent(action, ok, details))
            }
        )

        // Heal 1 (normal) at t=10_000
        assertTrue(runCall())
        assertEquals(1, normalEnableCalls)
        assertEquals(0, rebindEnableCalls)

        // Heal 2 after rate-limit window (unverifiedCount=1 -> triggers single rebind toggle)
        now += AccessibilityDriftWatcher.RATE_LIMIT_MS
        assertTrue(runCall())
        assertEquals(1, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)
        assertTrue(recorded.last().details?.contains("rebindRequested=true") == true)

        // Heal 3 after rate-limit window (unverifiedCount=2 -> normal enable)
        now += AccessibilityDriftWatcher.RATE_LIMIT_MS
        assertTrue(runCall())
        assertEquals(2, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)

        // 4th check after rate-limit window records 3rd unverified heal -> enters 15m backoff
        now += AccessibilityDriftWatcher.RATE_LIMIT_MS
        assertFalse(runCall())
        assertEquals(2, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)
        assertEquals("A11Y_DRIFT_UNBOUND_BACKOFF", recorded.last().action)
        assertFalse(recorded.last().isSuccess)

        // Suppressed during 15m backoff
        now += AccessibilityDriftWatcher.UNVERIFIED_HEAL_BACKOFF_MS - 1L
        assertFalse(runCall())
        assertEquals(2, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)

        // Allowed again once 15m backoff expires
        now += 1L
        assertTrue(runCall())
        assertEquals(3, normalEnableCalls)
    }

    @Test
    fun evaluateAndHeal_resetsUnboundCounterOnceServiceConnects() {
        var now = 10_000L
        var connected = false
        var lastConnectedAt = -1L
        var normalEnableCalls = 0
        var rebindEnableCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { now })

        fun runCall(): Boolean = watcher.evaluateAndHeal(
            appContext = dummyContext,
            isTeardownInProgress = { false },
            isIntentionalDisableActive = { false },
            isRebindToggleActive = { false },
            isCloaked = { false },
            isOnDemandStandby = { false },
            isAccessibilityRequired = { true },
            isServiceEnabledInSettings = { false },
            canWriteSecureSettings = { true },
            isServiceConnected = { connected },
            lastServiceConnectedAtMs = { lastConnectedAt },
            enableSilently = {
                normalEnableCalls++
                true
            },
            enableSilentlyRebind = {
                rebindEnableCalls++
                true
            },
            recordA11y = { _, action, ok, details ->
                recorded.add(RecordedA11yEvent(action, ok, details))
            }
        )

        // Two unbound heals (normal + rebind toggle)
        assertTrue(runCall())
        now += AccessibilityDriftWatcher.RATE_LIMIT_MS
        assertTrue(runCall())
        assertEquals(1, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)

        // Service connects briefly -> resets unbound tracker
        now += AccessibilityDriftWatcher.RATE_LIMIT_MS
        connected = true
        lastConnectedAt = now
        assertTrue(runCall())
        assertEquals(2, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)

        // Subsequent unbound heals start fresh (no backoff)
        connected = false
        now += AccessibilityDriftWatcher.RATE_LIMIT_MS
        assertTrue(runCall())
        now += AccessibilityDriftWatcher.RATE_LIMIT_MS
        assertTrue(runCall())
        assertFalse(recorded.any { it.action == "A11Y_DRIFT_UNBOUND_BACKOFF" })
    }

    @Test
    fun evaluateAndHeal_healthyServiceBindingBetweenFourTogglesNeverEntersBackoff() {
        var now = 10_000L
        var lastConnectedAt = -1L
        var enableCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { now })

        repeat(4) {
            val healed = watcher.evaluateAndHeal(
                appContext = dummyContext,
                isTeardownInProgress = { false },
                isIntentionalDisableActive = { false },
                isRebindToggleActive = { false },
                isCloaked = { false },
                isOnDemandStandby = { false },
                isAccessibilityRequired = { true },
                isServiceEnabledInSettings = { false },
                canWriteSecureSettings = { true },
                isServiceConnected = { false },
                lastServiceConnectedAtMs = { lastConnectedAt },
                enableSilently = {
                    enableCalls++
                    true
                },
                recordA11y = { _, action, ok, details ->
                    recorded.add(RecordedA11yEvent(action, ok, details))
                }
            )
            assertTrue("Expected heal #${it + 1} to succeed", healed)
            // Simulate Android binding 200ms after silent enable before the next user toggle 5s later.
            lastConnectedAt = now + 200L
            now += 5_000L
        }

        assertEquals(4, enableCalls)
        assertFalse(recorded.any { it.action == "A11Y_DRIFT_UNBOUND_BACKOFF" })
    }

    @Test
    fun evaluateAndHeal_rapidOemStripLoopEveryTwoSecondsTriggersRebindAnd15mUnboundBackoffWithoutAutoRetry() {
        var now = 10_000L
        var normalEnableCalls = 0
        var rebindEnableCalls = 0
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(
            isActiveGeneration = { true },
            clockMs = { now },
            scheduleRetry = { delayMs, action -> scheduled.add(delayMs to action) }
        )

        fun runStrip(): Boolean = watcher.evaluateAndHeal(
            appContext = dummyContext,
            isTeardownInProgress = { false },
            isIntentionalDisableActive = { false },
            isRebindToggleActive = { false },
            isCloaked = { false },
            isOnDemandStandby = { false },
            isAccessibilityRequired = { true },
            isServiceEnabledInSettings = { false },
            canWriteSecureSettings = { true },
            isServiceConnected = { false },
            lastServiceConnectedAtMs = { -1L },
            enableSilently = {
                normalEnableCalls++
                true
            },
            enableSilentlyRebind = {
                rebindEnableCalls++
                true
            },
            recordA11y = { _, action, ok, details ->
                recorded.add(RecordedA11yEvent(action, ok, details))
            }
        )

        // Sub-1.5s burst from the first strip must stay rate-limited and NOT double-count.
        assertTrue(runStrip())
        now += 500L
        assertFalse(runStrip())
        assertEquals(1, normalEnableCalls)
        assertEquals(0, rebindEnableCalls)
        scheduled.clear()

        // Strip #2 at +2s total (passes 1.5s rate limit, <4s) -> counts unbound #1, triggers 1 rebind toggle.
        now += 1_500L
        assertTrue(runStrip())
        assertEquals(1, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)

        // Strip #3 at +2s -> counts unbound #2, normal heal.
        now += 2_000L
        assertTrue(runStrip())
        assertEquals(2, normalEnableCalls)
        assertEquals(1, rebindEnableCalls)

        // Strip #4 at +2s -> counts unbound #3 -> enters 15m backoff with NO auto-retry.
        now += 2_000L
        assertFalse(runStrip())
        assertEquals("A11Y_DRIFT_UNBOUND_BACKOFF", recorded.last().action)
        assertTrue("Unbound backoff must not schedule auto-retry on Drift #4", scheduled.isEmpty())

        // Strip #5 during 15m backoff must NOT schedule an inconsistent auto-retry either.
        now += 2_000L
        assertFalse(runStrip())
        assertTrue("Unbound backoff must not schedule auto-retry on Drift #5", scheduled.isEmpty())
    }

    @Test
    fun evaluateAndHeal_skipsWhenRebindToggleIsActive() {
        var enableCalls = 0
        var rebindCalls = 0
        val recorded = mutableListOf<RecordedA11yEvent>()
        val watcher = AccessibilityDriftWatcher(isActiveGeneration = { true }, clockMs = { 10_000L })

        val result = watcher.evaluateAndHeal(
            appContext = dummyContext,
            isTeardownInProgress = { false },
            isIntentionalDisableActive = { false },
            isRebindToggleActive = { true },
            isCloaked = { false },
            isOnDemandStandby = { false },
            isAccessibilityRequired = { true },
            isServiceEnabledInSettings = { false },
            canWriteSecureSettings = { true },
            enableSilently = {
                enableCalls++
                true
            },
            enableSilentlyRebind = {
                rebindCalls++
                true
            },
            recordA11y = { _, action, ok, details ->
                recorded.add(RecordedA11yEvent(action, ok, details))
            }
        )

        assertFalse(result)
        assertEquals(0, enableCalls)
        assertEquals(0, rebindCalls)
        assertTrue(recorded.isEmpty())
    }
}
