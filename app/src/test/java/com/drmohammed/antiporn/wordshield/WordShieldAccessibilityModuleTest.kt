package com.drmohammed.antiporn.wordshield

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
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
    private var fakeIsPassword: Boolean = false
    private var fakeSelfSuppressed: Boolean = false
    private var fakeEditableFocus: Boolean = true
    private var fakeExtractedText: String? = null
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

    private fun createModule(enableWord: String = "xnxx"): WordShieldAccessibilityModule {
        return WordShieldAccessibilityModule(
            activeServiceProvider = { null },
            clockMs = { fakeClockMs },
            eventPackageNameProvider = { fakePkg },
            eventWindowIdProvider = { 42 },
            eventTypeProvider = { fakeEventType },
            isPasswordEventProvider = { fakeIsPassword },
            ownPackageProvider = { "com.drmohammed.antiporn" },
            selfSuppressionChecker = { _, _ -> fakeSelfSuppressed },
            editableFocusChecker = { fakeEditableFocus },
            inputTextExtractor = { _, _ -> fakeExtractedText },
            reactionExecutor = { _, _, pkg, _, _ -> triggeredPackages.add(pkg) }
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
}
