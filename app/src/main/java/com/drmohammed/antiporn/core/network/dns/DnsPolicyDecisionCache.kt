package com.drmohammed.antiporn.core.network.dns

/**
 * Bounded LRU cache of [DnsPolicyEvaluator.PolicyAction] decisions strictly fenced by
 * policy-version generation, [BinaryDomainFilter] load generation, and loaded-entry count.
 *
 * Any change to policy rules or reload/reset of [BinaryDomainFilter] immediately invalidates
 * all cached entries so a stale `Pass` decision can never survive.
 */
class DnsPolicyDecisionCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
    }

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val lock = Any()
    private var cachedPolicyGeneration: Long = Long.MIN_VALUE
    private var cachedBinaryEntriesCount: Int = -1
    private var cachedBinaryLoadGeneration: Long = Long.MIN_VALUE
    private val entries = object : LinkedHashMap<String, DnsPolicyEvaluator.PolicyAction>(
        (maxEntries / 0.75f).toInt() + 1,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, DnsPolicyEvaluator.PolicyAction>?
        ): Boolean = size > maxEntries
    }

    fun get(
        normalizedQName: String,
        expectedPolicyGeneration: Long,
        expectedBinaryEntriesCount: Int,
        expectedBinaryLoadGeneration: Long = 0L
    ): DnsPolicyEvaluator.PolicyAction? = synchronized(lock) {
        if (cachedPolicyGeneration != expectedPolicyGeneration ||
            cachedBinaryEntriesCount != expectedBinaryEntriesCount ||
            cachedBinaryLoadGeneration != expectedBinaryLoadGeneration
        ) {
            entries.clear()
            cachedPolicyGeneration = expectedPolicyGeneration
            cachedBinaryEntriesCount = expectedBinaryEntriesCount
            cachedBinaryLoadGeneration = expectedBinaryLoadGeneration
            return null
        }
        entries[normalizedQName]
    }

    fun putIfGenerationMatches(
        normalizedQName: String,
        action: DnsPolicyEvaluator.PolicyAction,
        expectedPolicyGeneration: Long,
        expectedBinaryEntriesCount: Int,
        currentPolicyGenerationProvider: () -> Long,
        currentBinaryEntriesCountProvider: () -> Int,
        expectedBinaryLoadGeneration: Long = 0L,
        currentBinaryLoadGenerationProvider: () -> Long = { 0L }
    ): Boolean {
        if (currentPolicyGenerationProvider() != expectedPolicyGeneration ||
            currentBinaryEntriesCountProvider() != expectedBinaryEntriesCount ||
            currentBinaryLoadGenerationProvider() != expectedBinaryLoadGeneration
        ) {
            return false
        }
        synchronized(lock) {
            if (currentPolicyGenerationProvider() != expectedPolicyGeneration ||
                currentBinaryEntriesCountProvider() != expectedBinaryEntriesCount ||
                currentBinaryLoadGenerationProvider() != expectedBinaryLoadGeneration
            ) {
                return false
            }
            if (cachedPolicyGeneration != expectedPolicyGeneration ||
                cachedBinaryEntriesCount != expectedBinaryEntriesCount ||
                cachedBinaryLoadGeneration != expectedBinaryLoadGeneration
            ) {
                entries.clear()
                cachedPolicyGeneration = expectedPolicyGeneration
                cachedBinaryEntriesCount = expectedBinaryEntriesCount
                cachedBinaryLoadGeneration = expectedBinaryLoadGeneration
            }
            entries[normalizedQName] = action
            return true
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        cachedPolicyGeneration = Long.MIN_VALUE
        cachedBinaryEntriesCount = -1
        cachedBinaryLoadGeneration = Long.MIN_VALUE
    }

    internal fun size(): Int = synchronized(lock) { entries.size }
}
