package com.drmohammed.antiporn.accessibility.control

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OnDemandA11yControllerTest {

    private companion object {
        const val LAUNCHER = "com.android.launcher3"
        const val BANKING = "com.egyptianbanks.instapay"
        const val WAQFA_TARGET = "com.youtube.app"
        const val HISN = "com.drmohammed.antiporn"
    }

    private class FakePrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<*>)?.mapNotNull { it as? String }?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = also { key?.let { k -> values[k] = value } }
            override fun putStringSet(key: String?, value: MutableSet<String>?) = also { key?.let { k -> values[k] = value } }
            override fun putInt(key: String?, value: Int) = also { key?.let { k -> values[k] = value } }
            override fun putLong(key: String?, value: Long) = also { key?.let { k -> values[k] = value } }
            override fun putFloat(key: String?, value: Float) = also { key?.let { k -> values[k] = value } }
            override fun putBoolean(key: String?, value: Boolean) = also { key?.let { k -> values[k] = value } }
            override fun remove(key: String?) = also { key?.let { k -> values.remove(k) } }
            override fun clear() = also { values.clear() }
            override fun commit(): Boolean = true
            override fun apply() {}
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class FakeScheduler : OnDemandA11yController.StandbyScheduler {
        var pending: Runnable? = null
        override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean {
            pending = runnable
            return true
        }
        override fun removeCallbacks(runnable: Runnable) {
            if (pending === runnable) pending = null
        }
        fun runPending() {
            val r = pending ?: return
            pending = null
            r.run()
        }
    }

    private val prefs = FakePrefs()
    private val scheduler = FakeScheduler()
    private var boot = 7
    private var policy = DevicePolicyBundle.defaultPolicy()
    private val context: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = HISN
    }

    @Before
    fun setUp() {
        OnDemandA11yController.resetForTesting()
        boot = 7
        policy = DevicePolicyBundle.defaultPolicy()
        OnDemandA11yController.deps = OnDemandDeps(
            canWriteSecure = { true },
            hasUsageStats = { true },
            accessibilityRequired = { true },
            launcherCheck = { _, pkg -> pkg == LAUNCHER },
            bankingCheck = { pkg -> pkg == BANKING },
            policyProvider = { policy },
            prefsProvider = { prefs },
            bootCount = { boot },
            scheduler = scheduler,
            foregroundProvider = { LAUNCHER },
            disable = { true },
            enable = { true },
            wakeWatcher = { },
            recorder = { _, _, _, _ -> }
        )
    }

    @After
    fun tearDown() {
        OnDemandA11yController.resetForTesting()
    }

    private fun requires(pkg: String?): Boolean =
        OnDemandA11yController.requiresAccessibilityForPackage(context, policy, pkg)

    private fun enterStandby() {
        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        scheduler.runPending()
    }

    @Test
    fun requiresAccessibilityForPackage_exemptsLauncherBankingHisnAndSystemPackages() {
        assertFalse(requires(null))
        assertFalse(requires(""))
        assertFalse(requires(LAUNCHER))
        assertFalse(requires(BANKING))
        assertFalse(requires(HISN))
        assertFalse(requires("com.android.systemui"))
        assertFalse(requires("android"))
        assertFalse(requires("com.android.chrome"))
    }

    @Test
    fun requiresAccessibilityForPackage_trueForWaqfaAndPageShieldTargets() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        assertTrue(requires(WAQFA_TARGET))
        assertFalse(requires("com.android.chrome"))

        policy = policy.copy(
            waqfaConfig = WaqfaConfig(),
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    WAQFA_TARGET to AppPageShieldPolicy(
                        packageName = WAQFA_TARGET,
                        enabledPageIds = setOf("shorts")
                    )
                )
            )
        )
        assertTrue(requires(WAQFA_TARGET))
        assertFalse(requires("com.android.chrome"))
    }

    @Test
    fun requiresAccessibilityForPackage_wordShieldActive_onlyExemptsHomeBankAndSystem() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("word"))
        )
        assertFalse(requires(LAUNCHER))
        assertFalse(requires(BANKING))
        assertFalse(requires(HISN))
        assertFalse(requires("com.android.systemui"))
        assertTrue(requires("com.android.chrome"))
        assertTrue(requires(WAQFA_TARGET))
    }

    @Test
    fun isStandbyDormant_clearedAutomaticallyWhenBootCountChanges() {
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        boot = 8
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun onForegroundObservedByUsageStats_wakesOnlyForTargetPackage() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        var enableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(enable = {
            enableCalls++
            true
        })

        OnDemandA11yController.onForegroundObservedByUsageStats(context, BANKING)
        assertEquals(0, enableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.onForegroundObservedByUsageStats(context, WAQFA_TARGET)
        assertEquals(1, enableCalls)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun onForegroundObservedByUsageStats_keepsStandbyWhenEnableFails() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(enable = { false })
        OnDemandA11yController.onForegroundObservedByUsageStats(context, WAQFA_TARGET)

        // A failed enable must keep the latch so a later usage event retries.
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun isStandbyDormant_clearedWhenUsageAccessIsRevoked() {
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(hasUsageStats = { false })
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun standby_notEnteredWhileWordShieldIsActive() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("word"))
        )
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(disable = {
            disableCalls++
            true
        })

        enterStandby()

        // A real-time shield needs a bound service; unbinding would create a blind window.
        assertEquals(0, disableCalls)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }
}
