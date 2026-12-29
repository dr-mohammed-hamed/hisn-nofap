package com.drmohammed.antiporn.accessibility.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe

class AccessibilityCapabilitiesManagerTest {

    @Before
    fun setUp() {
        AccessibilityCapabilitiesManager.invalidateCache()
        AccessibilityModuleRegistry.clearForTesting()
        AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { false }
        AccessibilityCapabilitiesManager.policyProviderForTesting = null
    }

    @After
    fun tearDown() {
        AccessibilityCapabilitiesManager.invalidateCache()
        AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = null
        AccessibilityCapabilitiesManager.policyProviderForTesting = null
        AccessibilityModuleRegistry.clearForTesting()
    }

    private class FakeAccessibilityService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    private fun allocateFakeService(): AccessibilityService {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(FakeAccessibilityService::class.java) as AccessibilityService
    }

    private fun allocateServiceInfo(
        eventTypes: Int = 0,
        flags: Int = 0,
        notificationTimeout: Long = 80L
    ): AccessibilityServiceInfo {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        val info = unsafe.allocateInstance(AccessibilityServiceInfo::class.java) as AccessibilityServiceInfo
        info.eventTypes = eventTypes
        info.flags = flags
        info.notificationTimeout = notificationTimeout
        return info
    }

    private fun testModule(
        id: String,
        targetPackage: String,
        eventTypes: Int,
        flags: Int
    ): HisnAccessibilityModule = object : HisnAccessibilityModule {
        override val moduleId: String = id
        override val priority: Int = 10
        override val requirementReason: AccessibilityRequirementReason =
            AccessibilityRequirementReason.CUSTOM_SHIELD

        override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean = true

        override fun requiredEventTypes(foregroundPackage: String?): Int =
            if (foregroundPackage == targetPackage) eventTypes else 0

        override fun requiredFlags(foregroundPackage: String?): Int =
            if (foregroundPackage == targetPackage) flags else 0
    }

    @Test
    fun baseCapabilities_areLeastPrivilegeWithoutHeavyVisionFlags() {
        assertEquals(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityCapabilitiesManager.BASE_EVENT_TYPES
        )
        assertEquals(AccessibilityServiceInfo.DEFAULT, AccessibilityCapabilitiesManager.BASE_FLAGS)

        val (events, flags) = AccessibilityCapabilitiesManager.computeDesiredCapabilities(null)
        assertEquals(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, events)
        assertEquals(AccessibilityServiceInfo.DEFAULT, flags)
        assertEquals(0, events and AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        assertEquals(0, events and AccessibilityEvent.TYPE_VIEW_SCROLLED)
        assertEquals(0, flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS)
        assertEquals(0, flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS)
        assertEquals(0, flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS)
    }

    @Test
    fun computeDesiredCapabilities_visionAiActiveAddsScrollAndInteractiveWindowBits() {
        AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { true }

        val (events, flags) = AccessibilityCapabilitiesManager.computeDesiredCapabilities(null)

        assertEquals(
            AccessibilityCapabilitiesManager.BASE_EVENT_TYPES or AccessibilityEvent.TYPE_VIEW_SCROLLED,
            events
        )
        assertEquals(
            AccessibilityCapabilitiesManager.BASE_FLAGS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS,
            flags
        )
    }

    @Test
    fun computeDesiredCapabilities_emptyRegistryReturnsBaseCapabilities() {
        val (events, flags) = AccessibilityCapabilitiesManager.computeDesiredCapabilities(null)

        assertTrue((AccessibilityCapabilitiesManager.BASE_FLAGS and AccessibilityServiceInfo.DEFAULT) != 0)
        assertEquals(AccessibilityCapabilitiesManager.BASE_EVENT_TYPES, events)
        assertEquals(AccessibilityCapabilitiesManager.BASE_FLAGS, flags)
    }

    @Test
    fun computeDesiredCapabilities_appliesModuleRequirementsOnlyForTargetPackage() {
        val targetPackage = "com.example.target"
        val extraEvents = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED
        val extraFlags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS

        AccessibilityModuleRegistry.register(
            testModule(
                id = "dynamic_test",
                targetPackage = targetPackage,
                eventTypes = extraEvents,
                flags = extraFlags
            )
        )

        val (targetEvents, targetFlags) =
            AccessibilityCapabilitiesManager.computeDesiredCapabilities(targetPackage)
        assertEquals(
            AccessibilityCapabilitiesManager.BASE_EVENT_TYPES or extraEvents,
            targetEvents
        )
        assertEquals(
            AccessibilityCapabilitiesManager.BASE_FLAGS or extraFlags,
            targetFlags
        )

        val (otherEvents, otherFlags) =
            AccessibilityCapabilitiesManager.computeDesiredCapabilities("com.example.other")
        assertEquals(AccessibilityCapabilitiesManager.BASE_EVENT_TYPES, otherEvents)
        assertEquals(AccessibilityCapabilitiesManager.BASE_FLAGS, otherFlags)
        assertEquals(0, otherEvents and AccessibilityEvent.TYPE_VIEW_SCROLLED)
        assertEquals(0, otherFlags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS)
    }

    @Test
    fun syncServiceInfo_skipsSetterWhenCapabilitiesAlreadyMatch() {
        val currentInfo = allocateServiceInfo(
            eventTypes = AccessibilityCapabilitiesManager.BASE_EVENT_TYPES,
            flags = AccessibilityCapabilitiesManager.BASE_FLAGS
        )
        var setterCalled = false

        val updated = AccessibilityCapabilitiesManager.syncServiceInfo(
            foregroundPackage = null,
            serviceInfoGetter = { currentInfo },
            serviceInfoSetter = { setterCalled = true },
            serviceInfoFactory = { allocateServiceInfo() }
        )

        assertFalse(updated)
        assertFalse(setterCalled)
    }

    @Test
    fun syncServiceInfo_updatesAndCallsSetterWhenEventTypesOrFlagsDiffer() {
        val currentWithDifferentEvents = allocateServiceInfo(
            eventTypes = 0,
            flags = AccessibilityCapabilitiesManager.BASE_FLAGS
        )
        var appliedInfo: AccessibilityServiceInfo? = null
        var setterCalls = 0

        val updatedEvents = AccessibilityCapabilitiesManager.syncServiceInfo(
            foregroundPackage = null,
            serviceInfoGetter = { currentWithDifferentEvents },
            serviceInfoSetter = { info ->
                setterCalls++
                appliedInfo = info
            },
            serviceInfoFactory = { allocateServiceInfo() }
        )

        assertTrue(updatedEvents)
        assertEquals(1, setterCalls)
        assertSame(currentWithDifferentEvents, appliedInfo)
        assertEquals(AccessibilityCapabilitiesManager.BASE_EVENT_TYPES, appliedInfo?.eventTypes)
        assertEquals(AccessibilityCapabilitiesManager.BASE_FLAGS, appliedInfo?.flags)
        assertEquals(80L, appliedInfo?.notificationTimeout)

        val currentWithDifferentFlags = allocateServiceInfo(
            eventTypes = AccessibilityCapabilitiesManager.BASE_EVENT_TYPES,
            flags = 0
        )
        appliedInfo = null

        val updatedFlags = AccessibilityCapabilitiesManager.syncServiceInfo(
            foregroundPackage = null,
            serviceInfoGetter = { currentWithDifferentFlags },
            serviceInfoSetter = { info ->
                setterCalls++
                appliedInfo = info
            },
            serviceInfoFactory = { allocateServiceInfo() }
        )

        assertTrue(updatedFlags)
        assertEquals(2, setterCalls)
        assertSame(currentWithDifferentFlags, appliedInfo)
        assertEquals(AccessibilityCapabilitiesManager.BASE_EVENT_TYPES, appliedInfo?.eventTypes)
        assertEquals(AccessibilityCapabilitiesManager.BASE_FLAGS, appliedInfo?.flags)
    }

    @Test
    fun syncServiceInfo_createsInfoViaFactoryWhenCurrentInfoIsNull() {
        val createdInfo = allocateServiceInfo()
        var factoryCalls = 0
        var appliedInfo: AccessibilityServiceInfo? = null

        val updated = AccessibilityCapabilitiesManager.syncServiceInfo(
            foregroundPackage = null,
            serviceInfoGetter = { null },
            serviceInfoSetter = { info -> appliedInfo = info },
            serviceInfoFactory = {
                factoryCalls++
                createdInfo
            }
        )

        assertTrue(updated)
        assertEquals(1, factoryCalls)
        assertSame(createdInfo, appliedInfo)
        assertEquals(AccessibilityCapabilitiesManager.BASE_EVENT_TYPES, createdInfo.eventTypes)
        assertEquals(AccessibilityCapabilitiesManager.BASE_FLAGS, createdInfo.flags)
    }

    @Test
    fun syncServiceInfo_returnsFalseSafelyWhenGetterOrSetterThrows() {
        var setterCalled = false
        val getterFailed = AccessibilityCapabilitiesManager.syncServiceInfo(
            foregroundPackage = null,
            serviceInfoGetter = { throw IllegalStateException("binder dead") },
            serviceInfoSetter = { setterCalled = true },
            serviceInfoFactory = { allocateServiceInfo() }
        )

        assertFalse(getterFailed)
        assertFalse(setterCalled)

        val setterFailed = AccessibilityCapabilitiesManager.syncServiceInfo(
            foregroundPackage = null,
            serviceInfoGetter = { allocateServiceInfo() },
            serviceInfoSetter = { throw IllegalStateException("write rejected") },
            serviceInfoFactory = { allocateServiceInfo() }
        )

        assertFalse(setterFailed)
    }

    @Test
    fun syncServiceInfo_providerResolvesLatestPackageAtomically() {
        val targetPackage = "com.example.target"
        val extraEvents = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        AccessibilityModuleRegistry.register(
            testModule(
                id = "provider_test",
                targetPackage = targetPackage,
                eventTypes = extraEvents,
                flags = 0
            )
        )
        var currentPkg: String? = null
        var appliedInfo: AccessibilityServiceInfo? = null

        currentPkg = targetPackage
        val updated = AccessibilityCapabilitiesManager.syncServiceInfo(
            foregroundPackageProvider = { currentPkg },
            serviceInfoGetter = { allocateServiceInfo() },
            serviceInfoSetter = { info -> appliedInfo = info },
            serviceInfoFactory = { allocateServiceInfo() }
        )

        assertTrue(updated)
        assertEquals(AccessibilityCapabilitiesManager.BASE_EVENT_TYPES or extraEvents, appliedInfo?.eventTypes)
    }

    @Test
    fun syncServiceInfo_withServiceCachesAndSkipsBinderIpcWhenUnchanged() {
        val service = allocateFakeService()
        var currentInfo: AccessibilityServiceInfo? = allocateServiceInfo()
        var getterCalls = 0
        var setterCalls = 0
        val getter: () -> AccessibilityServiceInfo? = {
            getterCalls++
            currentInfo
        }
        val setter: (AccessibilityServiceInfo) -> Unit = { info ->
            setterCalls++
            currentInfo = info
        }

        val firstSync = AccessibilityCapabilitiesManager.syncServiceInfo(
            service = service,
            foregroundPackageProvider = { null },
            serviceInfoGetter = getter,
            serviceInfoSetter = setter
        )
        assertTrue(firstSync)
        assertEquals(1, getterCalls)
        assertEquals(1, setterCalls)

        val secondSync = AccessibilityCapabilitiesManager.syncServiceInfo(
            service = service,
            foregroundPackageProvider = { null },
            serviceInfoGetter = getter,
            serviceInfoSetter = setter
        )
        assertFalse(secondSync)
        assertEquals(1, getterCalls)
        assertEquals(1, setterCalls)
    }

    @Test
    fun invalidateCache_forcesRequeryOnNextSync() {
        val service = allocateFakeService()
        val otherService = allocateFakeService()
        var currentInfo: AccessibilityServiceInfo? = allocateServiceInfo()
        var getterCalls = 0
        val getter: () -> AccessibilityServiceInfo? = {
            getterCalls++
            currentInfo
        }
        val setter: (AccessibilityServiceInfo) -> Unit = { info -> currentInfo = info }

        assertTrue(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { null },
                serviceInfoGetter = getter,
                serviceInfoSetter = setter
            )
        )
        assertEquals(1, getterCalls)

        // Invalidating a different service leaves the cached entry intact.
        AccessibilityCapabilitiesManager.invalidateCache(otherService)
        assertFalse(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { null },
                serviceInfoGetter = getter,
                serviceInfoSetter = setter
            )
        )
        assertEquals(1, getterCalls)

        // Invalidating the matching service clears the cache.
        AccessibilityCapabilitiesManager.invalidateCache(service)
        assertFalse(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { null },
                serviceInfoGetter = getter,
                serviceInfoSetter = setter
            )
        )
        assertEquals(2, getterCalls)

        // Unconditional invalidation (null) also clears the cache.
        AccessibilityCapabilitiesManager.invalidateCache()
        assertFalse(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { null },
                serviceInfoGetter = getter,
                serviceInfoSetter = setter
            )
        )
        assertEquals(3, getterCalls)
    }

    @Test
    fun isInteractiveWindowsEnabled_usesCacheWhenWarmAndFallsBackSafely() {
        val service = allocateFakeService()
        var currentInfo: AccessibilityServiceInfo? = allocateServiceInfo()
        val getter: () -> AccessibilityServiceInfo? = { currentInfo }
        val setter: (AccessibilityServiceInfo) -> Unit = { info -> currentInfo = info }

        // Warm cache without FLAG_RETRIEVE_INTERACTIVE_WINDOWS.
        assertTrue(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { null },
                serviceInfoGetter = getter,
                serviceInfoSetter = setter
            )
        )
        assertFalse(AccessibilityCapabilitiesManager.isInteractiveWindowsEnabled(service))

        // Warm cache with FLAG_RETRIEVE_INTERACTIVE_WINDOWS via Vision AI active.
        AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { true }
        assertTrue(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { null },
                serviceInfoGetter = getter,
                serviceInfoSetter = setter
            )
        )
        assertTrue(AccessibilityCapabilitiesManager.isInteractiveWindowsEnabled(service))

        // After invalidation, falls back to service.serviceInfo (which throws in JVM stub and returns false safely).
        AccessibilityCapabilitiesManager.invalidateCache(service)
        assertFalse(AccessibilityCapabilitiesManager.isInteractiveWindowsEnabled(service))
    }

    @Test
    fun computeDesiredCapabilities_visionAiSkipsScrollAndInteractiveWindowsOutsideTargets_andSupportsPip() {
        AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { true }
        AccessibilityCapabilitiesManager.policyProviderForTesting = {
            DevicePolicyBundle.defaultPolicy().copy(isScreenAiEnabledGlobally = true)
        }

        // Exempt / non-target / banking apps must NOT receive TYPE_VIEW_SCROLLED or FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        for (nonTarget in listOf(
            "com.oppo.launcher",
            "com.android.settings",
            "com.whatsapp",
            "com.egyptianbanks.instapay",
            "com.drmohammed.antiporn",
            "com.android.systemui"
        )) {
            val (events, flags) = AccessibilityCapabilitiesManager.computeDesiredCapabilities(nonTarget)
            assertEquals("Expected no scroll bit for $nonTarget", 0, events and AccessibilityEvent.TYPE_VIEW_SCROLLED)
            assertEquals(
                "Expected no interactive windows flag for $nonTarget",
                0,
                flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            )
        }

        // Target apps receive both Vision AI bits
        for (target in listOf("com.google.android.youtube", "com.android.chrome")) {
            val (events, flags) = AccessibilityCapabilitiesManager.computeDesiredCapabilities(target)
            assertTrue("Expected scroll bit for $target", (events and AccessibilityEvent.TYPE_VIEW_SCROLLED) != 0)
            assertTrue(
                "Expected interactive windows flag for $target",
                (flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
            )
        }

        // PiP / Split-Screen: YouTube visible over Launcher keeps Vision AI capabilities active
        val (pipEvents, pipFlags) = AccessibilityCapabilitiesManager.computeDesiredCapabilities(
            foregroundPackage = "com.oppo.launcher",
            visiblePackages = setOf("com.oppo.launcher", "com.google.android.youtube")
        )
        assertTrue((pipEvents and AccessibilityEvent.TYPE_VIEW_SCROLLED) != 0)
        assertTrue((pipFlags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0)

        // Banking foreground still strips everything even if another package was in visiblePackages
        val (bankEvents, bankFlags) = AccessibilityCapabilitiesManager.computeDesiredCapabilities(
            foregroundPackage = "com.egyptianbanks.instapay",
            visiblePackages = setOf("com.google.android.youtube")
        )
        assertEquals(0, bankEvents and AccessibilityEvent.TYPE_VIEW_SCROLLED)
        assertEquals(0, bankFlags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS)
    }

    @Test
    fun syncServiceInfo_skipsPolicyLookupWhenVisionAiInactiveOrBanking() {
        val service = allocateFakeService()
        var currentInfo: AccessibilityServiceInfo? = allocateServiceInfo()
        var policyCalls = 0
        AccessibilityCapabilitiesManager.policyProviderForTesting = {
            policyCalls++
            DevicePolicyBundle.defaultPolicy().copy(isScreenAiEnabledGlobally = true)
        }

        // Vision AI inactive -> must skip policy lookup completely
        AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { false }
        assertTrue(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { "com.android.chrome" },
                serviceInfoGetter = { currentInfo },
                serviceInfoSetter = { info -> currentInfo = info }
            )
        )
        assertEquals(0, policyCalls)

        // Vision AI active on banking app -> must still skip policy lookup
        AccessibilityCapabilitiesManager.invalidateCache(service)
        AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { true }
        assertFalse(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { "com.egyptianbanks.instapay" },
                serviceInfoGetter = { currentInfo },
                serviceInfoSetter = { info -> currentInfo = info }
            )
        )
        assertEquals(0, policyCalls)

        // Vision AI active on target package -> policy lookup is performed
        AccessibilityCapabilitiesManager.invalidateCache(service)
        assertTrue(
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = service,
                foregroundPackageProvider = { "com.android.chrome" },
                serviceInfoGetter = { currentInfo },
                serviceInfoSetter = { info -> currentInfo = info }
            )
        )
        assertEquals(1, policyCalls)
    }
}
