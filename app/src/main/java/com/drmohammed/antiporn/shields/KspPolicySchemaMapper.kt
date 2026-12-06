package com.drmohammed.antiporn.shields

import android.content.RestrictionEntry
import com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.KspPolicyMapResult
import com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.KspRestrictionNode

/**
 * Pure-Kotlin mapper for Knox Service Plugin (KSP) Managed Configuration payloads.
 * Separated from Android Bundle mapping so JVM unit tests can verify the full hierarchy.
 */
internal object KspPolicySchemaMapper {

    private data class BundlePathStep(
        val bundleKey: String,
        val siblings: List<KspRestrictionNode>
    )

    private data class GalaxyStoreNodeMatch(
        val pathSteps: List<BundlePathStep>,
        val targetNode: KspRestrictionNode,
        val siblingNodes: List<KspRestrictionNode>
    )

    internal fun buildKspPolicyMap(
        nodes: List<KspRestrictionNode>,
        showGalaxyStore: Boolean,
        profileNameSuffix: String = "",
        enableDebugMode: Boolean = false
    ): KspPolicyMapResult {
        val rootMap = LinkedHashMap<String, Any>()
        val usedKeys = mutableListOf<String>()

        // Set profileName (v2 + state-dependent suffix so KSP re-applies cleanly over failed v1)
        val profileNode = findProfileNameNode(nodes)
        val profileKey = profileNode?.key?.takeIf { it.isNotBlank() } ?: "profileName"
        val baseProfileValue = if (showGalaxyStore) "Hisn_GalaxyStore_Show_v2" else "Hisn_GalaxyStore_Hide_v2"
        val profileValue = "$baseProfileValue$profileNameSuffix"
        rootMap[profileKey] = profileValue
        usedKeys.add("$profileKey=$profileValue")

        if (enableDebugMode) {
            val debugMatch = findDebugModeNodeWithPath(nodes, emptyList())
            val debugKey = debugMatch?.targetNode?.key?.takeIf { it.isNotBlank() } ?: "debugMode"
            if (debugMatch != null && debugMatch.pathSteps.isNotEmpty()) {
                val leafParentKey = debugMatch.pathSteps.lastOrNull()?.bundleKey
                val debugLeafMap = LinkedHashMap<String, Any>()
                val debugEnableKey = resolveEnableControlsKey(
                    siblings = debugMatch.siblingNodes,
                    excludedKey = debugKey,
                    parentBundleKey = leafParentKey
                )
                debugLeafMap[debugEnableKey] = true
                debugLeafMap[debugKey] = true
                wrapAncestorBundles(
                    rootMap = rootMap,
                    pathSteps = debugMatch.pathSteps,
                    leafMap = debugLeafMap,
                    leafEnableKey = debugEnableKey,
                    targetKey = debugKey,
                    selectedValue = "true",
                    usedKeys = usedKeys
                )
            } else {
                rootMap[debugKey] = true
                usedKeys.add("$debugKey=true")
            }
        }

        // Locate Show Galaxy Store node and its full ancestor bundle chain
        val targetMatch = findGalaxyStoreNodeWithPath(nodes, emptyList())
        val targetKey = targetMatch?.targetNode?.key?.takeIf { it.isNotBlank() }
        if (targetMatch != null && targetKey != null) {
            val (pathSteps, targetNode, siblingNodes) = targetMatch
            val isBooleanTarget = targetNode.type == RestrictionEntry.TYPE_BOOLEAN
            val selectedValue = if (isBooleanTarget) {
                showGalaxyStore.toString()
            } else {
                resolveChoiceValues(
                    targetNode.choiceValues,
                    targetNode.choiceEntries,
                    showGalaxyStore
                )
            }

            val leafParentKey = pathSteps.lastOrNull()?.bundleKey
            val leafMap = LinkedHashMap<String, Any>()
            val leafEnableKey = resolveEnableControlsKey(
                siblings = siblingNodes,
                excludedKey = targetKey,
                parentBundleKey = leafParentKey
            )
            leafMap[leafEnableKey] = true
            leafMap[targetKey] = if (isBooleanTarget) showGalaxyStore else selectedValue

            wrapAncestorBundles(
                rootMap = rootMap,
                pathSteps = pathSteps,
                leafMap = leafMap,
                leafEnableKey = leafEnableKey,
                targetKey = targetKey,
                selectedValue = selectedValue,
                usedKeys = usedKeys
            )

            return KspPolicyMapResult(
                payload = rootMap,
                usedKeys = usedKeys.joinToString(","),
                selectedValue = selectedValue
            )
        }

        // Fallback matching verified KSP 1.5.74+ DO schema
        val fallbackValue = if (showGalaxyStore) "SHOW" else "NONE"
        val appMgmtMap = linkedMapOf<String, Any>(
            "doAppMgmtIsControlled" to true,
            "doAppMgmtShowGalaxyStoreApp" to fallbackValue
        )
        val doPoliciesMap = linkedMapOf<String, Any>(
            "doPoliciesIsControlled" to true,
            "doAppMgmt" to appMgmtMap
        )
        rootMap["doPolicies"] = doPoliciesMap
        usedKeys.add("fallback:doPolicies.doPoliciesIsControlled=true")
        usedKeys.add("fallback:doPolicies.doAppMgmt.doAppMgmtIsControlled=true")
        usedKeys.add("fallback:doPolicies.doAppMgmt.doAppMgmtShowGalaxyStoreApp=$fallbackValue")

        return KspPolicyMapResult(
            payload = rootMap,
            usedKeys = usedKeys.joinToString(","),
            selectedValue = fallbackValue
        )
    }

    private fun wrapAncestorBundles(
        rootMap: MutableMap<String, Any>,
        pathSteps: List<BundlePathStep>,
        leafMap: Map<String, Any>,
        leafEnableKey: String,
        targetKey: String,
        selectedValue: String,
        usedKeys: MutableList<String>
    ) {
        if (pathSteps.isEmpty()) {
            rootMap.putAll(leafMap)
            usedKeys.add("$leafEnableKey=true")
            usedKeys.add("$targetKey=$selectedValue")
            return
        }

        val ancestorKeyLogs = mutableListOf<String>()
        var currentChildKey = pathSteps.last().bundleKey
        var currentBundleMap: Map<String, Any> = leafMap

        for (i in pathSteps.indices.reversed()) {
            val step = pathSteps[i]
            if (i == pathSteps.lastIndex) {
                val fullPathPrefix = pathSteps.joinToString(".") { it.bundleKey }
                ancestorKeyLogs.add("$fullPathPrefix.$leafEnableKey=true")
                ancestorKeyLogs.add("$fullPathPrefix.$targetKey=$selectedValue")
                if (i == 0) {
                    mergeBundleMaps(rootMap, step.bundleKey, currentBundleMap)
                }
                continue
            }

            val parentMap = LinkedHashMap<String, Any>()
            val parentEnableKey = resolveEnableControlsKey(
                siblings = step.siblings,
                excludedKey = currentChildKey,
                parentBundleKey = step.bundleKey
            )
            parentMap[parentEnableKey] = true
            parentMap[currentChildKey] = currentBundleMap

            val parentPathPrefix = pathSteps.take(i + 1).joinToString(".") { it.bundleKey }
            ancestorKeyLogs.add(0, "$parentPathPrefix.$parentEnableKey=true")

            currentBundleMap = parentMap
            currentChildKey = step.bundleKey

            if (i == 0) {
                mergeBundleMaps(rootMap, step.bundleKey, currentBundleMap)
            }
        }
        usedKeys.addAll(ancestorKeyLogs)
    }

    private fun findProfileNameNode(nodes: List<KspRestrictionNode>): KspRestrictionNode? {
        return nodes.firstOrNull { node ->
            if (node.type == RestrictionEntry.TYPE_BUNDLE ||
                node.type == RestrictionEntry.TYPE_BUNDLE_ARRAY
            ) {
                return@firstOrNull false
            }
            val key = node.key
            val title = node.title
            key.equals("profileName", ignoreCase = true) ||
                key.equals("profile_name", ignoreCase = true) ||
                (key.contains("profile", ignoreCase = true) && key.contains("name", ignoreCase = true)) ||
                (title.contains("profile", ignoreCase = true) && title.contains("name", ignoreCase = true))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun mergeBundleMaps(
        target: MutableMap<String, Any>,
        key: String,
        incoming: Map<String, Any>
    ) {
        val existing = target[key] as? MutableMap<String, Any>
        if (existing == null) {
            target[key] = LinkedHashMap(incoming)
            return
        }
        for ((k, v) in incoming) {
            if (v is Map<*, *> && existing[k] is MutableMap<*, *>) {
                mergeBundleMaps(existing, k, v as Map<String, Any>)
            } else {
                existing[k] = v
            }
        }
    }

    private fun findDebugModeNodeWithPath(
        nodes: List<KspRestrictionNode>,
        currentPath: List<BundlePathStep>
    ): GalaxyStoreNodeMatch? {
        val matches = mutableListOf<GalaxyStoreNodeMatch>()
        collectDebugModeNodes(nodes, currentPath, matches)
        if (matches.isEmpty()) return null
        return matches.firstOrNull { match ->
            match.pathSteps.none { step -> PO_OR_WP_PREFIX_REGEX.containsMatchIn(step.bundleKey) }
        } ?: matches.first()
    }

    private fun collectDebugModeNodes(
        nodes: List<KspRestrictionNode>,
        currentPath: List<BundlePathStep>,
        out: MutableList<GalaxyStoreNodeMatch>
    ) {
        for (node in nodes) {
            val isDebugNode = node.type == RestrictionEntry.TYPE_BOOLEAN && isDebugModeKeyOrTitle(node.key, node.title)
            if (isDebugNode) {
                out.add(
                    GalaxyStoreNodeMatch(
                        pathSteps = currentPath,
                        targetNode = node,
                        siblingNodes = nodes
                    )
                )
            }
            if (node.children.isNotEmpty()) {
                val nextPath = if (node.key.isNotBlank()) {
                    currentPath + BundlePathStep(bundleKey = node.key, siblings = node.children)
                } else {
                    currentPath
                }
                collectDebugModeNodes(node.children, nextPath, out)
            }
        }
    }

    private fun isDebugModeKeyOrTitle(key: String, title: String): Boolean {
        return key.equals("debugMode", ignoreCase = true) ||
            key.equals("debug_mode", ignoreCase = true) ||
            (key.contains("debug", ignoreCase = true) && key.contains("mode", ignoreCase = true)) ||
            (title.contains("debug", ignoreCase = true) && title.contains("mode", ignoreCase = true))
    }

    private val PO_OR_WP_PREFIX_REGEX = Regex("^(?:wp|po|WP|PO)(?:[A-Z_]|$)")

    private fun findGalaxyStoreNodeWithPath(
        nodes: List<KspRestrictionNode>,
        currentPath: List<BundlePathStep>
    ): GalaxyStoreNodeMatch? {
        val matches = mutableListOf<GalaxyStoreNodeMatch>()
        collectGalaxyStoreNodes(nodes, currentPath, matches)
        if (matches.isEmpty()) return null
        return matches.firstOrNull { match ->
            match.pathSteps.any { step ->
                step.bundleKey.startsWith("do", ignoreCase = true)
            } && match.pathSteps.none { step ->
                PO_OR_WP_PREFIX_REGEX.containsMatchIn(step.bundleKey)
            }
        } ?: matches.first()
    }

    private fun collectGalaxyStoreNodes(
        nodes: List<KspRestrictionNode>,
        currentPath: List<BundlePathStep>,
        out: MutableList<GalaxyStoreNodeMatch>
    ) {
        for (node in nodes) {
            val isGalaxyStoreNode = isGalaxyStoreKeyOrTitle(node.key) || isGalaxyStoreKeyOrTitle(node.title)
            if (isGalaxyStoreNode &&
                node.type != RestrictionEntry.TYPE_BUNDLE &&
                node.type != RestrictionEntry.TYPE_BUNDLE_ARRAY
            ) {
                out.add(
                    GalaxyStoreNodeMatch(
                        pathSteps = currentPath,
                        targetNode = node,
                        siblingNodes = nodes
                    )
                )
            }
            if (node.children.isNotEmpty()) {
                val nextPath = if (node.key.isNotBlank()) {
                    currentPath + BundlePathStep(bundleKey = node.key, siblings = node.children)
                } else {
                    currentPath
                }
                collectGalaxyStoreNodes(node.children, nextPath, out)
            }
        }
    }

    internal fun isGalaxyStoreKeyOrTitle(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return lower.contains("galaxystore") ||
            lower.contains("galaxy store") ||
            lower.contains("galaxy_store") ||
            lower.contains("samsungapps")
    }

    internal fun resolveEnableControlsKey(
        siblings: List<KspRestrictionNode>,
        excludedKey: String?,
        parentBundleKey: String?
    ): String {
        val booleans = siblings.filter {
            it.key.isNotBlank() && it.key != excludedKey && it.type == RestrictionEntry.TYPE_BOOLEAN
        }
        if (!parentBundleKey.isNullOrBlank()) {
            booleans.firstOrNull { it.key.equals("${parentBundleKey}IsControlled", ignoreCase = true) }
                ?.let { return it.key }
        }
        booleans.firstOrNull { it.key.endsWith("IsControlled", ignoreCase = true) }
            ?.let { return it.key }
        booleans.firstOrNull {
            it.key.contains("enable", ignoreCase = true) || it.title.contains("enable", ignoreCase = true)
        }?.let { return it.key }

        return when {
            parentBundleKey.equals("doPolicies", ignoreCase = true) -> "doPoliciesIsControlled"
            parentBundleKey.equals("doAppMgmt", ignoreCase = true) -> "doAppMgmtIsControlled"
            !parentBundleKey.isNullOrBlank() -> "${parentBundleKey}IsControlled"
            else -> "doAppMgmtIsControlled"
        }
    }

    internal fun resolveChoiceValues(
        values: List<String>,
        labels: List<String>,
        showGalaxyStore: Boolean
    ): String {
        if (showGalaxyStore) {
            for (i in values.indices) {
                val v = values[i]
                if (v.isBlank()) continue
                val l = labels.getOrNull(i).orEmpty()
                if (v.equals("Show", ignoreCase = true) || l.equals("Show", ignoreCase = true)) {
                    return v
                }
            }
            for (i in values.indices) {
                val v = values[i]
                if (v.isBlank()) continue
                val l = labels.getOrNull(i).orEmpty()
                if (v.contains("show", ignoreCase = true) || l.contains("show", ignoreCase = true)) {
                    return v
                }
            }
            return "SHOW"
        } else {
            val hideCandidates = listOf("none", "hide", "default", "do not", "disable")
            for (candidate in hideCandidates) {
                for (i in values.indices) {
                    val v = values[i]
                    if (v.isBlank()) continue
                    val l = labels.getOrNull(i).orEmpty()
                    if (v.equals(candidate, ignoreCase = true) || l.equals(candidate, ignoreCase = true)) {
                        return v
                    }
                }
            }
            for (candidate in hideCandidates) {
                for (i in values.indices) {
                    val v = values[i]
                    if (v.isBlank()) continue
                    val l = labels.getOrNull(i).orEmpty()
                    if (v.contains(candidate, ignoreCase = true) || l.contains(candidate, ignoreCase = true)) {
                        return v
                    }
                }
            }
            return values.firstOrNull { it.isNotBlank() } ?: "NONE"
        }
    }
}
