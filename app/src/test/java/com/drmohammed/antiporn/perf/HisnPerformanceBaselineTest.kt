package com.drmohammed.antiporn.perf

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardModule
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.dns.BinaryDomainFilter
import com.drmohammed.antiporn.core.network.dns.DnsPacketParser
import com.drmohammed.antiporn.core.network.dns.DnsPolicyDecisionCache
import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.PornKeywordMatcher
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Repeatable, low-overhead performance benchmark & regression test suite covering each
 * independent shield's hot-path cost on JVM (no emulator or background polling required).
 *
 * Asserts deterministic algorithmic/IPC invariants and generous CI-safe regression ceilings
 * while printing exact timings via stdout so BEFORE/AFTER diffs are reproducible and auditable.
 */
class HisnPerformanceBaselineTest {

    private val mixedDomains = listOf(
        "www.google.com",
        "web.whatsapp.com",
        "g.whatsapp.net",
        "graph.instagram.com",
        "api.telegram.org",
        "youtubei.googleapis.com",
        "google-analytics.com",
        "sussex.ac.uk",
        "classroom.google.com",
        "stjerome.edu",
        "beegarden.com",
        "webcam4k.com",
        "heteromeric.org",
        "cloudflare.com",
        "cdn.jsdelivr.net",
        "pornhub.com",
        "www.xvideos.com",
        "sub.xnxx.com",
        "free-erome-pics.com",
        "free-xxx-videos.net"
    )

    @Test
    fun benchmark_pornKeywordMatcher_throughputAndLatency() {
        repeat(5_000) { i -> PornKeywordMatcher.isAdultDomain(mixedDomains[i % mixedDomains.size]) }

        val iterations = 20_000
        var adultHits = 0
        val startNs = System.nanoTime()
        for (i in 0 until iterations) {
            if (PornKeywordMatcher.isAdultDomain(mixedDomains[i % mixedDomains.size])) {
                adultHits++
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgUs = (elapsedMs * 1000.0) / iterations
        println(String.format("PERF[PornKeywordMatcher]: %d queries in %.2f ms (avg %.3f us/query, hits=%d)", iterations, elapsedMs, avgUs, adultHits))
        assertEquals(5 * (iterations / mixedDomains.size), adultHits)
        assertTrue("PornKeywordMatcher regression: ${elapsedMs}ms exceeded 2000ms ceiling", elapsedMs < 2_000.0)
    }

    @Test
    fun benchmark_dnsPolicyEvaluator_throughputAndLatency() {
        val customBlockedDomain = "blocked-site-25.example"
        val binaryPornDomain = "hisn-binfilter-tier1.example"
        val binaryAdDomain = "hisn-binfilter-tier4.example"
        val dnsCorpus = mixedDomains + listOf(customBlockedDomain, binaryPornDomain, binaryAdDomain)

        val tempFilterFile = writeTempBinaryFilter(
            pornDomains = listOf(binaryPornDomain),
            adDomains = listOf(binaryAdDomain)
        )
        try {
            assertTrue("Temp BinaryDomainFilter must initialize cleanly", BinaryDomainFilter.initForTesting(tempFilterFile))
            val binaryEntriesCount = BinaryDomainFilter.getLoadedEntriesCount()
            assertEquals(2, binaryEntriesCount)

            val policy = DevicePolicyBundle.defaultPolicy().copy(
                browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
                isFullSystemFilteringEnabled = true,
                isAdBlockingEnabled = true,
                customBlockedUrls = (1..50).map { "blocked-site-$it.example" }.toSet()
            )
            val compiledBlocked = DnsPacketParser.compileEffectiveBlockedDomains(policy.customBlockedUrls)
            val dummyIp = InetAddress.getByName("10.255.255.1").address
            val queries = dnsCorpus.map { domain ->
                DnsPacketParser.ParsedDnsQuery(
                    ipVersion = 4,
                    srcIp = dummyIp,
                    dstIp = dummyIp,
                    srcPort = 54321,
                    dstPort = 53,
                    ipId = 1,
                    transactionId = 1,
                    qName = domain,
                    qType = 1,
                    questionSection = ByteArray(0),
                    rawDnsPayload = ByteArray(12)
                )
            }

            assertEquals(
                DnsPolicyEvaluator.PolicyAction.BlockCustom,
                DnsPolicyEvaluator.evaluate(queries[mixedDomains.size], policy, compiledBlocked)
            )
            assertEquals(
                DnsPolicyEvaluator.PolicyAction.BlockPorn,
                DnsPolicyEvaluator.evaluate(queries[mixedDomains.size + 1], policy, compiledBlocked)
            )
            assertEquals(
                DnsPolicyEvaluator.PolicyAction.BlockAds,
                DnsPolicyEvaluator.evaluate(queries[mixedDomains.size + 2], policy, compiledBlocked)
            )

            repeat(5_000) { i -> DnsPolicyEvaluator.evaluate(queries[i % queries.size], policy, compiledBlocked) }

            val iterations = dnsCorpus.size * 1_000
            var blockedUncached = 0
            val startUncachedNs = System.nanoTime()
            for (i in 0 until iterations) {
                val action = DnsPolicyEvaluator.evaluate(queries[i % queries.size], policy, compiledBlocked)
                if (action !is DnsPolicyEvaluator.PolicyAction.Pass) blockedUncached++
            }
            val uncachedMs = (System.nanoTime() - startUncachedNs) / 1_000_000.0
            val uncachedAvgUs = (uncachedMs * 1000.0) / iterations

            val decisionCache = DnsPolicyDecisionCache(maxEntries = 256)
            var blockedCached = 0
            var cacheHits = 0
            val startCachedNs = System.nanoTime()
            for (i in 0 until iterations) {
                val q = queries[i % queries.size]
                val cached = decisionCache.get(
                    q.qName,
                    expectedPolicyGeneration = 1L,
                    expectedBinaryEntriesCount = binaryEntriesCount
                )
                val action = if (cached != null) {
                    cacheHits++
                    cached
                } else {
                    DnsPolicyEvaluator.evaluate(q, policy, compiledBlocked).also { evaluated ->
                        decisionCache.putIfGenerationMatches(
                            normalizedQName = q.qName,
                            action = evaluated,
                            expectedPolicyGeneration = 1L,
                            expectedBinaryEntriesCount = binaryEntriesCount,
                            currentPolicyGenerationProvider = { 1L },
                            currentBinaryEntriesCountProvider = { BinaryDomainFilter.getLoadedEntriesCount() }
                        )
                    }
                }
                if (action !is DnsPolicyEvaluator.PolicyAction.Pass) blockedCached++
            }
            val cachedMs = (System.nanoTime() - startCachedNs) / 1_000_000.0
            val cachedAvgUs = (cachedMs * 1000.0) / iterations

            println(String.format("PERF[DnsPolicyEvaluator.uncached]: %d evals in %.2f ms (avg %.3f us/eval, blocked=%d)", iterations, uncachedMs, uncachedAvgUs, blockedUncached))
            println(String.format("PERF[DnsPolicyEvaluator.cached]:   %d evals in %.2f ms (avg %.3f us/eval, blocked=%d, hits=%d)", iterations, cachedMs, cachedAvgUs, blockedCached, cacheHits))
            // 1 Google SafeSearch + 5 keyword porn + 1 custom block + 1 binary porn + 1 binary ads = 9 non-Pass per sweep
            assertEquals(9 * (iterations / dnsCorpus.size), blockedUncached)
            assertEquals(blockedUncached, blockedCached)
            assertEquals(iterations - dnsCorpus.size, cacheHits)
            assertTrue("DnsPolicyEvaluator uncached regression: ${uncachedMs}ms exceeded 5000ms ceiling", uncachedMs < 5_000.0)
            assertTrue("DnsPolicyEvaluator cached regression: ${cachedMs}ms exceeded 2000ms ceiling", cachedMs < 2_000.0)
            assertTrue(
                "Cached DNS evaluation should be faster than uncached (cached=${cachedMs}ms, uncached=${uncachedMs}ms)",
                cachedMs < uncachedMs
            )
        } finally {
            BinaryDomainFilter.resetForTesting()
            tempFilterFile.delete()
        }
    }

    @Test
    fun benchmark_bankingAppRegistry_ipcCount() {
        BankingAppRegistry.resetForTesting()
        var launchIntentCalls = 0
        var categoryQueryCalls = 0
        var iconCalls = 0
        val installed = setOf("com.egyptianbanks.instapay", "com.cibeg.ddc1.digitalbanking.live")
        BankingAppRegistry.categoryIntentQueryOverride = { _, category ->
            categoryQueryCalls++
            if (category == Intent.CATEGORY_LAUNCHER) {
                installed.map { pkg ->
                    ResolveInfo().apply {
                        activityInfo = ActivityInfo().apply {
                            packageName = pkg
                            name = "$pkg.MainActivity"
                            enabled = true
                            exported = true
                        }
                    }
                }
            } else {
                emptyList()
            }
        }
        val pm = createCountingPackageManager(
            installedPackages = installed,
            onLaunchIntent = { launchIntentCalls++ },
            onQueryIntent = {},
            onIcon = { iconCalls++ }
        )
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageManager(): PackageManager = pm
        }

        try {
            val startNs = System.nanoTime()
            val pure = BankingAppRegistry.getInstalledPureBankingPackages(context)
            val pureMs = (System.nanoTime() - startNs) / 1_000_000.0
            println(String.format("PERF[BankingAppRegistry.pure]: %.2f ms | launchIntent=%d | categoryQueries=%d | iconCalls=%d | found=%d", pureMs, launchIntentCalls, categoryQueryCalls, iconCalls, pure.size))
            assertEquals(installed, pure)
            assertEquals(0, launchIntentCalls)
            assertEquals(2, categoryQueryCalls)
            assertEquals(0, iconCalls)

            // Reset counters and check full list + metadata-only shortcut prompt lookup
            categoryQueryCalls = 0
            launchIntentCalls = 0
            iconCalls = 0
            val startFullNs = System.nanoTime()
            val full = BankingAppRegistry.getInstalledBankingApps(context)
            val fullMs = (System.nanoTime() - startFullNs) / 1_000_000.0
            println(String.format("PERF[BankingAppRegistry.full]: %.2f ms | launchIntent=%d | categoryQueries=%d | iconCalls=%d | found=%d", fullMs, launchIntentCalls, categoryQueryCalls, iconCalls, full.size))
            assertEquals(installed.size, full.size)
            assertEquals(0, launchIntentCalls)
            assertEquals(2, categoryQueryCalls)
            assertEquals(installed.size, iconCalls)

            categoryQueryCalls = 0
            launchIntentCalls = 0
            iconCalls = 0
            val primary = BankingAppRegistry.findPrimaryInstalledBankingAppMetadata(context)
            println(String.format("PERF[BankingAppRegistry.primaryMeta]: launchIntent=%d | categoryQueries=%d | iconCalls=%d | primary=%s", launchIntentCalls, categoryQueryCalls, iconCalls, primary?.first))
            assertEquals("com.egyptianbanks.instapay", primary?.first)
            assertEquals(0, launchIntentCalls)
            assertEquals(2, categoryQueryCalls)
            assertEquals(0, iconCalls)
        } finally {
            BankingAppRegistry.resetForTesting()
        }
    }

    @Test
    fun benchmark_wordShieldScopeResolver_allAppsCostAndUtilityIsolation() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("badword"),
            scopeMode = WordShieldScopeMode.ALL_APPS
        )
        val pkgs = listOf(
            "com.whatsapp",
            "org.hisngram.messenger",
            "com.android.chrome",
            "com.samsung.android.incallui",
            "com.sec.android.app.clockpackage",
            "com.sec.android.app.camera",
            "com.egyptianbanks.instapay",
            "com.drmohammed.antiporn"
        )
        val startNs = System.nanoTime()
        val iterations = 50_000
        var targeted = 0
        for (i in 0 until iterations) {
            if (WordShieldScopeResolver.isPackageTargeted(null, config, pkgs[i % pkgs.size])) {
                targeted++
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        println(String.format("PERF[WordShieldScopeResolver]: %d checks in %.2f ms (targeted=%d)", iterations, elapsedMs, targeted))
        // 3 targeted (whatsapp, hisngram, chrome) out of 8 packages per sweep
        assertEquals(3 * (iterations / pkgs.size), targeted)
        assertTrue("WordShieldScopeResolver regression: ${elapsedMs}ms exceeded 2000ms ceiling", elapsedMs < 2_000.0)
        assertFalse(WordShieldScopeResolver.isPackageTargeted(null, config, "com.egyptianbanks.instapay"))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(null, config, "com.samsung.android.incallui"))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(null, config, "com.sec.android.app.clockpackage"))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(null, config, "com.sec.android.app.camera"))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(null, config, "com.drmohammed.antiporn"))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(null, config, "com.whatsapp"))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(null, config, "org.hisngram.messenger"))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(null, config, "com.android.chrome"))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(null, config, "com.android.calculator2"))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(null, config, "com.samsung.android.app.contacts"))
    }

    @Test
    fun regression_transientWindowFilterSkipsWindowsIpcForNormalApps() {
        val ownPkg = "com.drmohammed.antiporn"
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = ownPkg
            override fun getSystemService(name: String): Any? = null
        }
        val filter = TransientWindowEventFilter(ctx)
        assertTrue(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "com.example.app.MainActivity",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "android.widget.FrameLayout",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = null,
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.android.systemui",
                ownPackage = ownPkg,
                className = "com.android.systemui.recents.RecentsActivity",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "com.example.app.MainActivity",
                isRecentsGuardActive = true
            )
        )

        var windowsCalls = 0
        val countingService = object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun getWindows(): List<AccessibilityWindowInfo> {
                windowsCalls++
                return emptyList()
            }
        }
        val dummyEvent = allocateDummyEvent()
        val guard = RecentsLockGuardModule.getInstance()
        val basePolicy = DevicePolicyBundle.defaultPolicy()
        val prevGuardEnabled = guard.isGuardActive()
        try {
            guard.onPolicyUpdated(basePolicy.copy(isRecentsLockGuardEnabled = false))

            assertFalse(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = countingService,
                    event = dummyEvent,
                    packageName = "com.example.app",
                    className = "com.example.app.MainActivity"
                )
            )
            assertEquals("Expected zero service.windows IPC calls for third-party Activity", 0, windowsCalls)

            filter.isNonApplicationOrSelfOverlayEvent(
                service = countingService,
                event = dummyEvent,
                packageName = "com.example.app",
                className = "android.widget.FrameLayout"
            )
            assertTrue("Expected service.windows inspection for FrameLayout class", windowsCalls >= 1)

            windowsCalls = 0
            filter.isNonApplicationOrSelfOverlayEvent(
                service = countingService,
                event = dummyEvent,
                packageName = "com.example.app",
                className = null
            )
            assertTrue("Expected service.windows inspection for null className", windowsCalls >= 1)

            windowsCalls = 0
            filter.isNonApplicationOrSelfOverlayEvent(
                service = countingService,
                event = dummyEvent,
                packageName = "com.example.app",
                className = "com.example.app.FloatingOverlayView"
            )
            assertTrue("Expected service.windows inspection for overlay className", windowsCalls >= 1)

            windowsCalls = 0
            guard.onPolicyUpdated(basePolicy.copy(isRecentsLockGuardEnabled = true))
            filter.isNonApplicationOrSelfOverlayEvent(
                service = countingService,
                event = dummyEvent,
                packageName = "com.example.app",
                className = "com.example.app.MainActivity"
            )
            assertTrue("Expected service.windows inspection when RecentsLockGuard is active", windowsCalls >= 1)
        } finally {
            guard.onPolicyUpdated(basePolicy.copy(isRecentsLockGuardEnabled = prevGuardEnabled))
        }
    }

    private fun writeTempBinaryFilter(
        pornDomains: List<String>,
        adDomains: List<String>
    ): File {
        val taggedEntries = ArrayList<Long>(pornDomains.size + adDomains.size)
        pornDomains.forEach { domain ->
            val normalized = domain.trim().lowercase().trimEnd('.').removePrefix("www.")
            val key = BinaryDomainFilter.fnv1a64(normalized) and -2L
            taggedEntries.add(key or 1L)
        }
        adDomains.forEach { domain ->
            val normalized = domain.trim().lowercase().trimEnd('.').removePrefix("www.")
            val key = BinaryDomainFilter.fnv1a64(normalized) and -2L
            taggedEntries.add(key)
        }
        taggedEntries.sortWith { a, b ->
            java.lang.Long.compareUnsigned(a and -2L, b and -2L)
        }
        val count = taggedEntries.size
        val bucketCounts = IntArray(256)
        for (entry in taggedEntries) {
            val bucket = (((entry and -2L) ushr 56) and 0xFFL).toInt()
            bucketCounts[bucket]++
        }
        val bucketOffsets = IntArray(257)
        for (i in 0 until 256) {
            bucketOffsets[i + 1] = bucketOffsets[i] + bucketCounts[i]
        }
        val headerSize = 1040
        val buf = ByteBuffer.allocate(headerSize + count * 8).order(ByteOrder.BIG_ENDIAN)
        buf.put('H'.code.toByte())
        buf.put('I'.code.toByte())
        buf.put('S'.code.toByte())
        buf.put('N'.code.toByte())
        buf.putInt(1)
        buf.putInt(count)
        for (offset in bucketOffsets) {
            buf.putInt(offset)
        }
        for (entry in taggedEntries) {
            buf.putLong(entry)
        }
        val tempFile = File.createTempFile("hisn_perf_filter_", ".bin")
        tempFile.deleteOnExit()
        tempFile.writeBytes(buf.array())
        return tempFile
    }

    private fun allocateDummyEvent(): AccessibilityEvent {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(AccessibilityEvent::class.java) as AccessibilityEvent
    }

    private fun createCountingPackageManager(
        installedPackages: Set<String>,
        onLaunchIntent: () -> Unit,
        onQueryIntent: () -> Unit,
        onIcon: () -> Unit
    ): PackageManager {
        val drawable = android.graphics.drawable.ColorDrawable(0)
        return object : PackageManager() {
            override fun getLaunchIntentForPackage(packageName: String): Intent? {
                onLaunchIntent()
                return if (packageName in installedPackages) Intent() else null
            }

            override fun queryIntentActivities(intent: Intent, flags: Int): MutableList<ResolveInfo> {
                onQueryIntent()
                return mutableListOf()
            }

            override fun getApplicationInfo(packageName: String, flags: Int): ApplicationInfo {
                if (packageName !in installedPackages) throw NameNotFoundException(packageName)
                return ApplicationInfo().apply { this.packageName = packageName }
            }

            override fun getApplicationLabel(info: ApplicationInfo): CharSequence = info.packageName
            override fun getApplicationIcon(info: ApplicationInfo) = drawable.also { onIcon() }
            override fun getPackageInfo(packageName: String, flags: Int) = throw NameNotFoundException()
            override fun getPackageInfo(versionedPackage: android.content.pm.VersionedPackage, flags: Int) = throw NameNotFoundException()
            override fun getPackageGids(packageName: String) = throw NameNotFoundException()
            override fun getPackageGids(packageName: String, flags: Int) = throw NameNotFoundException()
            override fun getPackageUid(packageName: String, flags: Int) = throw NameNotFoundException()
            override fun currentToCanonicalPackageNames(packageNames: Array<out String>) = emptyArray<String>()
            override fun canonicalToCurrentPackageNames(packageNames: Array<out String>) = emptyArray<String>()
            override fun getLeanbackLaunchIntentForPackage(packageName: String): Intent? = null
            override fun getPermissionInfo(permName: String, flags: Int) = throw NameNotFoundException()
            override fun queryPermissionsByGroup(permissionGroup: String?, flags: Int) = emptyList<android.content.pm.PermissionInfo>()
            override fun getPermissionGroupInfo(groupName: String, flags: Int) = throw NameNotFoundException()
            override fun getAllPermissionGroups(flags: Int) = emptyList<android.content.pm.PermissionGroupInfo>()
            override fun getActivityInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getReceiverInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getServiceInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getProviderInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getInstalledPackages(flags: Int) = emptyList<android.content.pm.PackageInfo>()
            override fun getPackagesHoldingPermissions(permissions: Array<out String>, flags: Int) = emptyList<android.content.pm.PackageInfo>()
            override fun checkPermission(permName: String, packageName: String) = PERMISSION_DENIED
            override fun isPermissionRevokedByPolicy(permName: String, packageName: String) = false
            override fun addPermission(info: android.content.pm.PermissionInfo) = false
            override fun addPermissionAsync(info: android.content.pm.PermissionInfo) = false
            override fun removePermission(permName: String) {}
            override fun checkSignatures(packageName1: String, packageName2: String) = SIGNATURE_NO_MATCH
            override fun checkSignatures(uid1: Int, uid2: Int) = SIGNATURE_NO_MATCH
            override fun getPackagesForUid(uid: Int): Array<String>? = null
            override fun getNameForUid(uid: Int): String? = null
            override fun getInstalledApplications(flags: Int) = emptyList<ApplicationInfo>()
            override fun isInstantApp() = false
            override fun isInstantApp(packageName: String) = false
            override fun getInstantAppCookieMaxBytes() = 0
            override fun getInstantAppCookie() = byteArrayOf()
            override fun clearInstantAppCookie() {}
            override fun updateInstantAppCookie(cookie: ByteArray?) {}
            override fun getSystemSharedLibraryNames(): Array<String>? = null
            override fun getSharedLibraries(flags: Int) = emptyList<android.content.pm.SharedLibraryInfo>()
            override fun getChangedPackages(sequenceNumber: Int): android.content.pm.ChangedPackages? = null
            override fun getSystemAvailableFeatures() = emptyArray<android.content.pm.FeatureInfo>()
            override fun hasSystemFeature(featureName: String) = false
            override fun hasSystemFeature(featureName: String, version: Int) = false
            override fun resolveActivity(intent: Intent, flags: Int): ResolveInfo? = null
            override fun queryIntentActivityOptions(caller: android.content.ComponentName?, specifics: Array<out Intent>?, intent: Intent, flags: Int) = emptyList<ResolveInfo>()
            override fun queryBroadcastReceivers(intent: Intent, flags: Int) = emptyList<ResolveInfo>()
            override fun resolveService(intent: Intent, flags: Int): ResolveInfo? = null
            override fun queryIntentServices(intent: Intent, flags: Int) = emptyList<ResolveInfo>()
            override fun queryIntentContentProviders(intent: Intent, flags: Int) = emptyList<ResolveInfo>()
            override fun resolveContentProvider(authority: String, flags: Int): android.content.pm.ProviderInfo? = null
            override fun queryContentProviders(processName: String?, uid: Int, flags: Int) = emptyList<android.content.pm.ProviderInfo>()
            override fun getInstrumentationInfo(className: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun queryInstrumentation(targetPackage: String, flags: Int) = emptyList<android.content.pm.InstrumentationInfo>()
            override fun getDrawable(packageName: String, resid: Int, appInfo: ApplicationInfo?) = null
            override fun getActivityIcon(activityName: android.content.ComponentName) = throw NameNotFoundException()
            override fun getActivityIcon(intent: Intent) = throw NameNotFoundException()
            override fun getActivityBanner(activityName: android.content.ComponentName) = null
            override fun getActivityBanner(intent: Intent) = null
            override fun getDefaultActivityIcon() = drawable
            override fun getApplicationIcon(packageName: String) = throw NameNotFoundException()
            override fun getApplicationBanner(info: ApplicationInfo) = null
            override fun getApplicationBanner(packageName: String) = null
            override fun getActivityLogo(activityName: android.content.ComponentName) = null
            override fun getActivityLogo(intent: Intent) = null
            override fun getApplicationLogo(info: ApplicationInfo) = null
            override fun getApplicationLogo(packageName: String) = null
            override fun getUserBadgedIcon(drawable: android.graphics.drawable.Drawable, user: android.os.UserHandle) = drawable
            override fun getUserBadgedDrawableForDensity(drawable: android.graphics.drawable.Drawable, user: android.os.UserHandle, badgeLocation: android.graphics.Rect?, badgeDensity: Int) = drawable
            override fun getUserBadgedLabel(label: CharSequence, user: android.os.UserHandle) = label
            override fun getText(packageName: String, resid: Int, appInfo: ApplicationInfo?) = null
            override fun getXml(packageName: String, resid: Int, appInfo: ApplicationInfo?) = null
            override fun getResourcesForActivity(activityName: android.content.ComponentName) = throw NameNotFoundException()
            override fun getResourcesForApplication(app: ApplicationInfo) = throw NameNotFoundException()
            override fun getResourcesForApplication(packageName: String) = throw NameNotFoundException()
            override fun verifyPendingInstall(id: Int, verificationCode: Int) {}
            override fun extendVerificationTimeout(id: Int, verificationCodeAtTimeout: Int, millisecondsToDelay: Long) {}
            override fun setInstallerPackageName(targetPackage: String, installerPackageName: String?) {}
            override fun getInstallerPackageName(packageName: String): String? = null
            override fun addPackageToPreferred(packageName: String) {}
            override fun removePackageFromPreferred(packageName: String) {}
            override fun getPreferredPackages(flags: Int) = emptyList<android.content.pm.PackageInfo>()
            override fun addPreferredActivity(filter: IntentFilter, match: Int, set: Array<out android.content.ComponentName>?, activity: android.content.ComponentName) {}
            override fun clearPackagePreferredActivities(packageName: String) {}
            override fun getPreferredActivities(outFilters: MutableList<IntentFilter>, outActivities: MutableList<android.content.ComponentName>, packageName: String?) = 0
            override fun setComponentEnabledSetting(componentName: android.content.ComponentName, newState: Int, flags: Int) {}
            override fun getComponentEnabledSetting(componentName: android.content.ComponentName) = COMPONENT_ENABLED_STATE_DEFAULT
            override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) {}
            override fun getApplicationEnabledSetting(packageName: String) = COMPONENT_ENABLED_STATE_DEFAULT
            override fun isSafeMode() = false
            override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) {}
            override fun getPackageInstaller() = throw UnsupportedOperationException()
            override fun canRequestPackageInstalls() = false
        }
    }
}
