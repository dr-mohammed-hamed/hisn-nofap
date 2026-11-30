package com.drmohammed.antiporn.core.model

/**
 * Pure utilities for three-way merging of local drafts against concurrent cloud/remote updates.
 */
object PolicyMergeUtils {

    fun <T> pickIfChanged(latestVal: T, baseVal: T, draftVal: T): T =
        if (draftVal != baseVal) draftVal else latestVal

    fun <T> mergeSet(latest: Set<T>, base: Set<T>, draft: Set<T>): Set<T> =
        latest + (draft - base) - (base - draft)

    fun <K, V> mergeMap(latest: Map<K, V>, base: Map<K, V>, draft: Map<K, V>): Map<K, V> {
        val result = latest.toMutableMap()
        for ((key, draftValue) in draft) {
            if (base[key] != draftValue) {
                result[key] = draftValue
            }
        }
        for (baseKey in base.keys) {
            if (baseKey !in draft && latest[baseKey] == base[baseKey]) {
                result.remove(baseKey)
            }
        }
        return result
    }
}
