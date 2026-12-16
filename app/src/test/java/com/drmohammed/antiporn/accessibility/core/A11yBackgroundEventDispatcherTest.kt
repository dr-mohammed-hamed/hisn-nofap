package com.drmohammed.antiporn.accessibility.core

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserKind
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.SemanticQueryExtractor
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class A11yBackgroundEventDispatcherTest {

    private class RecordingScheduledExecutor : AbstractExecutorService(), ScheduledExecutorService {
        data class ScheduledTask(val delayMs: Long, val command: Runnable, var cancelled: Boolean = false, var ran: Boolean = false)
        val submittedTasks = CopyOnWriteArrayList<Runnable>()
        val scheduledTasks = CopyOnWriteArrayList<ScheduledTask>()
        @Volatile var shutDown = false

        override fun shutdown() { shutDown = true }
        override fun shutdownNow(): MutableList<Runnable> { shutDown = true; return mutableListOf() }
        override fun isShutdown(): Boolean = shutDown
        override fun isTerminated(): Boolean = shutDown
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) {
            if (shutDown) throw java.util.concurrent.RejectedExecutionException("shut down")
            submittedTasks.add(command)
        }
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            if (shutDown) throw java.util.concurrent.RejectedExecutionException("shut down")
            val task = ScheduledTask(unit.toMillis(delay), command)
            scheduledTasks.add(task)
            return object : ScheduledFuture<Any?> {
                override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                    if (task.ran || task.cancelled) return false
                    task.cancelled = true
                    return true
                }
                override fun isCancelled(): Boolean = task.cancelled
                override fun isDone(): Boolean = task.ran || task.cancelled
                override fun get(): Any? = null
                override fun get(timeout: Long, unit: TimeUnit): Any? = null
                override fun getDelay(u: TimeUnit): Long = task.delayMs
                override fun compareTo(other: Delayed): Int = 0
            }
        }
        override fun <V : Any?> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
            throw UnsupportedOperationException()
        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
            throw UnsupportedOperationException()
        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            throw UnsupportedOperationException()

        fun runAllPendingScheduled() {
            scheduledTasks.filter { !it.cancelled && !it.ran }.forEach {
                it.ran = true
                it.command.run()
            }
        }
    }

    @Before
    fun setUp() {
        InstalledBrowsersCache.setInstalledBrowsersForTesting(setOf("com.android.chrome"))
    }

    @After
    fun tearDown() {
        InstalledBrowsersCache.setInstalledBrowsersForTesting(null)
    }

    private fun dummyService(): AccessibilityService = object : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
        override fun onInterrupt() {}
        override fun getApplicationContext(): Context = object : ContextWrapper(null) {
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
    }

    private fun allocateDummyEvent(): AccessibilityEvent {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        return (field.get(null) as Unsafe).allocateInstance(AccessibilityEvent::class.java) as AccessibilityEvent
    }

    @Test
    fun onContentChanged_coalescesRapidBurstIntoSingleBoundedBackgroundExecution() {
        val executor = RecordingScheduledExecutor()
        var nowMs = 1_000L
        var activeFg = "com.android.chrome"
        val executedSnapshots = mutableListOf<A11yEventSnapshot>()

        val dispatcher = A11yBackgroundEventDispatcher(
            isActiveProvider = { true },
            currentForegroundProvider = { activeFg },
            clockMs = { nowMs },
            coalesceWindowMs = 280L,
            executor = executor,
            ownsExecutor = false,
            onInspectForeground = { _, _ -> },
            onInspectContent = { snapshot, _ -> executedSnapshots.add(snapshot) }
        )

        val epoch = dispatcher.bumpEpochAndCancel()
        val syncGates = (1..60).map { idx ->
            nowMs += 4L
            dispatcher.onContentChanged(
                A11yEventSnapshot(
                    packageName = "com.android.chrome",
                    className = "Window#$idx",
                    eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                    windowId = idx,
                    isPassword = false,
                    epoch = epoch
                )
            )
        }

        // Only 1 leading sync gate permitted and only 1 background task scheduled for all 60 events
        assertEquals(1, syncGates.count { it })
        assertEquals(1, executor.scheduledTasks.size)
        assertEquals(280L, executor.scheduledTasks[0].delayMs)

        nowMs += 280L
        executor.runAllPendingScheduled()

        assertEquals(1, executedSnapshots.size)
        assertEquals("Window#60", executedSnapshots[0].className)
        assertEquals(60, executedSnapshots[0].windowId)

        // Next window opens cleanly after flush
        val nextGate = dispatcher.onContentChanged(
            A11yEventSnapshot("com.android.chrome", "Window#61", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 61, false, epoch)
        )
        assertTrue(nextGate)
        assertEquals(2, executor.scheduledTasks.size)
    }

    @Test
    fun switchToInstaPay_bumpsEpochCancelsPendingAndAbortsInFlightScanImmediately() {
        val executor = RecordingScheduledExecutor()
        var activeFg = "com.android.chrome"
        val contentExecutions = AtomicInteger(0)
        val foregroundAbortObserved = AtomicBoolean(false)

        lateinit var dispatcher: A11yBackgroundEventDispatcher
        dispatcher = A11yBackgroundEventDispatcher(
            isActiveProvider = { true },
            currentForegroundProvider = { activeFg },
            coalesceWindowMs = 280L,
            executor = executor,
            ownsExecutor = false,
            onInspectForeground = { _, shouldAbort ->
                assertFalse(shouldAbort())
                // Simulate user switching to InstaPay mid-tree-walk
                activeFg = "com.egyptianbanks.instapay"
                dispatcher.bumpEpochAndCancel()
                foregroundAbortObserved.set(shouldAbort())
            },
            onInspectContent = { _, _ -> contentExecutions.incrementAndGet() }
        )

        val chromeEpoch = dispatcher.bumpEpochAndCancel()
        assertTrue(
            dispatcher.enqueueForegroundInspection(
                A11yEventSnapshot("com.android.chrome", "Main", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, 1, false, chromeEpoch)
            )
        )
        assertFalse(
            dispatcher.onContentChanged(
                A11yEventSnapshot("com.egyptianbanks.instapay", "Pay", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 2, false, chromeEpoch)
            )
        )
        dispatcher.onContentChanged(
            A11yEventSnapshot("com.android.chrome", "Omnibox", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 1, false, chromeEpoch)
        )

        // Running the foreground task simulates mid-scan InstaPay switch, cancelling pending content task
        executor.submittedTasks[0].run()
        assertTrue(foregroundAbortObserved.get())
        assertTrue(executor.scheduledTasks[0].cancelled)

        // Running any leftover scheduled task or trying to enqueue for InstaPay produces 0 executions
        executor.runAllPendingScheduled()
        assertEquals(0, contentExecutions.get())
        assertFalse(
            dispatcher.enqueueForegroundInspection(
                A11yEventSnapshot("com.egyptianbanks.instapay", "Pay", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, 2, false, dispatcher.currentEpoch())
            )
        )
    }

    @Test
    fun shutdown_cancelsPendingWorkAndRunsRealWorkerOffCallerThread() {
        val realExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "TestBgWorker").apply { isDaemon = true }
        }
        val active = AtomicBoolean(true)
        var activeFg = "com.android.chrome"
        val workerThreadName = CopyOnWriteArrayList<String>()
        val executedCount = AtomicInteger(0)
        val latch = CountDownLatch(1)

        val dispatcher = A11yBackgroundEventDispatcher(
            isActiveProvider = { active.get() },
            currentForegroundProvider = { activeFg },
            coalesceWindowMs = 250L,
            executor = realExecutor,
            ownsExecutor = true,
            onInspectForeground = { _, _ ->
                workerThreadName.add(Thread.currentThread().name)
                executedCount.incrementAndGet()
                latch.countDown()
            },
            onInspectContent = { _, _ -> executedCount.incrementAndGet() }
        )

        val epoch = dispatcher.bumpEpochAndCancel()
        assertTrue(
            dispatcher.enqueueForegroundInspection(
                A11yEventSnapshot("com.android.chrome", "Browser", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, 1, false, epoch)
            )
        )
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("TestBgWorker"), workerThreadName)

        // Schedule coalesced content task then immediately shut down before 250ms fires
        dispatcher.onContentChanged(
            A11yEventSnapshot("com.android.chrome", "Burst", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 1, false, epoch)
        )
        dispatcher.shutdown()

        assertTrue(realExecutor.isShutdown)
        assertEquals(1, executedCount.get())
        assertFalse(
            dispatcher.enqueueForegroundInspection(
                A11yEventSnapshot("com.android.chrome", "AfterShutdown", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, 2, false, dispatcher.currentEpoch())
            )
        )
    }

    @Test
    fun wordShieldAndHiddenBrowser_skipIpcOnThrottledOrStaleEpochs() {
        val service = dummyService()
        val event = allocateDummyEvent()
        var nowMs = 5_000L
        val focusChecks = AtomicInteger(0)
        val imeChecks = AtomicInteger(0)
        val wordTriggers = mutableListOf<String>()

        val wordShield = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { nowMs },
            eventPackageNameProvider = { "com.android.chrome" },
            eventWindowIdProvider = { 7 },
            eventTypeProvider = { AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED },
            isPasswordEventProvider = { false },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            editableFocusChecker = { _, _ -> focusChecks.incrementAndGet(); false },
            imeVisibleChecker = { imeChecks.incrementAndGet(); false },
            inputTextExtractor = { _, _, _ -> null },
            deepBrowserChecker = { _, _ -> true },
            urlBarExtractor = { _, _ -> "https://xnxx.com" },
            semanticQueryExtractor = { _, _ -> null },
            reactionExecutor = { _, _, pkg, _, _ -> wordTriggers.add(pkg) },
            trailingScheduler = { _, _ -> }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("xnxx"))
                )
            )
        }

        // First 0x800 runs, then next 10 storm events within 150ms must do ZERO focus/IME IPCs
        wordShield.onForegroundStateReset("com.android.chrome")
        nowMs = 5_200L
        wordShield.onEvent(service, event, false)
        val checksAfterFirst = focusChecks.get() + imeChecks.get()
        repeat(10) {
            nowMs += 5L
            wordShield.onEvent(service, event, false)
        }
        assertEquals(checksAfterFirst, focusChecks.get() + imeChecks.get())

        // Stale epoch / banking switch aborts evaluateFromBackground without triggering
        wordTriggers.clear()
        nowMs = 6_000L
        wordShield.onForegroundStateReset("com.egyptianbanks.instapay")
        wordShield.evaluateFromBackground(service, "com.android.chrome", isStillValid = { false })
        assertTrue(wordTriggers.isEmpty())

        // HiddenBrowser fast path skips WebView tree walk on main thread, and background aborts when stale
        val webViewWalks = AtomicInteger(0)
        val hbTriggered = mutableListOf<Pair<String, HiddenBrowserKind>>()
        val hiddenBrowser = HiddenBrowserShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { nowMs },
            browserPackageChecker = { _, _ -> false },
            webViewPresenceChecker = { _, _, _ -> webViewWalks.incrementAndGet(); true },
            screenSizeProvider = { 1080 to 2400 },
            reactionExecutor = { _, host, kind, _, _, _ -> hbTriggered.add(host to kind) },
            retryDispatcher = Dispatchers.Unconfined
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    hiddenBrowserShieldConfig = HiddenBrowserShieldConfig(
                        isEnabled = true,
                        appRules = mapOf("com.whatsapp" to HiddenBrowserBlockMode.WEBVIEW_ONLY)
                    )
                )
            )
        }

        val (_, needsBg) = hiddenBrowser.onForegroundFastPath(service, "com.whatsapp", "MainActivity", event, false)
        assertTrue(needsBg)
        assertEquals(0, webViewWalks.get())

        // Stale epoch aborts before WebView tree walk
        hiddenBrowser.evaluateWebViewFromBackground(service, "com.whatsapp", scheduleRetryIfAbsent = false) { false }
        assertEquals(0, webViewWalks.get())
        assertTrue(hbTriggered.isEmpty())
    }

    @Test
    fun semanticQueryExtractor_abortsMidTraversalWhenPredicateFlipsAndRecyclesRoots() {
        val aborted = AtomicBoolean(false)
        data class FakeRoot(val pkg: String, val text: String, var recycled: Boolean = false)
        val r1 = FakeRoot("com.android.chrome", "safe")
        val r2 = FakeRoot("com.android.chrome", "blocked")
        val fallback = FakeRoot("com.android.chrome", "fallback")

        val result = SemanticQueryExtractor.extractQueryFromWindows(
            packageName = "com.android.chrome",
            windows = listOf(
                AccessibilityWindowInfo.TYPE_APPLICATION to r1,
                AccessibilityWindowInfo.TYPE_APPLICATION to r2
            ),
            fallbackRootProvider = { fallback },
            rootPackageProvider = { it.pkg },
            rootScanner = { root, out ->
                out.append(root.text)
                aborted.set(true)
            },
            recycleRoot = { it.recycled = true },
            shouldAbort = { aborted.get() }
        )

        assertNull(result)
        assertTrue(r1.recycled)
        assertTrue(r2.recycled)
        assertFalse(fallback.recycled)
    }

    @Test
    fun onContentChanged_allowsVisibleSplitScreenWindowWhileBlockingHiddenOrBankingWindows() {
        val executor = RecordingScheduledExecutor()
        var activeFg = "com.whatsapp"
        var visiblePkgs = setOf("com.whatsapp", "com.android.chrome")
        val inspected = mutableListOf<String>()

        val dispatcher = A11yBackgroundEventDispatcher(
            isActiveProvider = { true },
            currentForegroundProvider = { activeFg },
            isContentPackageVisibleProvider = { pkg -> pkg in visiblePkgs },
            coalesceWindowMs = 280L,
            executor = executor,
            ownsExecutor = false,
            onInspectForeground = { _, _ -> },
            onInspectContent = { snapshot, _ -> inspected.add(snapshot.packageName) }
        )

        val epoch = dispatcher.bumpEpochAndCancel()
        assertTrue(
            dispatcher.onContentChanged(
                A11yEventSnapshot(
                    packageName = "com.android.chrome",
                    className = "ChromeWindow",
                    eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                    windowId = 10,
                    isPassword = false,
                    epoch = epoch
                )
            )
        )
        assertFalse(
            dispatcher.onContentChanged(
                A11yEventSnapshot(
                    packageName = "com.hidden.other",
                    className = "Other",
                    eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                    windowId = 11,
                    isPassword = false,
                    epoch = epoch
                )
            )
        )

        executor.runAllPendingScheduled()
        assertEquals(listOf("com.android.chrome"), inspected)
    }

    @Test
    fun scheduleEpochTask_executesWhenEpochMatchesAndCancelsOnEpochBump() {
        val executor = RecordingScheduledExecutor()
        val dispatcher = A11yBackgroundEventDispatcher(
            isActiveProvider = { true },
            currentForegroundProvider = { "com.android.chrome" },
            coalesceWindowMs = 280L,
            executor = executor,
            ownsExecutor = false,
            onInspectForeground = { _, _ -> },
            onInspectContent = { _, _ -> }
        )

        val runs = AtomicInteger(0)
        val epoch1 = dispatcher.bumpEpochAndCancel()
        assertTrue(
            dispatcher.scheduleEpochTask(delayMs = 350L, expectedEpoch = epoch1) { shouldAbort ->
                if (!shouldAbort()) runs.incrementAndGet()
            }
        )
        // Bump epoch before scheduled task fires -> task must be ignored
        dispatcher.bumpEpochAndCancel()
        executor.runAllPendingScheduled()
        assertEquals(0, runs.get())

        val epoch2 = dispatcher.currentEpoch()
        assertTrue(
            dispatcher.scheduleEpochTask(delayMs = 350L, expectedEpoch = epoch2) { shouldAbort ->
                if (!shouldAbort()) runs.incrementAndGet()
            }
        )
        executor.runAllPendingScheduled()
        assertEquals(1, runs.get())
    }
}
