package com.drmohammed.antiporn.curfew

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurfewVpnTunnelHandlerTest {

    @Test
    fun dnsSinkholeRoutesIncludeNonAdultSecurityResolversAndExcludeFamilyResolvers() {
        val ipv4 = CurfewVpnTunnelHandler.DNS_SINKHOLE_IPV4_ROUTES.toSet()
        val ipv6 = CurfewVpnTunnelHandler.DNS_SINKHOLE_IPV6_ROUTES.toSet()

        // Cloudflare Security (malware-only, non-adult-filtering) MUST be sinkholed
        assertTrue("1.1.1.2" in ipv4)
        assertTrue("1.0.0.2" in ipv4)
        assertTrue("2606:4700:4700::1112" in ipv6)
        assertTrue("2606:4700:4700::1002" in ipv6)

        // CleanBrowsing Security (malware-only, non-adult-filtering) MUST be sinkholed
        assertTrue("185.228.168.9" in ipv4)
        assertTrue("185.228.169.9" in ipv4)
        assertTrue("2a0d:2a00:1::2" in ipv6)
        assertTrue("2a0d:2a00:2::2" in ipv6)

        // Adult/Family filtering resolvers MUST NOT be sinkholed
        assertFalse("1.1.1.3" in ipv4)
        assertFalse("1.0.0.3" in ipv4)
        assertFalse("2606:4700:4700::1113" in ipv6)
        assertFalse("2606:4700:4700::1003" in ipv6)
        assertFalse("185.228.168.10" in ipv4)
        assertFalse("185.228.169.10" in ipv4)
        assertFalse("185.228.168.168" in ipv4)
        assertFalse("185.228.169.168" in ipv4)
        assertFalse("2a0d:2a00:1::1" in ipv6)
        assertFalse("2a0d:2a00:2::1" in ipv6)
    }

    @Test
    fun captivePortalLoginPackagesAreExplicitlyExcluded() {
        val pkgs = CurfewVpnTunnelHandler.CAPTIVE_PORTAL_LOGIN_PACKAGES
        assertTrue("com.android.captiveportallogin" in pkgs)
        assertTrue("com.google.android.captiveportallogin" in pkgs)
    }
}
