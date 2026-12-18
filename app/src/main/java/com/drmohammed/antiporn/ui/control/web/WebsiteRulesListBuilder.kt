package com.drmohammed.antiporn.ui.control.web

import androidx.annotation.StringRes
import com.drmohammed.antiporn.core.util.BrowserUrlSanitizer

sealed interface WebsiteListRow {
    val stableId: String

    data class GroupHeader(
        val groupId: String,
        val customTitle: String?,
        @StringRes val builtInTitleRes: Int?,
        val memberDomains: List<String>,
        val isBuiltIn: Boolean,
        val isExpanded: Boolean,
        val isAllowed: Boolean
    ) : WebsiteListRow {
        override val stableId: String = "group_${isAllowed}_$groupId"
    }

    data class GroupMember(
        val groupId: String,
        val domain: String,
        val isAllowed: Boolean,
        val isBrowserOnlyPath: Boolean
    ) : WebsiteListRow {
        override val stableId: String = "member_${isAllowed}_${groupId}_$domain"
    }

    data class StandaloneDomain(
        val domain: String,
        val isAllowed: Boolean,
        val isBrowserOnlyPath: Boolean
    ) : WebsiteListRow {
        override val stableId: String = "domain_${isAllowed}_$domain"
    }
}

object WebsiteRulesListBuilder {

    /**
     * Splits raw user input (single domain, full URL, or pasted multi-line/comma/space list)
     * into individual raw tokens ready for [BrowserUrlSanitizer].
     */
    fun tokenizeInput(raw: String): List<String> {
        return raw.split(Regex("[\\s,;\n\r]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /**
     * Returns true when a sanitized block rule contains a URL path or query (e.g. "youtube.com/shorts"),
     * which is enforced by Chromium BrowserShield only (ignored by DNS-level filtering).
     */
    fun isBrowserOnlyPathRule(sanitizedRule: String): Boolean {
        return sanitizedRule.contains('/') || sanitizedRule.contains('?')
    }

    /**
     * Builds the flat RecyclerView row list for either the blocked or allowed set:
     * 1. User custom groups (always shown as collapsible groups, even if 1 domain remains).
     * 2. Built-in multi-domain presets (grouped when >= 2 recognized domains are active in [activeDomains],
     *    OR for Telegram Web whenever >= 1 Telegram Web domain is present so technical domains like graph.org
     *    never appear orphaned).
     * 3. Remaining standalone domains sorted alphabetically.
     */
    fun buildRows(
        activeDomains: Set<String>,
        isAllowed: Boolean,
        customGroups: List<CustomWebsiteGroup>,
        expandedGroupIds: Set<String>,
        searchQuery: String,
        presetTitleResolver: (Int) -> String = { "" }
    ): List<WebsiteListRow> {
        if (activeDomains.isEmpty()) return emptyList()

        val q = searchQuery.trim().lowercase()
        val claimed = hashSetOf<String>()
        val rows = mutableListOf<WebsiteListRow>()

        // 1. User Custom Groups
        val relevantCustomGroups = customGroups
            .filter { it.isAllowed == isAllowed }
            .sortedBy { it.name.lowercase() }

        for (group in relevantCustomGroups) {
            val members = group.domains.filter { activeDomains.contains(it) && !claimed.contains(it) }.sorted()
            if (members.isEmpty()) continue
            claimed.addAll(members)

            val titleMatches = q.isNotEmpty() && group.name.lowercase().contains(q)
            val matchingMembers = if (q.isEmpty() || titleMatches) {
                members
            } else {
                members.filter { it.lowercase().contains(q) }
            }
            if (q.isNotEmpty() && !titleMatches && matchingMembers.isEmpty()) continue

            val expanded = expandedGroupIds.contains(group.id) || (q.isNotEmpty() && !titleMatches)
            rows.add(
                WebsiteListRow.GroupHeader(
                    groupId = group.id,
                    customTitle = group.name,
                    builtInTitleRes = null,
                    memberDomains = members,
                    isBuiltIn = false,
                    isExpanded = expanded,
                    isAllowed = isAllowed
                )
            )
            if (expanded) {
                for (domain in matchingMembers) {
                    rows.add(
                        WebsiteListRow.GroupMember(
                            groupId = group.id,
                            domain = domain,
                            isAllowed = isAllowed,
                            isBrowserOnlyPath = !isAllowed && isBrowserOnlyPathRule(domain)
                        )
                    )
                }
            }
        }

        // 2. Built-in Presets (Blocklist only)
        if (!isAllowed) {
            for (preset in WebsitePresetRegistry.ALL_PRESETS) {
                val members = preset.allRecognizedDomains
                    .filter { activeDomains.contains(it) && !claimed.contains(it) }
                    .sorted()
                val alwaysGroupPreset = preset.id == WebsitePresetRegistry.GROUP_ID_TELEGRAM ||
                    preset.id == WebsitePresetRegistry.GROUP_ID_UNPROTECTED_SEARCH
                val shouldGroup = members.size >= 2 || (alwaysGroupPreset && members.isNotEmpty())
                if (!shouldGroup) continue

                claimed.addAll(members)
                val resolvedTitle = presetTitleResolver(preset.titleRes).lowercase()
                val titleMatches = q.isNotEmpty() && resolvedTitle.contains(q)
                val matchingMembers = if (q.isEmpty() || titleMatches) {
                    members
                } else {
                    members.filter { it.lowercase().contains(q) }
                }
                if (q.isNotEmpty() && !titleMatches && matchingMembers.isEmpty()) continue

                val expanded = expandedGroupIds.contains(preset.id) || (q.isNotEmpty() && !titleMatches)
                rows.add(
                    WebsiteListRow.GroupHeader(
                        groupId = preset.id,
                        customTitle = null,
                        builtInTitleRes = preset.titleRes,
                        memberDomains = members,
                        isBuiltIn = true,
                        isExpanded = expanded,
                        isAllowed = false
                    )
                )
                if (expanded) {
                    for (domain in matchingMembers) {
                        rows.add(
                            WebsiteListRow.GroupMember(
                                groupId = preset.id,
                                domain = domain,
                                isAllowed = false,
                                isBrowserOnlyPath = isBrowserOnlyPathRule(domain)
                            )
                        )
                    }
                }
            }
        }

        // 3. Remaining Standalone Domains
        val standalone = activeDomains
            .filter { !claimed.contains(it) }
            .filter { q.isEmpty() || it.lowercase().contains(q) }
            .sorted()

        for (domain in standalone) {
            rows.add(
                WebsiteListRow.StandaloneDomain(
                    domain = domain,
                    isAllowed = isAllowed,
                    isBrowserOnlyPath = !isAllowed && isBrowserOnlyPathRule(domain)
                )
            )
        }

        return rows
    }

    /**
     * Sanitizes a list of raw tokens for blocklist or allowlist mode.
     * Returns Pair(validSanitizedDistinct, invalidRawTokens).
     */
    fun sanitizeTokens(rawTokens: List<String>, isAllowed: Boolean): Pair<List<String>, List<String>> {
        val valid = linkedSetOf<String>()
        val invalid = mutableListOf<String>()
        for (token in rawTokens) {
            val sanitized = if (isAllowed) {
                BrowserUrlSanitizer.sanitizeForAllowlist(token)
            } else {
                BrowserUrlSanitizer.sanitize(token)
            }
            if (sanitized != null) {
                valid.add(sanitized)
            } else {
                invalid.add(token)
            }
        }
        return valid.toList() to invalid
    }
}
