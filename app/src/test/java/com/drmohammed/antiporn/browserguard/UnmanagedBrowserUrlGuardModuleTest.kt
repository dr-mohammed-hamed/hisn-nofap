package com.drmohammed.antiporn.browserguard

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnmanagedBrowserUrlGuardModuleTest {

    private val dummyService: AccessibilityService = object : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
        override fun onInterrupt() {}
        override fun getApplicationContext(): Context = object : ContextWrapper(null) {
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
    }

    private fun createModule(
        hostToReturn: String? = null,
        onReact: (String, String, UnmanagedBrowserReaction) -> Unit = { _, _, _ -> }
    ): UnmanagedBrowserUrlGuardModule {
        return UnmanagedBrowserUrlGuardModule(
            clockMs = { 10_000L },
            urlHostExtractor = { _, _ -> hostToReturn },
            focusedInputChecker = { _, _ -> false },
            reactionExecutor = { _, pkg, host, reaction, _, _, _ ->
                onReact(pkg, host, reaction)
                true
            }
        )
    }

    @Test
    fun isRequired_returnsFalseWhenNoUnmanagedBrowsersInstalled() {
        val module = createModule()
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com")
        )
        module.onPolicyUpdated(policy)
        module.setInstalledUnmanagedPackagesForTesting(emptySet())
        assertFalse(module.isRequired(policy))
    }

    @Test
    fun unmanagedBrowser_navigatingToBlockedReddit_triggersExitHomeImmediately() {
        var reactedPkg: String? = null
        var reactedHost: String? = null
        var reactedMode: UnmanagedBrowserReaction? = null
        val module = createModule(hostToReturn = "old.reddit.com") { pkg, host, mode ->
            reactedPkg = pkg
            reactedHost = host
            reactedMode = mode
        }
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com")
        )
        module.onPolicyUpdated(policy)
        module.setInstalledUnmanagedPackagesForTesting(setOf("mark.via.gp"))

        val result = module.onForegroundChanged(dummyService, "mark.via.gp", null, null, false)
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, result)
        assertEquals("mark.via.gp", reactedPkg)
        assertEquals("old.reddit.com", reactedHost)
        assertEquals(UnmanagedBrowserReaction.EXIT_HOME, reactedMode)
    }

    @Test
    fun unmanagedBrowser_navigatingToAllowedSite_returnsObservedWithoutAction() {
        var acted = false
        val module = createModule(hostToReturn = "wikipedia.org") { _, _, _ -> acted = true }
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com")
        )
        module.onPolicyUpdated(policy)
        module.setInstalledUnmanagedPackagesForTesting(setOf("mark.via.gp"))

        val result = module.onForegroundChanged(dummyService, "mark.via.gp", null, null, false)
        assertEquals(ModuleDispatchResult.OBSERVED, result)
        assertFalse(acted)
    }

    @Test
    fun managedChromeBrowser_isIgnoredCompletely() {
        val module = createModule(hostToReturn = "reddit.com")
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com")
        )
        module.onPolicyUpdated(policy)
        module.setInstalledUnmanagedPackagesForTesting(setOf("mark.via.gp"))

        assertEquals(0, module.requiredEventTypes("com.android.chrome"))
        val result = module.onForegroundChanged(dummyService, "com.android.chrome", null, null, false)
        assertEquals(ModuleDispatchResult.IGNORED, result)
    }

    @Test
    fun whitelistOnlyMode_blocksNonAllowedHostInViaBrowser() {
        var reactedHost: String? = null
        val module = createModule(hostToReturn = "news.example.com") { _, host, _ ->
            reactedHost = host
        }
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = setOf("wikipedia.org")
        )
        module.onPolicyUpdated(policy)
        module.setInstalledUnmanagedPackagesForTesting(setOf("mark.via.gp"))

        val result = module.onForegroundChanged(dummyService, "mark.via.gp", null, null, false)
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, result)
        assertEquals("news.example.com", reactedHost)
    }

    @Test
    fun fullSystemVpnEnabled_moduleIsNotRequiredAndIgnoresEvents() {
        val module = createModule(hostToReturn = "reddit.com")
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = true,
            customBlockedUrls = setOf("reddit.com")
        )
        module.onPolicyUpdated(policy)
        module.setInstalledUnmanagedPackagesForTesting(setOf("mark.via.gp"))

        assertFalse(module.isRequired(policy))
        assertEquals(ModuleDispatchResult.IGNORED, module.onForegroundChanged(dummyService, "mark.via.gp", null, null, false))
    }

    @Test
    fun onPackageRemoved_andResetForTeardown_clearTrackedPackages() {
        val module = createModule(hostToReturn = "reddit.com")
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com")
        )
        module.onPolicyUpdated(policy)
        module.setInstalledUnmanagedPackagesForTesting(setOf("mark.via.gp", "net.quetta.browser"))
        assertTrue(module.isRequired(policy))

        module.onPackageRemoved("mark.via.gp")
        assertTrue(module.isRequired(policy))
        assertEquals(0, module.requiredEventTypes("mark.via.gp"))

        module.resetForTeardown()
        assertFalse(module.isRequired(policy))
    }

    @Test
    fun policyWeakeningDiffEvaluator_detectsUnmanagedBrowserGuardWeakening() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            unmanagedBrowserGuardConfig = com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig(
                isEnabled = true,
                defaultReaction = UnmanagedBrowserReaction.SUSPEND_BROWSER
            )
        )
        val weakened = base.copy(
            unmanagedBrowserGuardConfig = base.unmanagedBrowserGuardConfig.copy(
                defaultReaction = UnmanagedBrowserReaction.EXIT_HOME
            )
        )
        val diff = com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator.evaluateWebFilter(
            base,
            weakened
        )
        assertTrue(com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.WEB_SITE_RULES in diff)
    }
}
