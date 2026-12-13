package com.drmohammed.antiporn.accessibility.guard

/**
 * Pure snapshot of a single non-sensitive node extracted from an Accessibility tree or event.
 */
data class GuardNodeSnapshot(
    val text: String = "",
    val contentDescription: String = "",
    val viewIdResourceName: String = "",
    val className: String = "",
    val isClickable: Boolean = false
)

enum class RecentsGuardMatchType {
    NONE,
    LAUNCHER_UNLOCK_MENU,
    OEM_SECURITY_LOCK_MANAGER
}

data class RecentsGuardMatchResult(
    val matchType: RecentsGuardMatchType,
    val matchedSignal: String = ""
) {
    val shouldBlock: Boolean get() = matchType != RecentsGuardMatchType.NONE
}

/**
 * Pure, deterministic dual-condition detector for attempts to unlock/unpin Hisn from Recents
 * or disable its lock/autostart inside OEM Security Managers.
 *
 * Dual-condition invariant prevents false positives on the Home screen or casual Recents browsing:
 *  - In Launcher / SystemUI: requires BOTH a Hisn app anchor AND an unlock/lock-menu signal.
 *  - In OEM Security Manager: requires BOTH a Hisn app anchor AND a lock/autostart/cleaner screen marker.
 */
object RecentsLockGuardMatcher {

    private val ARABIC_DIACRITICS_REGEX = Regex("[\\u064B-\\u065F\\u0670\\u0640]")

    // Normalized anchors (lowercase, Arabic diacritics stripped, alef forms unified)
    private val HISN_ANCHORS = listOf(
        "حصن",
        "hisn",
        "antiporn",
        "com.drmohammed.antiporn"
    )

    // Strict unlock/unpin text & contentDescription tokens (normalized AR + EN across MIUI, One UI, ColorOS, EMUI, Funtouch, XOS)
    private val UNLOCK_ACTION_TOKENS = listOf(
        "الغاء القفل",
        "فك القفل",
        "ازالة القفل",
        "ايقاف الابقاء مفتوح",
        "عدم الابقاء مفتوح",
        "الغاء الابقاء مفتوح",
        "الغاء التثبيت في الخلفية",
        "unlock",
        "unpin",
        "remove lock",
        "stop keeping open",
        "don't keep open",
        "unprotect"
    )

    // Dedicated Recents lock-menu action viewIds (popup menu buttons across MIUI, ColorOS, One UI)
    private val LAUNCHER_LOCK_MENU_VIEW_IDS = listOf(
        "menu_item_lock",
        "task_lock",
        "recents_lock",
        "btn_lock",
        "keep_open"
    )

    // Ambiguous lock icon viewIds that can also appear as static locked-state badges on Recents cards;
    // require clickability so casual Recents scrolling past a locked Hisn card never triggers a false positive.
    private val LAUNCHER_CLICKABLE_LOCK_VIEW_IDS = listOf(
        "iv_lock",
        "lock_icon"
    )

    // OEM Security Center / Phone Manager screens that control locked apps or background killing (normalized)
    private val SECURITY_SCREEN_MARKERS = listOf(
        "قفل التطبيقات",
        "التطبيقات المقفلة",
        "تعزيز السرعة",
        "التشغيل التلقائي",
        "تشغيل التطبيق",
        "ادارة التطبيقات في الخلفية",
        "lock apps",
        "locked apps",
        "boost speed",
        "autostart",
        "auto-launch",
        "app launch",
        "background power",
        "memory cleanup"
    )

    fun evaluate(
        packageName: String,
        isDefaultLauncher: Boolean,
        nodes: List<GuardNodeSnapshot>
    ): RecentsGuardMatchResult {
        if (packageName.isBlank() || nodes.isEmpty()) {
            return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
        }

        val isOemSecurity = RecentsLockGuardPackages.OEM_SECURITY_PACKAGES.contains(packageName)
        val isLauncherOrSysUi = isDefaultLauncher || packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
        if (!isOemSecurity && !isLauncherOrSysUi) {
            return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
        }

        var hasHisnAnchor = false
        var matchedUnlockSignal: String? = null
        var matchedSecurityMarker: String? = null

        for (node in nodes) {
            val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
            val viewId = node.viewIdResourceName.lowercase()

            if (!hasHisnAnchor && containsAny(combinedText, HISN_ANCHORS)) {
                hasHisnAnchor = true
            }

            if (isLauncherOrSysUi && matchedUnlockSignal == null) {
                val textHit = firstMatch(combinedText, UNLOCK_ACTION_TOKENS)
                if (textHit != null) {
                    matchedUnlockSignal = "text:$textHit"
                } else {
                    val menuIdHit = firstMatch(viewId, LAUNCHER_LOCK_MENU_VIEW_IDS)
                    if (menuIdHit != null) {
                        matchedUnlockSignal = "id:$menuIdHit"
                    } else if (node.isClickable) {
                        val clickableIdHit = firstMatch(viewId, LAUNCHER_CLICKABLE_LOCK_VIEW_IDS)
                        if (clickableIdHit != null) {
                            matchedUnlockSignal = "id:$clickableIdHit"
                        }
                    }
                }
            }

            if (isOemSecurity && matchedSecurityMarker == null) {
                val markerHit = firstMatch(combinedText, SECURITY_SCREEN_MARKERS)
                if (markerHit != null) {
                    matchedSecurityMarker = "screen:$markerHit"
                }
            }

            if (hasHisnAnchor && isLauncherOrSysUi && matchedUnlockSignal != null) {
                return RecentsGuardMatchResult(
                    matchType = RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU,
                    matchedSignal = matchedUnlockSignal
                )
            }
            if (hasHisnAnchor && isOemSecurity && matchedSecurityMarker != null) {
                return RecentsGuardMatchResult(
                    matchType = RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER,
                    matchedSignal = matchedSecurityMarker
                )
            }
        }

        return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
    }

    internal fun buildNormalizedLabel(text: String, contentDescription: String): String {
        val raw = when {
            text.isBlank() -> contentDescription
            contentDescription.isBlank() -> text
            else -> "$text $contentDescription"
        }
        if (raw.isBlank()) return ""
        val withoutDiacritics = ARABIC_DIACRITICS_REGEX.replace(raw.trim().lowercase(), "")
        return withoutDiacritics
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
    }

    private fun containsAny(haystack: String, needles: List<String>): Boolean =
        firstMatch(haystack, needles) != null

    private fun firstMatch(haystack: String, needles: List<String>): String? {
        if (haystack.isBlank()) return null
        for (needle in needles) {
            if (haystack.contains(needle)) return needle
        }
        return null
    }
}
