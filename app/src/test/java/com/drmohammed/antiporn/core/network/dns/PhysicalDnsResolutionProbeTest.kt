package com.drmohammed.antiporn.core.network.dns

import android.net.Network
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class PhysicalDnsResolutionProbeTest {

    @After
    fun tearDown() {
        PhysicalDnsResolutionProbe.resetForTest()
    }

    private fun createMockNetwork(netId: Int): Network {
        val constructor = Network::class.java.declaredConstructors.firstOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: Network::class.java.declaredConstructors.first()
        constructor.isAccessible = true
        return if (constructor.parameterTypes.isEmpty()) {
            constructor.newInstance() as Network
        } else {
            constructor.newInstance(netId) as Network
        }
    }

    private fun buildDnsResponse(
        query: ByteArray,
        rcode: Int = 0,
        ipv4Bytes: ByteArray? = null
    ): ByteArray {
        val questionBytes = query.copyOfRange(12, query.size)
        val anCount = if (ipv4Bytes != null) 1 else 0
        val answerLen = if (ipv4Bytes != null) 16 else 0
        val buf = ByteBuffer.allocate(12 + questionBytes.size + answerLen)
        buf.put(query[0])
        buf.put(query[1])
        buf.put(0x81.toByte()) // QR=1, OPCODE=0, RD=1
        buf.put((0x80 or (rcode and 0x0F)).toByte()) // RA=1, RCODE
        buf.putShort(1.toShort()) // QDCOUNT=1
        buf.putShort(anCount.toShort())
        buf.putShort(0.toShort()) // NSCOUNT=0
        buf.putShort(0.toShort()) // ARCOUNT=0
        buf.put(questionBytes)
        if (ipv4Bytes != null) {
            buf.put(0xC0.toByte())
            buf.put(0x0C.toByte()) // Pointer to offset 12
            buf.putShort(1.toShort()) // TYPE=A
            buf.putShort(1.toShort()) // CLASS=IN
            buf.putInt(60) // TTL
            buf.putShort(4.toShort()) // RDLENGTH
            buf.put(ipv4Bytes)
        }
        return buf.array()
    }

    @Test
    fun testEvaluateDnsReplyBytes_validPublicIpv4_returnsResolved() {
        val query = DotBootstrapResolver.buildMinimalAQuery("family.adguard-dns.com", 0x1234.toShort())
            ?: throw AssertionError("Expected valid query bytes")
        val reply = buildDnsResponse(query, rcode = 0, ipv4Bytes = byteArrayOf(94, 140.toByte(), 14, 15))

        val dnsResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(reply, reply.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.RESOLVED, dnsResult.status)
        assertEquals("94.140.14.15", dnsResult.resolvedIp)
    }

    @Test
    fun testEvaluateDnsReplyBytes_truncatedInvalidOrLengthTrimmed() {
        val query = DotBootstrapResolver.buildMinimalAQuery("family.adguard-dns.com", 0x4455.toShort())
            ?: throw AssertionError("Expected valid query bytes")

        val truncated = buildDnsResponse(query, rcode = 0)
        truncated[2] = (truncated[2].toInt() or 0x02).toByte() // TC=1
        val truncResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(truncated, truncated.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.INCONCLUSIVE, truncResult.status)
        assertEquals("dns_truncated", truncResult.detail)

        val mismatched = buildDnsResponse(query, rcode = 0, ipv4Bytes = byteArrayOf(94, 140.toByte(), 14, 15))
        mismatched[0] = (mismatched[0].toInt() xor 0xFF).toByte()
        val mismatchResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(mismatched, mismatched.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.INCONCLUSIVE, mismatchResult.status)
        assertEquals("invalid_wire_reply", mismatchResult.detail)

        val valid = buildDnsResponse(query, rcode = 0, ipv4Bytes = byteArrayOf(94, 140.toByte(), 14, 15))
        val padded = valid + ByteArray(64)
        val paddedResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(padded, valid.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.RESOLVED, paddedResult.status)
        assertEquals("94.140.14.15", paddedResult.resolvedIp)

        val emptyDualStack = buildDnsResponse(query, rcode = 0)
        val dualStackResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(
            reply = emptyDualStack,
            length = emptyDualStack.size,
            requestPayload = query,
            allowIpv6Fallback = true
        )
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.INCONCLUSIVE, dualStackResult.status)
        assertEquals("no_a_answer_dual_stack", dualStackResult.detail)
    }

    @Test
    fun testProbeHostOnPhysicalDns_blankHostIpv6OnlyAndBudgetExhausted_returnInconclusive() {
        val network = createMockNetwork(403)
        assertEquals(
            "blank_host",
            PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(null, network, "   ").detail
        )
        assertEquals(
            "ipv6_only_skipped",
            PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(
                cm = null,
                network = network,
                host = "family.adguard-dns.com",
                families = LinkIpFamilies(hasIpv4 = false, hasIpv6 = true)
            ).detail
        )
        assertEquals(
            "budget_exhausted",
            PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(
                cm = null,
                network = network,
                host = "family.adguard-dns.com",
                maxBudgetMs = 100L
            ).detail
        )
    }

    @Test
    fun testEvaluateDnsReplyBytes_nxdomainOrServfail_returnsUnresolved() {
        val query = DotBootstrapResolver.buildMinimalAQuery("family.adguard-dns.com", 0x2233.toShort())
            ?: throw AssertionError("Expected valid query bytes")

        val nxdomain = buildDnsResponse(query, rcode = 3)
        val nxResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(nxdomain, nxdomain.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.UNRESOLVED, nxResult.status)
        assertEquals("dns_rcode_3", nxResult.detail)

        val servfail = buildDnsResponse(query, rcode = 2)
        val sfResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(servfail, servfail.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.UNRESOLVED, sfResult.status)
        assertEquals("dns_rcode_2", sfResult.detail)
    }

    @Test
    fun testEvaluateDnsReplyBytes_privateOrSinkholeIpv4_returnsUnresolved() {
        val query = DotBootstrapResolver.buildMinimalAQuery("family.adguard-dns.com", 0x3344.toShort())
            ?: throw AssertionError("Expected valid query bytes")

        val sinkhole = buildDnsResponse(query, rcode = 0, ipv4Bytes = byteArrayOf(0, 0, 0, 0))
        val sinkholeResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(sinkhole, sinkhole.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.UNRESOLVED, sinkholeResult.status)
        assertEquals("no_public_ipv4_answer", sinkholeResult.detail)

        val privateIp = buildDnsResponse(query, rcode = 0, ipv4Bytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 1))
        val privateResult = PhysicalDnsResolutionProbe.evaluateDnsReplyBytes(privateIp, privateIp.size, query)
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.UNRESOLVED, privateResult.status)
        assertEquals("no_public_ipv4_answer", privateResult.detail)
    }

    @Test
    fun testProbeHostOnPhysicalDns_nullConnectivityManager_returnsInconclusive() {
        val network = createMockNetwork(401)
        val result = PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(
            cm = null,
            network = network,
            host = "family.adguard-dns.com"
        )

        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.INCONCLUSIVE, result.status)
        assertEquals("no_link_properties", result.detail)
        assertNull(result.resolvedIp)
    }

    @Test
    fun testProbeHostOnPhysicalDns_overrideReturnsConfiguredResult_andResetClearsIt() {
        val network = createMockNetwork(402)
        val expected = PhysicalDnsResolutionProbe.ProbeResult(
            status = PhysicalDnsResolutionProbe.ResolutionStatus.UNRESOLVED,
            detail = "udp_timeout"
        )
        PhysicalDnsResolutionProbe.probeOverride = { _, _ -> expected }

        assertEquals(
            expected,
            PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(null, network, "family.adguard-dns.com")
        )

        PhysicalDnsResolutionProbe.resetForTest()
        val afterReset = PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(null, network, "family.adguard-dns.com")
        assertEquals(PhysicalDnsResolutionProbe.ResolutionStatus.INCONCLUSIVE, afterReset.status)
        assertEquals("no_link_properties", afterReset.detail)
    }
}
