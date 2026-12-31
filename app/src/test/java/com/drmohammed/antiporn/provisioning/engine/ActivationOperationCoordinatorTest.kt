package com.drmohammed.antiporn.provisioning.engine

import android.app.Application
import android.content.ContextWrapper
import com.drmohammed.antiporn.di.appModule
import com.drmohammed.antiporn.provisioning.service.AdbPairingServiceController
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardViewModel
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.dsl.koinApplication
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 5 regression tests for [ActivationOperationCoordinator], [ActivationOperationState],
 * [ActivationFailureRouter], unified lock/cancellation ownership, coordinated recovery persistence,
 * and ViewModel lifecycle synchronization.
 */
class ActivationOperationCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var coordinator: ActivationOperationCoordinator

    private fun testContextWithRecoveryDir(): android.content.Context {
        val dir = tempFolder.newFolder("rec_${System.nanoTime()}")
        val base = FakeProvisioningContext()
        return object : ContextWrapper(base) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getNoBackupFilesDir(): File = dir
            override fun getFilesDir(): File = dir
            override fun getResources() = base.resources
            override fun getPackageName(): String = base.packageName
        }
    }

    @Before
    fun setUp() {
        coordinator = ActivationOperationCoordinator()
        ActivationOperationCoordinator.defaultInstance().resetForTesting()
        AdbPairingServiceController.resetDiscoveryStopReasons()
        ConnectRecoveryStore.nowMsProvider = null
        ConnectRecoveryStore.bootCountProvider = null
        ConnectRecoveryStore.rawReadOverride = null
        ConnectRecoveryStore.rawWriteOverride = null
        ConnectRecoveryStore.rawDeleteOverride = null
    }

    @After
    fun tearDown() {
        coordinator.resetForTesting()
        ActivationOperationCoordinator.defaultInstance().resetForTesting()
        AdbPairingServiceController.resetDiscoveryStopReasons()
        ConnectRecoveryStore.nowMsProvider = null
        ConnectRecoveryStore.bootCountProvider = null
        ConnectRecoveryStore.rawReadOverride = null
        ConnectRecoveryStore.rawWriteOverride = null
        ConnectRecoveryStore.rawDeleteOverride = null
    }

    @Test
    fun concurrentCallers_onlyOneWinsLock_losersReceiveBusyWithoutMutatingWinnerState() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val winnerCalls = AtomicInteger(0)

        val winnerJob = async(Dispatchers.Default) {
            coordinator.runExclusive(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                owner = ActivationOperationOwner.WIZARD_UI,
                kind = ActivationOperationKind.PAIR_AND_PROMOTE
            ) { handle ->
                winnerCalls.incrementAndGet()
                handle.transitionStage(ActivationOperationStage.PAIRING)
                entered.complete(Unit)
                release.await()
                PromotionResult.Success
            }
        }
        entered.await()

        val loserResults = (1..12).map {
            async(Dispatchers.Default) {
                coordinator.runExclusive(
                    flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                    owner = ActivationOperationOwner.NOTIFICATION_SERVICE,
                    kind = ActivationOperationKind.PAIR_AND_SILENT_UPGRADE
                ) {
                    winnerCalls.incrementAndGet()
                    PromotionResult.Success
                }
            }
        }.awaitAll()

        assertTrue(
            "Every concurrent loser must receive RejectedBusy",
            loserResults.all { it is ActivationOperationCoordinator.ExclusiveRunResult.RejectedBusy }
        )
        // Winner's state must remain completely untouched by losers.
        val liveState = coordinator.state.value
        assertTrue(liveState.isActive)
        assertEquals(ActivationOperationOwner.WIZARD_UI, liveState.owner)
        assertEquals(ActivationOperationStage.PAIRING, liveState.stage)
        assertEquals(1, winnerCalls.get())

        release.complete(Unit)
        val winnerOutcome = winnerJob.await()
        assertTrue(winnerOutcome is ActivationOperationCoordinator.ExclusiveRunResult.Completed)
        assertFalse(coordinator.isOperationActive)
        assertEquals(ActivationOperationStage.COMPLETED, coordinator.state.value.stage)
    }

    @Test
    fun cancellationBeforeSystemMutation_cancelsCleanlyAndBlocksMutation() = runBlocking {
        val enteredConnecting = CompletableDeferred<Unit>()
        val mutationExecuted = AtomicBoolean(false)
        val onBeforeUnlockSawCancelled = AtomicBoolean(false)
        val lockStillHeldInBeforeUnlock = AtomicBoolean(false)

        val job = async(Dispatchers.Default) {
            coordinator.runExclusive(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                owner = ActivationOperationOwner.WIZARD_UI,
                kind = ActivationOperationKind.PROMOTE_EXISTING_KEY,
                onBeforeUnlock = { _, cancellationKind ->
                    onBeforeUnlockSawCancelled.set(cancellationKind == ActivationCancellationKind.EXPLICIT_USER_CANCEL)
                    lockStillHeldInBeforeUnlock.set(coordinator.isOperationActive)
                }
            ) { handle ->
                handle.transitionStage(ActivationOperationStage.CONNECTING)
                enteredConnecting.complete(Unit)
                CompletableDeferred<Unit>().await()
                if (handle.tryEnterSystemMutation()) {
                    mutationExecuted.set(true)
                }
                PromotionResult.Success
            }
        }
        enteredConnecting.await()
        val activeOpId = coordinator.state.value.operationId
        assertTrue(coordinator.state.value.isCancellable)

        // Wrong owner cannot cancel.
        val wrongOwnerRes = coordinator.requestCancellation(
            expectedOperationId = activeOpId,
            requesterOwner = ActivationOperationOwner.NOTIFICATION_SERVICE
        )
        assertTrue(wrongOwnerRes is CancelRequestResult.StaleOperationId)

        // Correct owner cancels cleanly.
        val cancelRes = coordinator.requestCancellation(
            expectedOperationId = activeOpId,
            requesterOwner = ActivationOperationOwner.WIZARD_UI
        )
        assertEquals(CancelRequestResult.Cancelled(activeOpId), cancelRes)

        val caught = runCatching { job.await() }.exceptionOrNull()
        assertTrue("Cancelled operation must throw CancellationException", caught is CancellationException)
        assertFalse("System mutation must NEVER run after cancellation", mutationExecuted.get())
        assertTrue("onBeforeUnlock must observe cancelled=true", onBeforeUnlockSawCancelled.get())
        assertTrue("onBeforeUnlock must run BEFORE mutex unlock", lockStillHeldInBeforeUnlock.get())
        assertFalse(coordinator.isOperationActive)
        assertEquals(ActivationOperationStage.CANCELLED, coordinator.state.value.stage)
    }

    @Test
    fun systemMutationBoundary_blocksLateCancellationAndNeverDowngradesStage() = runBlocking {
        val enteredMutation = CompletableDeferred<Unit>()
        val finishMutation = CompletableDeferred<Unit>()

        val job = async(Dispatchers.Default) {
            coordinator.runExclusive(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                owner = ActivationOperationOwner.WIZARD_UI,
                kind = ActivationOperationKind.PAIR_AND_PROMOTE
            ) { handle ->
                handle.transitionStage(ActivationOperationStage.CONNECTING)
                assertTrue("Must win atomic mutation boundary", handle.tryEnterSystemMutation())
                // Attempting to downgrade back to a cancellable stage must be ignored.
                handle.transitionStage(ActivationOperationStage.CONNECTING)
                enteredMutation.complete(Unit)
                finishMutation.await()
                handle.transitionStage(ActivationOperationStage.VERIFYING)
                PromotionResult.Success
            }
        }
        enteredMutation.await()
        val state = coordinator.state.value
        assertEquals(ActivationOperationStage.MUTATING_SYSTEM, state.stage)
        assertFalse("Operation must NOT be cancellable once in MUTATING_SYSTEM", state.isCancellable)

        val cancelRes = coordinator.requestCancellation(
            expectedOperationId = state.operationId,
            requesterOwner = ActivationOperationOwner.WIZARD_UI
        )
        assertTrue("Late cancel must return PastCancellationPoint", cancelRes is CancelRequestResult.PastCancellationPoint)
        assertFalse("Active job must NOT be cancelled past mutation boundary", job.isCancelled)

        finishMutation.complete(Unit)
        val completed = job.await()
        assertTrue(completed is ActivationOperationCoordinator.ExclusiveRunResult.Completed)
        assertEquals(ActivationOperationStage.COMPLETED, coordinator.state.value.stage)
    }

    @Test
    fun promoterConcurrentRejection_returnsTypedBusyReasonWithoutClearingRecoveryStore() = runBlocking {
        val ctx = testContextWithRecoveryDir()
        var storedPayload: String? = null
        ConnectRecoveryStore.nowMsProvider = { 10_000L }
        ConnectRecoveryStore.bootCountProvider = { 3 }
        ConnectRecoveryStore.rawWriteOverride = { _, payload -> storedPayload = payload }
        ConnectRecoveryStore.rawReadOverride = { storedPayload }
        ConnectRecoveryStore.rawDeleteOverride = { storedPayload = null }

        assertTrue(ConnectRecoveryStore.markManualRequired(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING))
        assertEquals(
            ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
            ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        )

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val winner = async(Dispatchers.Default) {
            DeviceOwnerPromoter.runWithPromotionLockAndTimeout(
                appContext = ctx,
                timeoutMs = 5_000L,
                checkDangerAck = false,
                operationName = "winner",
                exceptionEventName = "WINNER_EX",
                ownsRecovery = false,
                nowMs = { 10_000L },
                operationCoordinator = coordinator
            ) {
                entered.complete(Unit)
                release.await()
                PromotionResult.Success
            }
        }
        entered.await()

        val loser = DeviceOwnerPromoter.runWithPromotionLockAndTimeout(
            appContext = ctx,
            timeoutMs = 5_000L,
            checkDangerAck = false,
            operationName = "loser",
            exceptionEventName = "LOSER_EX",
            ownsRecovery = true,
            nowMs = { 10_000L },
            operationCoordinator = coordinator
        ) {
            PromotionResult.Success
        }
        assertTrue(ActivationFailureRouter.isBusyFailure(loser))
        assertEquals(
            "Busy rejection must NEVER clear existing MANUAL_REQUIRED recovery entry",
            ConnectRecoveryStore.Stage.MANUAL_REQUIRED,
            ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        )

        release.complete(Unit)
        assertEquals(PromotionResult.Success, winner.await())
    }

    @Test
    fun promoterExplicitCancellation_clearsTransientPendingAttemptOnlyAndPreservesManualRequired() = runBlocking {
        val ctx = testContextWithRecoveryDir()
        var storedPayload: String? = null
        ConnectRecoveryStore.nowMsProvider = { 20_000L }
        ConnectRecoveryStore.bootCountProvider = { 4 }
        ConnectRecoveryStore.rawWriteOverride = { _, payload -> storedPayload = payload }
        ConnectRecoveryStore.rawReadOverride = { storedPayload }
        ConnectRecoveryStore.rawDeleteOverride = { storedPayload = null }

        // Case 1: FIRST_PENDING is cleared on explicit cancellation so cancelled run never auto-resumes.
        ConnectRecoveryStore.markAttempt(ctx, 1, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        val entered1 = CompletableDeferred<Unit>()
        val job1 = async(Dispatchers.Default) {
            DeviceOwnerPromoter.runWithPromotionLockAndTimeout(
                appContext = ctx,
                timeoutMs = 5_000L,
                checkDangerAck = false,
                operationName = "cancelPending",
                exceptionEventName = "CANCEL_EX",
                ownsRecovery = true,
                nowMs = { 20_000L },
                owner = ActivationOperationOwner.WIZARD_UI,
                operationCoordinator = coordinator
            ) {
                entered1.complete(Unit)
                CompletableDeferred<Unit>().await()
                PromotionResult.Success
            }
        }
        entered1.await()
        coordinator.requestCancellation(requesterOwner = ActivationOperationOwner.WIZARD_UI)
        assertTrue(runCatching { job1.await() }.exceptionOrNull() is CancellationException)
        assertNull(
            "Explicit cancellation must clear FIRST_PENDING resume marker",
            ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        )

        // Case 2: MANUAL_REQUIRED is preserved on explicit cancellation.
        ConnectRecoveryStore.markManualRequired(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        val entered2 = CompletableDeferred<Unit>()
        val job2 = async(Dispatchers.Default) {
            DeviceOwnerPromoter.runWithPromotionLockAndTimeout(
                appContext = ctx,
                timeoutMs = 5_000L,
                checkDangerAck = false,
                operationName = "cancelManual",
                exceptionEventName = "CANCEL_EX",
                ownsRecovery = true,
                nowMs = { 20_000L },
                owner = ActivationOperationOwner.WIZARD_UI,
                operationCoordinator = coordinator
            ) {
                entered2.complete(Unit)
                CompletableDeferred<Unit>().await()
                PromotionResult.Success
            }
        }
        entered2.await()
        coordinator.requestCancellation(requesterOwner = ActivationOperationOwner.WIZARD_UI)
        assertTrue(runCatching { job2.await() }.exceptionOrNull() is CancellationException)
        // Case 3: Unintentional scope interruption (WITHOUT requestCancellation) preserves FIRST_PENDING.
        ConnectRecoveryStore.markAttempt(ctx, 1, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        val entered3 = CompletableDeferred<Unit>()
        val job3 = async(Dispatchers.Default) {
            DeviceOwnerPromoter.runWithPromotionLockAndTimeout(
                appContext = ctx,
                timeoutMs = 5_000L,
                checkDangerAck = false,
                operationName = "scopeInterrupted",
                exceptionEventName = "CANCEL_EX",
                ownsRecovery = true,
                nowMs = { 20_000L },
                owner = ActivationOperationOwner.WIZARD_UI,
                operationCoordinator = coordinator
            ) {
                entered3.complete(Unit)
                CompletableDeferred<Unit>().await()
                PromotionResult.Success
            }
        }
        entered3.await()
        // Cancel coroutine scope directly (simulating Activity/Service teardown, NOT user cancel button).
        job3.cancel()
        assertTrue(runCatching { job3.await() }.exceptionOrNull() is CancellationException)
        assertEquals(
            "Scope interruption must PRESERVE FIRST_PENDING recovery marker for safe resumption",
            ConnectRecoveryStore.Stage.FIRST_PENDING,
            ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        )
    }

    @Test
    fun koinAppModule_resolvesExactSameStableCoordinatorAsServiceAndEnforcesSingleWinner() = runBlocking {
        val defaultCoord = ActivationOperationCoordinator.defaultInstance()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        // Service starts operation via defaultInstance() BEFORE Koin resolves appModule.
        val serviceJob = async(Dispatchers.Default) {
            defaultCoord.runExclusive(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                owner = ActivationOperationOwner.NOTIFICATION_SERVICE,
                kind = ActivationOperationKind.PAIR_AND_PROMOTE
            ) { handle ->
                handle.transitionStage(ActivationOperationStage.PAIRING)
                entered.complete(Unit)
                release.await()
                PromotionResult.Success
            }
        }
        entered.await()

        val koinApp = koinApplication { modules(appModule) }
        try {
            val koinCoord = koinApp.koin.get<ActivationOperationCoordinator>()
            assertSame("Koin must resolve the exact same stable process coordinator", defaultCoord, koinCoord)
            assertTrue("Screen opening after service start must observe active operation immediately", koinCoord.state.value.isActive)
            assertEquals(ActivationOperationOwner.NOTIFICATION_SERVICE, koinCoord.state.value.owner)

            // Concurrent screen request via Koin instance receives RejectedBusy.
            val screenAttempt = koinCoord.runExclusive(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                owner = ActivationOperationOwner.WIZARD_UI,
                kind = ActivationOperationKind.PROMOTE_EXISTING_KEY
            ) {
                PromotionResult.Success
            }
            assertTrue(screenAttempt is ActivationOperationCoordinator.ExclusiveRunResult.RejectedBusy)

            release.complete(Unit)
            assertTrue(serviceJob.await() is ActivationOperationCoordinator.ExclusiveRunResult.Completed)
            assertFalse(koinCoord.isOperationActive)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun u06_u07_notificationCompletion_releasesLockBeforePublishingTerminalStateSoUiReEnablesImmediately() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val observedTerminalLockState = CompletableDeferred<Pair<Boolean, Boolean>>()

        val collectorJob = launch(Dispatchers.Unconfined) {
            coordinator.state.collect { state ->
                if (state.stage == ActivationOperationStage.COMPLETED && !observedTerminalLockState.isCompleted) {
                    observedTerminalLockState.complete(state.isActive to coordinator.isOperationActive)
                }
            }
        }
        try {
            val notifJob = async(Dispatchers.Default) {
                coordinator.runExclusive(
                    flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    owner = ActivationOperationOwner.NOTIFICATION_SERVICE,
                    kind = ActivationOperationKind.PAIR_AND_PROMOTE
                ) { handle ->
                    handle.transitionStage(ActivationOperationStage.CONNECTING)
                    entered.complete(Unit)
                    release.await()
                    PromotionResult.Success
                }
            }
            entered.await()
            assertTrue(coordinator.state.value.isActive)

            release.complete(Unit)
            val (stateActiveAtTerminal, lockActiveAtTerminal) = observedTerminalLockState.await()
            assertFalse("Terminal state must have isActive=false", stateActiveAtTerminal)
            assertFalse(
                "Lock must ALREADY be unlocked when terminal state is published so UI buttons re-enable without extra events",
                lockActiveAtTerminal
            )
            assertTrue(notifJob.await() is ActivationOperationCoordinator.ExclusiveRunResult.Completed)

            // Immediate follow-up attempt from UI succeeds cleanly without BUSY rejection.
            val nextAttempt = coordinator.runExclusive(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                owner = ActivationOperationOwner.WIZARD_UI,
                kind = ActivationOperationKind.PROMOTE_EXISTING_KEY
            ) {
                PromotionResult.Success
            }
            assertTrue(nextAttempt is ActivationOperationCoordinator.ExclusiveRunResult.Completed)
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun failureRouter_mapsAllFailureReasonsDeterministicallyWithoutLocalizedStrings() {
        assertEquals(ActivationNextStep.WAIT_ACTIVE_OPERATION, ActivationFailureRouter.resolveNextStep(PromotionFailureReason.BUSY))
        assertEquals(ActivationNextStep.RETRY_PAIRING_SAME_PORT, ActivationFailureRouter.resolveNextStep(PromotionFailureReason.WRONG_PAIRING_CODE))
        assertEquals(ActivationNextStep.REQUIRE_NEW_PAIRING, ActivationFailureRouter.resolveNextStep(PromotionFailureReason.NOT_PAIRED))
        assertEquals(ActivationNextStep.REQUIRE_NEW_PAIRING, ActivationFailureRouter.resolveNextStep(PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED))
        assertEquals(ActivationNextStep.ENTER_CONNECT_PORT, ActivationFailureRouter.resolveNextStep(PromotionFailureReason.CONNECT_PORT_TIMEOUT))
        assertEquals(ActivationNextStep.REQUIRE_DANGER_ACK, ActivationFailureRouter.resolveNextStep(PromotionFailureReason.ACK_REQUIRED))
        assertEquals(ActivationNextStep.SHOW_GENERIC_FAILURE, ActivationFailureRouter.resolveNextStep(PromotionFailureReason.OTHER))
        assertEquals(
            ActivationNextStep.COMPLETE_FREEZE_RECOVERY,
            ActivationFailureRouter.resolveNextStep(PromotionFailureReason.CONNECT_PORT_TIMEOUT, hasPendingFreezeRecovery = true)
        )
        assertEquals(
            ActivationNextStep.WAIT_ACTIVE_OPERATION,
            ActivationFailureRouter.resolveNextStep(PromotionFailureReason.BUSY, hasPendingFreezeRecovery = true)
        )
        assertEquals(
            ActivationBlockReason.DISCOVERY_DENIED,
            ActivationFailureRouter.toBlockReason(
                PromotionFailureReason.CONNECT_PORT_TIMEOUT,
                ConnectDiscoveryResolutionReason.PERMISSION_DENIED
            )
        )
    }

    @Test
    fun viewModels_loadRecoveryOffMainWithoutWipingTypedPort_andIgnoreTypedBusyWithoutStringMatch() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val wizardVm = ProvisioningWizardViewModel(Application(), coordinator).apply {
                ioDispatcher = Dispatchers.Unconfined
                coroutineScopeOverride = scope
                isDeviceOwnerCheck = { false }
                connectRecoveryStageReader = { ConnectRecoveryStore.Stage.MANUAL_REQUIRED }
            }
            wizardVm.loadConnectRecoveryStateAsync(Application())
            assertTrue(wizardVm.uiState.value.isConnectRecovery)
            wizardVm.updateManualPorts(pairingPort = null, connectPort = 43210)
            // Re-loading MANUAL_REQUIRED on Activity restart must NOT wipe user's typed port!
            wizardVm.loadConnectRecoveryStateAsync(Application())
            assertEquals(43210, wizardVm.uiState.value.manualConnectPort)

            val silentVm = SilentActivationUpgradeViewModel(Application(), coordinator).apply {
                ioDispatcher = Dispatchers.Unconfined
                coroutineScopeOverride = scope
                upgradeIfAlreadyPairedAction = { _, _, _ ->
                    // Arbitrary non-localized message with typed PromotionFailureReason.BUSY.
                    PromotionResult.Failure("arbitrary non-localized busy message", reason = PromotionFailureReason.BUSY)
                }
            }
            silentVm.updateWifiConnected(true)
            silentVm.enterConnectRecovery()
            silentVm.updateManualPorts(0, 44444)
            silentVm.retryWithExistingPairing(Application(), allowDirectEnable = false)
            assertFalse("Silent VM must never freeze isPromoting=true after finally", silentVm.uiState.value.isPromoting)
            assertTrue("Typed BUSY rejection must preserve existing connect recovery", silentVm.uiState.value.isConnectRecovery)
            assertNull("Typed BUSY rejection must NOT emit spurious error banner", silentVm.uiState.value.errorMessage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun discoveryController_mirrorsChannelDenialsAndRecomputesOnIndividualChannelReset() {
        val defaultCoord = ActivationOperationCoordinator.defaultInstance()
        AdbPairingServiceController.recordChannelStopReason(
            isPairing = true,
            reason = DiscoveryStopReason.PERMISSION_DENIED,
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        )
        assertEquals(DiscoveryStopReason.PERMISSION_DENIED, defaultCoord.state.value.pairingDiscoveryStopReason)
        assertEquals(ActivationBlockReason.NONE, defaultCoord.state.value.blockReason)

        AdbPairingServiceController.recordChannelStopReason(
            isPairing = false,
            reason = DiscoveryStopReason.PERMISSION_DENIED,
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        )
        assertEquals(DiscoveryStopReason.PERMISSION_DENIED, defaultCoord.state.value.connectDiscoveryStopReason)
        assertEquals(ActivationBlockReason.DISCOVERY_DENIED, defaultCoord.state.value.blockReason)

        // Resetting pairing channel individually clears DISCOVERY_DENIED while preserving connect denial.
        AdbPairingServiceController.resetChannelStopReason(isPairing = true)
        assertEquals(DiscoveryStopReason.NONE, defaultCoord.state.value.pairingDiscoveryStopReason)
        assertEquals(DiscoveryStopReason.PERMISSION_DENIED, defaultCoord.state.value.connectDiscoveryStopReason)
        assertEquals(ActivationBlockReason.NONE, defaultCoord.state.value.blockReason)

        // Resetting connect channel individually keeps NONE cleanly.
        AdbPairingServiceController.resetChannelStopReason(isPairing = false)
        assertEquals(DiscoveryStopReason.NONE, defaultCoord.state.value.connectDiscoveryStopReason)
        assertEquals(ActivationBlockReason.NONE, defaultCoord.state.value.blockReason)

        // INVALID_CONFIGURATION on both channels classifies as DISCOVERY_UNAVAILABLE (distinct from PERMISSION_DENIED).
        defaultCoord.updateDiscoveryStopReason(isPairing = true, reason = DiscoveryStopReason.INVALID_CONFIGURATION)
        defaultCoord.updateDiscoveryStopReason(isPairing = false, reason = DiscoveryStopReason.INVALID_CONFIGURATION)
        assertEquals(ActivationBlockReason.DISCOVERY_UNAVAILABLE, defaultCoord.state.value.blockReason)

        defaultCoord.updateDiscoveryStopReason(isPairing = true, reason = DiscoveryStopReason.NONE)
        assertEquals(ActivationBlockReason.NONE, defaultCoord.state.value.blockReason)
    }

    @Test
    fun silentUpgradeViewModel_ignoresStaleExternalFailureWhileActiveOperationRuns() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gate = CompletableDeferred<PromotionResult>()
            val silentVm = SilentActivationUpgradeViewModel(Application(), coordinator).apply {
                ioDispatcher = Dispatchers.Unconfined
                coroutineScopeOverride = scope
                upgradeIfAlreadyPairedAction = { _, _, _ -> gate.await() }
                postUpgradeAction = { _, _ ->
                    SilentUpgradePostResult(
                        activationOutcome = com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION,
                        wirelessAdbDisabled = true,
                        freezeLedgerPending = false,
                        shouldPromptDisableDevOptions = false
                    )
                }
                stopPairingServiceAction = {}
                hasSavedPairingKeyCheck = { true }
            }
            silentVm.updateWifiConnected(true)
            silentVm.enterConnectRecovery()
            silentVm.updateManualPorts(0, 44444)
            silentVm.retryWithExistingPairing(Application(), allowDirectEnable = false)
            assertTrue(silentVm.uiState.value.isPromoting)

            // Stale external failure broadcast from a previous notification attempt must be ignored.
            silentVm.onExternalResult(success = false, oemType = null, errorMsg = "stale error")
            assertTrue("Stale external failure must NOT clear active isPromoting", silentVm.uiState.value.isPromoting)
            assertNull("Stale external failure must NOT display stale error banner", silentVm.uiState.value.errorMessage)

            gate.complete(PromotionResult.Success)
            assertTrue(silentVm.uiState.value.isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun finalReview_m2_cancellationAcceptedBeforeNonMutatingReturn_resolvesCancelledWithoutNormalFailure() = runBlocking {
        val started = CompletableDeferred<Long>()
        val allowReturn = CompletableDeferred<Unit>()
        var observedCancellationKind: ActivationCancellationKind? = null
        var observedValue: PromotionResult? = null

        val opJob = launch(Dispatchers.Default) {
            try {
                coordinator.runExclusive(
                    flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    owner = ActivationOperationOwner.WIZARD_UI,
                    kind = ActivationOperationKind.PROMOTE_EXISTING_KEY,
                    outcomeClassifier = ActivationOperationCoordinator::classifyPromotionResult,
                    onBeforeUnlock = { value, cancelKind ->
                        observedValue = value
                        observedCancellationKind = cancelKind
                    }
                ) { handle ->
                    handle.transitionStage(ActivationOperationStage.CONNECTING)
                    started.complete(handle.operationId)
                    // Non-cancellable wait simulating a blocking call returning right after cancel is accepted.
                    withContext(NonCancellable) { allowReturn.await() }
                    PromotionResult.Failure("connect timeout", reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT)
                }
            } catch (_: CancellationException) {
                // Expected on explicit cancellation.
            }
        }

        val opId = started.await()
        val cancelResult = coordinator.requestCancellation(expectedOperationId = opId, requesterOwner = ActivationOperationOwner.WIZARD_UI)
        assertEquals(CancelRequestResult.Cancelled(opId), cancelResult)
        allowReturn.complete(Unit)
        opJob.join()

        assertEquals(
            "Accepted cancel must reach onBeforeUnlock as EXPLICIT_USER_CANCEL, never NONE",
            ActivationCancellationKind.EXPLICIT_USER_CANCEL,
            observedCancellationKind
        )
        assertNull("Cancelled operation must not pass a normal Failure value into onBeforeUnlock", observedValue)
        assertEquals(ActivationOperationStage.CANCELLED, coordinator.state.value.stage)
        assertTrue(coordinator.state.value.cancellationRequested)
        assertFalse(coordinator.isOperationActive)
    }
}
