package com.drmohammed.antiporn.wordshield

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.engine.WordShieldClickExtractor
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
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
}
