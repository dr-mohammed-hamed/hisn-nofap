package com.drmohammed.antiporn.accessibility.guard

/**
 * Pure snapshot of a single non-sensitive node extracted from an Accessibility tree or event.
 */
data class GuardNodeSnapshot(
    val text: String = "",
    val contentDescription: String = "",
    val viewIdResourceName: String = "",
    val className: String = "",
    val isClickable: Boolean = false,
    val isInActiveWindow: Boolean = true,
    val centerX: Int = -1,
    val centerY: Int = -1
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
 *  - In Launcher / SystemUI: requires BOTH a centered Hisn app anchor AND an unlock/lock-menu signal.
 *  - In OEM Security Manager / Settings: requires BOTH a Hisn app anchor AND a lock/autostart/cleaner screen marker.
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
        "الغاء التامين",
        "فك التامين",
        "ازالة التامين",
        "الغاء القفل",
        "فك القفل",
        "ازالة القفل",
        "فتح القفل",
        "ايقاف الابقاء مفتوح",
        "ايقاف ابقاء التطبيق مفتوح",
        "عدم الابقاء مفتوح",
        "الغاء الابقاء مفتوح",
        "الغاء التثبيت في الخلفية",
        "فك التثبيت",
        "unlock app",
        "unlock",
        "unpin",
        "remove lock",
        "release lock",
        "stop keeping open",
        "don't keep open",
        "unprotect"
    )

    // "Manage" / "إدارة" in ColorOS/Realme Recents popup only triggers when paired with a sibling Recents menu item
    private val RECENTS_MANAGE_TOKENS = listOf(
        "ادارة",
        "manage"
    )

    private val RECENTS_MENU_SIBLING_TOKENS = listOf(
        "تقسيم الشاشة",
        "نافذة عائمة",
        "نوافذ مرنة",
        "معلومات التطبيق",
        "ايقاف اجباري",
        "split screen",
        "floating window",
        "flexible windows",
        "app info"
    )

    // Dedicated Recents lock-menu action viewIds (popup menu buttons across MIUI, ColorOS, One UI)
    private val LAUNCHER_LOCK_MENU_VIEW_IDS = listOf(
        "menu_item_lock",
        "task_lock",
        "recents_lock",
        "btn_lock",
        "keep_open",
        "lock_task",
        "task_view_lock",
        "action_lock"
    )

    // Ambiguous lock icon viewIds that can also appear as static locked-state badges on Recents cards;
    // require clickability so casual Recents scrolling past a locked Hisn card never triggers a false positive.
    private val LAUNCHER_CLICKABLE_LOCK_VIEW_IDS = listOf(
        "iv_lock",
        "lock_icon",
        "img_lock",
        "icon_lock"
    )

    // OEM Security Center / Phone Manager screens that control locked apps or background killing (normalized)
    private val SECURITY_SCREEN_MARKERS = listOf(
        "التطبيقات المؤمنة",
        "تامين التطبيقات",
        "ادارة التطبيقات المقفلة",
        "قفل التطبيقات",
        "التطبيقات المقفلة",
        "التجميد السريع للتطبيقات",
        "تعزيز السرعة",
        "التشغيل التلقائي",
        "تشغيل التطبيق",
        "ادارة التطبيقات في الخلفية",
        "حدود استخدام الخلفية",
        "تطبيقات السكون",
        "locked apps",
        "lock apps",
        "app quick freeze",
        "boost speed",
        "autostart",
        "auto-launch",
        "app launch",
        "background power",
        "background usage limits",
        "never auto sleeping",
        "memory cleanup"
    )

    fun evaluate(
        packageName: String,
        isDefaultLauncher: Boolean,
        nodes: List<GuardNodeSnapshot>,
        recentHisnAnchorActive: Boolean = false,
        screenWidthPx: Int = 0
    ): RecentsGuardMatchResult {
        if (packageName.isBlank() || nodes.isEmpty()) {
            return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
        }

        val isOemSecurity = RecentsLockGuardPackages.isSecurityOrSettingsPackage(packageName)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(packageName, isDefaultLauncher)
        if (!isOemSecurity && !isLauncherOrSysUi) {
            return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
        }

        var hasHisnAnchor = recentHisnAnchorActive
        var matchedUnlockSignal: String? = null
        var matchedManageSignal: String? = null
        var matchedSiblingMenuSignal: String? = null
        var matchedSecurityMarker: String? = null

        for (node in nodes) {
            val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
            val viewId = node.viewIdResourceName.lowercase()

            if (!hasHisnAnchor && containsAny(combinedText, HISN_ANCHORS)) {
                val anchorValid = isOemSecurity ||
                    (node.isInActiveWindow && isNodeCenteredHorizontally(node, screenWidthPx))
                if (anchorValid) {
                    hasHisnAnchor = true
                }
            }

            if (isLauncherOrSysUi) {
                if (matchedUnlockSignal == null) {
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
                if (matchedManageSignal == null) {
                    val manageHit = firstMatch(combinedText, RECENTS_MANAGE_TOKENS)
                    if (manageHit != null) {
                        matchedManageSignal = "manage:$manageHit"
                    }
                }
                if (matchedSiblingMenuSignal == null) {
                    val siblingHit = firstMatch(combinedText, RECENTS_MENU_SIBLING_TOKENS)
                    if (siblingHit != null) {
                        matchedSiblingMenuSignal = siblingHit
                    }
                }
            }

            if ((isOemSecurity || isLauncherOrSysUi) && matchedSecurityMarker == null) {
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
            if (hasHisnAnchor && isLauncherOrSysUi && matchedManageSignal != null && matchedSiblingMenuSignal != null) {
                return RecentsGuardMatchResult(
                    matchType = RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU,
                    matchedSignal = "$matchedManageSignal+$matchedSiblingMenuSignal"
                )
            }
            if (hasHisnAnchor && (isOemSecurity || isLauncherOrSysUi) && matchedSecurityMarker != null) {
                return RecentsGuardMatchResult(
                    matchType = RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER,
                    matchedSignal = matchedSecurityMarker
                )
            }
        }

        return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
    }

    /**
     * Returns true if [nodes] contain a Hisn anchor that is horizontally centered (or has unknown bounds),
     * preventing peeking neighboring Recents cards from falsely refreshing the anchor TTL.
     */
    fun containsHisnAnchor(nodes: List<GuardNodeSnapshot>, screenWidthPx: Int = 0): Boolean {
        for (node in nodes) {
            if (!node.isInActiveWindow) continue
            val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
            if (containsAny(combinedText, HISN_ANCHORS) && isNodeCenteredHorizontally(node, screenWidthPx)) {
                return true
            }
        }
        return false
    }

    internal fun isNodeCenteredHorizontally(node: GuardNodeSnapshot, screenWidthPx: Int): Boolean {
        if (screenWidthPx <= 0 || node.centerX < 0) return true
        val minX = (screenWidthPx * CENTER_BAND_MIN_PERCENT) / 100
        val maxX = (screenWidthPx * CENTER_BAND_MAX_PERCENT) / 100
        return node.centerX in minX..maxX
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

    private const val CENTER_BAND_MIN_PERCENT = 15
    private const val CENTER_BAND_MAX_PERCENT = 85
}
