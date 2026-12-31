package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.ContextWrapper
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies [DiscoveryAccessPolicy] and [AdbMdnsDiscovery] handling for NSD error code 7,
 * channel isolation, SecurityException, transient retries, and auto-restart suppression
 * (N03, N04, N05, N06).
 */
class DiscoveryAccessPolicyTest {

    private fun dummyContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
    }

    @Test
    fun n03_code7ClassifiesAsPermissionDeniedAndDisablesAllRetries() {
        val errorClass = DiscoveryAccessPolicy.classifyNsdErrorCode(DiscoveryAccessPolicy.NSD_FAILURE_PERMISSION_DENIED)
        assertEquals(NsdErrorClass.PERMISSION_DENIED, errorClass)
        assertTrue(DiscoveryAccessPolicy.isTerminalAccessOrConfigError(errorClass))
        assertFalse(DiscoveryAccessPolicy.shouldRetryStart(errorClass, attempt = 1, maxRetries = 3))
        assertFalse(DiscoveryAccessPolicy.shouldRetryModernCallback(errorClass, attempt = 1, maxRetries = 2))
        assertFalse(DiscoveryAccessPolicy.shouldAutoRestartChannel(DiscoveryStopReason.PERMISSION_DENIED, explicitUserRetry = false))
        assertTrue(DiscoveryAccessPolicy.shouldAutoRestartChannel(DiscoveryStopReason.PERMISSION_DENIED, explicitUserRetry = true))
    }

    @Test
    fun n05_transientAndBusyErrorsRemainRetryable() {
        assertEquals(NsdErrorClass.BUSY, DiscoveryAccessPolicy.classifyNsdErrorCode(NsdManager.FAILURE_ALREADY_ACTIVE))
        assertEquals(NsdErrorClass.TRANSIENT, DiscoveryAccessPolicy.classifyNsdErrorCode(NsdManager.FAILURE_INTERNAL_ERROR))
        assertTrue(DiscoveryAccessPolicy.shouldRetryStart(NsdErrorClass.TRANSIENT, attempt = 1, maxRetries = 3))
        assertTrue(DiscoveryAccessPolicy.shouldRetryStart(NsdErrorClass.BUSY, attempt = 1, maxRetries = 3))
        assertFalse(DiscoveryAccessPolicy.shouldRetryStart(NsdErrorClass.TRANSIENT, attempt = 4, maxRetries = 3))
        assertTrue(DiscoveryAccessPolicy.shouldAutoRestartChannel(DiscoveryStopReason.TRANSIENT_EXHAUSTED, explicitUserRetry = false))
    }

    @Test
    fun n04_securityAndIllegalArgumentExceptionsClassifySeparatelyAndDoNotRetry() {
        assertEquals(NsdErrorClass.SECURITY_EXCEPTION, DiscoveryAccessPolicy.classifyStartException(SecurityException("denied")))
        assertEquals(NsdErrorClass.INVALID_CONFIGURATION, DiscoveryAccessPolicy.classifyStartException(IllegalArgumentException("bad")))
        assertFalse(DiscoveryAccessPolicy.shouldRetryStart(NsdErrorClass.SECURITY_EXCEPTION, attempt = 1, maxRetries = 3))
        assertFalse(DiscoveryAccessPolicy.shouldRetryStart(NsdErrorClass.INVALID_CONFIGURATION, attempt = 1, maxRetries = 3))
        assertFalse(DiscoveryAccessPolicy.shouldAutoRestartChannel(DiscoveryStopReason.SECURITY_EXCEPTION, explicitUserRetry = false))
        assertFalse(DiscoveryAccessPolicy.shouldAutoRestartChannel(DiscoveryStopReason.INVALID_CONFIGURATION, explicitUserRetry = false))
    }

    @Test
    fun n03_pairingOnlyCode7_stopsPairingImmediatelyWithoutFailingConnectOrSchedulingRetry() {
        val channelFailures = mutableListOf<Triple<Boolean, DiscoveryStopReason, Int?>>()
        var pairingFailedCount = 0
        var allFailedCount = 0
        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onPairingDiscoveryFailed = { pairingFailedCount++ },
            onAllDiscoveryFailed = { allFailedCount++ },
            onChannelFailure = { isPairing, reason, code ->
                channelFailures.add(Triple(isPairing, reason, code))
            }
        )
        try {
            discovery.handleChannelStartFailed(isPairing = true, epoch = 0L, errorCode = 7)
            assertEquals(DiscoveryStopReason.PERMISSION_DENIED, discovery.channelStopReasonForTest(isPairing = true))
            assertEquals(DiscoveryStopReason.NONE, discovery.channelStopReasonForTest(isPairing = false))
            assertFalse("No retry timer must be scheduled on code 7", discovery.hasPendingStartRetryForTest(isPairing = true))
            assertEquals(1, pairingFailedCount)
            assertEquals(0, allFailedCount)
            assertEquals(listOf(Triple(true, DiscoveryStopReason.PERMISSION_DENIED, 7)), channelFailures)

            // Now Connect fails with code 7 too -> all-discovery-failed fires exactly once.
            discovery.handleChannelStartFailed(isPairing = false, epoch = 0L, errorCode = 7)
            assertEquals(DiscoveryStopReason.PERMISSION_DENIED, discovery.channelStopReasonForTest(isPairing = false))
            assertFalse("No retry timer must be scheduled on connect code 7", discovery.hasPendingStartRetryForTest(isPairing = false))
            assertEquals(1, allFailedCount)
            assertEquals(2, channelFailures.size)
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun n03_connectFirstThenPairingCode7_preservesReverseOrderReporting() {
        val channelFailures = mutableListOf<Triple<Boolean, DiscoveryStopReason, Int?>>()
        var pairingFailedCount = 0
        var allFailedCount = 0
        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onPairingDiscoveryFailed = { pairingFailedCount++ },
            onAllDiscoveryFailed = { allFailedCount++ },
            onChannelFailure = { isPairing, reason, code ->
                channelFailures.add(Triple(isPairing, reason, code))
            }
        )
        try {
            discovery.handleChannelStartFailed(isPairing = false, epoch = 0L, errorCode = 7)
            assertEquals(0, pairingFailedCount)
            assertEquals(0, allFailedCount)
            assertEquals(listOf(Triple(false, DiscoveryStopReason.PERMISSION_DENIED, 7)), channelFailures)

            discovery.handleChannelStartFailed(isPairing = true, epoch = 0L, errorCode = 7)
            assertEquals(1, pairingFailedCount)
            assertEquals(1, allFailedCount)
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun n04_synchronousSecurityException_terminatesChannelWithoutSchedulingRetry() {
        val channelFailures = mutableListOf<Triple<Boolean, DiscoveryStopReason, Int?>>()
        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onChannelFailure = { isPairing, reason, code ->
                channelFailures.add(Triple(isPairing, reason, code))
            }
        )
        try {
            val started = discovery.startSingleChannelDiscoveryForTest(isPairing = true, epoch = 0L) {
                throw SecurityException("local network denied")
            }
            assertFalse(started)
            assertEquals(DiscoveryStopReason.SECURITY_EXCEPTION, discovery.channelStopReasonForTest(isPairing = true))
            assertFalse(discovery.hasPendingStartRetryForTest(isPairing = true))
            assertEquals(listOf(Triple(true, DiscoveryStopReason.SECURITY_EXCEPTION, null)), channelFailures)
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun p31_pairingDenied_connectRefreshAndRestartNeverRestartPairingChannel() {
        val pairingStarts = AtomicInteger(0)
        val connectStarts = AtomicInteger(0)
        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            initialPairingStopReason = DiscoveryStopReason.PERMISSION_DENIED,
            initialConnectStopReason = DiscoveryStopReason.NONE
        )
        discovery.startChannelOverrideForTest = { isPairing ->
            if (isPairing) pairingStarts.incrementAndGet() else connectStarts.incrementAndGet()
        }
        discovery.stopChannelOverrideForTest = {}
        try {
            assertTrue(discovery.startDiscovery())
            assertEquals("Denied pairing channel must not start", 0, pairingStarts.get())
            assertEquals(1, connectStarts.get())

            discovery.restartChannel(isPairing = false)
            discovery.restartDiscovery()
            assertEquals("Denied pairing channel must NEVER restart on connect refresh or restartDiscovery", 0, pairingStarts.get())
            assertEquals(3, connectStarts.get())
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun p31_connectDenied_pairingRefreshNeverRestartsConnectAndExplicitRetryWorksOnce() {
        val pairingStarts = AtomicInteger(0)
        val connectStarts = AtomicInteger(0)
        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            initialPairingStopReason = DiscoveryStopReason.NONE,
            initialConnectStopReason = DiscoveryStopReason.PERMISSION_DENIED
        )
        discovery.startChannelOverrideForTest = { isPairing ->
            if (isPairing) pairingStarts.incrementAndGet() else connectStarts.incrementAndGet()
        }
        discovery.stopChannelOverrideForTest = {}
        try {
            assertTrue(discovery.startDiscovery())
            assertEquals(1, pairingStarts.get())
            assertEquals(0, connectStarts.get())

            assertFalse(discovery.restartChannel(isPairing = false, explicitUserRetry = false))
            discovery.restartChannel(isPairing = true)
            assertEquals(2, pairingStarts.get())
            assertEquals("Denied connect channel must remain stopped", 0, connectStarts.get())

            assertTrue(discovery.restartChannel(isPairing = false, explicitUserRetry = true))
            assertEquals("Explicit retry must restart connect exactly once", 1, connectStarts.get())
            assertEquals(DiscoveryStopReason.NONE, discovery.channelStopReasonForTest(isPairing = false))
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun p31_bothDeniedAndInvalidConfig_recreationPreservesStateAndSuppressesAutoStart() {
        val starts = AtomicInteger(0)
        val bothDenied = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            initialPairingStopReason = DiscoveryStopReason.PERMISSION_DENIED,
            initialConnectStopReason = DiscoveryStopReason.INVALID_CONFIGURATION
        )
        bothDenied.startChannelOverrideForTest = { starts.incrementAndGet() }
        try {
            assertFalse(bothDenied.startDiscovery())
            bothDenied.restartDiscovery()
            assertFalse(bothDenied.restartChannel(isPairing = true, explicitUserRetry = false))
            assertFalse(bothDenied.restartChannel(isPairing = false, explicitUserRetry = false))
            assertEquals("Neither denied nor invalid-config channel may auto-start", 0, starts.get())
        } finally {
            bothDenied.stopDiscovery()
        }
    }

    @Test
    fun p31_singleServiceDenial_blocksDuplicateServiceAWithoutFailingSiblingServiceBOrChannel() {
        val channelFailures = mutableListOf<Triple<Boolean, DiscoveryStopReason, Int?>>()
        val serviceFailures = mutableListOf<Pair<String, DiscoveryStopReason>>()
        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onChannelFailure = { isPairing, reason, code ->
                channelFailures.add(Triple(isPairing, reason, code))
            },
            onServiceFailure = { _, key, reason, _ ->
                serviceFailures.add(key to reason)
            }
        )
        try {
            assertTrue(discovery.shouldRegisterModernCallbackOnServiceFound("svcA", isNew = true))
            assertTrue(discovery.shouldRegisterModernCallbackOnServiceFound("svcB", isNew = true))

            discovery.recordModernCallbackDeniedForTest("svcA", isPairing = true, reason = DiscoveryStopReason.PERMISSION_DENIED)

            assertFalse(
                "Duplicate onServiceFound for denied service A must not re-register",
                discovery.shouldRegisterModernCallbackOnServiceFound("svcA", isNew = true)
            )
            assertFalse(
                "Existing denied service A must remain blocked",
                discovery.shouldRegisterModernCallbackOnServiceFound("svcA", isNew = false)
            )
            assertTrue(
                "Healthy sibling service B must remain eligible",
                discovery.shouldRegisterModernCallbackOnServiceFound("svcB", isNew = true)
            )
            assertTrue("Single service denial must NOT mark the whole channel failed", channelFailures.isEmpty())
            assertEquals(DiscoveryStopReason.NONE, discovery.channelStopReasonForTest(isPairing = true))
            assertEquals(listOf("svcA" to DiscoveryStopReason.PERMISSION_DENIED), serviceFailures)
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun p31_legacyResolve_syncSecurityExceptionAndCode7_advanceQueueToHealthyServiceB() {
        val channelFailures = mutableListOf<DiscoveryStopReason>()
        val serviceFailures = mutableListOf<Pair<String, DiscoveryStopReason>>()
        val resolvedOrder = mutableListOf<String>()
        val bLatch = CountDownLatch(1)
        val infoA = NsdServiceInfo()
        val infoB = NsdServiceInfo()
        val infoC = NsdServiceInfo()

        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onChannelFailure = { _, reason, _ -> channelFailures.add(reason) },
            onServiceFailure = { _, key, reason, _ -> serviceFailures.add(key to reason) }
        )
        discovery.resolveServiceOverrideForTest = { info, listener ->
            when {
                info === infoA -> throw SecurityException("resolve denied")
                info === infoB -> listener.onResolveFailed(info, 7)
                info === infoC -> {
                    resolvedOrder.add("svcC")
                    bLatch.countDown()
                    listener.onServiceResolved(info)
                }
            }
        }
        try {
            discovery.enqueueLegacyResolveForTest("svcA", isPairing = true, serviceInfo = infoA)
            discovery.enqueueLegacyResolveItemForTest("svcB", isPairing = false, serviceInfo = infoB)
            discovery.enqueueLegacyResolveItemForTest("svcC", isPairing = true, serviceInfo = infoC)

            assertTrue("Queue must advance past denied A and B to resolve healthy C", bLatch.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("svcC"), resolvedOrder)
            assertTrue(discovery.isServiceDeniedForTest("svcA"))
            assertTrue(discovery.isServiceDeniedForTest("svcB"))
            assertFalse(discovery.isServiceDeniedForTest("svcC"))
            assertTrue("Service-level resolve failures must not fail channel", channelFailures.isEmpty())
            assertEquals(
                listOf(
                    "svcA" to DiscoveryStopReason.SECURITY_EXCEPTION,
                    "svcB" to DiscoveryStopReason.PERMISSION_DENIED
                ),
                serviceFailures
            )
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun p31_restartChannel_preservesSiblingConnectResolveRequestsAndRejectsStaleDenial() {
        val serviceFailures = mutableListOf<Pair<String, DiscoveryStopReason>>()
        val capturedListeners = mutableMapOf<NsdServiceInfo, NsdManager.ResolveListener>()
        val connectResolved = CountDownLatch(1)
        val pairingStaleInfo = NsdServiceInfo()
        val connectInfo = NsdServiceInfo()

        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onServiceFailure = { _, key, reason, _ -> serviceFailures.add(key to reason) }
        )
        discovery.startChannelOverrideForTest = {}
        discovery.stopChannelOverrideForTest = {}
        discovery.resolveServiceOverrideForTest = { info, listener ->
            capturedListeners[info] = listener
            if (info === connectInfo) {
                connectResolved.countDown()
                listener.onServiceResolved(info)
            }
        }
        try {
            discovery.enqueueLegacyResolveForTest("pairSvcOld", isPairing = true, serviceInfo = pairingStaleInfo)
            discovery.enqueueLegacyResolveItemForTest("connSvcLive", isPairing = false, serviceInfo = connectInfo)

            // Restart ONLY pairing channel while pairing resolve is in-flight and connect resolve is queued.
            assertTrue(discovery.restartChannel(isPairing = true, explicitUserRetry = true))

            assertTrue(
                "Restarting pairing channel must preserve and advance queued connect resolve request",
                connectResolved.await(2, TimeUnit.SECONDS)
            )
            // Deliver late code-7 denial from the old pairing channel epoch.
            capturedListeners[pairingStaleInfo]?.onResolveFailed(pairingStaleInfo, 7)

            assertFalse(
                "Stale denial from old pairing epoch must NOT poison deniedServices",
                discovery.isServiceDeniedForTest("pairSvcOld")
            )
            assertTrue(
                "Stale denial from old pairing epoch must NOT invoke onServiceFailure",
                serviceFailures.isEmpty()
            )
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun p31_serialResolveCoordinator_resetChannelDropsOnlyTargetChannelQueue() {
        val dispatched = mutableListOf<String>()
        val activeAttempts = mutableMapOf<String, SerialResolveCoordinator.ResolveAttemptHandle>()
        val coordinator = SerialResolveCoordinator<Pair<Boolean, String>>(
            timeoutMs = 5_000L,
            busyRetryDelayMs = 200L,
            labelOf = { it.second },
            channelOf = { it.first }
        ) { item, attempt ->
            dispatched.add(item.second)
            activeAttempts[item.second] = attempt
        }
        try {
            coordinator.enqueue(true to "pair1")
            coordinator.enqueue(true to "pair2")
            coordinator.enqueue(false to "conn1")
            coordinator.enqueue(true to "pair3")
            coordinator.enqueue(false to "conn2")

            assertEquals(listOf("pair1"), dispatched)
            val siblingDispatch = coordinator.resetChannel(true)
            siblingDispatch?.invoke()
            assertEquals(listOf("pair1", "conn1"), dispatched)

            // Stale completion for pair1 must NOT claim ownership, disrupt conn1, or start pair2/pair3.
            assertFalse(activeAttempts.getValue("pair1").tryClaim())
            assertEquals(listOf("pair1", "conn1"), dispatched)

            // Completing conn1 advances cleanly to conn2 (and never pair2/pair3).
            assertTrue(activeAttempts.getValue("conn1").tryClaim())
            activeAttempts.getValue("conn1").finishClaimed(scheduleBusyRetry = false)
            assertEquals(listOf("pair1", "conn1", "conn2"), dispatched)
        } finally {
            coordinator.stopAndClear()
        }
    }

    @Test
    fun p42_legacyResolve_timedOutRequestALateCode7AndLateResolved_doNotPoisonRequestBInSameChannelEpoch() {
        val serviceFailures = mutableListOf<Pair<String, DiscoveryStopReason>>()
        val resolvedPorts = mutableListOf<Int>()
        val listenerA = AtomicInteger(0)
        var capturedListenerA: NsdManager.ResolveListener? = null
        val bDispatched = CountDownLatch(1)
        val bResolved = CountDownLatch(1)
        val infoA = NsdServiceInfo()
        val infoB = NsdServiceInfo()

        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onServiceFailure = { _, key, reason, _ -> serviceFailures.add(key to reason) },
            resolveTimeoutMs = 80L
        )
        discovery.extractResolvedPortHostForTest = { info ->
            if (info === infoA) 41111 to "127.0.0.1" else 42222 to "127.0.0.1"
        }
        discovery.resolveServiceOverrideForTest = { info, listener ->
            if (info === infoA) {
                listenerA.incrementAndGet()
                capturedListenerA = listener
                // Stall Request A until timeout fires (80ms) while staying in the exact same channelEpoch.
            } else if (info === infoB) {
                bDispatched.countDown()
                listener.onServiceResolved(infoB)
                bResolved.countDown()
            }
        }
        try {
            discovery.enqueueLegacyResolveForTest("svcSame", isPairing = false, serviceInfo = infoA) { port, _ ->
                resolvedPorts.add(port)
            }
            discovery.enqueueLegacyResolveItemForTest("svcSame", isPairing = false, serviceInfo = infoB) { port, _ ->
                resolvedPorts.add(port)
            }

            assertTrue("Request B must dispatch after Request A times out", bDispatched.await(2, TimeUnit.SECONDS))
            assertTrue("Request B must resolve cleanly", bResolved.await(2, TimeUnit.SECONDS))
            assertEquals(1, listenerA.get())

            // Deliver late code-7 denial and late resolved callback from timed-out Request A in the SAME channelEpoch.
            val staleListener = capturedListenerA
            assertTrue("Request A listener must have been captured", staleListener != null)
            staleListener?.onResolveFailed(infoA, DiscoveryAccessPolicy.NSD_FAILURE_PERMISSION_DENIED)
            staleListener?.onServiceResolved(infoA)

            assertFalse(
                "Timed-out Request A's late code-7 callback must NOT poison deniedServices for svcSame",
                discovery.isServiceDeniedForTest("svcSame")
            )
            assertTrue(
                "Timed-out Request A's late code-7 callback must NOT trigger onServiceFailure",
                serviceFailures.isEmpty()
            )
            assertEquals(
                "Only active Request B's port must be delivered; stale Request A must be ignored",
                listOf(42222),
                resolvedPorts
            )
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun finalReview_c2_restartChannelBeforeOldOnDiscoveryStarted_keepsNewListenerAndSiblingAlive() {
        val pairingListeners = mutableListOf<NsdManager.DiscoveryListener>()
        val connectListeners = mutableListOf<NsdManager.DiscoveryListener>()
        val stoppedListeners = mutableListOf<NsdManager.DiscoveryListener>()

        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        discovery.nsdDiscoverOverrideForTest = { serviceType, listener ->
            if (serviceType.contains("_adb-tls-pairing")) {
                pairingListeners.add(listener)
            } else {
                connectListeners.add(listener)
            }
        }
        discovery.nsdStopOverrideForTest = { listener ->
            stoppedListeners.add(listener)
        }
        try {
            assertTrue(discovery.startDiscovery())
            assertEquals(1, pairingListeners.size)
            assertEquals(1, connectListeners.size)

            // Confirm sibling connect channel started, while pairing channel is still pending onDiscoveryStarted.
            val connectListener = connectListeners[0]
            connectListener.onDiscoveryStarted("_adb-tls-connect._tcp")
            val oldPairingListener = pairingListeners[0]

            // Track a callback per channel so we verify restartChannel only drops the restarted channel's callback.
            val pairingCb = Any()
            val connectCb = Any()
            discovery.putCallbackForTest("pair_svc", pairingCb, isPairing = true)
            discovery.putCallbackForTest("conn_svc", connectCb, isPairing = false)

            // Restart pairing channel BEFORE oldPairingListener.onDiscoveryStarted() arrives.
            assertTrue(discovery.restartChannel(isPairing = true))
            assertEquals(2, pairingListeners.size)
            val newPairingListener = pairingListeners[1]

            // Late start callback for the superseded pairing listener self-stops the old listener ONLY.
            oldPairingListener.onDiscoveryStarted("_adb-tls-pairing._tcp")
            // Start callback for the brand-new pairing listener MUST remain active (not poisoned by pendingStopPairing).
            newPairingListener.onDiscoveryStarted("_adb-tls-pairing._tcp")

            assertTrue("Superseded pairing listener must self-stop", stoppedListeners.contains(oldPairingListener))
            assertFalse("New pairing listener must stay alive after restartChannel", stoppedListeners.contains(newPairingListener))
            assertFalse("Sibling connect listener must remain untouched", stoppedListeners.contains(connectListener))
            assertTrue("Sibling connect callback must remain registered", discovery.isCallbackCurrentForTest("conn_svc", connectCb))
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun finalReview_m6_unavailableNsdManager_emitsUnavailableDistinctFromDeniedAndOpensManualInput() {
        val channelFailures = mutableListOf<Pair<Boolean, DiscoveryStopReason>>()
        var allFailed = false
        val discovery = AdbMdnsDiscovery(
            context = dummyContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onChannelFailure = { isPairing, reason, _ -> channelFailures.add(isPairing to reason) },
            onAllDiscoveryFailed = { allFailed = true }
        )

        assertFalse(discovery.startDiscovery())
        assertTrue(allFailed)
        assertEquals(
            listOf(true to DiscoveryStopReason.UNAVAILABLE, false to DiscoveryStopReason.UNAVAILABLE),
            channelFailures
        )
        assertTrue(DiscoveryAccessPolicy.isTerminalStopReason(DiscoveryStopReason.UNAVAILABLE))
        assertFalse(DiscoveryAccessPolicy.isDeniedStopReason(DiscoveryStopReason.UNAVAILABLE))
        assertFalse(DiscoveryAccessPolicy.shouldAutoRestartChannel(DiscoveryStopReason.UNAVAILABLE, explicitUserRetry = false))
        assertTrue(DiscoveryAccessPolicy.shouldAutoRestartChannel(DiscoveryStopReason.UNAVAILABLE, explicitUserRetry = true))

        val coordinator = ActivationOperationCoordinator()
        coordinator.updateDiscoveryStopReason(isPairing = true, reason = DiscoveryStopReason.UNAVAILABLE)
        coordinator.updateDiscoveryStopReason(isPairing = false, reason = DiscoveryStopReason.UNAVAILABLE)
        assertEquals(ActivationBlockReason.DISCOVERY_UNAVAILABLE, coordinator.state.value.blockReason)

        val decision = com.drmohammed.antiporn.provisioning.ui.ActivationActionPolicy.evaluate(
            com.drmohammed.antiporn.provisioning.ui.ActivationActionInput(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                screenOwner = ActivationOperationOwner.WIZARD_UI,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = true,
                hasSavedPairingKey = false,
                isConnectRecovery = false,
                resumeConnectDiscoveryAttempt = null,
                discoveredPairingPort = 0,
                discoveredConnectPort = 0,
                rawPairingCode = "",
                rawManualPairingPort = "",
                rawManualConnectPort = "",
                isManualPortsExpanded = false,
                operationState = coordinator.state.value
            )
        )
        assertTrue("UNAVAILABLE must mark discovery unavailable", decision.isDiscoveryUnavailable)
        assertFalse("UNAVAILABLE must stay distinct from PERMISSION_DENIED", decision.isPairingDiscoveryDenied)
        assertFalse("UNAVAILABLE must stay distinct from PERMISSION_DENIED", decision.isConnectDiscoveryDenied)
        assertTrue("UNAVAILABLE must auto-expand manual port input", decision.shouldAutoExpandManualPorts)
    }
}
