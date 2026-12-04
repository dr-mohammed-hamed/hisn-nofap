package com.drmohammed.antiporn.waqfa

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import com.drmohammed.antiporn.waqfa.engine.WatcherScheduler
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WaqfaBankingCloakLinkTest {

    private lateinit var dummyContext: DummyWatcherContext
    private lateinit var testScheduler: TestWatcherScheduler
    private lateinit var testBus: ForegroundAppEventBus
    private var testConfig = WaqfaConfig(isEnabled = false, targetPackages = emptySet())

    private class TestWatcherScheduler : WatcherScheduler {
        val postedRunnables = mutableListOf<Runnable>()
        val delayedRunnables = mutableListOf<Pair<Runnable, Long>>()
        var removedCount = 0

        override fun post(runnable: Runnable) {
            postedRunnables.add(runnable)
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayedRunnables.add(runnable to delayMs)
        }

        override fun removeCallbacks(runnable: Runnable) {
            postedRunnables.removeAll { it == runnable }
            delayedRunnables.removeAll { it.first == runnable }
            removedCount++
        }
    }

    private class DummyWatcherContext : ContextWrapper(null) {
        private val prefs = object : android.content.SharedPreferences {
            private val map = linkedMapOf<String, Any?>()
            override fun getAll(): MutableMap<String, *> = map.toMutableMap()
            override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removals = mutableSetOf<String>()
                private var clearAll = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
                override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
                override fun clear() = apply { clearAll = true }
                override fun commit(): Boolean { apply(); return true }
                override fun apply() {
                    if (clearAll) map.clear()
                    removals.forEach { map.remove(it) }
                    pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                }
            }
        }
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = prefs
        override fun getSystemService(name: String): Any? = null
    }

    @Before
    fun setUp() {
        dummyContext = DummyWatcherContext()
        testScheduler = TestWatcherScheduler()
        testBus = ForegroundAppEventBus(dummyContext)
        ForegroundAppEventBus.setInstance(testBus)

        testConfig = WaqfaConfig(isEnabled = false, targetPackages = emptySet())
        AccessibilitySelfActivator.enableSilently(dummyContext, forceUncloak = true)
    }

    @After
    fun tearDown() {
        AccessibilitySelfActivator.enableSilently(dummyContext, forceUncloak = true)
        ForegroundAppEventBus.setInstance(null)
        WaqfaForegroundWatcher.setInstance(null)
    }

    private fun createWatcher(config: WaqfaConfig = testConfig): WaqfaForegroundWatcher {
        return WaqfaForegroundWatcher(
            context = dummyContext,
            checkIntervalMs = 400L,
            injectedUsageStatsManager = null,
            injectedEventBus = testBus,
            injectedScheduler = testScheduler,
            sessionManagerProvider = null,
            configProvider = { config }
        )
    }

    @Test
    fun `test foreground change when cloaked restores protection if app switched to browser`() {
        val watcher = createWatcher()

        // 1. تفعيل وضع التخفي البنكي
        AccessibilitySelfActivator.disableAndCloakSilently(dummyContext, isTemporaryCloak = true)
        assertTrue(BankingCloakManager.isCloaked)

        // 2. رصد مغادرة تطبيق البنك والتوجه إلى متصفح Chrome
        watcher.onForegroundPackageDetected("com.android.chrome")

        // 3. التحقق من استعادة الحماية تلقائياً وإلغاء وضع التخفي
        assertEquals("com.android.chrome", watcher.lastForegroundPackage)
        assertFalse("Cloak must be revoked immediately when switching away from bank", BankingCloakManager.isCloaked)
        assertEquals("com.android.chrome", testBus.activePackage.value)
    }

    @Test
    fun `test foreground change when cloaked stays cloaked if user is within banking app`() {
        val watcher = createWatcher()

        // 1. تفعيل وضع التخفي البنكي لتطبيق إنستاباي
        AccessibilitySelfActivator.disableAndCloakSilently(dummyContext, isTemporaryCloak = true)
        assertTrue(BankingCloakManager.isCloaked)

        // 2. استمرار التنقل داخل واجهات تطبيق البنك
        watcher.onForegroundPackageDetected(BankingCloakManager.INSTAPAY_PACKAGE)

        // 3. التأكد من بقاء التخفي نشطاً دون انقطاع
        assertTrue("Cloak must remain active while in target banking app", BankingCloakManager.isCloaked)
    }

    @Test
    fun `test foreground change when cloaked ignores transient system ui packages`() {
        val watcher = createWatcher()

        AccessibilitySelfActivator.disableAndCloakSilently(dummyContext, isTemporaryCloak = true)
        assertTrue(BankingCloakManager.isCloaked)

        // ظهور واجهة نظامية أو لوحة مفاتيح لا يلغي التخفي
        watcher.onForegroundPackageDetected("com.android.systemui")
        assertTrue("SystemUI overlay must not cancel banking cloak", BankingCloakManager.isCloaked)

        watcher.onForegroundPackageDetected("com.google.android.inputmethod.latin")
        assertTrue("Keyboard input method must not cancel banking cloak", BankingCloakManager.isCloaked)
    }

    @Test
    fun `test screen turned off while cloaked keeps cloak active until user navigates away`() {
        val watcher = createWatcher()
        watcher.isRunning = true
        watcher.isScreenOn = true

        AccessibilitySelfActivator.disableAndCloakSilently(dummyContext, isTemporaryCloak = true)
        assertTrue(BankingCloakManager.isCloaked)

        // إغلاق الشاشة
        watcher.onScreenStateChanged(false)

        assertFalse(watcher.isScreenOn)
        assertTrue("Screen off must keep cloak active until user navigates away", BankingCloakManager.isCloaked)
    }

    @Test
    fun `test checkRunnable when cloaked and waqfa disabled does not pause loop`() {
        // Waqfa معطل تماماً
        val disabledConfig = WaqfaConfig(isEnabled = false, targetPackages = emptySet())
        val watcher = createWatcher(disabledConfig)
        watcher.isRunning = true
        watcher.isScreenOn = true
        testBus.setAccessibilityActive(false)

        // تفعيل التخفي البنكي
        AccessibilitySelfActivator.disableAndCloakSilently(dummyContext, isTemporaryCloak = true)
        assertTrue(BankingCloakManager.isCloaked)

        // تشغيل دورة الفحص
        watcher.checkRunnable.run()

        // التأكد من استمرار جدولة الفحص التالي لأن وضع التخفي نشط
        assertEquals("Loop must schedule next check even if Waqfa is disabled", 1, testScheduler.delayedRunnables.size)
        assertEquals(400L, testScheduler.delayedRunnables[0].second)
    }

    @Test
    fun `test checkRunnable when not cloaked and waqfa disabled pauses loop`() {
        // Waqfa معطل والتخفي غير مفعل
        val disabledConfig = WaqfaConfig(isEnabled = false, targetPackages = emptySet())
        val watcher = createWatcher(disabledConfig)
        watcher.isRunning = true
        watcher.isScreenOn = true
        testBus.setAccessibilityActive(false)

        assertFalse(BankingCloakManager.isCloaked)

        // تشغيل دورة الفحص
        watcher.checkRunnable.run()

        // التأكد من توقف الفحص الدوري
        assertEquals("Loop must pause when Waqfa is disabled and not cloaked", 0, testScheduler.delayedRunnables.size)
    }

    @Test
    fun `test notifyConfigChanged schedules loop if cloaked even if config is disabled`() {
        val disabledConfig = WaqfaConfig(isEnabled = false, targetPackages = emptySet())
        val watcher = createWatcher(disabledConfig)
        watcher.isRunning = true
        watcher.isScreenOn = true
        testBus.setAccessibilityActive(false)

        AccessibilitySelfActivator.disableAndCloakSilently(dummyContext, isTemporaryCloak = true)
        assertTrue(BankingCloakManager.isCloaked)

        watcher.notifyConfigChanged()

        assertEquals(1, testScheduler.postedRunnables.size)
    }

    @Test
    fun `test stop and restart clears callbacks and manages lifecycle safely`() {
        val watcher = createWatcher()
        watcher.start()
        assertTrue(watcher.isRunning)

        watcher.stop()
        assertFalse(watcher.isRunning)
        assertTrue(testScheduler.removedCount > 0)

        // Starting again should succeed without issue
        watcher.start()
        assertTrue(watcher.isRunning)
        watcher.stop()
        assertFalse(watcher.isRunning)
    }

    @Test
    fun `test checkRunnable and notifyConfigChanged stay active for telecom session when a11y cloak is off`() {
        val disabledConfig = WaqfaConfig(isEnabled = false, targetPackages = emptySet())
        val watcher = createWatcher(disabledConfig)
        watcher.isRunning = true
        watcher.isScreenOn = true
        testBus.setAccessibilityActive(false)

        com.drmohammed.antiporn.banking.TelecomZeroRatingSessionManager.resetForTesting(dummyContext)
        com.drmohammed.antiporn.banking.TelecomZeroRatingSessionManager.deps =
            com.drmohammed.antiporn.banking.TelecomZeroRatingSessionManager.PlatformDeps(
                sdkInt = { android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
                isMainThread = { false },
                isTeardownInProgress = { false },
                isBlackoutActive = { false },
                isDeviceOwner = { true },
                canWriteSecureSettings = { true },
                evaluateRequiredMode = { com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE },
                getAlwaysOnVpnPackage = { dummyContext.packageName },
                isAlwaysOnLockdown = { false },
                isVpnConsentGranted = { true },
                syncVpnPolicy = {},
                waitForVpnReady = { _, _ -> true },
                getEffectiveDnsHost = { "family.cloudflare-dns.com" },
                setPrivateDnsOff = { true }
            )

        try {
            assertTrue(
                com.drmohammed.antiporn.banking.TelecomZeroRatingSessionManager.beginSessionBlocking(
                    dummyContext,
                    "com.emeint.android.myservices"
                )
            )
            assertFalse(BankingCloakManager.isCloaked(dummyContext))

            watcher.notifyConfigChanged()
            assertEquals(1, testScheduler.postedRunnables.size)

            watcher.checkRunnable.run()
            assertEquals(1, testScheduler.delayedRunnables.size)
        } finally {
            com.drmohammed.antiporn.banking.TelecomZeroRatingSessionManager.resetForTesting(dummyContext)
        }
    }
}
