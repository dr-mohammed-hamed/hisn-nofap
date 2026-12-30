package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.InAppNotificationDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.dao.PendingApprovalDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.InAppNotificationEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.local.db.entity.PendingApprovalEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianApprovalsHubViewModelTest {

    private fun createViewModel(
        scope: CoroutineScope,
        wards: List<PartnerEntity> = emptyList(),
        resolveApprovalAction: suspend (WardApprovalModel, Boolean) -> Boolean = { _, _ -> true },
        onCancelNotif: (Int) -> Unit = {}
    ): GuardianApprovalsHubViewModel {
        val app = FakeApplication()
        val partnerDao = FakePartnerDao(wards)
        val policyDao = FakeDevicePolicyDao()
        val approvalDao = FakePendingApprovalDao()
        val notifManager = AppNotificationManager(app, NotificationRepository(FakeInAppNotificationDao()), scope)
        val accRepo = AccountabilityRepository(app, partnerDao, policyDao)
        val approvalRepo = ApprovalRepository(app, approvalDao)

        return GuardianApprovalsHubViewModel(
            application = app,
            accountabilityRepository = accRepo,
            approvalRepository = approvalRepo,
            partnerDao = partnerDao,
            appNotificationManager = notifManager
        ).apply {
            this.ioDispatcher = Dispatchers.Unconfined
            this.defaultDispatcher = Dispatchers.Unconfined
            this.coroutineScopeOverride = scope
            this.attachListenersOverride = { _ -> }
            this.resolveApprovalAction = resolveApprovalAction
            this.cancelSystemNotificationAction = onCancelNotif
            this.nowProvider = { 1_700_000_000_000L }
        }
    }

    @Test
    fun `initialize preserves tab selection on rotation and resets on forceReset`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.initialize(targetWardId = "ward-1", targetPackage = "com.example.app", forceReset = false)
            vm.selectTab(2)
            assertEquals(2, vm.uiState.value.selectedTabIndex)

            // Rotation (forceReset = false) must keep selectedTabIndex
            vm.initialize(targetWardId = "ward-1", targetPackage = "com.example.app", forceReset = false)
            assertEquals(2, vm.uiState.value.selectedTabIndex)

            // New Intent (forceReset = true) resets selectedTabIndex & target
            vm.initialize(targetWardId = "ward-2", targetPackage = "com.other.app", forceReset = true)
            assertEquals(0, vm.uiState.value.selectedTabIndex)
            assertEquals("ward-2", vm.uiState.value.targetWardId)
            assertEquals("com.other.app", vm.uiState.value.targetPackage)
            assertFalse(vm.uiState.value.hasAutoSelectedTargetTab)
            assertFalse(vm.uiState.value.hasScrolledToTarget)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `processWardApprovals auto-selects tab matching targetPackage only once`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.initialize(targetWardId = "ward-1", targetPackage = "com.target.app", forceReset = false)

            val approvedItem = WardApprovalModel(
                packageName = "com.target.app",
                appName = "Target App",
                wardId = "ward-1",
                wardName = "Ward",
                status = "APPROVED",
                requestedAt = 1000L
            )
            vm.processWardApprovals("ward-1", listOf(approvedItem))

            assertTrue(vm.uiState.value.hasAutoSelectedTargetTab)
            assertEquals(1, vm.uiState.value.selectedTabIndex)
            assertEquals(1, vm.uiState.value.filteredItemsForSelectedTab().size)

            // User switches to Pending tab; subsequent snapshot must not hijack tab back
            vm.selectTab(0)
            vm.processWardApprovals("ward-1", listOf(approvedItem))
            assertEquals(0, vm.uiState.value.selectedTabIndex)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolveApproval tracks inFlightApprovalKeys and cancels notification on success`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gate = CompletableDeferred<Unit>()
            var cancelledNotifId: Int? = null
            val vm = createViewModel(
                scope = scope,
                resolveApprovalAction = { _, _ ->
                    gate.await()
                    true
                },
                onCancelNotif = { cancelledNotifId = it }
            )
            val item = WardApprovalModel(
                packageName = "com.pkg.test",
                appName = "Test",
                wardId = "ward-1",
                wardName = "Ward",
                status = "PENDING",
                requestedAt = 2000L
            )
            val expectedKey = GuardianApprovalsHubViewModel.approvalKey("ward-1", "com.pkg.test")

            vm.resolveApproval(item, approve = true)
            assertTrue(vm.uiState.value.inFlightApprovalKeys.contains(expectedKey))

            gate.complete(Unit)
            assertFalse(vm.uiState.value.inFlightApprovalKeys.contains(expectedKey))
            assertTrue(cancelledNotifId != null)
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_approval_granted), vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolveApproval clears inFlightApprovalKeys and emits error toast on failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                resolveApprovalAction = { _, _ -> false }
            )
            val item = WardApprovalModel(
                packageName = "com.pkg.fail",
                appName = "Fail",
                wardId = "ward-1",
                wardName = "Ward",
                status = "PENDING",
                requestedAt = 3000L
            )

            vm.resolveApproval(item, approve = false)

            assertTrue(vm.uiState.value.inFlightApprovalKeys.isEmpty())
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_approval_failed), vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolveApproval_completesCommit_andCancelsNotification_evenWhenScopeCancelledMidFlight`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var actionCompleted = false
        var caughtCancellation = false
        var cancelNotifCalled = false
        try {
            val vm = createViewModel(
                scope = scope,
                resolveApprovalAction = { _, _ ->
                    entered.complete(Unit)
                    try {
                        gate.await()
                        actionCompleted = true
                        true
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        caughtCancellation = true
                        throw e
                    }
                },
                onCancelNotif = { cancelNotifCalled = true }
            ).apply {
                this.ioDispatcher = Dispatchers.IO
            }
            val item = WardApprovalModel(
                packageName = "com.pkg.noncancel",
                appName = "NonCancel",
                wardId = "ward-1",
                wardName = "Ward",
                status = "PENDING",
                requestedAt = 4000L
            )

            vm.resolveApproval(item, approve = true)
            kotlinx.coroutines.withTimeout(5_000L) { entered.await() }
            scope.cancel()
            gate.complete(Unit)

            kotlinx.coroutines.withTimeout(5_000L) {
                vm.uiState.first { it.inFlightApprovalKeys.isEmpty() }
            }

            assertTrue(actionCompleted)
            assertFalse(caughtCancellation)
            assertTrue(cancelNotifCalled)
            assertTrue(vm.uiState.value.inFlightApprovalKeys.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolveApproval_emitsFailureToast_onTimeoutCancellationException`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                resolveApprovalAction = { _, _ ->
                    kotlinx.coroutines.withTimeout(1L) {
                        kotlinx.coroutines.delay(500L)
                        true
                    }
                }
            )
            val item = WardApprovalModel(
                packageName = "com.pkg.timeout",
                appName = "Timeout",
                wardId = "ward-1",
                wardName = "Ward",
                status = "PENDING",
                requestedAt = 5000L
            )

            vm.resolveApproval(item, approve = true)

            kotlinx.coroutines.withTimeout(5_000L) {
                vm.uiState.first { it.inFlightApprovalKeys.isEmpty() }
            }
            assertTrue(vm.uiState.value.inFlightApprovalKeys.isEmpty())
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_approval_failed), vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolveApproval_doesNotLeakInFlightKey_whenScopeAlreadyCancelled`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.cancel()
        var actionCalled = false
        val vm = createViewModel(
            scope = scope,
            resolveApprovalAction = { _, _ ->
                actionCalled = true
                true
            }
        )
        val item = WardApprovalModel(
            packageName = "com.pkg.cancelled",
            appName = "Cancelled",
            wardId = "ward-1",
            wardName = "Ward",
            status = "PENDING",
            requestedAt = 6000L
        )

        vm.resolveApproval(item, approve = true)

        assertFalse(actionCalled)
        assertTrue(vm.uiState.value.inFlightApprovalKeys.isEmpty())
    }

    @Test
    fun `onCleared removes all registered Firestore listeners`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            var removedCount = 0
            vm.addListenerForTesting(ListenerRegistration { removedCount++ })
            vm.addListenerForTesting(ListenerRegistration { removedCount++ })

            vm.onCleared()

            assertEquals(2, removedCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize with forceReset cancels prior load job and avoids stale ward attachment`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val firstCallEntered = CompletableDeferred<Unit>()
            val firstWardGate = CompletableDeferred<Unit>()
            val freshAttached = CompletableDeferred<Unit>()
            var callIndex = 0
            val attachedWardLists = mutableListOf<List<String>>()
            val app = FakeApplication()
            val partnerDao = object : PartnerDao by FakePartnerDao(
                listOf(
                    PartnerEntity("ward-1", "", "Ward 1", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE, 1L)
                )
            ) {
                override fun getPartnersByRoleBlocking(role: String): List<PartnerEntity> {
                    callIndex++
                    if (callIndex == 1) {
                        firstCallEntered.complete(Unit)
                        runBlocking { firstWardGate.await() }
                        return listOf(PartnerEntity("stale-ward", "", "Stale", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE, 1L))
                    }
                    return listOf(PartnerEntity("fresh-ward", "", "Fresh", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE, 1L))
                }
            }
            val policyDao = FakeDevicePolicyDao()
            val approvalDao = FakePendingApprovalDao()
            val notifManager = AppNotificationManager(app, NotificationRepository(FakeInAppNotificationDao()), scope)
            val accRepo = AccountabilityRepository(app, partnerDao, policyDao)
            val approvalRepo = ApprovalRepository(app, approvalDao)

            val vm = GuardianApprovalsHubViewModel(app, accRepo, approvalRepo, partnerDao, notifManager).apply {
                ioDispatcher = Dispatchers.IO
                defaultDispatcher = Dispatchers.Unconfined
                coroutineScopeOverride = scope
                resolvePartnerUidAction = { uid, _ -> uid }
                attachListenersOverride = { wards ->
                    attachedWardLists.add(wards.map { it.id })
                    if (wards.any { it.id == "fresh-ward" }) {
                        freshAttached.complete(Unit)
                    }
                }
            }

            kotlinx.coroutines.withTimeout(5_000L) {
                vm.initialize("stale-ward", null, forceReset = false)
                firstCallEntered.await()
                vm.initialize("fresh-ward", null, forceReset = true)
                firstWardGate.complete(Unit)
                freshAttached.await()
            }

            assertEquals(listOf(listOf("fresh-ward")), attachedWardLists)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize clears isLoading when no wards exist and targetWardId is null`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope, wards = emptyList())
            vm.initialize(targetWardId = null, targetPackage = null, forceReset = false)

            assertFalse(vm.uiState.value.isLoading)
            assertTrue(vm.uiState.value.allApprovals.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize synthesizes fallback ward when targetWardId is missing from partnerDao`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val attachedWards = mutableListOf<List<String>>()
            val vm = createViewModel(scope = scope, wards = emptyList()).apply {
                resolvePartnerUidAction = { uid, _ -> uid }
                attachListenersOverride = { wards -> attachedWards.add(wards.map { it.id }) }
            }
            vm.initialize(targetWardId = "ward-missing", targetPackage = null, forceReset = false)

            assertEquals(listOf(listOf("ward-missing")), attachedWards)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolveApproval ignores duplicate in-flight key and emits toast when action throws`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val vm = createViewModel(
                scope = scope,
                resolveApprovalAction = { _, _ ->
                    calls++
                    gate.await()
                    true
                }
            )
            val item = WardApprovalModel("com.dup.app", "Dup", "ward-1", "Ward", "PENDING", 100L)
            vm.resolveApproval(item, approve = true)
            vm.resolveApproval(item, approve = true)
            gate.complete(Unit)

            assertEquals(1, calls)
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_approval_granted), vm.events.first())

            val throwingVm = createViewModel(
                scope = scope,
                resolveApprovalAction = { _, _ -> throw IllegalStateException("network down") }
            )
            throwingVm.resolveApproval(item, approve = false)
            assertTrue(throwingVm.uiState.value.inFlightApprovalKeys.isEmpty())
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_approval_failed), throwingVm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `filteredItemsForSelectedTab sorts descending by requestedAt and filters REJECTED`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.processWardApprovals(
                "ward-1",
                listOf(
                    WardApprovalModel("com.a", "A", "ward-1", "W", "PENDING", 100L),
                    WardApprovalModel("com.b", "B", "ward-1", "W", "PENDING", 300L),
                    WardApprovalModel("com.r", "R", "ward-1", "W", "REJECTED", 200L)
                )
            )
            assertEquals(
                listOf("com.b", "com.a"),
                vm.uiState.value.filteredItemsForSelectedTab()
                    .filterIsInstance<GuardianApprovalHubItem.AppApprovalItem>()
                    .map { it.model.packageName }
            )

            vm.selectTab(2)
            assertEquals(
                listOf("com.r"),
                vm.uiState.value.filteredItemsForSelectedTab()
                    .filterIsInstance<GuardianApprovalHubItem.AppApprovalItem>()
                    .map { it.model.packageName }
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `processWardApprovals with empty list keeps isLoading true until explicitly loaded`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            assertTrue(vm.uiState.value.isLoading)

            vm.processWardApprovals("ward-1", emptyList())
            assertTrue("Empty list without markLoaded must not flash empty state", vm.uiState.value.isLoading)

            vm.processWardApprovals("ward-1", emptyList(), markLoaded = true)
            assertFalse(vm.uiState.value.isLoading)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mergeWardBuckets deduplicates pending and history by packageName`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            val pending = listOf(
                WardApprovalModel("com.dup", "Dup App", "ward-1", "W", "PENDING", 0L),
                WardApprovalModel("com.new", "New App", "ward-1", "W", "PENDING", 500L)
            )
            val history = listOf(
                WardApprovalModel("com.dup", "Dup App", "ward-1", "W", "APPROVED", 100L, decidedBy = "Father", decidedAt = 200L),
                WardApprovalModel("com.old", "Old App", "ward-1", "W", "REJECTED", 50L, decidedBy = "Father", decidedAt = 150L)
            )
            val merged = vm.mergeWardBuckets(pending, history)
            assertEquals(3, merged.size)
            val dup = merged.first { it.packageName == "com.dup" }
            assertEquals("APPROVED", dup.status)
            assertTrue(merged.any { it.packageName == "com.new" && it.requestedAt == 500L })
            assertTrue(merged.any { it.packageName == "com.old" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `selectWardFilter filters approvals and tab counts by ward`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.processWardApprovals(
                "ward-1",
                listOf(
                    WardApprovalModel("com.w1.a", "W1 A", "ward-1", "Ward 1", "PENDING", 100L),
                    WardApprovalModel("com.w1.b", "W1 B", "ward-1", "Ward 1", "APPROVED", 200L)
                )
            )
            vm.processWardApprovals(
                "ward-2",
                listOf(
                    WardApprovalModel("com.w2.a", "W2 A", "ward-2", "Ward 2", "PENDING", 300L),
                    WardApprovalModel("com.w2.b", "W2 B", "ward-2", "Ward 2", "REJECTED", 400L)
                )
            )

            assertEquals(2, vm.uiState.value.countForStatus("PENDING"))
            assertEquals(2, vm.uiState.value.filteredItemsForSelectedTab().size)

            vm.selectWardFilter("ward-1")
            assertEquals(1, vm.uiState.value.countForStatus("PENDING"))
            assertEquals(1, vm.uiState.value.countForStatus("APPROVED"))
            assertEquals(0, vm.uiState.value.countForStatus("REJECTED"))
            assertEquals(
                listOf("com.w1.a"),
                vm.uiState.value.filteredItemsForSelectedTab()
                    .filterIsInstance<GuardianApprovalHubItem.AppApprovalItem>()
                    .map { it.model.packageName }
            )

            vm.selectWardFilter(null)
            assertEquals(2, vm.uiState.value.countForStatus("PENDING"))
            assertEquals(2, vm.uiState.value.filteredItemsForSelectedTab().size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `filteredItemsForSelectedTab and countForStatus handle ALL APPS LOCKS CONSUMED and CANCELLED`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.processWardApprovals(
                "ward-1",
                listOf(
                    WardApprovalModel("com.app.pending", "App P", "ward-1", "Ward 1", "PENDING", 100L),
                    WardApprovalModel("com.app.approved", "App A", "ward-1", "Ward 1", "APPROVED", 200L),
                    WardApprovalModel("com.app.rejected", "App R", "ward-1", "Ward 1", "REJECTED", 300L)
                )
            )
            vm.processWardUnlockRequests(
                "ward-1",
                listOf(
                    lockItem("t_pending", "ward-1", UnlockRequestStatus.PENDING, 400L),
                    lockItem("t_approved", "ward-1", UnlockRequestStatus.APPROVED, 500L),
                    lockItem("t_consumed", "ward-1", UnlockRequestStatus.CONSUMED, 600L),
                    lockItem("t_rejected", "ward-1", UnlockRequestStatus.REJECTED, 700L),
                    lockItem("t_cancelled", "ward-1", UnlockRequestStatus.CANCELLED, 800L)
                )
            )

            // ALL filter: REJECTED tab now includes CANCELLED lock requests
            assertEquals(2, vm.uiState.value.countForStatus("PENDING"))
            assertEquals(3, vm.uiState.value.countForStatus("APPROVED")) // APPROVED app + APPROVED lock + CONSUMED lock
            assertEquals(3, vm.uiState.value.countForStatus("REJECTED")) // REJECTED app + REJECTED lock + CANCELLED lock
            assertEquals(
                listOf("lock_ward-1_t_pending", "app_ward-1_com.app.pending"),
                vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey }
            )

            vm.selectTab(1)
            assertEquals(
                listOf("lock_ward-1_t_consumed", "lock_ward-1_t_approved", "app_ward-1_com.app.approved"),
                vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey }
            )

            // LOCKS filter excludes app approvals and keeps CANCELLED in REJECTED bucket
            vm.selectTypeFilter(ApprovalsHubTypeFilter.LOCKS)
            assertEquals(1, vm.uiState.value.countForStatus("PENDING"))
            assertEquals(2, vm.uiState.value.countForStatus("APPROVED"))
            assertEquals(2, vm.uiState.value.countForStatus("REJECTED"))
            assertEquals(
                listOf("lock_ward-1_t_consumed", "lock_ward-1_t_approved"),
                vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey }
            )

            // APPS filter excludes lock requests
            vm.selectTypeFilter(ApprovalsHubTypeFilter.APPS)
            assertEquals(1, vm.uiState.value.countForStatus("PENDING"))
            assertEquals(1, vm.uiState.value.countForStatus("APPROVED"))
            assertEquals(1, vm.uiState.value.countForStatus("REJECTED"))
            assertEquals(
                listOf("app_ward-1_com.app.approved"),
                vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey }
            )

            vm.selectTab(2)
            assertEquals(
                listOf("app_ward-1_com.app.rejected"),
                vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey }
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize with targetLockId selects LOCKS filter and auto-selects tab once`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.initialize(
                targetWardId = "ward-1",
                targetPackage = null,
                forceReset = true,
                targetLockId = "setting:incognito"
            )
            assertEquals(ApprovalsHubTypeFilter.LOCKS, vm.uiState.value.selectedTypeFilter)

            val consumed = lockItem("setting:incognito", "ward-1", UnlockRequestStatus.CONSUMED, 900L)
            vm.processWardUnlockRequests("ward-1", listOf(consumed))

            assertTrue(vm.uiState.value.hasAutoSelectedTargetTab)
            assertEquals(1, vm.uiState.value.selectedTabIndex)

            vm.selectTab(0)
            vm.processWardUnlockRequests("ward-1", listOf(consumed))
            assertEquals(0, vm.uiState.value.selectedTabIndex)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize with targetLockId matching CANCELLED request selects rejected tab`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.initialize(
                targetWardId = "ward-1",
                targetPackage = null,
                forceReset = true,
                targetLockId = "setting:incognito"
            )

            val cancelled = lockItem("setting:incognito", "ward-1", UnlockRequestStatus.CANCELLED, 900L)
            vm.processWardUnlockRequests("ward-1", listOf(cancelled))

            assertEquals(2, vm.uiState.value.selectedTabIndex)
            assertTrue(vm.uiState.value.hasAutoSelectedTargetTab)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `filteredItemsForSelectedTab_resolvedTab_sortsByDecidedAtDescending`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.processWardApprovals(
                "ward-1",
                listOf(
                    WardApprovalModel("com.older.req", "Older Req", "ward-1", "Ward 1", "APPROVED", requestedAt = 100L, decidedAt = 900L),
                    WardApprovalModel("com.newer.req", "Newer Req", "ward-1", "Ward 1", "APPROVED", requestedAt = 500L, decidedAt = 600L)
                )
            )
            vm.selectTab(1)

            assertEquals(
                listOf("app_ward-1_com.older.req", "app_ward-1_com.newer.req"),
                vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey }
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `setSearchQuery_filtersByAppNamePackageAndWardName`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.processWardApprovals(
                "ward-1",
                listOf(
                    WardApprovalModel("org.hisngram.messenger", "HisnGram", "ward-1", "أحمد", "PENDING", requestedAt = 100L),
                    WardApprovalModel("net.mbc.shahid", "MBC Shahid", "ward-1", "أحمد", "PENDING", requestedAt = 200L)
                )
            )
            vm.processWardApprovals(
                "ward-2",
                listOf(
                    WardApprovalModel("com.example.calc", "Calculator", "ward-2", "محمد", "PENDING", requestedAt = 300L)
                )
            )

            vm.setSearchQuery("hisngram")
            assertEquals(listOf("app_ward-1_org.hisngram.messenger"), vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey })
            assertEquals(1, vm.uiState.value.countForStatus("PENDING"))

            vm.setSearchQuery("net.mbc")
            assertEquals(listOf("app_ward-1_net.mbc.shahid"), vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey })

            vm.setSearchQuery("محمد")
            assertEquals(listOf("app_ward-2_com.example.calc"), vm.uiState.value.filteredItemsForSelectedTab().map { it.stableKey })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `clearAllFilters_resetsTypeWardAndSearchQuery`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.selectTypeFilter(ApprovalsHubTypeFilter.LOCKS)
            vm.selectWardFilter("ward-1")
            vm.setSearchQuery("shahid")
            assertTrue(vm.uiState.value.hasActiveFilters())

            vm.clearAllFilters()
            assertEquals(ApprovalsHubTypeFilter.ALL, vm.uiState.value.selectedTypeFilter)
            assertEquals(null, vm.uiState.value.selectedWardFilterId)
            assertEquals("", vm.uiState.value.searchQuery)
            assertFalse(vm.uiState.value.hasActiveFilters())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolveLockUnlockRequest emits expected toasts clears inFlight key and cancels notification`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val cancelledIds = mutableListOf<Int>()
            val vm = createViewModel(
                scope = scope,
                onCancelNotif = { cancelledIds.add(it) }
            ).apply {
                resolveUnlockAction = { _, _, _ -> Result.success(Unit) }
            }
            val item = lockItem("setting:incognito", "ward-1", UnlockRequestStatus.PENDING, 1000L)

            vm.resolveLockUnlockRequest(item, approve = true, removeLock = false)
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_lock_unlock_approved_once), vm.events.first())
            assertTrue(vm.uiState.value.inFlightApprovalKeys.isEmpty())

            vm.resolveLockUnlockRequest(item, approve = true, removeLock = true)
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_lock_unlock_removed), vm.events.first())
            assertTrue(vm.uiState.value.inFlightApprovalKeys.isEmpty())

            vm.resolveLockUnlockRequest(item, approve = false, removeLock = false)
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_lock_unlock_rejected), vm.events.first())
            assertEquals(3, cancelledIds.size)

            val failingVm = createViewModel(scope = scope).apply {
                resolveUnlockAction = { _, _, _ -> Result.failure(IllegalStateException("boom")) }
            }
            failingVm.resolveLockUnlockRequest(item, approve = true, removeLock = false)
            assertEquals(ApprovalsHubEvent.ShowToastRes(R.string.toast_lock_unlock_failed), failingVm.events.first())
            assertTrue(failingVm.uiState.value.inFlightApprovalKeys.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize with initialWardFilterId pre-selects ward filter and resets to All when null or blank`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val wards = listOf(
                PartnerEntity("ward-1", "", "Ward 1", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE, 1L),
                PartnerEntity("ward-2", "", "Ward 2", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE, 2L)
            )
            val vm = createViewModel(scope = scope, wards = wards).apply {
                resolvePartnerUidAction = { uid, _ -> uid }
            }

            vm.initialize(
                targetWardId = null,
                targetPackage = null,
                forceReset = true,
                initialWardFilterId = "ward-2"
            )
            assertEquals("ward-2", vm.uiState.value.selectedWardFilterId)

            vm.processWardApprovals(
                "ward-1",
                listOf(WardApprovalModel("com.w1.app", "W1 App", "ward-1", "Ward 1", "PENDING", 100L))
            )
            vm.processWardApprovals(
                "ward-2",
                listOf(WardApprovalModel("com.w2.app", "W2 App", "ward-2", "Ward 2", "PENDING", 200L))
            )
            assertEquals(1, vm.uiState.value.countForStatus("PENDING"))
            assertEquals(
                listOf("com.w2.app"),
                vm.uiState.value.filteredItemsForSelectedTab()
                    .filterIsInstance<GuardianApprovalHubItem.AppApprovalItem>()
                    .map { it.model.packageName }
            )

            // Blank initialWardFilterId resets cleanly to All
            vm.initialize(
                targetWardId = null,
                targetPackage = null,
                forceReset = true,
                initialWardFilterId = "   "
            )
            assertEquals(null, vm.uiState.value.selectedWardFilterId)

            // Null initialWardFilterId keeps All
            vm.initialize(
                targetWardId = null,
                targetPackage = null,
                forceReset = true,
                initialWardFilterId = null
            )
            assertEquals(null, vm.uiState.value.selectedWardFilterId)

            // Unknown initialWardFilterId falls back to All
            vm.initialize(
                targetWardId = null,
                targetPackage = null,
                forceReset = true,
                initialWardFilterId = "ward-unknown"
            )
            assertEquals(null, vm.uiState.value.selectedWardFilterId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize with initialWardFilterId falls back to All when only one ward exists`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val wards = listOf(
                PartnerEntity("ward-only", "", "Ward Only", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE, 1L)
            )
            val vm = createViewModel(scope = scope, wards = wards).apply {
                resolvePartnerUidAction = { uid, _ -> uid }
            }

            vm.initialize(
                targetWardId = null,
                targetPackage = null,
                forceReset = true,
                initialWardFilterId = "ward-only"
            )
            assertEquals(null, vm.uiState.value.selectedWardFilterId)
        } finally {
            scope.cancel()
        }
    }

    private fun lockItem(
        targetId: String,
        wardId: String,
        status: UnlockRequestStatus,
        requestedAt: Long
    ): GuardianApprovalHubItem.LockUnlockItem = GuardianApprovalHubItem.LockUnlockItem(
        request = GuardianUnlockRequest(
            targetId = targetId,
            wardUid = wardId,
            actionSummaryAr = "تعديل $targetId",
            actionSummaryEn = "Change $targetId",
            targetLabelAr = targetId,
            targetLabelEn = targetId,
            status = status,
            requestedAt = requestedAt,
            resolutionType = if (status == UnlockRequestStatus.APPROVED || status == UnlockRequestStatus.CONSUMED) {
                UnlockResolutionType.GRANT_ONCE
            } else {
                null
            }
        ),
        wardName = "Ward"
    )

    @Test
    fun `pendingCountForWard hasActiveFilters selectWardFilter and docId validation behave correctly`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.processWardApprovals(
                "ward-1",
                listOf(
                    WardApprovalModel("com.a", "A", "ward-1", "Ward 1", "PENDING", 100L),
                    WardApprovalModel("com.b", "B", "ward-1", "Ward 1", "APPROVED", 200L)
                )
            )
            vm.processWardApprovals(
                "ward-2",
                listOf(WardApprovalModel("com.c", "C", "ward-2", "Ward 2", "PENDING", 300L))
            )
            assertEquals(2, vm.uiState.value.pendingCountForWard(null))
            assertEquals(1, vm.uiState.value.pendingCountForWard("ward-1"))
            assertEquals(1, vm.uiState.value.pendingCountForWard("ward-2"))
            assertEquals(0, vm.uiState.value.pendingCountForWard("ward-missing"))

            vm.setSearchQuery("   ")
            assertFalse(vm.uiState.value.hasActiveFilters())

            vm.selectWardFilter("   ")
            assertEquals(null, vm.uiState.value.selectedWardFilterId)

            assertTrue(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId("ward-1"))
            assertFalse(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(""))
            assertFalse(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId("   "))
            assertFalse(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId("."))
            assertFalse(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(".."))
            assertFalse(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId("a/b"))
            assertFalse(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId("__reserved__"))
            assertFalse(GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId("a".repeat(1501)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialize with targetWardId pointing to REVOKED ward does not re-add it`() = runBlocking {
        val revokedWard = PartnerEntity(
            id = "ward-revoked",
            pairingCode = "",
            displayName = "Revoked",
            role = PartnerEntity.ROLE_WARD,
            status = PartnerEntity.STATUS_REVOKED,
            createdAt = 100L
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val attached = mutableListOf<PartnerEntity>()
            val vm = createViewModel(scope = scope, wards = listOf(revokedWard)).apply {
                resolvePartnerUidAction = { uid, _ -> uid }
                attachListenersOverride = { attached.addAll(it) }
            }
            vm.initialize(targetWardId = "ward-revoked", targetPackage = "com.example.app", forceReset = true)
            assertTrue("Revoked ward must not attach listeners", attached.isEmpty())
            assertTrue(vm.uiState.value.availableWards.isEmpty())
            assertFalse(vm.uiState.value.isLoading)
        } finally {
            scope.cancel()
        }
    }

    private class FakePartnerDao(private val wards: List<PartnerEntity>) : PartnerDao {
        override fun getAllPartnersFlow(): Flow<List<PartnerEntity>> = MutableStateFlow(wards)
        override suspend fun getAllPartners(): List<PartnerEntity> = wards
        override fun getAllPartnersBlocking(): List<PartnerEntity> = wards
        override fun getPartnersByRoleFlow(role: String): Flow<List<PartnerEntity>> = MutableStateFlow(wards)
        override suspend fun getPartnersByRole(role: String): List<PartnerEntity> = wards
        override fun getPartnersByRoleBlocking(role: String): List<PartnerEntity> = wards
        override suspend fun getPartnersById(id: String): List<PartnerEntity> = wards.filter { it.id == id }
        override fun getPartnersByIdBlocking(id: String): List<PartnerEntity> = wards.filter { it.id == id }
        override suspend fun getPartnerByIdAndRole(id: String, role: String): PartnerEntity? =
            wards.firstOrNull { it.id == id && it.role == role }
        override fun getPartnerByIdAndRoleBlocking(id: String, role: String): PartnerEntity? =
            wards.firstOrNull { it.id == id && it.role == role }
        override suspend fun savePartner(partner: PartnerEntity) {}
        override fun savePartnerBlocking(partner: PartnerEntity) {}
        override fun savePartnersBlocking(partners: List<PartnerEntity>) {}
        override suspend fun deletePartnerByIdAndRole(id: String, role: String): Int = 0
        override fun deletePartnerByIdAndRoleBlocking(id: String, role: String): Int = 0
        override suspend fun updatePartnerDisplayNameByRole(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
        override fun updatePartnerDisplayNameByRoleBlocking(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
    }

    private class FakeDevicePolicyDao : DevicePolicyDao {
        private var entity: DevicePolicyEntity? = null
        private val flow = MutableStateFlow<DevicePolicyEntity?>(null)
        override fun getDevicePolicyFlow(): Flow<DevicePolicyEntity?> = flow
        override suspend fun getDevicePolicy(): DevicePolicyEntity? = entity
        override fun getDevicePolicyBlocking(): DevicePolicyEntity? = entity
        override suspend fun saveDevicePolicy(entity: DevicePolicyEntity) { this.entity = entity; flow.value = entity }
        override fun saveDevicePolicyBlocking(entity: DevicePolicyEntity) { this.entity = entity; flow.value = entity }
    }

    private class FakePendingApprovalDao : PendingApprovalDao {
        override fun getPendingApprovalsFlow(): Flow<List<PendingApprovalEntity>> = MutableStateFlow(emptyList())
        override suspend fun getPendingApprovals(): List<PendingApprovalEntity> = emptyList()
        override fun getPendingApprovalsBlocking(): List<PendingApprovalEntity> = emptyList()
        override suspend fun getActualPendingApprovals(): List<PendingApprovalEntity> = emptyList()
        override fun getActualPendingApprovalsBlocking(): List<PendingApprovalEntity> = emptyList()
        override suspend fun getUnsyncedApprovals(): List<PendingApprovalEntity> = emptyList()
        override fun getUnsyncedApprovalsBlocking(): List<PendingApprovalEntity> = emptyList()
        override suspend fun getApprovalByPackageName(packageName: String): PendingApprovalEntity? = null
        override fun getApprovalByPackageNameBlocking(packageName: String): PendingApprovalEntity? = null
        override suspend fun savePendingApproval(approval: PendingApprovalEntity) {}
        override fun savePendingApprovalBlocking(approval: PendingApprovalEntity) {}
        override suspend fun savePendingApprovals(approvals: List<PendingApprovalEntity>) {}
        override fun savePendingApprovalsBlocking(approvals: List<PendingApprovalEntity>) {}
        override suspend fun updateApprovalStatus(
            packageName: String,
            status: String,
            decidedBy: String?,
            decidedAt: Long,
            isSynced: Int
        ): Int = 0
        override fun updateApprovalStatusBlocking(
            packageName: String,
            status: String,
            decidedBy: String?,
            decidedAt: Long,
            isSynced: Int
        ): Int = 0
        override suspend fun markApprovalCloudSynced(packageName: String, isSynced: Int): Int = 0
        override fun markApprovalCloudSyncedBlocking(packageName: String, isSynced: Int): Int = 0
        override fun markApprovalCloudSyncedIfMatchingBlocking(
            packageName: String,
            expectedStatus: String,
            expectedDecidedAt: Long?,
            isSynced: Int
        ): Int = 0
        override suspend fun deletePendingApproval(packageName: String): Int = 0
        override fun deletePendingApprovalBlocking(packageName: String): Int = 0
        override fun clearAllPendingApprovalsBlocking(): Int = 0
    }

    private class FakeInAppNotificationDao : InAppNotificationDao {
        override suspend fun insertOrReplace(notification: InAppNotificationEntity): Long = 1L
        override suspend fun getAllNotifications(limit: Int): List<InAppNotificationEntity> = emptyList()
        override fun observeAllNotifications(limit: Int): Flow<List<InAppNotificationEntity>> = MutableStateFlow(emptyList())
        override suspend fun getUnreadCount(): Int = 0
        override fun observeUnreadCount(): Flow<Int> = MutableStateFlow(0)
        override suspend fun getImportantUnreadCount(): Int = 0
        override fun observeImportantUnreadCount(): Flow<Int> = MutableStateFlow(0)
        override suspend fun deleteByDedupKeyPrefixPattern(prefixPattern: String): Int = 0
        override suspend fun getByDedupKey(dedupKey: String): InAppNotificationEntity? = null
        override fun getByDedupKeyBlocking(dedupKey: String): InAppNotificationEntity? = null
        override suspend fun markAsRead(id: Long): Int = 0
        override suspend fun markAllAsRead(): Int = 0
        override suspend fun deleteById(id: Long): Int = 0
        override suspend fun clearAll(): Int = 0
        override suspend fun getTotalCount(): Int = 0
        override suspend fun deleteOlderThan(olderThanMs: Long): Int = 0
        override suspend fun deleteOldest(count: Int): Int = 0
    }

    private class FakeApplication : Application() {
        private val prefsMap = mutableMapOf<String, InMemorySharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefsMap.getOrPut(name ?: "default") { InMemorySharedPreferences() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = apply { if (key != null) data[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
            override fun putInt(key: String?, value: Int) = apply { if (key != null) data[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) data[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) data[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) data[key] = value }
            override fun remove(key: String?) = apply { if (key != null) data.remove(key) }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean = true
            override fun apply() {}
        }
    }
}
