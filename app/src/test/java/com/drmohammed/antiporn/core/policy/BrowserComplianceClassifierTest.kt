package com.drmohammed.antiporn.core.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BrowserComplianceClassifierTest {

    @Test
    fun chromePackage_classifiedAsManagedVerified() {
        val result = BrowserComplianceClassifier.classify(null, "com.android.chrome")
        assertEquals(BrowserComplianceTier.MANAGED_VERIFIED, result.tier)
        assertFalse(result.declaresUrlBlocklistInManifest)
    }

    @Test
    fun viaBrowserPackage_classifiedAsUnmanaged() {
        val resultGp = BrowserComplianceClassifier.classify(null, "mark.via.gp")
        val resultBase = BrowserComplianceClassifier.classify(null, "mark.via")
        assertEquals(BrowserComplianceTier.UNMANAGED, resultGp.tier)
        assertEquals(BrowserComplianceTier.UNMANAGED, resultBase.tier)
    }

    @Test
    fun quettaNonCompliantBrowser_classifiedAsUnmanagedEvenWithManifestClaim() {
        val result = BrowserComplianceClassifier.classify(null, "net.quetta.browser")
        assertEquals(BrowserComplianceTier.UNMANAGED, result.tier)
    }

    @Test
    fun operaAndTor_classifiedAsBlacklistedProxy() {
        val opera = BrowserComplianceClassifier.classify(null, "com.opera.browser")
        val tor = BrowserComplianceClassifier.classify(null, "org.torproject.torbrowser")
        val firefox = BrowserComplianceClassifier.classify(null, "org.mozilla.firefox")
        assertEquals(BrowserComplianceTier.BLACKLISTED_PROXY, opera.tier)
        assertEquals(BrowserComplianceTier.BLACKLISTED_PROXY, tor.tier)
        assertEquals(BrowserComplianceTier.BLACKLISTED_PROXY, firefox.tier)
    }
}
