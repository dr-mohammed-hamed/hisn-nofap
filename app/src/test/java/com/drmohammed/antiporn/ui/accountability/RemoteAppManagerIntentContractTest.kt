package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAppManagerIntentContractTest {

    @Test
    fun resolveIsLocalMode_extraIsRemoteTrue_returnsFalse() {
        val intent = FakeContractIntent().apply {
            putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, true)
        }
        assertFalse(RemoteAppManagerActivity.resolveIsLocalMode(intent, defaultLocal = true))
    }

    @Test
    fun resolveIsLocalMode_extraIsRemoteFalse_returnsTrue() {
        val intent = FakeContractIntent().apply {
            putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
        }
        assertTrue(RemoteAppManagerActivity.resolveIsLocalMode(intent, defaultLocal = false))
    }

    @Test
    fun resolveIsLocalMode_legacyExtraIsLocalTrue_returnsTrueWhenRemoteAbsent() {
        val intent = FakeContractIntent().apply {
            @Suppress("DEPRECATION")
            putExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, true)
        }
        assertTrue(RemoteAppManagerActivity.resolveIsLocalMode(intent, defaultLocal = false))
    }

    @Test
    fun resolveIsLocalMode_legacyExtraIsLocalFalse_returnsFalseWhenRemoteAbsent() {
        val intent = FakeContractIntent().apply {
            @Suppress("DEPRECATION")
            putExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, false)
        }
        assertFalse(RemoteAppManagerActivity.resolveIsLocalMode(intent, defaultLocal = true))
    }

    @Test
    fun resolveIsLocalMode_extraIsRemoteTakesPrecedenceOverLegacyExtraIsLocal() {
        val remoteWins = FakeContractIntent().apply {
            putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, true)
            @Suppress("DEPRECATION")
            putExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, true)
        }
        assertFalse(RemoteAppManagerActivity.resolveIsLocalMode(remoteWins, defaultLocal = true))

        val localWins = FakeContractIntent().apply {
            putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
            @Suppress("DEPRECATION")
            putExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, false)
        }
        assertTrue(RemoteAppManagerActivity.resolveIsLocalMode(localWins, defaultLocal = false))
    }

    @Test
    fun resolveIsLocalMode_returnsDefaultWhenIntentNullOrExtrasMissing() {
        assertFalse(RemoteAppManagerActivity.resolveIsLocalMode(null, defaultLocal = false))
        assertTrue(RemoteAppManagerActivity.resolveIsLocalMode(null, defaultLocal = true))

        val empty = FakeContractIntent()
        assertFalse(RemoteAppManagerActivity.resolveIsLocalMode(empty, defaultLocal = false))
        assertTrue(RemoteAppManagerActivity.resolveIsLocalMode(empty, defaultLocal = true))
        // Default overload must fail closed (remote mode)
        assertFalse(RemoteAppManagerIntentContract.resolveIsLocalMode(empty))
    }

    private class FakeContractIntent : Intent() {
        private val booleans = mutableMapOf<String, Boolean>()

        override fun putExtra(name: String, value: Boolean): Intent {
            booleans[name] = value
            return this
        }

        override fun hasExtra(name: String): Boolean = booleans.containsKey(name)

        override fun getBooleanExtra(name: String, defaultValue: Boolean): Boolean =
            booleans[name] ?: defaultValue
    }
}
