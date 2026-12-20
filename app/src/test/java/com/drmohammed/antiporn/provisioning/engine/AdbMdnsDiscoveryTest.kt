package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.ContextWrapper
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AdbMdnsDiscoveryTest {

    private fun fakeContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
    }

    @Before
    fun setUp() {
        AdbMdnsDiscovery.lastDiscoveredHost = null
        AdbMdnsDiscovery.lastDiscoveredPairingHost = null
        AdbMdnsDiscovery.lastDiscoveredConnectHost = null
    }

    @After
    fun tearDown() {
        AdbMdnsDiscovery.lastDiscoveredHost = null
        AdbMdnsDiscovery.lastDiscoveredPairingHost = null
        AdbMdnsDiscovery.lastDiscoveredConnectHost = null
    }

    @Test
    fun pairingServiceMap_losingOneServiceFallsBackToOtherActivePairingService() {
        val discovered = mutableListOf<Int>()
        var lostCount = 0
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = { discovered.add(it) },
            onConnectPortDiscovered = {},
            onPairingServiceLost = { lostCount++ }
        )
        val exec = discovery.initProbeExecutorForTest()
        try {
            discovery.registerPairingServiceForTest("svcA")
            discovery.registerPairingServiceForTest("svcB")

            discovery.handleDiscoveredPairingPort(37001, "127.0.0.1", 0L, "svcA", { emptySet() }) { _, _ -> true }
            discovery.handleDiscoveredPairingPort(37002, "127.0.0.1", 0L, "svcB", { emptySet() }) { _, _ -> true }
            exec.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(37001, 37002), discovered)

            discovery.handlePairingServiceLost("svcB", 0L)
            assertEquals(0, lostCount)
            assertEquals(37001, discovered.last())

            discovery.handlePairingServiceLost("svcA", 0L)
            assertEquals(1, lostCount)
            assertNull(AdbMdnsDiscovery.lastDiscoveredPairingHost)
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun pairingServiceLostBeforeAsyncProbeCompletes_dropsLateProbeResult() {
        val discovered = mutableListOf<Int>()
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = { discovered.add(it) },
            onConnectPortDiscovered = {}
        )
        val exec = discovery.initProbeExecutorForTest()
        try {
            discovery.registerPairingServiceForTest("svcLate")
            discovery.handleDiscoveredPairingPort(37999, "127.0.0.1", 0L, "svcLate", { emptySet() }) { _, _ ->
                probeEntered.countDown()
                releaseProbe.await(2, TimeUnit.SECONDS)
                true
            }
            assertTrue(probeEntered.await(2, TimeUnit.SECONDS))
            // Service lost while TCP probe is in flight
            discovery.handlePairingServiceLost("svcLate", 0L)
            releaseProbe.countDown()
            exec.submit {}.get(2, TimeUnit.SECONDS)
            assertTrue("Late probe for lost pairing service must not publish port", discovered.isEmpty())
        } finally {
            releaseProbe.countDown()
            discovery.stopDiscovery()
        }
    }

    @Test
    fun serviceKeyAndCallbackIdentityAndMultiAddressSelection() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        assertEquals(
            "adb_pair__adb-tls-pairing_net123",
            discovery.buildServiceKey("adb_pair", "_adb-tls-pairing", "123")
        )
        assertFalse(
            discovery.buildServiceKey("adb_pair", "_adb-tls-pairing", "123") ==
                discovery.buildServiceKey("adb_pair", "_adb-tls-pairing", "456")
        )

        val preferred = discovery.selectPreferredHost(
            candidates = listOf("10.0.0.9", "192.168.1.42", "127.0.0.1"),
            localAddressesProvider = { setOf("192.168.1.42") }
        )
        assertEquals("127.0.0.1", preferred)

        val localOnly = discovery.selectPreferredHost(
            candidates = listOf("10.0.0.9", "fe80::abcd%wlan0"),
            localAddressesProvider = { setOf("fe80::abcd%wlan0") }
        )
        assertEquals("fe80::abcd%wlan0", localOnly)

        val oldCb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        val newCb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        discovery.putCallbackForTest("k", oldCb)
        assertTrue(discovery.isCallbackCurrentForTest("k", oldCb))
        discovery.putCallbackForTest("k", newCb)
        assertFalse("Superseded callback must fail identity check", discovery.isCallbackCurrentForTest("k", oldCb))
        assertTrue(discovery.isCallbackCurrentForTest("k", newCb))
    }

    @Test
    fun api34ServiceLost_atomicClaimAndUnregisterNeverDropOrDoubleReport() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        fun newCb() = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }

        // Case 1: Callback claims loss first -> duplicate claim rejected; unregister reports alreadyReported=true
        val cb1 = newCb()
        discovery.putCallbackForTest("k1", cb1)
        assertTrue(discovery.claimCallbackLoss("k1", cb1))
        assertFalse("Duplicate callback loss must return false", discovery.claimCallbackLoss("k1", cb1))
        assertTrue("Unregister after callback loss must report alreadyReported=true", discovery.unregisterCallbackByKeyForTest("k1"))

        // Case 2: Unregister runs first -> returns alreadyReported=false; late callback claim returns false
        val cb2 = newCb()
        discovery.putCallbackForTest("k2", cb2)
        assertFalse("Unregister winning race must report alreadyReported=false so listener handles loss", discovery.unregisterCallbackByKeyForTest("k2"))
        assertFalse("Late superseded callback must not claim loss after unregister", discovery.claimCallbackLoss("k2", cb2))

        // Case 3: Old callback superseded by new callback -> old callback cannot consume new callback's loss
        val oldCb = newCb()
        val newCb = newCb()
        discovery.putCallbackForTest("k3", oldCb)
        discovery.putCallbackForTest("k3", newCb)
        assertFalse("Superseded callback must not win loss claim", discovery.claimCallbackLoss("k3", oldCb))
        assertTrue("Active replacement callback must still win loss claim", discovery.claimCallbackLoss("k3", newCb))
    }
}
