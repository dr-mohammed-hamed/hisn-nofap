package com.drmohammed.antiporn.shields

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.enterprise.feedback.KeyedAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KspFeedbackStoreTest {

    @Test
    fun classifyFeedback_detects13008AndNetworkGeneralError() {
        val (cat1, code1) = KspFeedbackStore.classifyFeedback(
            isError = true,
            key = "kpePartnerLicenseKey",
            message = "[13008] KPE Partner License key validation failed: ERROR_NETWORK_GENERAL",
            data = null
        )
        assertEquals(KspFeedbackCategory.LICENSE_NETWORK_ERROR, cat1)
        assertEquals("13008", code1)

        val (cat2, code2) = KspFeedbackStore.classifyFeedback(
            isError = true,
            key = "license",
            message = "License error: ERROR_NETWORK_GENERAL",
            data = "13008"
        )
        assertEquals(KspFeedbackCategory.LICENSE_NETWORK_ERROR, cat2)
        assertEquals("13008", code2)
    }

    @Test
    fun classifyFeedback_detects12001SchemaError() {
        val (cat, code) = KspFeedbackStore.classifyFeedback(
            isError = true,
            key = "doAppMgmt",
            message = "[12001] Mandatory field missing",
            data = null
        )
        assertEquals(KspFeedbackCategory.SCHEMA_ERROR, cat)
        assertEquals("12001", code)
    }

    @Test
    fun classifyFeedback_mapsInfoToSuccess() {
        val (cat, code) = KspFeedbackStore.classifyFeedback(
            isError = false,
            key = "doAppMgmtShowGalaxyStoreApp",
            message = "Successfully completed",
            data = null
        )
        assertEquals(KspFeedbackCategory.SUCCESS, cat)
        assertEquals("", code)
    }

    @Test
    fun extractErrorCode_parsesPlainDataAndBracketedMessage() {
        assertEquals("13008", KspFeedbackStore.extractErrorCode("13008", null))
        assertEquals("12001", KspFeedbackStore.extractErrorCode(null, "[12001] Schema error"))
        assertEquals("13005", KspFeedbackStore.extractErrorCode("code=13005", "Failed"))
        assertEquals("", KspFeedbackStore.extractErrorCode(null, "Unknown failure"))
    }

    @Test
    fun isSuccessForGalaxyStore_matchesGalaxyStoreKeyOrMessageAndRejectsErrors() {
        assertTrue(
            KspFeedbackStore.isSuccessForGalaxyStore(
                KeyedAppState.SEVERITY_INFO,
                "doAppMgmtShowGalaxyStoreApp",
                "Applied"
            )
        )
        assertTrue(
            KspFeedbackStore.isSuccessForGalaxyStore(
                KeyedAppState.SEVERITY_INFO,
                "policyResult",
                "Show Galaxy Store app: Successfully completed"
            )
        )
        assertFalse(
            KspFeedbackStore.isSuccessForGalaxyStore(
                KeyedAppState.SEVERITY_ERROR,
                "doAppMgmtShowGalaxyStoreApp",
                "Failed"
            )
        )
    }

    @Test
    fun recordState_readLatest_andClear_persistsSanitizedStateAndResets() {
        val prefs = InMemoryPrefs()
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }

        val longMsg = "Line1\nLine2\rLine3 " + "x".repeat(300)
        KspFeedbackStore.recordState(
            context = ctx,
            severity = KeyedAppState.SEVERITY_ERROR,
            key = "kpePartnerLicenseKey",
            message = longMsg,
            data = "13008",
            nowMs = 123_456L
        )

        val snap = KspFeedbackStore.readLatest(ctx)
        assertEquals(KspFeedbackCategory.LICENSE_NETWORK_ERROR, snap.category)
        assertEquals("13008", snap.errorCode)
        assertEquals("kpePartnerLicenseKey", snap.key)
        assertEquals(240, snap.message.length)
        assertFalse(snap.message.contains("\n"))
        assertFalse(snap.message.contains("\r"))
        assertEquals(123_456L, snap.updatedAtMs)

        KspFeedbackStore.clear(ctx)
        val cleared = KspFeedbackStore.readLatest(ctx)
        assertEquals(KspFeedbackCategory.NONE, cleared.category)
        assertEquals("", cleared.errorCode)
        assertEquals("", cleared.message)
        assertEquals(0L, cleared.updatedAtMs)
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }
}
