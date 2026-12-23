package com.drmohammed.antiporn.data.repository

import android.content.Intent
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemotePolicyHandoffCacheTest {

    @Before
    fun setUp() {
        RemotePolicyHandoffCache.clearForTesting()
    }

    @After
    fun tearDown() {
        RemotePolicyHandoffCache.clearForTesting()
    }

    @Test
    fun writeToIntent_and_resolveFromIntent_returnsPolicyViaToken() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("alpha", "beta")
            )
        )
        val intent = FakeStringExtrasIntent()

        val token = RemotePolicyHandoffCache.writeToIntent(intent, policy, EXTRA_JSON_KEY)

        assertEquals(token, intent.getStringExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN))
        assertTrue(intent.hasStringExtra(EXTRA_JSON_KEY))

        // Token should take precedence even if inline JSON differs.
        intent.putExtra(EXTRA_JSON_KEY, DevicePolicyBundle.defaultPolicy().toJson())

        val resolved = RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_JSON_KEY)
        assertNotNull(resolved)
        assertEquals(true, resolved?.wordShieldConfig?.isEnabled)
        assertEquals(listOf("alpha", "beta"), resolved?.wordShieldConfig?.blockedWords)

        // Ensure resolving does NOT evict the token (rotation safety).
        val resolvedAgain = RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_JSON_KEY)
        assertEquals(listOf("alpha", "beta"), resolvedAgain?.wordShieldConfig?.blockedWords)
    }

    @Test
    fun resolveFromIntent_fallsBackToJsonWhenTokenEvictedOrMissing() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("fallback-word")
            )
        )
        val evictedIntent = FakeStringExtrasIntent()
        val token = RemotePolicyHandoffCache.writeToIntent(evictedIntent, policy, EXTRA_JSON_KEY)
        RemotePolicyHandoffCache.remove(token)

        val resolvedAfterEvict = RemotePolicyHandoffCache.resolveFromIntent(evictedIntent, EXTRA_JSON_KEY)
        assertNotNull(resolvedAfterEvict)
        assertEquals(listOf("fallback-word"), resolvedAfterEvict?.wordShieldConfig?.blockedWords)

        val missingTokenIntent = FakeStringExtrasIntent().apply {
            putExtra(EXTRA_JSON_KEY, policy.toJson())
        }
        val resolvedWithoutToken = RemotePolicyHandoffCache.resolveFromIntent(missingTokenIntent, EXTRA_JSON_KEY)
        assertNotNull(resolvedWithoutToken)
        assertEquals(listOf("fallback-word"), resolvedWithoutToken?.wordShieldConfig?.blockedWords)

        assertNull(RemotePolicyHandoffCache.resolveFromIntent(null, EXTRA_JSON_KEY))
        assertNull(RemotePolicyHandoffCache.resolveFromIntent(FakeStringExtrasIntent(), EXTRA_JSON_KEY))
    }

    @Test
    fun writeToIntent_omitsInlineJsonWhenPayloadExceedsSafeThreshold() {
        val largeWords = List(5_000) { idx -> "blocked_term_entry_${idx}_padding_value" }
        val largePolicy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = largeWords
            )
        )
        assertTrue(largePolicy.toJson().length > RemotePolicyHandoffCache.SAFE_INLINE_JSON_MAX_CHARS)

        val intent = FakeStringExtrasIntent()
        val token = RemotePolicyHandoffCache.writeToIntent(intent, largePolicy, EXTRA_JSON_KEY)

        assertEquals(token, intent.getStringExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN))
        assertFalse(intent.hasStringExtra(EXTRA_JSON_KEY))

        val resolved = RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_JSON_KEY)
        assertNotNull(resolved)
        assertEquals(largeWords.size, resolved?.wordShieldConfig?.blockedWords?.size)
        assertEquals(largeWords.first(), resolved?.wordShieldConfig?.blockedWords?.first())
    }

    @Test
    fun writeToIntent_removesStaleInlineJsonWhenReusingIntentForLargePayload() {
        val smallPolicy = DevicePolicyBundle.defaultPolicy()
        val largeWords = List(5_000) { idx -> "blocked_term_entry_${idx}_padding_value" }
        val largePolicy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = largeWords)
        )
        val intent = FakeStringExtrasIntent()
        RemotePolicyHandoffCache.writeToIntent(intent, smallPolicy, EXTRA_JSON_KEY)
        assertTrue(intent.hasStringExtra(EXTRA_JSON_KEY))

        RemotePolicyHandoffCache.writeToIntent(intent, largePolicy, EXTRA_JSON_KEY)
        assertFalse(intent.hasStringExtra(EXTRA_JSON_KEY))
    }

    @Test
    fun cache_evictsLeastRecentlyUsedAfterMaxEntries_andHandlesInvalidInputs() {
        val firstPolicy = DevicePolicyBundle.defaultPolicy().copy(version = 1L)
        val firstToken = RemotePolicyHandoffCache.put(firstPolicy)
        repeat(16) { idx ->
            RemotePolicyHandoffCache.put(DevicePolicyBundle.defaultPolicy().copy(version = (idx + 2).toLong()))
        }
        assertNull(RemotePolicyHandoffCache.get(firstToken))
        assertNull(RemotePolicyHandoffCache.get(null))
        assertNull(RemotePolicyHandoffCache.get("   "))
        RemotePolicyHandoffCache.remove(null)
        RemotePolicyHandoffCache.remove("   ")

        val corruptIntent = FakeStringExtrasIntent().apply {
            putExtra(EXTRA_JSON_KEY, "{not-valid-json")
        }
        assertNull(RemotePolicyHandoffCache.resolveFromIntent(corruptIntent, EXTRA_JSON_KEY))
    }

    private class FakeStringExtrasIntent : Intent() {
        private val strings = mutableMapOf<String, String?>()

        override fun putExtra(name: String, value: String?): Intent {
            strings[name] = value
            return this
        }

        override fun removeExtra(name: String) {
            strings.remove(name)
        }

        override fun getStringExtra(name: String): String? = strings[name]

        fun hasStringExtra(name: String): Boolean = strings.containsKey(name)
    }

    companion object {
        private const val EXTRA_JSON_KEY = "extra_policy_json"
    }
}
