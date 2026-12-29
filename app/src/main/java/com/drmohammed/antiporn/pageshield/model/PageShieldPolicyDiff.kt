package com.drmohammed.antiporn.pageshield.model

import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry

/**
 * Single source of truth for detecting whether a draft [PageShieldConfig] weakens
 * an existing [PageShieldConfig] (used by both Self-Control locks and Guardian lock sanitization).
 */
object PageShieldPolicyDiff {
    fun isWeakened(initial: PageShieldConfig, draft: PageShieldConfig): Boolean {
        if (initial.isEnabled && !draft.isEnabled) return true
        val normalizedDraft = draft.appPolicies.entries.associate { (k, v) ->
            PageShieldRegistry.canonicalPackageName(k) to v
        }
        for ((pkg, initPolicy) in initial.appPolicies) {
            if (initPolicy.enabledPageIds.isEmpty()) continue
            val draftPolicy = normalizedDraft[PageShieldRegistry.canonicalPackageName(pkg)] ?: return true
            if (!draftPolicy.enabledPageIds.containsAll(initPolicy.enabledPageIds)) return true
            if (initPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.reaction == PageShieldReaction.EXIT_ONLY
            ) return true
            if (initPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.freezeDurationMinutes < initPolicy.freezeDurationMinutes
            ) return true
        }
        return false
    }
}
