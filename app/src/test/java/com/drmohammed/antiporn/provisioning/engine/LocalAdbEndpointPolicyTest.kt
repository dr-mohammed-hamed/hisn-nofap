package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalAdbEndpointPolicyTest {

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
    fun isAllowedLocalAddress_acceptsLoopbackLiteralsWithoutCallingLocalProvider() {
        var providerCalls = 0
        val provider = { providerCalls++; emptySet<String>() }

        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("127.0.0.1", provider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("::1", provider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("[::1]", provider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("0:0:0:0:0:0:0:1", provider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("::ffff:127.0.0.1", provider))
        assertEquals("Loopback literals should short-circuit without interface query", 0, providerCalls)
    }

    @Test
    fun isAllowedLocalAddress_acceptsLiveLocalIpv4AndIpv6WithZoneStripping() {
        val localProvider = {
            setOf("192.168.1.42", "fe80::1234:abcd%wlan0")
        }

        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("192.168.1.42", localProvider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("fe80::1234:abcd%wlan0", localProvider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("FE80::1234:ABCD", localProvider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("[fe80::1234:abcd%wlan0]", localProvider))
    }

    @Test
    fun isAllowedLocalAddress_rejectsRemoteIpsHostnamesAndMalformedStrings() {
        val localProvider = { setOf("192.168.1.42", "fe80::1%wlan0") }

        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("192.168.1.99", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("10.0.0.5", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("8.8.8.8", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("evil.example.com", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("localhost", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("   ", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress(null, localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("999.1.1.1", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("fe80:::1", localProvider))
    }

    @Test
    fun isAllowedLocalAddress_failsClosedToLoopbackWhenProviderThrows() {
        val throwingProvider: () -> Set<String> = { throw SecurityException("netif blocked") }

        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("127.0.0.1", throwingProvider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("::1", throwingProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("192.168.1.42", throwingProvider))
    }

    @Test
    fun filterAllowedHosts_deduplicatesDropsRemoteAndPlacesLoopbackFirst() {
        val localProvider = { setOf("192.168.1.42", "fe80::abcd%wlan0") }
        val filtered = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = listOf(
                "192.168.1.42",
                "192.168.1.250",
                "evil.local",
                "fe80::abcd%wlan0",
                "127.0.0.1",
                "FE80::ABCD",
                null,
                "127.0.0.1"
            ),
            localAddressesProvider = localProvider
        )

        assertEquals(listOf("127.0.0.1", "192.168.1.42", "fe80::abcd%wlan0"), filtered)
    }

    @Test
    fun isValidIpv6Literal_acceptsLeadingTrailingDoubleColonAndRejectsMalformedWithoutDns() {
        assertTrue(LocalAdbEndpointPolicy.isValidIpv6Literal("::"))
        assertTrue(LocalAdbEndpointPolicy.isValidIpv6Literal("::1"))
        assertTrue(LocalAdbEndpointPolicy.isValidIpv6Literal("fe80::"))
        assertTrue(LocalAdbEndpointPolicy.isValidIpv6Literal("fe80::1234:abcd"))
        assertTrue(LocalAdbEndpointPolicy.isValidIpv6Literal("2001:db8::1"))
        assertTrue(LocalAdbEndpointPolicy.isValidIpv6Literal("::ffff:127.0.0.1"))
        assertTrue(LocalAdbEndpointPolicy.isValidIpv6Literal("2001:db8:85a3:0:0:8a2e:370:7334"))

        // Malformed numeric-looking strings that InetAddress.getByName would otherwise treat as invalid/DNS
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal("1234:5678"))
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal("1.2:3"))
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal("fe80:::1"))
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal(":1:2:3:4:5:6:7"))
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal("1:2:3:4:5:6:7:"))
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal("192.168.1.1::"))
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal("1:2:3:4:5:6:7:8:9"))
        assertFalse(LocalAdbEndpointPolicy.isValidIpv6Literal("fe80::gggg"))

        assertNull(LocalAdbEndpointPolicy.parseNumericIpLiteralOrNull("1234:5678"))
        assertNull(LocalAdbEndpointPolicy.parseNumericIpLiteralOrNull("1.2:3"))
    }

    @Test
    fun filterAllowedHosts_preservesIpv6ZoneIdAndDeduplicatesByCanonicalAddress() {
        val localProvider = { setOf("fe80::1234:abcd%wlan0") }
        val filtered = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = listOf("[fe80::1234:abcd%wlan0]", "FE80::1234:ABCD%eth0"),
            localAddressesProvider = localProvider
        )
        assertEquals(listOf("fe80::1234:abcd%wlan0"), filtered)

        val unsafeZoneFiltered = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = listOf("fe80::1234:abcd%wlan0;evil", "fe80::1234:abcd%wlan 0", "fe80::1234:abcd%"),
            localAddressesProvider = localProvider
        )
        assertEquals(listOf("fe80::1234:abcd"), unsafeZoneFiltered)

        val ipv6LoopbackFirst = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = listOf("192.168.1.42", "::1"),
            localAddressesProvider = { setOf("192.168.1.42") }
        )
        assertEquals(listOf("::1", "192.168.1.42"), ipv6LoopbackFirst)

        val mappedLoopbackFirst = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = listOf("192.168.1.42", "::ffff:127.0.0.1"),
            localAddressesProvider = { setOf("192.168.1.42") }
        )
        assertEquals(listOf("::ffff:127.0.0.1", "192.168.1.42"), mappedLoopbackFirst)
    }

    @Test
    fun mdnsDiscovery_pairingAndConnectRejectRemoteHostAnnouncements() {
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = null
        }
        val connectPorts = mutableListOf<Int>()
        val discovery = AdbMdnsDiscovery(
            context = ctx,
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = { connectPorts.add(it) }
        )
        val localProvider = { setOf("192.168.1.42") }

        // Pairing: remote host must NEVER be probed or stored; if loopback succeeds, store 127.0.0.1
        val probedHosts = mutableListOf<String?>()
        val acceptedWhenLoopbackOpen = discovery.resolveAcceptedPairingHost(
            port = 37123,
            host = "192.168.1.200",
            localAddressesProvider = localProvider,
            portProbe = { _, h ->
                probedHosts.add(h)
                h == "127.0.0.1"
            }
        )
        assertEquals("127.0.0.1", acceptedWhenLoopbackOpen)
        assertEquals(listOf("127.0.0.1"), probedHosts)

        val acceptedWhenLoopbackClosed = discovery.resolveAcceptedPairingHost(
            port = 37123,
            host = "192.168.1.200",
            localAddressesProvider = localProvider,
            portProbe = { _, h -> h == "192.168.1.200" }
        )
        assertNull(acceptedWhenLoopbackClosed)

        // Connect: remote host announcement must be completely ignored
        discovery.handleDiscoveredConnectPort(
            port = 40123,
            host = "192.168.1.200",
            api34Plus = false,
            epoch = 0L,
            serviceKey = "rogue_svc",
            localAddressesProvider = localProvider
        )
        assertTrue(connectPorts.isEmpty())
        assertNull(AdbMdnsDiscovery.lastDiscoveredConnectHost)
        assertNull(AdbMdnsDiscovery.lastDiscoveredHost)
    }

    @Test
    fun isPortActuallyListening_returnsFalseForInvalidPortOrRemoteOnly() {
        assertFalse(AdbMdnsDiscovery.isPortActuallyListening(0, "127.0.0.1"))
        assertFalse(AdbMdnsDiscovery.isPortActuallyListening(70000, "127.0.0.1"))
        assertFalse(AdbMdnsDiscovery.isPortActuallyListening(1, "evil.example.com") { emptySet() })
    }

    @Test
    fun rejectsIpv4ZoneSpoofingInvalidIpv6ZonesAndUnspecifiedOrMulticastIps() {
        val localProvider = { setOf("192.168.1.42", "0.0.0.0", "::", "224.0.0.251", "ff02::fb", "fe80::1") }
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("127.0.0.1%evil.com", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("127.0.0.1%evil;cmd", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("fe80::1%wlan0;evil", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("0.0.0.0", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("::", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("224.0.0.251", localProvider))
        assertFalse(LocalAdbEndpointPolicy.isAllowedLocalAddress("ff02::fb", localProvider))
        assertTrue(LocalAdbEndpointPolicy.isAllowedLocalAddress("fe80::1%wlan0", localProvider))

        val filtered = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = listOf("127.0.0.1%evil.com", "127.0.0.1", "0.0.0.0", "fe80::1%wlan0"),
            localAddressesProvider = localProvider
        )
        assertEquals(listOf("127.0.0.1", "fe80::1%wlan0"), filtered)
    }
}
