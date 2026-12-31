package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber
import java.lang.reflect.Proxy

class SupervisionRevocationSelfHealTest {

    @Before
    fun setUp() {
        ProtectionTransitionGuard.isTeardownInProgress = false
    }

    @After
    fun tearDown() {
        ProtectionTransitionGuard.isTeardownInProgress = false
    }

    @Test
    fun `buildLocalPreservingUnsupervisedPolicy preserves all local protection settings while clearing supervision fields`() {
        val customFortress = FortressProfile(
            id = "focus_deep",
            name = "Deep Focus",
            durationMinutes = 90,
            allowedPackages = setOf("com.xodo.pdf.reader")
        )
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 22,
            curfewStartMinute = 0,
            curfewEndHour = 6,
            curfewEndMinute = 0,
            isWeekendCurfewEnabled = true,
            weekendCurfewStartHour = 23,
            weekendCurfewStartMinute = 30,
            weekendCurfewEndHour = 8,
            weekendCurfewEndMinute = 15,
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
            isAdBlockingEnabled = true,
            isFullSystemFilteringEnabled = true,
            customBlacklistPackages = setOf("com.example.blocked"),
            customCurfewWhitelistPackages = setOf("com.whatsapp", "com.athanotify"),
            curfewVpnBypassPackages = setOf("com.whatsapp"),
            fortressesConfig = FortressesConfig(profiles = listOf(customFortress)),
            isSelfControlAllowed = false,
            selfControlCurfewAllowed = false,
            selfControlAppsAllowed = true,
            guardianUid = "guardian-42",
            guardianName = "Mentor",
            isSupervised = true,
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
            breakoutRequestedAt = 1_790_000_000_000L,
            breakoutUnlockAt = 1_790_086_400_000L,
            deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
            deactivationRequestedAt = 1_790_001_000_000L,
            deactivationUnlockAt = 1_790_173_800_000L,
            deactivationHasQr = true,
            guardianPolicySnapshot = """{"version":90}""",
            guardianLockedTargets = mapOf("curfew_toggle" to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue),
            appTimerConfig = AppTimerConfig(
                guardianFloorLimitsMinutes = mapOf("com.example.social" to 30)
            ),
            appScheduleConfig = AppScheduleConfig(
                guardianLockedSchedules = mapOf(
                    "com.example.social" to listOf(
                        AppScheduleWindow(
                            startMinuteOfDay = AppScheduleWindow.DEFAULT_NIGHT_START_MIN,
                            endMinuteOfDay = AppScheduleWindow.DEFAULT_NIGHT_END_MIN
                        )
                    )
                )
            ),
            remoteSelfControlResetRequestedAt = 1_790_002_000_000L,
            remoteSelfControlResetTarget = "ALL",
            remoteModeUnlockTarget = DevicePolicyBundle.REMOTE_MODE_UNLOCK_CURFEW,
            remoteModeUnlockRequestedAt = 1_790_003_000_000L,
            remoteTeardownRequestedAt = 1_790_004_000_000L,
            version = 93L,
            updatedAt = 1_790_005_000_000L
        )

        val now = 1_790_010_000_000L
        val healed = AccountabilityRepository.buildLocalPreservingUnsupervisedPolicy(
            localPolicy = localPolicy,
            nextVersion = 94L,
            now = now
        )

        assertFalse(healed.isSupervised)
        assertFalse(healed.isEffectivelySupervised)
        assertNull(healed.guardianUid)
        assertNull(healed.guardianName)
        assertNull(healed.breakoutStatus)
        assertNull(healed.breakoutRequestedAt)
        assertNull(healed.breakoutUnlockAt)
        assertNull(healed.deactivationStatus)
        assertNull(healed.deactivationRequestedAt)
        assertNull(healed.deactivationUnlockAt)
        assertFalse(healed.deactivationHasQr)
        assertNull(healed.guardianPolicySnapshot)
        assertTrue(healed.guardianLockedTargets.isEmpty())
        assertTrue(healed.appTimerConfig.guardianFloorLimitsMinutes.isEmpty())
        assertTrue(healed.appScheduleConfig.guardianLockedSchedules.isEmpty())
        assertNull(healed.remoteSelfControlResetRequestedAt)
        assertNull(healed.remoteSelfControlResetTarget)
        assertNull(healed.remoteModeUnlockTarget)
        assertNull(healed.remoteModeUnlockRequestedAt)
        assertNull(healed.remoteTeardownRequestedAt)
        assertEquals(94L, healed.version)
        assertEquals(now, healed.updatedAt)

        // Preserved local protection settings
        assertTrue(healed.isCurfewEnabled)
        assertEquals(22, healed.curfewStartHour)
        assertEquals(0, healed.curfewStartMinute)
        assertEquals(6, healed.curfewEndHour)
        assertEquals(0, healed.curfewEndMinute)
        assertTrue(healed.isWeekendCurfewEnabled)
        assertEquals(23, healed.weekendCurfewStartHour)
        assertEquals(30, healed.weekendCurfewStartMinute)
        assertEquals(8, healed.weekendCurfewEndHour)
        assertEquals(15, healed.weekendCurfewEndMinute)
        assertEquals(DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST, healed.dnsHost)
        assertTrue(healed.isAdBlockingEnabled)
        assertTrue(healed.isFullSystemFilteringEnabled)
        assertEquals(setOf("com.example.blocked"), healed.customBlacklistPackages)
        assertEquals(setOf("com.whatsapp", "com.athanotify"), healed.customCurfewWhitelistPackages)
        assertEquals(setOf("com.whatsapp"), healed.curfewVpnBypassPackages)
        assertEquals(
            localPolicy.fortressesConfig.normalized().getAllOrdered(),
            healed.fortressesConfig.getAllOrdered()
        )
        assertFalse(healed.isSelfControlAllowed)
        assertFalse(healed.selfControlCurfewAllowed)
        assertTrue(healed.selfControlAppsAllowed)
    }

    @Test
    fun `buildLocalPreservingUnsupervisedPolicy preserves completed breakout status when explicitly passed`() {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
            version = 10L
        )
        val healed = AccountabilityRepository.buildLocalPreservingUnsupervisedPolicy(
            localPolicy = localPolicy,
            nextVersion = 11L,
            now = 2_000L,
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
        )
        assertEquals(DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED, healed.breakoutStatus)
        assertFalse(healed.isSupervised)
        assertNull(healed.guardianUid)
    }

    @Test
    fun `saturatingNext prevents Long overflow`() {
        assertEquals(11L, AccountabilityRepository.saturatingNext(10L))
        assertEquals(Long.MAX_VALUE, AccountabilityRepository.saturatingNext(Long.MAX_VALUE))
    }

    @Test
    fun `cached stale supervised snapshot cannot resurrect revoked guardian`() = runBlocking {
        val localUnsupervised = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = false,
            guardianUid = null,
            version = 11L,
            updatedAt = 20_000L
        )
        val cachedStaleSupervisedMap = toNonNullMap(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                guardianUid = "guardian-revoked",
                guardianName = "Old Mentor",
                version = 10L,
                updatedAt = 19_000L
            ).toMap()
        )
        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { localUnsupervised },
            onApply = { _, _ ->
                appliedCount++
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = cachedStaleSupervisedMap,
                isFromCache = true
            )
            assertEquals(0, appliedCount)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `cached stale status change on supervised device is rejected`() = runBlocking {
        val requestedAt = 1_790_000_000_000L
        val unlockAt = requestedAt + DevicePolicyBundle.BREAKOUT_GRACE_PERIOD_MS
        val localPending = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
            breakoutRequestedAt = requestedAt,
            breakoutUnlockAt = unlockAt,
            version = 36L,
            updatedAt = 11_000L
        )
        val cachedOldNullMap = toNonNullMap(
            localPending.copy(
                breakoutStatus = null,
                breakoutRequestedAt = null,
                breakoutUnlockAt = null,
                version = 35L,
                updatedAt = 10_000L
            ).toMap()
        )
        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { localPending },
            onApply = { _, _ ->
                appliedCount++
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = cachedOldNullMap,
                isFromCache = true
            )
            assertEquals(0, appliedCount)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `lower version server breakout status merges only status fields without clobbering newer local settings`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            isCurfewEnabled = true,
            dnsHost = DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST,
            customBlacklistPackages = setOf("com.example.localblocked"),
            isSelfControlAllowed = true,
            breakoutStatus = null,
            version = 35L,
            updatedAt = 10_000L
        )
        val requestedAt = 1_790_000_000_000L
        val unlockAt = requestedAt + DevicePolicyBundle.BREAKOUT_GRACE_PERIOD_MS
        val olderServerWithBreakoutMap = toNonNullMap(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                guardianUid = "guardian-1",
                isCurfewEnabled = false,
                dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
                customBlacklistPackages = emptySet(),
                isSelfControlAllowed = false,
                breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
                breakoutRequestedAt = requestedAt,
                breakoutUnlockAt = unlockAt,
                version = 22L,
                updatedAt = 9_000L
            ).toMap()
        )
        var current = localPolicy
        var appliedPolicy: DevicePolicyBundle? = null
        val harness = createBridgeHarness(
            currentPolicy = { current },
            onApply = { policy, _ ->
                appliedPolicy = policy
                current = policy
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = olderServerWithBreakoutMap,
                isFromCache = false
            )
            val result = appliedPolicy
            assertNotNull(result)
            assertEquals(DevicePolicyBundle.BREAKOUT_STATUS_PENDING, result?.breakoutStatus)
            assertEquals(requestedAt, result?.breakoutRequestedAt)
            assertEquals(unlockAt, result?.breakoutUnlockAt)
            // Newer local fields preserved
            assertEquals(true, result?.isCurfewEnabled)
            assertEquals(DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST, result?.dnsHost)
            assertEquals(setOf("com.example.localblocked"), result?.customBlacklistPackages)
            assertEquals(true, result?.isSelfControlAllowed)
            assertEquals(36L, result?.version)
            assertEquals(10_001L, result?.updatedAt)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `server snapshot missing explicit supervision fields or retaining guardianUid does not revoke supervision`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            version = 20L,
            updatedAt = 5_000L
        )
        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { localPolicy },
            onApply = { _, _ ->
                appliedCount++
                true
            }
        )
        try {
            // Missing both isSupervised and guardianUid
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = mapOf("version" to 19L, "updatedAt" to 4_000L),
                isFromCache = false
            )
            // isSupervised=false while guardianUid is still non-null (inconsistent partial write)
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = mapOf(
                    "isSupervised" to false,
                    "guardianUid" to "guardian-1",
                    "version" to 19L,
                    "updatedAt" to 4_000L
                ),
                isFromCache = false
            )
            assertEquals(0, appliedCount)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `unsupervised device rejects stale equal-version breakout status change`() = runBlocking {
        val localUnsupervised = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = false,
            guardianUid = null,
            breakoutStatus = null,
            version = 15L,
            updatedAt = 8_000L
        )
        val staleBreakoutMap = toNonNullMap(
            localUnsupervised.copy(
                breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
                version = 15L,
                updatedAt = 7_000L
            ).toMap()
        )
        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { localUnsupervised },
            onApply = { _, _ ->
                appliedCount++
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = staleBreakoutMap,
                isFromCache = false
            )
            assertEquals(0, appliedCount)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `server verified revocation at lower version is accepted with forceOverride and preserves local curfew`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            guardianName = "Mentor",
            isCurfewEnabled = true,
            curfewStartHour = 22,
            curfewStartMinute = 0,
            curfewEndHour = 6,
            curfewEndMinute = 0,
            dnsHost = DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST,
            customCurfewWhitelistPackages = setOf("com.whatsapp"),
            curfewVpnBypassPackages = setOf("com.whatsapp"),
            version = 93L,
            updatedAt = 5_000L
        )
        val serverRevokedMap = toNonNullMap(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = false,
                guardianUid = null,
                guardianName = null,
                isCurfewEnabled = false,
                dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
                version = 92L,
                updatedAt = 4_000L
            ).toMap()
        )

        var current = localPolicy
        var appliedPolicy: DevicePolicyBundle? = null
        var appliedForceOverride: Boolean? = null

        val harness = createBridgeHarness(
            currentPolicy = { current },
            onApply = { policy, forceOverride ->
                appliedPolicy = policy
                appliedForceOverride = forceOverride
                current = policy
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = serverRevokedMap,
                isFromCache = false
            )

            val result = appliedPolicy
            assertNotNull("Server-verified revocation must be applied", result)
            assertEquals(true, appliedForceOverride)
            assertEquals(false, result?.isSupervised)
            assertNull(result?.guardianUid)
            assertEquals(94L, result?.version)
            assertEquals(5_001L, result?.updatedAt)
            assertEquals(true, result?.isCurfewEnabled)
            assertEquals(22, result?.curfewStartHour)
            assertEquals(0, result?.curfewStartMinute)
            assertEquals(6, result?.curfewEndHour)
            assertEquals(0, result?.curfewEndMinute)
            assertEquals(DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST, result?.dnsHost)
            assertEquals(setOf("com.whatsapp"), result?.customCurfewWhitelistPackages)
            assertEquals(setOf("com.whatsapp"), result?.curfewVpnBypassPackages)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `cached revocation at lower version is rejected to protect fresh pairing`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            isCurfewEnabled = true,
            curfewStartHour = 22,
            curfewEndHour = 6,
            version = 93L,
            updatedAt = 5_000L
        )
        val cachedRevokedMap = toNonNullMap(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = false,
                guardianUid = null,
                version = 92L,
                updatedAt = 4_000L
            ).toMap()
        )

        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { localPolicy },
            onApply = { _, _ ->
                appliedCount++
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = cachedRevokedMap,
                isFromCache = true
            )
            assertEquals(0, appliedCount)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `server verified breakout status change on supervised device is not blocked by lower version`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            guardianName = "Mentor",
            breakoutStatus = null,
            breakoutRequestedAt = null,
            breakoutUnlockAt = null,
            version = 35L,
            updatedAt = 10_000L
        )
        val requestedAt = 1_790_000_000_000L
        val unlockAt = requestedAt + DevicePolicyBundle.BREAKOUT_GRACE_PERIOD_MS
        val serverBreakoutMap = toNonNullMap(
            localPolicy.copy(
                breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
                breakoutRequestedAt = requestedAt,
                breakoutUnlockAt = unlockAt,
                version = 22L,
                updatedAt = 9_000L
            ).toMap()
        )

        var current = localPolicy
        var appliedPolicy: DevicePolicyBundle? = null
        var appliedForceOverride: Boolean? = null

        val harness = createBridgeHarness(
            currentPolicy = { current },
            onApply = { policy, forceOverride ->
                appliedPolicy = policy
                appliedForceOverride = forceOverride
                current = policy
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = serverBreakoutMap,
                isFromCache = false
            )

            val result = appliedPolicy
            assertNotNull("Server-verified breakout PENDING change must be accepted", result)
            assertEquals(true, appliedForceOverride)
            assertEquals(DevicePolicyBundle.BREAKOUT_STATUS_PENDING, result?.breakoutStatus)
            assertEquals(requestedAt, result?.breakoutRequestedAt)
            assertEquals(unlockAt, result?.breakoutUnlockAt)
            assertEquals(36L, result?.version)
            assertEquals(10_001L, result?.updatedAt)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `server verified deactivation status change on supervised device is not blocked by lower version`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            deactivationStatus = null,
            version = 35L,
            updatedAt = 10_000L
        )
        val requestedAt = 1_790_000_000_000L
        val unlockAt = requestedAt + DevicePolicyBundle.DEACTIVATION_DEFAULT_DELAY_MS
        val serverDeactivationMap = toNonNullMap(
            localPolicy.copy(
                deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                deactivationRequestedAt = requestedAt,
                deactivationUnlockAt = unlockAt,
                version = 22L,
                updatedAt = 9_000L
            ).toMap()
        )

        var current = localPolicy
        var appliedPolicy: DevicePolicyBundle? = null
        var appliedForceOverride: Boolean? = null

        val harness = createBridgeHarness(
            currentPolicy = { current },
            onApply = { policy, forceOverride ->
                appliedPolicy = policy
                appliedForceOverride = forceOverride
                current = policy
                true
            }
        )
        try {
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = serverDeactivationMap,
                isFromCache = false
            )

            val result = appliedPolicy
            assertNotNull("Server-verified deactivation PENDING change must be accepted", result)
            assertEquals(true, appliedForceOverride)
            assertEquals(DevicePolicyBundle.DEACTIVATION_STATUS_PENDING, result?.deactivationStatus)
            assertEquals(requestedAt, result?.deactivationRequestedAt)
            assertEquals(unlockAt, result?.deactivationUnlockAt)
            assertEquals(36L, result?.version)
            assertEquals(10_001L, result?.updatedAt)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `AccountabilityErrorResolver resolves typed message resource and masks raw technical exceptions`() {
        val context = FakePrefsContext()

        val offlineResolved = AccountabilityErrorResolver.resolveMessage(
            context,
            AccountabilityUserMessageException(R.string.error_revoke_offline)
        )
        assertEquals("OFFLINE_REVOKE_LOCALIZED", offlineResolved)

        val wrappedResolved = AccountabilityErrorResolver.resolveMessage(
            context,
            RuntimeException(
                "internal wrapper",
                AccountabilityUserMessageException(R.string.error_trusted_time_required)
            )
        )
        assertEquals("TRUSTED_TIME_REQUIRED_LOCALIZED", wrappedResolved)

        val rawError = RuntimeException("PERMISSION_DENIED: Missing or insufficient permissions for uid_secret_999")
        val maskedResolved = AccountabilityErrorResolver.resolveMessage(context, rawError)
        assertEquals("UNKNOWN_ERROR_LOCALIZED", maskedResolved)
        assertFalse(maskedResolved.contains("PERMISSION_DENIED"))
        assertFalse(maskedResolved.contains("uid_secret_999"))

        val nullResolved = AccountabilityErrorResolver.resolveMessage(context, null)
        assertEquals("UNKNOWN_ERROR_LOCALIZED", nullResolved)
    }

    @Test
    fun `SupervisionRevocationOutcome subtypes expose expected contracts`() {
        val cause = IllegalStateException("network timeout")
        val outcomes = listOf<SupervisionRevocationOutcome>(
            SupervisionRevocationOutcome.RevokedOnServer,
            SupervisionRevocationOutcome.UnverifiedPermissionDenied("ward-uid-42"),
            SupervisionRevocationOutcome.Failed(cause)
        )

        val mapped = outcomes.map { outcome ->
            when (outcome) {
                is SupervisionRevocationOutcome.RevokedOnServer -> "revoked"
                is SupervisionRevocationOutcome.UnverifiedPermissionDenied -> "unverified:${outcome.wardUid}"
                is SupervisionRevocationOutcome.Failed -> {
                    assertSame(cause, outcome.cause)
                    "failed"
                }
            }
        }
        assertEquals(listOf("revoked", "unverified:ward-uid-42", "failed"), mapped)
    }

    @Test
    fun `PolicyCloudSyncBridge stale log dedup ignores volatile heartbeat and capability timestamp changes`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = false,
            guardianUid = null,
            version = 20L,
            updatedAt = 20_000L
        )
        val staleBase = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = false,
            guardianUid = null,
            version = 10L,
            updatedAt = 10_000L,
            lastHeartbeat = 1_000L,
            wardCapabilitiesUpdatedAt = 1_000L,
            wardLocalVpnFallbackActive = false,
            wardSupportsDualApps = false
        )
        val staleVolatileChanged = staleBase.copy(
            lastHeartbeat = 99_000L,
            wardCapabilitiesUpdatedAt = 99_500L,
            wardLocalVpnFallbackActive = true,
            wardSupportsDualApps = true,
            wardActiveModesUpdatedAt = 99_900L
        )
        val staleSemanticChanged = staleBase.copy(isCurfewEnabled = !staleBase.isCurfewEnabled)

        assertEquals(
            PolicySnapshotFingerprintHelper.semanticFingerprint(staleBase),
            PolicySnapshotFingerprintHelper.semanticFingerprint(staleVolatileChanged)
        )
        assertTrue(
            PolicySnapshotFingerprintHelper.semanticFingerprint(staleBase) !=
                PolicySnapshotFingerprintHelper.semanticFingerprint(staleSemanticChanged)
        )

        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { localPolicy },
            onApply = { _, _ ->
                appliedCount++
                true
            }
        )
        val capturedLogs = mutableListOf<String>()
        val testTree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                capturedLogs.add(message)
            }
        }
        Timber.plant(testTree)
        try {
            val gen = harness.bridge.currentListenerGeneration()
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = toNonNullMap(staleBase.toMap()),
                isFromCache = false,
                hasPendingWrites = false
            )
            assertEquals(0, appliedCount)
            assertFalse(
                "First stale rejection must not be suppressed",
                capturedLogs.any { it.contains("Suppressed duplicate stale policy rejection log") }
            )

            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = toNonNullMap(staleVolatileChanged.toMap()),
                isFromCache = false,
                hasPendingWrites = false
            )
            assertEquals(0, appliedCount)
            assertTrue(
                "Second stale rejection differing only in volatile heartbeat/capability fields must be deduplicated",
                capturedLogs.any { it.contains("Suppressed duplicate stale policy rejection log") }
            )

            capturedLogs.clear()
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = toNonNullMap(staleSemanticChanged.toMap()),
                isFromCache = false,
                hasPendingWrites = false
            )
            assertEquals(0, appliedCount)
            assertFalse(
                "Semantic change must NOT be suppressed as duplicate stale rejection",
                capturedLogs.any { it.contains("Suppressed duplicate stale policy rejection log") }
            )
        } finally {
            Timber.uproot(testTree)
            harness.scope.cancel()
        }
    }

    @Test
    fun `pending local writes snapshot is skipped and server confirmed snapshot applies`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            isCurfewEnabled = false,
            version = 10L,
            updatedAt = 10_000L
        )
        val newerSnapshotMap = toNonNullMap(
            localPolicy.copy(
                isCurfewEnabled = true,
                version = 11L,
                updatedAt = 11_000L
            ).toMap()
        )
        var current = localPolicy
        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { current },
            onApply = { policy, _ ->
                appliedCount++
                current = policy
                true
            }
        )
        try {
            val gen = harness.bridge.currentListenerGeneration()
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = newerSnapshotMap,
                isFromCache = false,
                hasPendingWrites = true
            )
            assertEquals(0, appliedCount)

            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = newerSnapshotMap,
                isFromCache = false,
                hasPendingWrites = false
            )
            assertEquals(1, appliedCount)
            assertTrue(current.isCurfewEnabled)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `cached revocation deferred then accepted once server confirmation arrives`() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            version = 40L,
            updatedAt = 40_000L
        )
        val revokedMap = toNonNullMap(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = false,
                guardianUid = null,
                version = 39L,
                updatedAt = 39_000L
            ).toMap()
        )
        var current = localPolicy
        var appliedCount = 0
        val harness = createBridgeHarness(
            currentPolicy = { current },
            onApply = { policy, _ ->
                appliedCount++
                current = policy
                true
            }
        )
        try {
            val gen = harness.bridge.currentListenerGeneration()
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = revokedMap,
                isFromCache = true,
                hasPendingWrites = false
            )
            assertEquals(0, appliedCount)
            assertTrue(current.isSupervised)

            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = revokedMap,
                isFromCache = false,
                hasPendingWrites = false
            )
            assertEquals(1, appliedCount)
            assertFalse(current.isSupervised)
            assertNull(current.guardianUid)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun `isAuthoritativeRevocationVerified accepts migrated activeUid even when legacy uid denied`() {
        assertTrue(
            AccountabilityErrorResolver.isAuthoritativeRevocationVerified(
                originalWardUid = "legacy-anon-uid",
                resolvedActiveUid = "active-google-uid",
                targetUids = setOf("legacy-anon-uid", "active-google-uid"),
                revokedTargets = setOf("active-google-uid"),
                hasTransientFailure = false
            )
        )
        assertFalse(
            AccountabilityErrorResolver.isAuthoritativeRevocationVerified(
                originalWardUid = "legacy-anon-uid",
                resolvedActiveUid = "active-google-uid",
                targetUids = setOf("legacy-anon-uid", "active-google-uid"),
                revokedTargets = setOf("legacy-anon-uid"),
                hasTransientFailure = false
            )
        )
        assertFalse(
            AccountabilityErrorResolver.isAuthoritativeRevocationVerified(
                originalWardUid = "same-uid",
                resolvedActiveUid = "same-uid",
                targetUids = setOf("same-uid"),
                revokedTargets = emptySet(),
                hasTransientFailure = false
            )
        )
        assertFalse(
            AccountabilityErrorResolver.isAuthoritativeRevocationVerified(
                originalWardUid = "legacy-anon-uid",
                resolvedActiveUid = "active-google-uid",
                targetUids = setOf("legacy-anon-uid", "active-google-uid"),
                revokedTargets = setOf("active-google-uid"),
                hasTransientFailure = true
            )
        )
    }

    private data class BridgeHarness(
        val bridge: PolicyCloudSyncBridge,
        val scope: CoroutineScope
    )

    private fun createBridgeHarness(
        currentPolicy: () -> DevicePolicyBundle,
        onApply: (DevicePolicyBundle, Boolean) -> Boolean
    ): BridgeHarness {
        val context = FakePrefsContext()
        // Never start async Firebase ack coroutines in JVM tests
        val scope = CoroutineScope(SupervisorJob()).also { it.cancel() }
        val remoteHandler = RemoteTeardownHandler(
            appContext = context,
            executeTeardown = { Result.success(Unit) },
            onTeardownCompletedNotify = {}
        )
        val dummyPartnerDao = Proxy.newProxyInstance(
            PartnerDao::class.java.classLoader,
            arrayOf(PartnerDao::class.java)
        ) { _, method, _ ->
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                List::class.java -> emptyList<Any>()
                else -> null
            }
        } as PartnerDao
        val bridge = PolicyCloudSyncBridge(
            appContext = context,
            partnerDao = dummyPartnerDao,
            repositoryScope = scope,
            currentPolicyProvider = currentPolicy,
            remoteTeardownHandler = remoteHandler,
            onApplyCloudPolicy = onApply,
            isCloudSyncEnabledProvider = { true }
        )
        return BridgeHarness(bridge = bridge, scope = scope)
    }

    private fun toNonNullMap(map: Map<String, Any?>): Map<String, Any> = buildMap {
        for ((key, value) in map) {
            if (value != null) put(key, value)
        }
    }

    private class FakePrefsContext : ContextWrapper(null) {
        private val prefsByName = mutableMapOf<String, InMemorySharedPreferences>()

        private val fakeResources: Resources by lazy {
            @Suppress("DEPRECATION")
            object : Resources(null, null, null) {
                override fun getString(id: Int): String = when (id) {
                    R.string.error_revoke_offline -> "OFFLINE_REVOKE_LOCALIZED"
                    R.string.error_trusted_time_required -> "TRUSTED_TIME_REQUIRED_LOCALIZED"
                    R.string.error_unknown -> "UNKNOWN_ERROR_LOCALIZED"
                    else -> "res_$id"
                }
            }
        }

        override fun getApplicationContext(): Context = this

        override fun getPackageName(): String = "com.drmohammed.antiporn"

        override fun getResources(): Resources = fakeResources

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            return prefsByName.getOrPut(name ?: "default") { InMemorySharedPreferences() }
        }

        override fun getSystemService(name: String): Any? = null
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") ((values[key] as? Set<String>)?.toMutableSet() ?: defValues)
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, v: MutableSet<String>?) = apply { if (key != null) pending[key] = v?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) {
                    values.clear()
                    clearAll = false
                }
                for ((k, v) in pending) {
                    if (v == null) values.remove(k) else values[k] = v
                }
                pending.clear()
            }
        }
    }
}
