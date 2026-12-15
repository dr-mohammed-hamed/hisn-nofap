package com.drmohammed.antiporn.hiddenbrowser

import android.graphics.Rect
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenBrowserDetectorTest {

    private fun rect(left: Int, top: Int, right: Int, bottom: Int): Rect = Rect().apply {
        this.left = left
        this.top = top
        this.right = right
        this.bottom = bottom
    }

    @Test
    fun isCustomTabClassName_matchesCustomTabsAndRejectsStandardOrBlank() {
        assertTrue(HiddenBrowserDetector.isCustomTabClassName("org.chromium.chrome.browser.customtabs.CustomTabActivity"))
        assertTrue(HiddenBrowserDetector.isCustomTabClassName("org.chromium.chrome.browser.customtabs.TranslucentCustomTabActivity"))
        assertTrue(HiddenBrowserDetector.isCustomTabClassName("com.sec.android.app.sbrowser.customtabs.SBrowserCustomTabActivity"))

        assertFalse(HiddenBrowserDetector.isCustomTabClassName("org.chromium.chrome.browser.ChromeTabbedActivity"))
        assertFalse(HiddenBrowserDetector.isCustomTabClassName("org.chromium.chrome.browser.document.DocumentActivity"))
        assertFalse(HiddenBrowserDetector.isCustomTabClassName(null))
        assertFalse(HiddenBrowserDetector.isCustomTabClassName("   "))
    }

    @Test
    fun isExplicitAdAndInAppBrowserActivities_distinguishAdsFromBrowsers() {
        assertTrue(HiddenBrowserDetector.isExplicitAdActivity("com.google.android.gms.ads.AdActivity"))
        assertTrue(HiddenBrowserDetector.isExplicitAdActivity("com.applovin.adview.AppLovinFullscreenActivity"))
        assertFalse(HiddenBrowserDetector.isExplicitAdActivity("com.facebook.browser.lite.BrowserLiteActivity"))

        assertTrue(HiddenBrowserDetector.isExplicitInAppBrowserActivity("com.facebook.browser.lite.BrowserLiteActivity"))
        assertTrue(HiddenBrowserDetector.isExplicitInAppBrowserActivity("com.example.ui.InAppBrowserActivity"))
        assertFalse(HiddenBrowserDetector.isExplicitInAppBrowserActivity("com.google.android.gms.ads.AdActivity"))
    }

    @Test
    fun isQualifyingWebViewNode_filtersInvisibleOffscreenZeroAndAds() {
        val screenW = 1080
        val screenH = 2400

        // Invisible node rejected
        assertFalse(
            HiddenBrowserDetector.isQualifyingWebViewNode(
                className = "android.webkit.WebView",
                viewId = null,
                isVisibleToUser = false,
                bounds = rect(0, 0, 1080, 2400),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // 0x0 bounds rejected
        assertFalse(
            HiddenBrowserDetector.isQualifyingWebViewNode(
                className = "android.webkit.WebView",
                viewId = null,
                isVisibleToUser = true,
                bounds = rect(0, 0, 0, 0),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // Offscreen ViewPager page rejected
        assertFalse(
            HiddenBrowserDetector.isQualifyingWebViewNode(
                className = "android.webkit.WebView",
                viewId = null,
                isVisibleToUser = true,
                bounds = rect(1080, 0, 2160, 2000),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // Small AdMob banner (<55% height) rejected
        assertFalse(
            HiddenBrowserDetector.isQualifyingWebViewNode(
                className = "android.webkit.WebView",
                viewId = null,
                isVisibleToUser = true,
                bounds = rect(0, 2200, 1080, 2350),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // Ad viewId rejected even when large
        assertFalse(
            HiddenBrowserDetector.isQualifyingWebViewNode(
                className = "android.webkit.WebView",
                viewId = "com.app:id/admob_banner",
                isVisibleToUser = true,
                bounds = rect(0, 100, 1080, 2200),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // Full-screen WebView accepted
        assertTrue(
            HiddenBrowserDetector.isQualifyingWebViewNode(
                className = "android.webkit.WebView",
                viewId = "com.app:id/browser_webview",
                isVisibleToUser = true,
                bounds = rect(0, 120, 1080, 2340),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // Large split-sheet visible WebView (>=70% width and >=55% height) accepted
        assertTrue(
            HiddenBrowserDetector.isQualifyingWebViewNode(
                className = "org.mozilla.geckoview.GeckoView",
                viewId = null,
                isVisibleToUser = true,
                bounds = rect(100, 900, 960, 2300),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
    }
}
