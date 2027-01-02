package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeBankingLauncherActivityTest {

    private class FakeIntent(
        private val actionName: String?,
        private val extras: Map<String, String?> = emptyMap()
    ) : Intent() {
        override fun getAction(): String? = actionName
        override fun getStringExtra(name: String?): String? = extras[name]
    }

    private fun createTokenContext(storedToken: String?): Context {
        val prefs = object : SharedPreferences {
            private val values = mutableMapOf<String, Any?>().apply {
                if (storedToken != null) put("banking_launch_token", storedToken)
            }
            override fun getAll(): MutableMap<String, *> = HashMap(values)
            override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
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
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    }

    @Test
    fun isAuthorizedIntent_validatesRestoreActionTokenStrictly() {
        val ctx = createTokenContext("valid-token-123")
        val valid = FakeIntent(
            actionName = BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING,
            extras = mapOf(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN to "valid-token-123")
        )
        val wrongToken = FakeIntent(
            actionName = BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING,
            extras = mapOf(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN to "bad-token")
        )
        val missingToken = FakeIntent(
            actionName = BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING
        )

        assertTrue(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, valid))
        assertFalse(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, wrongToken))
        assertFalse(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, missingToken))
    }

    @Test
    fun isAuthorizedIntent_validatesViewAndMainWithTokenAndWhitelist() {
        val ctx = createTokenContext("valid-token-123")
        val validView = FakeIntent(
            actionName = Intent.ACTION_VIEW,
            extras = mapOf(
                BankingShortcutHelper.EXTRA_LAUNCH_TOKEN to "valid-token-123",
                SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME to BankingCloakManager.INSTAPAY_PACKAGE
            )
        )
        val validMain = FakeIntent(
            actionName = Intent.ACTION_MAIN,
            extras = mapOf(
                BankingShortcutHelper.EXTRA_LAUNCH_TOKEN to "valid-token-123",
                SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME to BankingCloakManager.INSTAPAY_PACKAGE
            )
        )
        val nonBankPkg = FakeIntent(
            actionName = Intent.ACTION_VIEW,
            extras = mapOf(
                BankingShortcutHelper.EXTRA_LAUNCH_TOKEN to "valid-token-123",
                SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME to "com.android.chrome"
            )
        )
        val badToken = FakeIntent(
            actionName = Intent.ACTION_VIEW,
            extras = mapOf(
                BankingShortcutHelper.EXTRA_LAUNCH_TOKEN to "wrong",
                SafeBankingLauncherActivity.EXTRA_PACKAGE_NAME to BankingCloakManager.INSTAPAY_PACKAGE
            )
        )

        assertTrue(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, validView))
        assertTrue(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, validMain))
        assertFalse(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, nonBankPkg))
        assertFalse(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, badToken))
        assertFalse(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, FakeIntent("com.example.UNKNOWN")))
        assertFalse(SafeBankingLauncherActivity.isAuthorizedIntent(ctx, null))
    }

    @Test
    fun unauthorizedNewIntent_neverFinishesWhileRestoreIsInFlight_andDebounceOnlyAppliesAfterAuth() {
        assertFalse(SafeBankingLauncherActivity.shouldFinishOnUnauthorizedNewIntent(isRestoreInFlight = true))
        assertTrue(SafeBankingLauncherActivity.shouldFinishOnUnauthorizedNewIntent(isRestoreInFlight = false))

        assertTrue(SafeBankingLauncherActivity.shouldDebounceAuthorizedLaunch(nowMs = 1_500L, lastLaunchMs = 1_000L))
        assertFalse(SafeBankingLauncherActivity.shouldDebounceAuthorizedLaunch(nowMs = 2_000L, lastLaunchMs = 1_000L))
    }
}
