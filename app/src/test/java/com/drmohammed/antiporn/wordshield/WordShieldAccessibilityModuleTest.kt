package com.drmohammed.antiporn.wordshield

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.control.OnDemandDeps
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.engine.FocusedInputInspection
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.engine.WordShieldClickExtractor
import com.drmohammed.antiporn.wordshield.engine.WordShieldFastEventEvaluator
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe

class WordShieldAccessibilityModuleTest {

    private var fakeClockMs = 1_000L
    private var fakePkg: String? = "com.android.chrome"
    private var fakeEventType: Int = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
    private var fakeRemovedCount: Int = 0
    private var fakeAddedCount: Int = 0
    private var fakeIsPassword: Boolean = false
    private var fakeSelfSuppressed: Boolean = false
    private var fakeEditableFocus: Boolean = true
    private var fakeEditableFocusByPkg: MutableMap<String, Boolean> = mutableMapOf()
    private var fakeImeVisible: Boolean = true
    private var fakeExtractedText: String? = null
    private var fakeClickResult: WordShieldClickExtractor.ClickExtractionResult =
        WordShieldClickExtractor.ClickExtractionResult(isEditableTarget = false, extractedText = "")
    private var fakeDeepBrowser: Boolean = true
    private var fakeUrlBarText: String? = null
    private var fakeSemanticQueryText: String? = null
    private var scheduledDelayMs: Long? = null
    private var scheduledRunnable: Runnable? = null
    private var scheduledCount: Int = 0
    private val triggeredPackages = mutableListOf<String>()

    @Before
    fun setUp() {
        InstalledBrowsersCache.setInstalledBrowsersForTesting(setOf("com.android.chrome"))
    }

    @After
    fun tearDown() {
        InstalledBrowsersCache.setInstalledBrowsersForTesting(null)
    }

    private fun dummyService(): AccessibilityService {
        return object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun getApplicationContext(): Context = object : ContextWrapper(null) {
                override fun getPackageName(): String = "com.drmohammed.antiporn"
                override fun getApplicationContext(): Context = this
            }
        }
    }

    private fun allocateDummyEvent(): AccessibilityEvent {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(AccessibilityEvent::class.java) as AccessibilityEvent
    }

    private fun createModule(
        enableWord: String = "xnxx",
        serviceProvider: () -> AccessibilityService? = { null }
    ): WordShieldAccessibilityModule {
        return WordShieldAccessibilityModule(
            activeServiceProvider = serviceProvider,
            clockMs = { fakeClockMs },
            eventPackageNameProvider = { fakePkg },
            eventWindowIdProvider = { 42 },
            eventTypeProvider = { fakeEventType },
            eventRemovedCountProvider = { fakeRemovedCount },
            eventAddedCountProvider = { fakeAddedCount },
            isPasswordEventProvider = { fakeIsPassword },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> fakeSelfSuppressed },
            editableFocusChecker = { _, pkg -> fakeEditableFocusByPkg[pkg] ?: fakeEditableFocus },
            imeVisibleChecker = { fakeImeVisible },
            inputTextExtractor = { _, _, _ -> fakeExtractedText },
            clickExtractor = { fakeClickResult },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> fakeDeepBrowser },
            urlBarExtractor = { _, _ -> fakeUrlBarText },
            semanticQueryExtractor = { _, _ -> fakeSemanticQueryText },
            trailingScheduler = { delayMs, runnable ->
                scheduledDelayMs = delayMs
                scheduledRunnable = runnable
                scheduledCount++
            }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf(enableWord)
                    )
                )
            )
        }
    }

    @Test
    fun requiredEventTypes_respectsActiveStateOwnPackageAndBankingApps() {
        val service = dummyService()
        val module = WordShieldAccessibilityModule(activeServiceProvider = { service })
        assertEquals(0, module.requiredEventTypes("com.android.chrome"))

        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("xnxx"))
            )
        )
        assertEquals(0, module.requiredEventTypes(null))
        assertEquals(0, module.requiredEventTypes("com.drmohammed.antiporn"))
        assertEquals(0, module.requiredEventTypes("com.cib.mobilebanking"))
        assertTrue(module.requiredEventTypes("com.android.chrome") != 0)
    }

    @Test
    fun isRequired_trueOnlyWhenEnabledWithNonBlankWords() {
        val module = WordShieldAccessibilityModule(activeServiceProvider = { null })
        assertFalse(module.isRequired(DevicePolicyBundle.defaultPolicy()))
        assertFalse(
            module.isRequired(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("  "))
                )
            )
        )
        assertTrue(
            module.isRequired(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("badword"))
                )
            )
        )
    }

    @Test
    fun onEvent_ignoresOwnPackageBankingPasswordAndSelfSuppressed() {
        val module = createModule()
        val service = dummyService()
        val event = allocateDummyEvent()
        fakeExtractedText = "xnxx"

        // Own package
        fakePkg = "com.drmohammed.antiporn"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // Banking app
        fakePkg = "com.cib.mobilebanking"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // Password field
        fakePkg = "com.android.chrome"
        fakeIsPassword = true
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        fakeIsPassword = false

        // Self-suppression window
        fakeSelfSuppressed = true
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        fakeSelfSuppressed = false

        // Already blocked by higher priority
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, true))

        assertTrue(triggeredPackages.isEmpty())
    }

    @Test
    fun onEvent_windowContentChanged_throttlesAndRequiresEditableFocus() {
        val module = createModule()
        val service = dummyService()
        val event = allocateDummyEvent()
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeExtractedText = "xnxx"

        // Not editable focus -> ignored (consumes throttle slot at 1_000L)
        fakeEditableFocus = false
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // Within 150ms throttle -> ignored even if editable focus becomes true
        fakeClockMs = 1_100L
        fakeEditableFocus = true
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // After 150ms -> allowed and triggers reaction
        fakeClockMs = 1_200L
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onEvent_triggersReactionAndAppliesPostTriggerCooldown() {
        val module = createModule()
        val service = dummyService()
        val event = allocateDummyEvent()

        // Benign text -> OBSERVED
        fakeExtractedText = "hello world"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))
        assertTrue(triggeredPackages.isEmpty())

        // Blocked text -> ACTION_TAKEN
        fakeExtractedText = "x.n.x.x"
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.android.chrome"), triggeredPackages)

        // Within 500ms cooldown -> IGNORED
        fakeClockMs = 1_300L
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(1, triggeredPackages.size)

        // After 500ms cooldown -> triggers again
        fakeClockMs = 1_600L
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(2, triggeredPackages.size)
    }

    @Test
    fun requiredFlags_returnsZeroNormalOrDeepBrowserFlags() {
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            deepBrowserChecker = { _, pkg -> pkg == "com.android.chrome" }
        )
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("xnxx"))
            )
        )

        assertEquals(0, module.requiredFlags("com.cib.mobilebanking"))
        assertEquals(
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS,
            module.requiredFlags("com.google.android.youtube")
        )
        assertEquals(
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS,
            module.requiredFlags("com.android.chrome")
        )
    }

    @Test
    fun onEvent_fastTypingThrottledContent_schedulesAndExecutesTrailingCheck() {
        val service = dummyService()
        val module = createModule(serviceProvider = { service })
        val event = allocateDummyEvent()
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = true

        // First event at 1_000L consumes throttle slot with partial safe text
        fakeExtractedText = "xnx"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))
        assertTrue(triggeredPackages.isEmpty())

        // Second event within 150ms where blocked word completes -> throttled, schedules trailing check
        fakeClockMs = 1_080L
        fakeExtractedText = "xnxx"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(180L, scheduledDelayMs)
        assertTrue(triggeredPackages.isEmpty())

        // Execute trailing check after delay -> detects completed blocked word
        fakeClockMs = 1_260L
        scheduledRunnable?.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onEvent_unfocusedBrowserSuggestion_extractsUrlBarAndTriggers() {
        val service = dummyService()
        val module = createModule(serviceProvider = { service })
        val event = allocateDummyEvent()
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = false
        fakeDeepBrowser = true
        fakeUrlBarText = "xnxx"

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onEvent_focusLostAfterTyping_evaluatesLastTypedText() {
        val service = dummyService()
        val module = createModule(enableWord = "initial", serviceProvider = { service })
        val event = allocateDummyEvent()

        // Type text while not yet blocked -> stored as lastTypedText
        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeExtractedText = "laterblocked"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))
        assertTrue(triggeredPackages.isEmpty())

        // Policy updates to block that word, then focus is lost on content change
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("laterblocked"))
            )
        )
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = false
        fakeExtractedText = null
        fakeUrlBarText = null

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onForegroundChanged_detectsAlreadyPresentBlockedWordOnWakeup() {
        val service = dummyService()
        val module = createModule(serviceProvider = { service })
        val event = allocateDummyEvent()
        fakeEditableFocus = true
        fakeExtractedText = "xnxx"

        val result = module.onForegroundChanged(
            service = service,
            packageName = "com.android.chrome",
            className = null,
            event = event,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, result)
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onEvent_rapidContinuousContentChanges_usesBoundedTrailingThrottleWithoutStarvation() {
        val service = dummyService()
        val module = createModule(serviceProvider = { service })
        val event = allocateDummyEvent()
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = true

        // t=1_000L: first event consumes throttle slot
        fakeExtractedText = "x"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))
        assertEquals(0, scheduledCount)

        // t=1_050L: throttled -> schedules trailing check once
        fakeClockMs = 1_050L
        fakeExtractedText = "xn"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(1, scheduledCount)
        assertEquals(180L, scheduledDelayMs)
        val firstRunnable = scheduledRunnable

        // t=1_100L & t=1_140L: rapid continuous typing within throttle window must NOT cancel/reschedule
        fakeClockMs = 1_100L
        fakeExtractedText = "xnx"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        fakeClockMs = 1_140L
        fakeExtractedText = "xnxx"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(1, scheduledCount)

        // Original timer fires at +180ms and catches the completed blocked word
        fakeClockMs = 1_230L
        firstRunnable?.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun schedulePostWakeSafetyScan_catchesBlockedWordAfterPostWakeDelay() {
        val service = dummyService()
        val module = createModule(serviceProvider = { service })

        // Immediately on wake-up, Omnibox is still empty/benign
        fakeEditableFocus = false
        fakeDeepBrowser = true
        fakeUrlBarText = "https://google.com"
        module.schedulePostWakeSafetyScan(service, "com.android.chrome")

        assertTrue(triggeredPackages.isEmpty())
        assertEquals(WordShieldAccessibilityModule.NAVIGATION_SETTLE_DELAYS_MS.last(), scheduledDelayMs)
        assertEquals(WordShieldAccessibilityModule.NAVIGATION_SETTLE_DELAYS_MS.size, scheduledCount)

        // User finishes typing/submitting blocked word during the binder connect window
        fakeUrlBarText = "https://xnxx.com"
        fakeClockMs = 1_350L
        scheduledRunnable?.run()

        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun requiredEventTypes_includesViewClickedForTargetedPackages() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val eventTypes = module.requiredEventTypes("com.android.chrome")
        assertTrue((eventTypes and AccessibilityEvent.TYPE_VIEW_CLICKED) != 0)
        assertTrue((eventTypes and AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) != 0)
        assertTrue((eventTypes and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) != 0)
    }

    @Test
    fun requiredFlags_includesReportViewIdsForNonBrowserTargetedApps() {
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            deepBrowserChecker = { _, _ -> false }
        )
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("facebook"))
            )
        )
        val flags = module.requiredFlags("com.instagram.android")
        assertTrue((flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0)
        assertTrue((flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0)
    }

    @Test
    fun onEvent_viewClickedOnAutocompleteSuggestion_triggersImmediately() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()

        // User types partial safe prefix "face"
        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeExtractedText = "face"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))
        assertTrue(triggeredPackages.isEmpty())

        // User taps autocomplete suggestion "facebook"
        fakeEventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        fakeClickResult = WordShieldClickExtractor.ClickExtractionResult(
            isEditableTarget = false,
            extractedText = "facebook"
        )
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onEvent_viewClickedOnSearchResultLater_triggersAcrossTargetedApp() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()
        fakePkg = "com.google.android.youtube"
        fakeDeepBrowser = false

        fakeEventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        fakeClickResult = WordShieldClickExtractor.ClickExtractionResult(
            isEditableTarget = false,
            extractedText = "Watch facebook live video"
        )
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.google.android.youtube"), triggeredPackages)
    }

    @Test
    fun onEvent_viewClickedOnEditableField_isIgnored() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()

        fakeEventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        fakeClickResult = WordShieldClickExtractor.ClickExtractionResult(
            isEditableTarget = true,
            extractedText = "facebook"
        )
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))
        assertTrue(triggeredPackages.isEmpty())
    }

    @Test
    fun onEvent_composePostSubmitWithoutClick_caughtBySemanticQueryExtractor() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()
        fakePkg = "com.instagram.android"
        fakeDeepBrowser = false

        // Type partial prefix in editable box
        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeEditableFocus = true
        fakeImeVisible = true
        fakeExtractedText = "face"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // Focus lost on submit without click; semantic extractor resolves submitted query
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = false
        fakeImeVisible = false
        fakeExtractedText = null
        fakeSemanticQueryText = "facebook"
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.instagram.android"), triggeredPackages)
    }

    @Test
    fun onEvent_bulkClearOnSubmit_preservesTypedBlockedWord() {
        val service = dummyService()
        val module = createModule(enableWord = "initial", serviceProvider = { service })
        val event = allocateDummyEvent()

        // Type text while policy has different word
        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeExtractedText = "laterblocked"
        fakeAddedCount = 12
        fakeRemovedCount = 0
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // Policy updates and app programmatically wipes the input box on submit (bulk clear)
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("laterblocked"))
            )
        )
        fakeExtractedText = ""
        fakeAddedCount = 0
        fakeRemovedCount = 12
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // Focus lost -> preserved buffered text is evaluated and triggers immediately
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = false
        fakeImeVisible = false
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onEvent_delayedComposeResultsAfterImeClose_caughtByPostSubmitSlot() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()
        fakePkg = "com.instagram.android"
        fakeDeepBrowser = false

        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeEditableFocus = true
        fakeImeVisible = true
        fakeExtractedText = "face"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // IME closes on submit while Compose input retains focus and results haven't rendered yet
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = true
        fakeImeVisible = false
        fakeSemanticQueryText = null
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(WordShieldAccessibilityModule.POST_SUBMIT_DELAY_MS, scheduledDelayMs)

        // First post-submit fire still doesn't have header -> keeps window open and reschedules
        fakeClockMs = 1_400L
        scheduledRunnable?.run()
        assertTrue(triggeredPackages.isEmpty())
        assertEquals(2, scheduledCount)

        // Semantic header renders before 1,500ms post-submit window expires
        fakeClockMs = 1_800L
        fakeSemanticQueryText = "facebook"
        scheduledRunnable?.run()
        assertEquals(listOf("com.instagram.android"), triggeredPackages)
    }

    @Test
    fun onEvent_splitScreenBackgroundContentChange_doesNotHijackActiveFocusedSession() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()

        // Chrome has focus and active partial input
        fakePkg = "com.android.chrome"
        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeEditableFocusByPkg["com.android.chrome"] = true
        fakeEditableFocusByPkg["com.google.android.youtube"] = false
        fakeExtractedText = "face"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // Background/split-screen YouTube emits content change while Chrome still holds focus
        fakePkg = "com.google.android.youtube"
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertTrue(triggeredPackages.isEmpty())

        // Chrome completes blocked word -> attributes cleanly to Chrome
        fakePkg = "com.android.chrome"
        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeExtractedText = "facebook"
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun onEvent_eraseOnlyOnNonEditableHeader_doesNotLoopOnSameContent() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(
                    isEnabled = true,
                    blockedWords = listOf("facebook"),
                    reaction = WordShieldReaction.ERASE_ONLY
                )
            )
        )
        val event = allocateDummyEvent()
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = false
        fakeImeVisible = false
        fakeUrlBarText = "https://facebook.com"

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(1, triggeredPackages.size)

        // After cooldown, identical non-editable header must not loop ERASE_ONLY infinitely
        fakeClockMs = 2_000L
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(1, triggeredPackages.size)
    }

    @Test
    fun onPolicyUpdated_disablingWordShield_cancelsPendingSlotsAndResetsSession() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()

        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeExtractedText = "face"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        fakeClockMs = 1_050L
        fakeExtractedText = "facebook"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        val pending = scheduledRunnable

        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(isEnabled = false, blockedWords = listOf("facebook"))
            )
        )
        fakeClockMs = 1_300L
        pending?.run()
        assertTrue(triggeredPackages.isEmpty())
    }

    @Test
    fun onEvent_followUpContentChangeDuringPostSubmitWindow_keepsWindowAndCatchesDelayedResult() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()
        fakePkg = "com.instagram.android"
        fakeDeepBrowser = false

        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeEditableFocus = true
        fakeImeVisible = true
        fakeExtractedText = "face"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // IME closes on submit while Compose input retains focus
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = true
        fakeImeVisible = false
        fakeSemanticQueryText = null
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // Follow-up content change arrives before postSubmitSlot fires and must NOT wipe postSubmitWindow
        fakeClockMs = 1_200L
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // Once URL_BAR_THROTTLE_MS elapses (or postSubmitSlot fires), delayed result is caught
        fakeClockMs = 1_350L
        fakeSemanticQueryText = "facebook"
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.instagram.android"), triggeredPackages)
    }

    @Test
    fun onEvent_eraseOnlyWithBothUrlBarAndSemanticText_doesNotLoopBetweenExtractors() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(
                    isEnabled = true,
                    blockedWords = listOf("facebook"),
                    reaction = WordShieldReaction.ERASE_ONLY
                )
            )
        )
        val event = allocateDummyEvent()
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = false
        fakeImeVisible = false
        fakeUrlBarText = "https://facebook.com"
        fakeSemanticQueryText = "https://facebook.com Search Facebook"

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(1, triggeredPackages.size)

        // After 500ms cooldown, suppressed URL bar must not fall through to semantic query and loop
        fakeClockMs = 2_000L
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        fakeClockMs = 3_000L
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(1, triggeredPackages.size)
    }

    @Test
    fun onEvent_eraseOnlyViewClickedTwice_triggersAgainAfterCooldown() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(
                    isEnabled = true,
                    blockedWords = listOf("facebook"),
                    reaction = WordShieldReaction.ERASE_ONLY
                )
            )
        )
        val event = allocateDummyEvent()
        fakeEventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        fakeClickResult = WordShieldClickExtractor.ClickExtractionResult(
            isEditableTarget = false,
            extractedText = "facebook"
        )

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        fakeClockMs = 2_000L
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(2, triggeredPackages.size)
    }

    @Test
    fun onEvent_splitScreenContentChangeDuringPostSubmitWindow_doesNotHijackSession() {
        val service = dummyService()
        val module = createModule(enableWord = "facebook", serviceProvider = { service })
        val event = allocateDummyEvent()
        fakePkg = "com.instagram.android"
        fakeDeepBrowser = false
        fakeEditableFocusByPkg["com.instagram.android"] = true
        fakeEditableFocusByPkg["com.google.android.youtube"] = false

        fakeEventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        fakeImeVisible = true
        fakeExtractedText = "face"
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // Session ends -> post-submit window opens for Instagram
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocusByPkg["com.instagram.android"] = false
        fakeImeVisible = false
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // Background YouTube emits content change -> must not hijack or cancel Instagram post-submit
        fakeClockMs = 1_200L
        fakePkg = "com.google.android.youtube"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))

        // Delayed Instagram result still caught
        fakeClockMs = 1_400L
        fakePkg = "com.instagram.android"
        fakeSemanticQueryText = "facebook"
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.instagram.android"), triggeredPackages)
    }

    @Test
    fun onForegroundChanged_slowFirstVisitNavigation_caughtByMultiStageSettlingRescans() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            eventPackageNameProvider = { fakePkg },
            eventWindowIdProvider = { 42 },
            eventTypeProvider = { fakeEventType },
            eventRemovedCountProvider = { fakeRemovedCount },
            eventAddedCountProvider = { fakeAddedCount },
            isPasswordEventProvider = { fakeIsPassword },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> fakeSelfSuppressed },
            editableFocusChecker = { _, pkg -> fakeEditableFocusByPkg[pkg] ?: fakeEditableFocus },
            imeVisibleChecker = { fakeImeVisible },
            inputTextExtractor = { _, _, _ -> fakeExtractedText },
            clickExtractor = { fakeClickResult },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> fakeDeepBrowser },
            urlBarExtractor = { _, _ -> fakeUrlBarText },
            semanticQueryExtractor = { _, _ -> fakeSemanticQueryText },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("xnxx")
                    )
                )
            )
        }

        fakeEditableFocus = false
        fakeDeepBrowser = true
        fakeUrlBarText = "https://google.com"
        val initialResult = module.onForegroundChanged(
            service = service,
            packageName = "com.android.chrome",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.IGNORED, initialResult)
        assertEquals(listOf(350L, 950L, 1800L, 3200L), scheduled.map { it.first })
        assertTrue(triggeredPackages.isEmpty())

        // 350ms fire: page still loading
        fakeClockMs = 1_350L
        scheduled[0].second.run()
        assertTrue(triggeredPackages.isEmpty())

        // 950ms fire: slow navigation finished and URL bar now has blocked word
        fakeClockMs = 1_950L
        fakeUrlBarText = "https://xnxx.com"
        scheduled[1].second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)

        // 1800ms fire: cancelled by completeTrigger, must not re-fire
        fakeClockMs = 2_800L
        scheduled[2].second.run()
        assertEquals(1, triggeredPackages.size)
    }

    @Test
    fun onEvent_nonEditableClickWithoutMatch_schedulesSettlingRescansAndCancelsOnPackageChange() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            eventPackageNameProvider = { fakePkg },
            eventWindowIdProvider = { 42 },
            eventTypeProvider = { fakeEventType },
            eventRemovedCountProvider = { fakeRemovedCount },
            eventAddedCountProvider = { fakeAddedCount },
            isPasswordEventProvider = { fakeIsPassword },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> fakeSelfSuppressed },
            editableFocusChecker = { _, pkg -> fakeEditableFocusByPkg[pkg] ?: fakeEditableFocus },
            imeVisibleChecker = { fakeImeVisible },
            inputTextExtractor = { _, _, _ -> fakeExtractedText },
            clickExtractor = { fakeClickResult },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> fakeDeepBrowser },
            urlBarExtractor = { _, _ -> fakeUrlBarText },
            semanticQueryExtractor = { _, _ -> fakeSemanticQueryText },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("xnxx")
                    )
                )
            )
        }

        val event = allocateDummyEvent()
        fakePkg = "com.android.chrome"
        fakeEventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        fakeEditableFocus = false
        fakeClickResult = WordShieldClickExtractor.ClickExtractionResult(
            isEditableTarget = false,
            extractedText = "Open link"
        )
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))
        assertEquals(listOf(350L, 950L, 1800L, 3200L), scheduled.map { it.first })

        // User switches away before settling scan fires -> must cancel cleanly
        module.onForegroundStateReset("com.google.android.youtube")
        fakeUrlBarText = "https://xnxx.com"
        scheduled.forEach { it.second.run() }
        assertTrue(triggeredPackages.isEmpty())
    }

    @Test
    fun onForegroundChanged_smartScopeAppHostingCustomTab_checksUrlBarExtractor() {
        val service = dummyService()
        val module = createModule(enableWord = "xnxx", serviceProvider = { service })
        val event = allocateDummyEvent()
        fakePkg = "com.google.android.googlequicksearchbox"
        fakeDeepBrowser = false
        fakeEditableFocus = false
        fakeUrlBarText = "https://xnxx.com"
        fakeSemanticQueryText = null

        val result = module.onForegroundChanged(
            service = service,
            packageName = "com.google.android.googlequicksearchbox",
            className = null,
            event = event,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, result)
        assertEquals(listOf("com.google.android.googlequicksearchbox"), triggeredPackages)
    }

    @Test
    fun urlBarThrottle_schedulesTrailingCheckInsteadOfSilentDrop() {
        val service = dummyService()
        val module = createModule(enableWord = "xnxx", serviceProvider = { service })
        val event = allocateDummyEvent()
        fakePkg = "com.android.chrome"
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        fakeEditableFocus = false
        fakeImeVisible = false
        fakeDeepBrowser = true

        // t=1_000L: benign URL consumes both content throttle (150ms) and URL-bar throttle (300ms)
        fakeUrlBarText = "https://google.com"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(0, scheduledCount)
        assertTrue(triggeredPackages.isEmpty())

        // t=1_200L: passes content throttle (200ms >= 150ms) but blocked by URL-bar throttle (200ms < 300ms)
        // Must schedule trailing check instead of silently dropping
        fakeClockMs = 1_200L
        fakeUrlBarText = "https://xnxx.com"
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(1, scheduledCount)
        assertEquals(WordShieldAccessibilityModule.TRAILING_CHECK_DELAY_MS, scheduledDelayMs)
        assertTrue(triggeredPackages.isEmpty())

        // Trailing check executes and triggers on the first click without needing a second click
        fakeClockMs = 1_380L
        scheduledRunnable?.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun postWakeSafetyScan_schedulesNavigationSettleChecksIncluding3200ms() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            eventPackageNameProvider = { fakePkg },
            eventWindowIdProvider = { 42 },
            eventTypeProvider = { fakeEventType },
            eventRemovedCountProvider = { fakeRemovedCount },
            eventAddedCountProvider = { fakeAddedCount },
            isPasswordEventProvider = { fakeIsPassword },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> fakeSelfSuppressed },
            editableFocusChecker = { _, pkg -> fakeEditableFocusByPkg[pkg] ?: fakeEditableFocus },
            imeVisibleChecker = { fakeImeVisible },
            inputTextExtractor = { _, _, _ -> fakeExtractedText },
            clickExtractor = { fakeClickResult },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> fakeDeepBrowser },
            urlBarExtractor = { _, _ -> fakeUrlBarText },
            semanticQueryExtractor = { _, _ -> fakeSemanticQueryText },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("xnxx")
                    )
                )
            )
        }

        assertTrue(WordShieldAccessibilityModule.NAVIGATION_SETTLE_DELAYS_MS.contains(3200L))
        fakeEditableFocus = false
        fakeDeepBrowser = true
        fakeUrlBarText = "https://google.com"

        module.schedulePostWakeSafetyScan(service, "com.android.chrome")

        assertEquals(listOf(350L, 950L, 1800L, 3200L), scheduled.map { it.first })
        assertTrue(triggeredPackages.isEmpty())

        // Simulate slow cold DNS/TLS/redirect finishing right before the 3200ms check
        fakeUrlBarText = "https://xnxx.com"
        fakeClockMs = 4_200L
        scheduled.last().second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_coalescesRapidTextChangesAndChecksSensitiveInputOffMainThread() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        var inspection = FocusedInputInspection(
            hasNode = true,
            isSensitive = false,
            isEditable = true,
            matchesPackage = true,
            text = "xnxx"
        )
        var imeChecks = 0
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            imeVisibleChecker = {
                imeChecks++
                true
            },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputInspector = { _, _ -> inspection },
            focusedInputSensitiveChecker = { inspection.isSensitive }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("xnxx")
                    )
                )
            )
        }

        val s1 = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 2,
                eventText = "xn",
                contentDescription = null,
                epoch = 1L
            )
        )
        val s2 = s1.copy(eventText = "xnxx", addedCount = 4)

        assertTrue(module.enqueueEventFromMainThread(service, s1))
        assertTrue(module.enqueueEventFromMainThread(service, s2))
        assertEquals(1, scheduled.size)
        assertEquals(WordShieldFastEventEvaluator.TEXT_CHANGE_COALESCE_MS, scheduled[0].first)

        // Sensitive node aborts cleanly with zero trigger
        inspection = FocusedInputInspection(true, true, false, false, null)
        scheduled[0].second.run()
        assertTrue(triggeredPackages.isEmpty())
        assertEquals(0, imeChecks)

        // Non-sensitive focused node matches without calling imeVisibleChecker (zero service.windows IPC)
        inspection = FocusedInputInspection(true, false, true, true, "xnxx")
        assertTrue(module.enqueueEventFromMainThread(service, s2))
        assertEquals(2, scheduled.size)
        scheduled[1].second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
        assertEquals(0, imeChecks)
    }

    @Test
    fun enqueueEventFromMainThread_handlesNonEditableClickAndSkipsEditableClassClick() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputSensitiveChecker = { false }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("facebook")
                    )
                )
            )
        }

        val editableClick = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "facebook",
                contentDescription = null,
                epoch = 1L
            )
        )
        assertTrue(module.enqueueEventFromMainThread(service, editableClick))
        scheduled.removeAt(0).second.run()
        assertTrue(triggeredPackages.isEmpty())

        val suggestionClick = editableClick.copy(className = "android.widget.TextView")
        assertTrue(module.enqueueEventFromMainThread(service, suggestionClick))
        // Duplicate rapid tap coalesces into the single pending click worker slot
        assertTrue(module.enqueueEventFromMainThread(service, suggestionClick))
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_coalescesBurstClicksIntoSingleBoundedTaskAndPreservesBlockedClick() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputSensitiveChecker = { false }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("facebook")
                    )
                )
            )
        }

        val blockedClick = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.android.chrome",
                className = "android.widget.TextView",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "facebook",
                contentDescription = null,
                epoch = 1L
            )
        )
        assertTrue(module.enqueueEventFromMainThread(service, blockedClick))
        repeat(6) { idx ->
            assertTrue(
                module.enqueueEventFromMainThread(
                    service,
                    blockedClick.copy(windowId = idx + 10, eventText = "")
                )
            )
        }
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_newEpochAfterPasswordChangeReschedulesAndEvaluatesClick() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputSensitiveChecker = { false }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("facebook")
                    )
                )
            )
        }

        val staleClick = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.android.chrome",
                className = "android.widget.TextView",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "benign",
                contentDescription = null,
                epoch = 1L
            )
        )
        assertTrue(module.enqueueEventFromMainThread(service, staleClick))
        assertEquals(1, scheduled.size)

        // Simulate password TYPE_WINDOW_STATE_CHANGED bumping epoch without running stale task
        val nextEpochClick = staleClick.copy(epoch = 2L, eventText = "facebook")
        assertTrue(module.enqueueEventFromMainThread(service, nextEpochClick))
        assertEquals(2, scheduled.size)

        // Stale task from epoch 1 must be a no-op; epoch 2 task must drain and trigger
        scheduled[0].second.run()
        assertTrue(triggeredPackages.isEmpty())
        scheduled[1].second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_splitScreenTextChangesBothSurviveSameEpoch() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val inspectedPackages = mutableListOf<String>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            imeVisibleChecker = { true },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputInspector = { _, pkg ->
                inspectedPackages.add(pkg)
                FocusedInputInspection(
                    hasNode = true,
                    isSensitive = false,
                    isEditable = true,
                    matchesPackage = true,
                    text = if (pkg == "com.instagram.android") "facebook" else "safe"
                )
            }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("facebook"),
                        scopeMode = WordShieldScopeMode.ALL_APPS
                    )
                )
            )
        }

        val chromeText = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "",
                contentDescription = null,
                epoch = 5L
            )
        )
        val instaText = chromeText.copy(packageName = "com.instagram.android", windowId = 2)

        assertTrue(module.enqueueEventFromMainThread(service, chromeText))
        assertTrue(module.enqueueEventFromMainThread(service, instaText))
        assertEquals(2, scheduled.size)

        scheduled[0].second.run()
        scheduled[1].second.run()
        assertEquals(listOf("com.android.chrome", "com.instagram.android"), inspectedPackages)
        assertEquals(listOf("com.instagram.android"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_maxPendingClicksRetainsBlockedClickWhileBoundingCapacity() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> false },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputSensitiveChecker = { false }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("word0"),
                        scopeMode = WordShieldScopeMode.ALL_APPS
                    )
                )
            )
        }

        val baseClick = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.example.custom",
                className = "android.widget.TextView",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "word0",
                contentDescription = null,
                epoch = 1L
            )
        )
        // Queue 6 distinct non-blank clicks where "word0" is blocked and "word1".."word5" are benign;
        // "word0" must be retained while benign clicks are evicted to stay bounded <= 4.
        for (idx in 0 until 6) {
            val snap = baseClick.copy(windowId = idx + 1, eventText = "word$idx")
            assertTrue(module.enqueueEventFromMainThread(service, snap))
        }
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.example.custom"), triggeredPackages)

        // Reverse order: 4 benign clicks followed by blocked 5th click -> evicts oldest benign and triggers
        fakeClockMs += 1_000L
        triggeredPackages.clear()
        for (idx in 0 until 4) {
            assertTrue(
                module.enqueueEventFromMainThread(
                    service,
                    baseClick.copy(windowId = idx + 20, eventText = "benign$idx")
                )
            )
        }
        assertTrue(module.enqueueEventFromMainThread(service, baseClick.copy(windowId = 25, eventText = "word0")))
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.example.custom"), triggeredPackages)

        // All-blocked overflow: 4 blocked clicks queued, incoming benign click cannot evict any blocked click
        fakeClockMs += 1_000L
        triggeredPackages.clear()
        for (idx in 0 until 4) {
            assertTrue(
                module.enqueueEventFromMainThread(
                    service,
                    baseClick.copy(windowId = idx + 40, eventText = "word0")
                )
            )
        }
        assertTrue(module.enqueueEventFromMainThread(service, baseClick.copy(windowId = 45, eventText = "benign")))
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.example.custom"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_allBlockedOverflow_verifiedBlockedReplacesUnverifiedBlocked() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> false },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputSensitiveChecker = { true }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("facebook"),
                        scopeMode = WordShieldScopeMode.ALL_APPS
                    )
                )
            )
        }

        val unverifiedBlocked = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.example.custom",
                className = "android.widget.TextView",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "facebook",
                contentDescription = null,
                epoch = 1L,
                sourceSensitivityChecked = false
            )
        )
        for (idx in 0 until 4) {
            assertTrue(module.enqueueEventFromMainThread(service, unverifiedBlocked.copy(windowId = idx + 1)))
        }
        val verifiedBlocked = unverifiedBlocked.copy(windowId = 5, sourceSensitivityChecked = true)
        assertTrue(module.enqueueEventFromMainThread(service, verifiedBlocked))
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.example.custom"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_pasteBlockedThenRapidClear_triggersForVerifiedAndUnverifiedSource() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        var focusCalls = 0
        var inspection = FocusedInputInspection(false, false, false, false, null)
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            imeVisibleChecker = { true },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputInspector = { _, _ -> focusCalls++; inspection }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("xnxx")
                    )
                )
            )
        }

        // Case 1: source verified non-sensitive -> immediate 0ms, rapid clear preserves match, triggers without focus
        val pasteVerified = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "",
                contentDescription = null,
                epoch = 1L,
                sourceSensitivityChecked = true,
                matchedBlockedEventText = true,
                matchedMatcherRevision = module.currentMatcherRevision
            )
        )
        val rapidClear = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 4,
                addedCount = 0,
                eventText = "",
                contentDescription = null,
                epoch = 1L
            )
        )
        assertTrue(module.enqueueEventFromMainThread(service, pasteVerified))
        assertTrue(module.enqueueEventFromMainThread(service, rapidClear))
        assertEquals(1, scheduled.size)
        assertEquals(0L, scheduled[0].first)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
        assertEquals(0, focusCalls)

        // Case 2: source == null (unverified) -> rapid clear -> triggers when focused node proven non-sensitive & empty
        fakeClockMs += 1_000L
        triggeredPackages.clear()
        val pasteUnverified = pasteVerified.copy(sourceSensitivityChecked = false)
        assertTrue(module.enqueueEventFromMainThread(service, pasteUnverified))
        assertTrue(module.enqueueEventFromMainThread(service, rapidClear))
        assertEquals(1, scheduled.size)
        assertEquals(0L, scheduled[0].first)
        inspection = FocusedInputInspection(true, false, true, true, null)
        scheduled.removeAt(0).second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
        assertEquals(1, focusCalls)
    }

    @Test
    fun enqueueEventFromMainThread_blockedTextUpgradesPending120msSlotToImmediate0ms() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            imeVisibleChecker = { true },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputInspector = { _, _ -> FocusedInputInspection(true, false, true, true, null) }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("xnxx")
                    )
                )
            )
        }

        val benignPrefix = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 3,
                eventText = "",
                contentDescription = null,
                epoch = 2L
            )
        )
        val blockedMatch = benignPrefix.copy(
            addedCount = 4,
            sourceSensitivityChecked = true,
            matchedBlockedEventText = true,
            matchedMatcherRevision = module.currentMatcherRevision
        )

        assertTrue(module.enqueueEventFromMainThread(service, benignPrefix))
        assertEquals(1, scheduled.size)
        assertEquals(WordShieldFastEventEvaluator.TEXT_CHANGE_COALESCE_MS, scheduled[0].first)

        assertTrue(module.enqueueEventFromMainThread(service, blockedMatch))
        assertEquals(2, scheduled.size)
        assertEquals(0L, scheduled[1].first)

        // Old 120ms runnable must be a no-op because generation bumped
        scheduled[0].second.run()
        assertTrue(triggeredPackages.isEmpty())

        // Upgraded 0ms runnable triggers immediately
        scheduled[1].second.run()
        assertEquals(listOf("com.android.chrome"), triggeredPackages)
    }

    @Test
    fun enqueueEventFromMainThread_policyWordRemovalInvalidatesPendingAndStaleMatcherRevision() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            imeVisibleChecker = { true },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> true },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputInspector = { _, _ -> FocusedInputInspection(true, false, true, true, null) }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("xnxx")
                    )
                )
            )
        }

        val rev1 = module.currentMatcherRevision
        val staleSnapshot = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "",
                contentDescription = null,
                epoch = 3L,
                sourceSensitivityChecked = true,
                matchedBlockedEventText = true,
                matchedMatcherRevision = rev1
            )
        )
        assertTrue(module.enqueueEventFromMainThread(service, staleSnapshot))
        assertEquals(1, scheduled.size)

        // Policy removes "xnxx" -> bumps matcherRevision and cancels pending text change
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(
                    isEnabled = true,
                    blockedWords = listOf("otherword")
                )
            )
        )
        assertTrue(module.currentMatcherRevision > rev1)
        scheduled.removeAt(0).second.run()
        assertTrue(triggeredPackages.isEmpty())

        // Even direct evaluation of stale snapshot must NOT trigger
        val outcome = module.evaluateTextChangeSnapshotAsync(service, staleSnapshot)
        assertEquals(ModuleDispatchResult.OBSERVED, outcome)
        assertTrue(triggeredPackages.isEmpty())
    }

    @Test
    fun enqueueEventFromMainThread_blankClickInCustomAndAllAppsSchedulesBoundedSafetyScan() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) },
            deepBrowserChecker = { _, _ -> false },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) },
            focusedInputSensitiveChecker = { false }
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    wordShieldConfig = WordShieldConfig(
                        isEnabled = true,
                        blockedWords = listOf("facebook"),
                        scopeMode = WordShieldScopeMode.SMART_AUTO,
                        targetPackages = listOf("com.example.custom")
                    )
                )
            )
        }

        val blankClick = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.example.custom",
                className = "android.widget.FrameLayout",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "",
                contentDescription = null,
                epoch = 1L
            )
        )
        assertTrue(module.enqueueEventFromMainThread(service, blankClick))
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(
            WordShieldAccessibilityModule.BLANK_CLICK_TARGETED_APP_DELAYS_MS,
            scheduled.map { it.first }
        )
    }

    @Test
    fun onPolicyUpdated_switchingAllAppsToSmartAutoReevaluatesLauncherStandby() {
        OnDemandA11yController.resetForTesting()
        var pendingDelayMs: Long = -1L
        val fakeScheduler = object : OnDemandA11yController.StandbyScheduler {
            override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean {
                pendingDelayMs = delayMs
                return true
            }
            override fun removeCallbacks(runnable: Runnable) {}
        }
        val smartPolicy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("badword"),
                scopeMode = WordShieldScopeMode.SMART_AUTO
            )
        )
        val allAppsPolicy = smartPolicy.copy(
            wordShieldConfig = smartPolicy.wordShieldConfig.copy(scopeMode = WordShieldScopeMode.ALL_APPS)
        )
        OnDemandA11yController.deps = OnDemandDeps(
            canWriteSecure = { true },
            hasUsageStats = { true },
            accessibilityRequired = { true },
            launcherCheck = { _, pkg -> pkg == "com.android.launcher3" },
            bankingCheck = { false },
            policyProvider = { smartPolicy },
            scheduler = fakeScheduler
        )
        try {
            val service = dummyService()
            val module = WordShieldAccessibilityModule(activeServiceProvider = { service })
            module.onPolicyUpdated(allAppsPolicy)
            module.onForegroundStateReset("com.android.launcher3")
            module.onPolicyUpdated(smartPolicy)
            assertEquals(OnDemandA11yController.STANDBY_LAUNCHER_IDLE_DELAY_MS, pendingDelayMs)
        } finally {
            OnDemandA11yController.resetForTesting()
        }
    }

    @Test
    fun strippedBenignClickInTargetedApp_doesNotScheduleBlankClickSafetyScan_whileGenuineBlankClickDoes() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val service = dummyService()
        val module = WordShieldAccessibilityModule(
            activeServiceProvider = { service },
            clockMs = { fakeClockMs },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> false },
            deepBrowserChecker = { _, _ -> false },
            trailingScheduler = { delayMs, runnable -> scheduled.add(delayMs to runnable) }
        )
        module.onPolicyUpdated(
            DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(
                    isEnabled = true,
                    blockedWords = listOf("xnxx"),
                    scopeMode = WordShieldScopeMode.SMART_AUTO,
                    targetPackages = listOf("com.example.targeted")
                )
            )
        )
        module.onForegroundStateReset("com.example.targeted")

        // Match-gated stripped benign non-blank click: hasNonBlankClickText=true, eventText=""
        val strippedBenignClick = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.example.targeted",
                className = "android.widget.TextView",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "",
                contentDescription = null,
                epoch = 1L,
                hasNonBlankClickText = true
            )
        )
        assertTrue(module.enqueueEventFromMainThread(service, strippedBenignClick))
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertTrue("Stripped benign click must not schedule blank-click scans", scheduled.isEmpty())

        // Genuine blank click: hasNonBlankClickText=false, eventText=""
        val genuineBlankClick = strippedBenignClick.copy(hasNonBlankClickText = false)
        assertTrue(module.enqueueEventFromMainThread(service, genuineBlankClick))
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.run()
        assertEquals(
            WordShieldAccessibilityModule.BLANK_CLICK_TARGETED_APP_DELAYS_MS,
            scheduled.map { it.first }
        )
    }
}
