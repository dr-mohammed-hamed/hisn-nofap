package com.drmohammed.antiporn.ui.control.web

import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe

class WebFilterOptionLockDelegateTest {

    private lateinit var store: SelfControlLockStore
    private lateinit var policyFlow: MutableStateFlow<DevicePolicyBundle>
    private lateinit var policyRepository: PolicyRepository
    private val launchedRequests = mutableListOf<Pair<String, String>>()
    private val activeCallbacks = linkedMapOf<String, (SelfControlGuard.UnlockResult) -> Unit>()

    @Before
    fun setUp() {
        val prefs = GateTestSharedPreferences()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { 50_000L },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { 1_750_000_000_000L }
        )
        store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 1_750_000_000_000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 50_000L }
        )
        policyFlow = MutableStateFlow(DevicePolicyBundle.defaultPolicy())
        policyRepository = allocateInstance(PolicyRepository::class.java)
        setField(policyRepository, "_currentPolicyFlow", policyFlow)
        launchedRequests.clear()
        activeCallbacks.clear()
    }

    private fun createDelegate(isRemote: Boolean): WebFilterOptionLockDelegate {
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = { requestKey, targetId, _, onResult ->
                launchedRequests += requestKey to targetId
                activeCallbacks[requestKey] = onResult
            },
            exportGuardPendingFlow = { null },
            reattachGuardPendingUnlock = { _, _, _ -> },
            policyProvider = { policyFlow.value }
        )
        return allocateInstance(WebFilterOptionLockDelegate::class.java).also { delegate ->
            setField(delegate, "lockStore", store)
            setField(delegate, "policyRepository", policyRepository)
            setField(delegate, "isRemote", isRemote)
            setField(delegate, "optionLockHelper", helper)
            setField(delegate, "authorizedInDraft", mutableSetOf<String>())
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeWeakenedDiff(
        delegate: WebFilterOptionLockDelegate,
        state: WebFilterUiState
    ): Set<String> {
        val method = WebFilterOptionLockDelegate::class.java.getDeclaredMethod(
            "computeUnverifiedWeakenedTargets",
            WebFilterUiState::class.java
        )
        method.isAccessible = true
        return method.invoke(delegate, state) as Set<String>
    }

    private fun resolveRequest(requestKey: String, granted: Boolean) {
        val callback = requireNotNull(activeCallbacks.remove(requestKey)) {
            "No active unlock request for key=$requestKey"
        }
        callback(SelfControlGuard.UnlockResult(granted = granted))
    }

    private fun <T> allocateInstance(clazz: Class<T>): T {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        @Suppress("UNCHECKED_CAST")
        return unsafe.allocateInstance(clazz) as T
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    @Test
    fun computeUnverifiedWeakenedTargets_detectsWeakeningAndIgnoresStrengthening() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            isBlockExternalVpnEnabled = true,
            isIncognitoBlocked = true,
            isYouTubeRestrictedModeEnabled = true,
            isForceGoogleSearchEnabled = true,
            isFullSystemFilteringEnabled = true,
            isAdBlockingEnabled = true,
            isLocalVpnFallbackEnabled = true,
            customBlockedUrls = setOf("blocked.example"),
            customAllowedUrls = setOf("allowed.example"),
            unmanagedBrowserGuardConfig = UnmanagedBrowserGuardConfig(
                isEnabled = true,
                defaultReaction = UnmanagedBrowserReaction.SUSPEND_BROWSER
            )
        )
        val delegate = createDelegate(isRemote = false)
        val baseState = WebFilterUiState.fromPolicy(isRemote = false, wardId = "", policy = initial)

        assertTrue(invokeWeakenedDiff(delegate, baseState).isEmpty())

        val weakenedState = baseState.copy(
            dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
            isWhitelistOnlyMode = false,
            isBlockExternalVpn = false,
            isIncognitoBlocked = false,
            isYouTubeRestricted = false,
            isForceGoogleSearchEnabled = false,
            isFullSystemFiltering = false,
            isAdBlocking = false,
            isLocalVpnFallbackEnabled = false,
            blockedUrls = emptySet(),
            allowedUrls = emptySet(),
            unmanagedBrowserGuardConfig = UnmanagedBrowserGuardConfig(isEnabled = false)
        )
        assertEquals(
            setOf(
                LockTargetIds.WEB_DNS,
                LockTargetIds.WEB_SITE_MODE,
                LockTargetIds.WEB_SITE_RULES,
                LockTargetIds.WEB_EXTERNAL_VPN,
                LockTargetIds.WEB_INCOGNITO,
                LockTargetIds.WEB_YOUTUBE_RESTRICTED,
                LockTargetIds.WEB_FORCE_GOOGLE,
                LockTargetIds.WEB_FULL_SYSTEM,
                LockTargetIds.WEB_BLOCK_ADS,
                LockTargetIds.WEB_LOCAL_VPN_FALLBACK
            ),
            invokeWeakenedDiff(delegate, weakenedState)
        )

        val strengtheningOnly = WebFilterUiState.fromPolicy(
            isRemote = false,
            wardId = "",
            policy = DevicePolicyBundle.defaultPolicy().copy(
                browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF,
                isFullSystemFilteringEnabled = false,
                isAdBlockingEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        ).copy(
            isWhitelistOnlyMode = true,
            isFullSystemFiltering = true,
            isAdBlocking = false,
            isYouTubeRestricted = true,
            blockedUrls = setOf("new-block.example")
        )
        assertTrue(invokeWeakenedDiff(delegate, strengtheningOnly).isEmpty())
    }

    @Test
    fun clearAllDraftAuthorizations_resetsAllTrackedGrantsAndReEnablesInterception() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
            isIncognitoBlocked = true,
            customBlockedUrls = setOf("blocked.example")
        )
        policyFlow.value = initial
        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))

        val delegate = createDelegate(isRemote = false)
        val draft = WebFilterUiState.fromPolicy(isRemote = false, wardId = "", policy = initial).copy(
            dnsHost = "  ${DevicePolicyBundle.CLEANBROWSING_FAMILY_DNS_HOST.uppercase()}  ",
            isIncognitoBlocked = false,
            blockedUrls = emptySet()
        )

        delegate.authorizedInDraft += LockTargetIds.WEB_INCOGNITO
        delegate.authorizedDnsHost = DevicePolicyBundle.CLEANBROWSING_FAMILY_DNS_HOST.lowercase()
        delegate.dnsPickerUnlockedOnce = true
        delegate.authorizedSiteRulesSnapshot = emptySet<String>() to emptySet()

        assertTrue(invokeWeakenedDiff(delegate, draft).isEmpty())

        var allowedCalls = 0
        delegate.interceptSaveIfWeakened(draft) { allowedCalls++ }
        assertEquals(1, allowedCalls)
        assertTrue(launchedRequests.isEmpty())

        delegate.clearAllDraftAuthorizations()

        assertTrue(delegate.authorizedInDraft.isEmpty())
        assertNull(delegate.authorizedDnsHost)
        assertFalse(delegate.dnsPickerUnlockedOnce)
        assertNull(delegate.authorizedSiteRulesSnapshot)
        assertEquals(
            setOf(
                LockTargetIds.WEB_DNS,
                LockTargetIds.WEB_INCOGNITO,
                LockTargetIds.WEB_SITE_RULES
            ),
            invokeWeakenedDiff(delegate, draft)
        )

        delegate.interceptSaveIfWeakened(draft) { allowedCalls++ }
        assertEquals(1, allowedCalls)
        assertEquals(
            listOf("${WebFilterOptionLockDelegate.REQ_UNLOCK_WEB_SAVE}_step_0" to LockTargetIds.WEB_DNS),
            launchedRequests
        )
        resolveRequest("${WebFilterOptionLockDelegate.REQ_UNLOCK_WEB_SAVE}_step_0", granted = true)
        assertEquals(2, allowedCalls)
    }

    @Test
    fun isLocalTargetLocked_andInterceptSave_matchRemoteAndGuardianLockSemantics() {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = false,
            guardianLockedTargets = mapOf(
                LockTargetIds.WEB_FORCE_GOOGLE to GuardianTargetLockMode.HARD_LOCKED.wireValue
            ),
            isForceGoogleSearchEnabled = true,
            isIncognitoBlocked = true
        )
        policyFlow.value = localPolicy
        assertTrue(store.setRuleFor(LockTargetIds.WEB_INCOGNITO, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))

        val localDelegate = createDelegate(isRemote = false)
        assertTrue(localDelegate.isLocalTargetLocked(LockTargetIds.WEB_INCOGNITO))
        // Unsupervised policy must ignore stale guardianLockedTargets entries
        assertFalse(localDelegate.isLocalTargetLocked(LockTargetIds.WEB_FORCE_GOOGLE))

        val supervisedPolicy = localPolicy.copy(isSupervised = true)
        policyFlow.value = supervisedPolicy
        assertTrue(localDelegate.isLocalTargetLocked(LockTargetIds.WEB_FORCE_GOOGLE))

        val weakenedGuardianState = WebFilterUiState.fromPolicy(
            isRemote = false,
            wardId = "",
            policy = supervisedPolicy
        ).copy(isForceGoogleSearchEnabled = false)

        var localAllowedCalls = 0
        localDelegate.interceptSaveIfWeakened(weakenedGuardianState) { localAllowedCalls++ }
        assertEquals(0, localAllowedCalls)
        assertEquals(
            listOf("${WebFilterOptionLockDelegate.REQ_UNLOCK_WEB_SAVE}_step_0" to LockTargetIds.WEB_FORCE_GOOGLE),
            launchedRequests
        )

        // Remote guardian mode bypasses all local lock checks and save interception
        launchedRequests.clear()
        val remoteDelegate = createDelegate(isRemote = true)
        assertFalse(remoteDelegate.isLocalTargetLocked(LockTargetIds.WEB_INCOGNITO))
        assertFalse(remoteDelegate.isLocalTargetLocked(LockTargetIds.WEB_FORCE_GOOGLE))

        var remoteAllowedCalls = 0
        remoteDelegate.interceptSaveIfWeakened(
            weakenedGuardianState.copy(isRemote = true)
        ) { remoteAllowedCalls++ }
        assertEquals(1, remoteAllowedCalls)
        assertTrue(launchedRequests.isEmpty())
    }

    @Test
    fun computeUnverifiedWeakenedTargets_disablingFreezeUnmanagedBrowsers_emitsAppNewInstalls() {
        val delegate = createDelegate(isRemote = false)
        val initialPolicy = DevicePolicyBundle.defaultPolicy().copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
                freezeUnmanagedBrowsers = true
            )
        )
        val weakened = WebFilterUiState.fromPolicy(false, "", initialPolicy).copy(
            newInstallFreezeConfig = initialPolicy.newInstallFreezeConfig.copy(
                freezeUnmanagedBrowsers = false
            )
        )
        assertTrue(LockTargetIds.APP_NEW_INSTALLS in invokeWeakenedDiff(delegate, weakened))

        val offPolicy = DevicePolicyBundle.defaultPolicy().copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.OFF
            )
        )
        val tightened = WebFilterUiState.fromPolicy(false, "", offPolicy).copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
                freezeUnmanagedBrowsers = true
            )
        )
        assertFalse(LockTargetIds.APP_NEW_INSTALLS in invokeWeakenedDiff(delegate, tightened))

        val allPolicy = DevicePolicyBundle.defaultPolicy().copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL
            )
        )
        val downgradedAllToCustom = WebFilterUiState.fromPolicy(false, "", allPolicy).copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
                freezeUnmanagedBrowsers = true
            )
        )
        assertTrue(LockTargetIds.APP_NEW_INSTALLS in invokeWeakenedDiff(delegate, downgradedAllToCustom))

        val downgradedCustomToOff = WebFilterUiState.fromPolicy(false, "", initialPolicy).copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.OFF
            )
        )
        assertTrue(LockTargetIds.APP_NEW_INSTALLS in invokeWeakenedDiff(delegate, downgradedCustomToOff))
    }
}
