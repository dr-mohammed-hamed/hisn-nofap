package com.drmohammed.antiporn.plus

import com.drmohammed.antiporn.plus.data.PlusConfigRepository
import com.drmohammed.antiporn.plus.data.PlusKeyValueStore
import com.drmohammed.antiporn.plus.model.PlusConfigSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class PlusConfigRepositoryTest {

    private class FakeKeyValueStore : PlusKeyValueStore {
        private val strings = mutableMapOf<String, String>()
        private val booleans = mutableMapOf<String, Boolean>()
        private val longs = mutableMapOf<String, Long>()
        override fun getString(key: String): String? = strings[key]
        override fun putString(key: String, value: String?) {
            if (value == null) strings.remove(key) else strings[key] = value
        }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = booleans[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { booleans[key] = value }
        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue
        override fun putLong(key: String, value: Long) { longs[key] = value }
    }

    private fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun signBytesB64(keyPair: KeyPair, bytes: ByteArray): String {
        val sig = Signature.getInstance("Ed25519").apply {
            initSign(keyPair.private)
            update(bytes)
        }.sign()
        return Base64.getEncoder().encodeToString(sig)
    }

    private fun sampleConfigJson(coveragePercent: Int): String = """
        {
          "schemaVersion": 1,
          "updatedAtMs": 1700000000000,
          "plans": [
            {
              "id": "quarterly_150",
              "durationDays": 90,
              "priceEgp": 150,
              "monthlyEquivalentEgp": 50,
              "isDefault": true,
              "enabled": true,
              "titleAr": "باقة 3 شهور",
              "titleEn": "3 Months",
              "subtitleAr": "150 ج.م",
              "subtitleEn": "150 EGP"
            }
          ],
          "transparencyMeter": {
            "enabled": true,
            "coveragePercent": $coveragePercent,
            "activeSupportersCount": 42
          },
          "channels": [
            {
              "id": "instapay_eg",
              "type": "INSTAPAY",
              "enabled": true,
              "titleAr": "إنستاباي",
              "titleEn": "InstaPay",
              "displayValue": "mh22887565"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `accepts validly signed remote config and serves SWR cache within 6h TTL`() = runBlocking {
        val kp = generateKeyPair()
        val kv = FakeKeyValueStore()
        var now = 1_700_000_000_000L
        var networkCalls = 0
        val payloadBytes = sampleConfigJson(65).toByteArray(Charsets.UTF_8)
        val validSig = signBytesB64(kp, payloadBytes)

        val repo = PlusConfigRepository(
            kvStore = kv,
            fetchSignedConfig = {
                networkCalls++
                Result.success(payloadBytes to validSig)
            },
            nowMsProvider = { now },
            publicKeyB64Provider = { Base64.getEncoder().encodeToString(kp.public.encoded) }
        )

        assertEquals(PlusConfigSource.FALLBACK, repo.snapshot.value.source)
        assertTrue(repo.refresh(force = false))
        assertEquals(1, networkCalls)
        assertEquals(PlusConfigSource.REMOTE, repo.snapshot.value.source)
        assertEquals(65, repo.currentConfig().transparencyMeter.coveragePercent)

        // Within 6h TTL -> skips network
        now += PlusConfigRepository.CACHE_TTL_MS - 1_000L
        assertTrue(repo.prefetchIfStale())
        assertEquals(1, networkCalls)

        // Past 6h TTL -> refreshes again
        now += 2_000L
        assertTrue(repo.prefetchIfStale())
        assertEquals(2, networkCalls)
    }

    @Test
    fun `rejects tampered or unsigned remote config and preserves fallback`() = runBlocking {
        val kp = generateKeyPair()
        val wrongKp = generateKeyPair()
        val payloadBytes = sampleConfigJson(99).toByteArray(Charsets.UTF_8)
        val badSig = signBytesB64(wrongKp, payloadBytes)

        val repo = PlusConfigRepository(
            kvStore = FakeKeyValueStore(),
            fetchSignedConfig = { Result.success(payloadBytes to badSig) },
            nowMsProvider = { 1_700_000_000_000L },
            publicKeyB64Provider = { Base64.getEncoder().encodeToString(kp.public.encoded) }
        )

        assertFalse(repo.refresh(force = true))
        assertEquals(PlusConfigSource.FALLBACK, repo.snapshot.value.source)
        assertEquals("quarterly_150", repo.currentConfig().defaultPlan()?.id)
        assertEquals(0, repo.currentConfig().transparencyMeter.coveragePercent)
    }

    @Test
    fun `rethrows CancellationException and resets isRefreshing to false`() = runBlocking {
        val repo = PlusConfigRepository(
            kvStore = FakeKeyValueStore(),
            fetchSignedConfig = { throw kotlinx.coroutines.CancellationException("cancelled") },
            nowMsProvider = { 1_700_000_000_000L },
            publicKeyB64Provider = { "" }
        )

        var caught = false
        try {
            repo.refresh(force = true)
        } catch (_: kotlinx.coroutines.CancellationException) {
            caught = true
        }
        assertTrue(caught)
        assertFalse(repo.snapshot.value.isRefreshing)
    }

    @Test
    fun `rejects remote config when public key is blank`() = runBlocking {
        val kp = generateKeyPair()
        val payloadBytes = sampleConfigJson(77).toByteArray(Charsets.UTF_8)
        val sig = signBytesB64(kp, payloadBytes)

        val repo = PlusConfigRepository(
            kvStore = FakeKeyValueStore(),
            fetchSignedConfig = { Result.success(payloadBytes to sig) },
            nowMsProvider = { 1_700_000_000_000L },
            publicKeyB64Provider = { "   " }
        )

        assertFalse(repo.refresh(force = true))
        assertEquals(PlusConfigSource.FALLBACK, repo.snapshot.value.source)
        assertFalse(repo.snapshot.value.isRefreshing)
        assertEquals(0, repo.currentConfig().transparencyMeter.coveragePercent)
    }
}
