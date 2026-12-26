package com.drmohammed.antiporn.plus.data

import android.content.SharedPreferences

/**
 * Minimal key-value storage abstraction allowing [PlusEntitlementStore] to be unit tested on JVM.
 */
interface PlusKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getLong(key: String, defaultValue: Long): Long
    fun putLong(key: String, value: Long)

    fun commitBatch(entries: Map<String, Any?>): Boolean {
        for ((k, v) in entries) {
            when (v) {
                null -> putString(k, null)
                is String -> putString(k, v)
                is Boolean -> putBoolean(k, v)
                is Long -> putLong(k, v)
                else -> throw IllegalArgumentException("Unsupported PlusKeyValueStore value type for $k")
            }
        }
        return true
    }
}

class SharedPreferencesPlusKeyValueStore(
    private val prefs: SharedPreferences
) : PlusKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.commit()
    }
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).commit()
    }
    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)
    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).commit()
    }
    override fun commitBatch(entries: Map<String, Any?>): Boolean {
        val editor = prefs.edit()
        for ((k, v) in entries) {
            when (v) {
                null -> editor.remove(k)
                is String -> editor.putString(k, v)
                is Boolean -> editor.putBoolean(k, v)
                is Long -> editor.putLong(k, v)
                else -> throw IllegalArgumentException("Unsupported PlusKeyValueStore value type for $k")
            }
        }
        return editor.commit()
    }
}
