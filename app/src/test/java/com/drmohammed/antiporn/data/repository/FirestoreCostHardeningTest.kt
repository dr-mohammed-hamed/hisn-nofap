package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.model.InstalledAppDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

class FirestoreCostHardeningTest {

    @Before
    fun setUp() {
        ProtectionTransitionGuard.isTeardownInProgress = false
        WardCapabilitiesSyncGuard.reset()
        WardActiveModesTelemetrySyncer.resetForTesting()
    }

    @After
    fun tearDown() {
        ProtectionTransitionGuard.isTeardownInProgress = false
        WardCapabilitiesSyncGuard.reset()
        WardActiveModesTelemetrySyncer.resetForTesting()
    }

    // --- 1. WardCapabilitiesSyncGuard ---

    @Test
    fun capabilitiesGuard_skipsIdenticalPayloadWithinCooldown_evenWhenTimestampChanges() {
        val t0 = 100_000L
        val payload1 = mapOf<String, Any>(
            "wardHasAccessibilityService" to true,
            "wardHasUsageStats" to true,
            "wardCanWriteSecureSettings" to false,
            "wardCapabilitiesUpdatedAt" to 1_700_000_000_000L,
            "wardA11yTamperAt" to 0L
        )
        val fp1 = WardCapabilitiesSyncGuard.extractFingerprint("uid-1", payload1)
        assertFalse(WardCapabilitiesSyncGuard.shouldSkipSync(fp1, recordTamper = false, nowElapsedMs = t0))
        WardCapabilitiesSyncGuard.recordSynced(fp1, t0)

        val payload2 = payload1.toMutableMap().apply {
            put("wardCapabilitiesUpdatedAt", 1_700_000_060_000L)
        }
        val fp2 = WardCapabilitiesSyncGuard.extractFingerprint("uid-1", payload2)
        assertEquals(fp1, fp2)
        assertTrue(
            WardCapabilitiesSyncGuard.shouldSkipSync(
                current = fp2,
                recordTamper = false,
                nowElapsedMs = t0 + 60_000L
            )
        )
    }

    @Test
    fun capabilitiesGuard_neverSkipsOnRecordTamperOrStateChangeOrUidSwitchOrCooldownExpiry() {
        val t0 = 100_000L
        val basePayload = mapOf<String, Any>(
            "wardHasAccessibilityService" to true,
            "wardHasUsageStats" to true,
            "wardCanWriteSecureSettings" to true,
            "wardCapabilitiesUpdatedAt" to 1_700_000_000_000L
        )
        val fp1 = WardCapabilitiesSyncGuard.extractFingerprint("uid-1", basePayload)
        WardCapabilitiesSyncGuard.recordSynced(fp1, t0)

        // recordTamper = true must bypass cooldown immediately
        assertFalse(
            WardCapabilitiesSyncGuard.shouldSkipSync(
                current = fp1,
                recordTamper = true,
                nowElapsedMs = t0 + 1_000L
            )
        )

        // Real capability change must bypass cooldown immediately
        val changedPayload = basePayload.toMutableMap().apply {
            put("wardHasAccessibilityService", false)
        }
        val fpChanged = WardCapabilitiesSyncGuard.extractFingerprint("uid-1", changedPayload)
        assertFalse(
            WardCapabilitiesSyncGuard.shouldSkipSync(
                current = fpChanged,
                recordTamper = false,
                nowElapsedMs = t0 + 1_000L
            )
        )

        // Switching UID must bypass cooldown immediately
        val fpOtherUid = WardCapabilitiesSyncGuard.extractFingerprint("uid-2", basePayload)
        assertFalse(
            WardCapabilitiesSyncGuard.shouldSkipSync(
                current = fpOtherUid,
                recordTamper = false,
                nowElapsedMs = t0 + 1_000L
            )
        )

        // After cooldown expires, identical payload is allowed to sync again
        assertFalse(
            WardCapabilitiesSyncGuard.shouldSkipSync(
                current = fp1,
                recordTamper = false,
                nowElapsedMs = t0 + CAPABILITIES_SYNC_COOLDOWN_MS
            )
        )
    }

    // --- 2. WardActiveModesTelemetrySyncer ---

    @Test
    fun activeModesSyncer_skipsIdenticalWithinCooldown_andAllowsImmediateSyncOnStateChange() {
        val t0 = 50_000L
        val fpIdle = WardActiveModesTelemetrySyncer.ActiveModesFingerprint(
            uid = "ward-1",
            activeFortressId = null,
            activeFortressName = null,
            activeFortressIsEmergency = false,
            activeFortressEndsAtWall = 0L,
            isNightCurfewActive = false
        )
        assertFalse(WardActiveModesTelemetrySyncer.shouldSkipSync(fpIdle, t0))
        WardActiveModesTelemetrySyncer.recordSyncedForTesting(fpIdle, t0)

        // Identical within 5-min cooldown -> skip
        assertTrue(WardActiveModesTelemetrySyncer.shouldSkipSync(fpIdle, t0 + 60_000L))

        // Curfew becomes active -> must sync immediately
        val fpCurfew = fpIdle.copy(isNightCurfewActive = true)
        assertFalse(WardActiveModesTelemetrySyncer.shouldSkipSync(fpCurfew, t0 + 60_000L))

        // Fortress activates -> must sync immediately
        val fpFortress = fpIdle.copy(
            activeFortressId = "fortress_emergency",
            activeFortressName = "Emergency",
            activeFortressIsEmergency = true,
            activeFortressEndsAtWall = 1_700_003_600_000L
        )
        assertFalse(WardActiveModesTelemetrySyncer.shouldSkipSync(fpFortress, t0 + 60_000L))

        // Cooldown expires -> allowed
        assertFalse(
            WardActiveModesTelemetrySyncer.shouldSkipSync(
                fpIdle,
                t0 + WardActiveModesTelemetrySyncer.COOLDOWN_MS
            )
        )
    }

    // --- 3. AppInventoryManager Content Hash & Force Guarantee ---

    @Test
    fun inventoryHash_ignoresUpdatedAtAndListOrder_detectsRealChanges_andRespectsForce() {
        val appA = InstalledAppDto(
            packageName = "com.example.a",
            appName = "App A",
            isSuspended = false,
            updatedAt = 1_000L
        )
        val appB = InstalledAppDto(
            packageName = "com.example.b",
            appName = "App B",
            isSuspended = true,
            dailyUsedSecondsToday = 120,
            updatedAt = 2_000L
        )

        val hash1 = AppInventoryManager.computeInventoryContentHash("ward-1", listOf(appA, appB))
        val hash2 = AppInventoryManager.computeInventoryContentHash(
            "ward-1",
            listOf(appB.copy(updatedAt = 9_999L), appA.copy(updatedAt = 8_888L))
        )
        assertEquals(hash1, hash2)

        // Normal sync with identical hash skips upload
        assertTrue(
            AppInventoryManager.shouldSkipInventoryUpload(
                uid = "ward-1",
                contentHash = hash2,
                lastUid = "ward-1",
                lastHash = hash1,
                force = false
            )
        )

        // Forced guardian refresh MUST bypass hash deduplication
        assertFalse(
            AppInventoryManager.shouldSkipInventoryUpload(
                uid = "ward-1",
                contentHash = hash2,
                lastUid = "ward-1",
                lastHash = hash1,
                force = true
            )
        )

        // Any functional change (e.g., suspension toggled) produces a different hash
        val hashChanged = AppInventoryManager.computeInventoryContentHash(
            "ward-1",
            listOf(appA.copy(isSuspended = true), appB)
        )
        assertNotEquals(hash1, hashChanged)
        assertFalse(
            AppInventoryManager.shouldSkipInventoryUpload(
                uid = "ward-1",
                contentHash = hashChanged,
                lastUid = "ward-1",
                lastHash = hash1,
                force = false
            )
        )
    }

    // --- 4. PolicyCloudSyncBridge Content Hash Deduplication ---

    @Test
    fun policyUploadGuard_skipsIdenticalPayloadAtSameVersion_andAllowsRealEditsOrUidChange() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            version = 5L,
            isCurfewEnabled = true,
            lastHeartbeat = 1_000L
        )
        val sameWithNewHeartbeat = base.copy(lastHeartbeat = 9_999L)
        val changed = base.copy(isCurfewEnabled = false)

        val hashBase = PolicyCloudSyncBridge.computePolicyPayloadHash("uid-1", base.toMap())
        val hashHeartbeat = PolicyCloudSyncBridge.computePolicyPayloadHash("uid-1", sameWithNewHeartbeat.toMap())
        val hashChanged = PolicyCloudSyncBridge.computePolicyPayloadHash("uid-1", changed.toMap())

        assertEquals(hashBase, hashHeartbeat)
        assertNotEquals(hashBase, hashChanged)

        // Identical payload + same version + same UID -> skip
        assertTrue(
            PolicyCloudSyncBridge.shouldSkipPolicyUpload(
                uid = "uid-1",
                version = 5L,
                payloadHash = hashHeartbeat,
                lastUid = "uid-1",
                lastVersion = 5L,
                lastHash = hashBase
            )
        )

        // Changed policy content -> upload
        assertFalse(
            PolicyCloudSyncBridge.shouldSkipPolicyUpload(
                uid = "uid-1",
                version = 5L,
                payloadHash = hashChanged,
                lastUid = "uid-1",
                lastVersion = 5L,
                lastHash = hashBase
            )
        )

        // Different UID -> upload
        assertFalse(
            PolicyCloudSyncBridge.shouldSkipPolicyUpload(
                uid = "uid-2",
                version = 5L,
                payloadHash = hashBase,
                lastUid = "uid-1",
                lastVersion = 5L,
                lastHash = hashBase
            )
        )

        // Newer version -> upload
        assertFalse(
            PolicyCloudSyncBridge.shouldSkipPolicyUpload(
                uid = "uid-1",
                version = 6L,
                payloadHash = hashBase,
                lastUid = "uid-1",
                lastVersion = 5L,
                lastHash = hashBase
            )
        )
    }

    // --- 5. firestore.rules Backward-Compatibility & Zero-Breakage Regression Checks ---

    @Test
    fun firestoreRules_preservesOldClientCompatibilityAndSafeDeleteRules() {
        val candidates = listOf(File("firestore.rules"), File("../firestore.rules"))
        val rulesFile = candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("firestore.rules not found from working dir ${File(".").absolutePath}")
        val rules = rulesFile.readText()

        // 1. uid_mappings must block collection listing while allowing single get
        val uidMappingsBlock = rules.substringAfter("match /uid_mappings/{oldUid}")
        assertTrue("uid_mappings must allow get", uidMappingsBlock.contains("allow get: if request.auth != null;"))
        assertTrue("uid_mappings must block list", uidMappingsBlock.contains("allow list: if false;"))

        // 2. users/{userId} and nested subcollections must keep allow delete separate from request.resource checks
        val usersBlock = rules.substringAfter("match /users/{userId}")
            .substringBefore("match /inventories/{wardUid}")
        assertFalse("users rules must not put request.resource on allow write", usersBlock.contains("allow write:"))
        assertEquals(
            "Both users/{userId} and /{document=**} must explicitly allow delete without request.resource",
            2,
            Regex("""allow delete:\s*if isOwner\(userId\);""").findAll(usersBlock).count()
        )

        // 3. Every legacy request.query.limit check must allow null so older app clients never fail;
        //    the brand-new unlock_requests subcollection has no legacy clients and must require a limit <= 100.
        val unlockRequestsSection = rules.substringAfter("match /policies/{wardUid}/unlock_requests/{requestDocId}")
            .substringBefore("allow create:")
        assertTrue(
            "unlock_requests must require non-null request.query.limit",
            unlockRequestsSection.contains("request.query.limit != null")
        )
        assertTrue(
            "unlock_requests must cap request.query.limit <= 100",
            unlockRequestsSection.contains("request.query.limit <= 100")
        )
        val legacyRules = rules.replace(unlockRequestsSection, "")
        val limitExpressions = Regex("""request\.query\.limit[^\n;)]*""").findAll(legacyRules).map { it.value }.toList()
        assertTrue("Expected legacy query limit rules in firestore.rules", limitExpressions.isNotEmpty())
        val linesWithLimit = legacyRules.lines().filter { it.contains("request.query.limit") }
        for (line in linesWithLimit) {
            assertTrue(
                "Backward-compat violation: line must permit request.query.limit == null -> $line",
                line.contains("request.query.limit == null")
            )
        }

        // 4. Policy field cap (150) must have generous headroom over actual DevicePolicyBundle + telemetry fields
        val actualPolicyFieldCount = DevicePolicyBundle.defaultPolicy().toMap().size
        assertTrue(
            "Policy field cap 150 must leave generous headroom over $actualPolicyFieldCount base fields",
            actualPolicyFieldCount + 30 <= 150
        )

        // 5. Pairings create & update must both enforce key-count cap <= 20
        val pairingsBlock = rules.substringAfter("match /pairings/{code}")
            .substringBefore("match /policies/{wardUid}")
        assertEquals(
            "Both pairings create and update must enforce request.resource.data.size() <= 20",
            2,
            Regex("""request\.resource\.data\.size\(\)\s*<=\s*20""").findAll(pairingsBlock).count()
        )

        // 6. Inventories must block list and cap apps array size <= 1500
        val inventoriesBlock = rules.substringAfter("match /inventories/{wardUid}")
        assertTrue("inventories must block list", inventoriesBlock.contains("allow list: if false;"))
        assertTrue("inventories must cap apps size <= 1500", inventoriesBlock.contains("request.resource.data.apps.size() <= 1500"))

        // 7. Finding 06: Case 3 must lock guardianPolicySnapshot (checking == null, not 'in resource.data')
        // and lock/monotonically tighten appScheduleConfig & guardianLockedSchedules
        val case3Block = rules.substringAfter("// Case 3:")
            .substringBefore("// Case 4:")
        assertTrue(
            "Case 3 must guard guardianPolicySnapshot using == null check",
            case3Block.contains("resource.data.get('guardianPolicySnapshot', null) == null ||") &&
                case3Block.contains("request.resource.data.get('guardianPolicySnapshot', null) == resource.data.get('guardianPolicySnapshot', null)")
        )
        assertTrue(
            "Case 3 must lock appScheduleConfig under selfControlAppsAllowed with legacy carve-out",
            case3Block.contains("request.resource.data.get('appScheduleConfig', null) == resource.data.get('appScheduleConfig', null)") &&
                case3Block.contains("!('appScheduleConfig' in resource.data)")
        )
        assertTrue(
            "Case 3 must enforce monotonic tightening on guardianLockedSchedules",
            case3Block.contains("request.resource.data.appScheduleConfig.get('guardianLockedSchedules', null) ==") &&
                case3Block.contains("request.resource.data.appScheduleConfig.appSchedules.keys().hasAll(")
        )

        // 8. Finding 07: Case 5c must enforce fixed 48h deactivation (171900000) without 24h QR shortcut (85500000)
        val case5cBlock = rules.substringAfter("// Case 5c:")
            .substringBefore("// Case 5d:")
        assertTrue(
            "Case 5c must enforce 48h deactivation unlock floor (171900000)",
            case5cBlock.contains("request.resource.data.get('deactivationUnlockAt', 0) >= request.time.toMillis() + 171900000")
        )
        assertFalse(
            "Case 5c must NOT contain 24h QR shortcut (85500000)",
            case5cBlock.contains("85500000")
        )

        // 9. Finding 08: Pairing claim must verify pairedGuardianUid == request.auth.uid and expiry grace,
        // and pairings create/update must enforce 20-min skew bound (1200000)
        val case2Block = rules.substringAfter("// Case 2:")
            .substringBefore("// Case 3:")
        assertTrue(
            "Case 2 must verify pairedGuardianUid == request.auth.uid",
            case2Block.contains(".data.pairedGuardianUid == request.auth.uid")
        )
        assertTrue(
            "Case 2 must verify pairing expiry with 2-minute grace window",
            case2Block.contains(".data.expiresAt + 120000 >= request.time.toMillis()")
        )
        assertEquals(
            "Both pairings create and owner update must enforce + 1200000 expiry bound",
            2,
            Regex("""request\.time\.toMillis\(\)\s*\+\s*1200000""").findAll(pairingsBlock).count()
        )
    }

    @Test
    fun policyPayloadHashGuard_throttlesAutoResyncWithinCooldown_andAllowsAfterCooldownOrClockRewind() {
        val key = "uid-1:5:1000:false:true"
        assertFalse(
            PolicyPayloadHashGuard.shouldThrottleAutoResync(
                resyncKey = key,
                lastKey = null,
                lastElapsedMs = 0L,
                nowElapsedMs = 10_000L
            )
        )
        assertTrue(
            PolicyPayloadHashGuard.shouldThrottleAutoResync(
                resyncKey = key,
                lastKey = key,
                lastElapsedMs = 10_000L,
                nowElapsedMs = 10_000L + 59_999L
            )
        )
        assertFalse(
            PolicyPayloadHashGuard.shouldThrottleAutoResync(
                resyncKey = key,
                lastKey = key,
                lastElapsedMs = 10_000L,
                nowElapsedMs = 10_000L + PolicyPayloadHashGuard.AUTO_RESYNC_COOLDOWN_MS
            )
        )
        // Clock rewind (nowElapsedMs < lastElapsedMs) must fail-open and not throttle
        assertFalse(
            PolicyPayloadHashGuard.shouldThrottleAutoResync(
                resyncKey = key,
                lastKey = key,
                lastElapsedMs = 50_000L,
                nowElapsedMs = 10_000L
            )
        )
        // Different key must not throttle
        assertFalse(
            PolicyPayloadHashGuard.shouldThrottleAutoResync(
                resyncKey = "uid-1:6:2000:false:true",
                lastKey = key,
                lastElapsedMs = 10_000L,
                nowElapsedMs = 15_000L
            )
        )
    }

    @Test
    fun wardCapabilitiesAndActiveModes_doNotSkipOnClockRewindOrUidSwitch() {
        val capFp = WardCapabilitiesSyncGuard.extractFingerprint(
            uid = "ward-1",
            payload = mapOf("wardHasAccessibilityService" to true)
        )
        WardCapabilitiesSyncGuard.recordSynced(capFp, nowElapsedMs = 100_000L)
        assertFalse(
            "Clock rewind must not skip capabilities sync",
            WardCapabilitiesSyncGuard.shouldSkipSync(capFp, recordTamper = false, nowElapsedMs = 50_000L)
        )

        val modeFp = WardActiveModesTelemetrySyncer.ActiveModesFingerprint(
            uid = "ward-1",
            activeFortressId = "f1",
            activeFortressName = "Focus",
            activeFortressIsEmergency = false,
            activeFortressEndsAtWall = 999L,
            isNightCurfewActive = true
        )
        WardActiveModesTelemetrySyncer.recordSyncedForTesting(modeFp, nowElapsedMs = 100_000L)
        assertFalse(
            "Clock rewind must not skip active modes sync",
            WardActiveModesTelemetrySyncer.shouldSkipSync(modeFp, nowElapsedMs = 50_000L)
        )
        assertFalse(
            "Different UID must not skip active modes sync",
            WardActiveModesTelemetrySyncer.shouldSkipSync(modeFp.copy(uid = "ward-2"), nowElapsedMs = 105_000L)
        )
        assertFalse(
            "Changed activeLockTypes must not skip active modes sync",
            WardActiveModesTelemetrySyncer.shouldSkipSync(
                modeFp.copy(activeLockTypes = listOf("qr_code")),
                nowElapsedMs = 105_000L
            )
        )
        assertFalse(
            "Changed lockCombinationMode must not skip active modes sync",
            WardActiveModesTelemetrySyncer.shouldSkipSync(
                modeFp.copy(lockCombinationMode = "or"),
                nowElapsedMs = 105_000L
            )
        )
        assertFalse(
            "Changed timeLockUnlockAtMs must not skip active modes sync",
            WardActiveModesTelemetrySyncer.shouldSkipSync(
                modeFp.copy(timeLockUnlockAtMs = 123_456L),
                nowElapsedMs = 105_000L
            )
        )
        assertFalse(
            "Changed emergencyRecoveryLocks must not skip active modes sync",
            WardActiveModesTelemetrySyncer.shouldSkipSync(
                modeFp.copy(emergencyRecoveryLocks = listOf("nfc_tag")),
                nowElapsedMs = 105_000L
            )
        )
    }

    // --- 6. Case 4 Capability Rules, Semantic Fingerprinting & Pending-Writes Guard ---

    @Test
    fun firestoreRules_case4AllowsWardVpnFallbackAndDualAppsWithBoolGuards() {
        val candidates = listOf(File("firestore.rules"), File("../firestore.rules"))
        val rulesFile = candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("firestore.rules not found from working dir ${File(".").absolutePath}")
        val rules = rulesFile.readText()
        val case4Block = rules.substringAfter("// Case 4:")
            .substringBefore("// Case 4b:")

        assertTrue(
            "Case 4 allow-list must include wardLocalVpnFallbackActive",
            case4Block.contains("'wardLocalVpnFallbackActive'")
        )
        assertTrue(
            "Case 4 allow-list must include wardSupportsDualApps",
            case4Block.contains("'wardSupportsDualApps'")
        )
        assertTrue(
            "Case 4 must enforce bool guard on wardLocalVpnFallbackActive",
            case4Block.contains("(!('wardLocalVpnFallbackActive' in request.resource.data) || request.resource.data.wardLocalVpnFallbackActive is bool)")
        )
        assertTrue(
            "Case 4 must enforce bool guard on wardSupportsDualApps",
            case4Block.contains("(!('wardSupportsDualApps' in request.resource.data) || request.resource.data.wardSupportsDualApps is bool)")
        )
    }

    @Test
    fun semanticFingerprint_ignoresVolatileTelemetryAndDetectsPolicyChanges() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
            isSelfControlAllowed = false,
            breakoutStatus = null,
            version = 12L,
            updatedAt = 1_700_000_000_000L
        )
        val telemetryMutated = base.copy(
            lastHeartbeat = 1_700_000_123_000L,
            wardHasAccessibilityService = true,
            wardHasUsageStats = true,
            wardCanWriteSecureSettings = true,
            wardLocalVpnFallbackActive = true,
            wardCapabilitiesUpdatedAt = 1_700_000_123_000L,
            wardA11yTamperAt = 1_700_000_050_000L,
            wardSdkInt = 35,
            wardNeedsGalaxyStoreKsp = true,
            wardHasKnoxServicePlugin = true,
            wardSupportsDualApps = true,
            wardActiveFortressId = "fortress_focus",
            wardActiveFortressName = "Focus",
            wardActiveFortressIsEmergency = true,
            wardActiveFortressEndsAtWall = 1_700_003_600_000L,
            wardIsCurfewActiveNow = true,
            wardActiveModesUpdatedAt = 1_700_000_200_000L,
            wardActiveLockTypes = listOf("qr_code", "time_lock_vault"),
            wardLockCombinationMode = "or",
            wardTimeLockUnlockAtMs = 1_700_010_000_000L,
            wardEmergencyRecoveryLocks = listOf("nfc_tag"),
            wardLockedOptionIds = listOf("curfew_toggle")
        )

        val baseFp = PolicySnapshotFingerprintHelper.semanticFingerprint(base)
        assertEquals(
            "Volatile telemetry updates must not change semanticFingerprint",
            baseFp,
            PolicySnapshotFingerprintHelper.semanticFingerprint(telemetryMutated)
        )
        assertNotEquals(
            "breakoutStatus change must alter semanticFingerprint",
            baseFp,
            PolicySnapshotFingerprintHelper.semanticFingerprint(
                base.copy(breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING)
            )
        )
        assertNotEquals(
            "isSupervised change must alter semanticFingerprint",
            baseFp,
            PolicySnapshotFingerprintHelper.semanticFingerprint(base.copy(isSupervised = false))
        )
        assertNotEquals(
            "dnsHost change must alter semanticFingerprint",
            baseFp,
            PolicySnapshotFingerprintHelper.semanticFingerprint(
                base.copy(dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST)
            )
        )
        assertNotEquals(
            "isSelfControlAllowed change must alter semanticFingerprint",
            baseFp,
            PolicySnapshotFingerprintHelper.semanticFingerprint(base.copy(isSelfControlAllowed = true))
        )
    }

    @Test
    fun policyCloudSyncBridge_skipsPendingLocalWritesForStatusAndSupervisionChanges() = runBlocking {
        val localPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            breakoutStatus = null,
            version = 35L,
            updatedAt = 10_000L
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
            val pendingBreakoutMap = toNonNullMap(
                localPolicy.copy(
                    breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
                    breakoutRequestedAt = 1_790_000_000_000L,
                    breakoutUnlockAt = 1_790_086_400_000L,
                    version = 36L,
                    updatedAt = 11_000L
                ).toMap()
            )
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = pendingBreakoutMap,
                isFromCache = false,
                hasPendingWrites = true
            )

            val pendingRevocationMap = toNonNullMap(
                localPolicy.copy(
                    isSupervised = false,
                    guardianUid = null,
                    guardianName = null,
                    version = 36L,
                    updatedAt = 11_000L
                ).toMap()
            )
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = harness.bridge.currentListenerGeneration(),
                data = pendingRevocationMap,
                isFromCache = false,
                hasPendingWrites = true
            )

            assertEquals("Pending local writes must never call onApplyCloudPolicy", 0, appliedCount)
            assertEquals("Local version must not bump on pending writes", 35L, current.version)
            assertTrue("Supervision must remain intact on pending writes", current.isSupervised)
            assertNull("breakoutStatus must remain unchanged on pending writes", current.breakoutStatus)
        } finally {
            harness.scope.cancel()
        }
    }

    @Test
    fun policyCloudSyncBridge_cachedRevocationConfirmedByServerMetadataEvent_appliesOnce() = runBlocking {
        val localSupervised = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            isCurfewEnabled = true,
            version = 93L,
            updatedAt = 5_000L
        )
        val revokedData = toNonNullMap(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = false,
                guardianUid = null,
                version = 92L,
                updatedAt = 4_000L
            ).toMap()
        )
        var current = localSupervised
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
            // 1. Cached revocation must be deferred
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = revokedData,
                isFromCache = true,
                hasPendingWrites = false
            )
            assertEquals(0, appliedCount)
            assertTrue(current.isSupervised)

            // 2. Subsequent server-confirmed metadata event (isFromCache=false) must proceed and apply
            harness.bridge.processSnapshotForTesting(
                uid = "ward-1",
                gen = gen,
                data = revokedData,
                isFromCache = false,
                hasPendingWrites = false
            )
            assertEquals(1, appliedCount)
            assertFalse(current.isSupervised)
            assertNull(current.guardianUid)
            assertEquals(94L, current.version)
            assertTrue(current.isCurfewEnabled)
        } finally {
            harness.scope.cancel()
        }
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

        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefsByName.getOrPut(name ?: "default") { InMemorySharedPreferences() }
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
