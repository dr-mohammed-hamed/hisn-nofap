package com.drmohammed.antiporn.accessibility.guard

import java.util.Locale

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
    val centerY: Int = -1,
    val left: Int = -1,
    val right: Int = -1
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
    private val HISN_WORD_BOUNDARY_REGEX = Regex("(?<![\\p{L}\\p{N}_])(?:حصن|hisn)(?![\\p{L}\\p{N}_])")
    private val HISN_SUBSTRING_ANCHORS = listOf("antiporn", "com.drmohammed.antiporn")
    private val EXCLUDED_ANCHOR_PHRASES = listOf("حصن المسلم", "اذكار حصن", "hisn al", "hisnul", "حصن مسلم")
    private val UNLOCK_ACTION_TOKENS = listOf(
        "الغاء التامين", "فك التامين", "ازالة التامين", "الغاء القفل", "فك القفل",
        "ازالة القفل", "فتح القفل", "ايقاف الابقاء مفتوح", "ايقاف ابقاء التطبيق مفتوح",
        "عدم الابقاء مفتوح", "الغاء الابقاء مفتوح", "الغاء التثبيت في الخلفية", "فك التثبيت",
        "unlock app", "unlock", "unpin", "remove lock", "release lock",
        "stop keeping open", "don't keep open", "unprotect"
    )
    private val RECENTS_MANAGE_TOKENS = listOf("ادارة", "manage")
    private val RECENTS_MENU_SIBLING_TOKENS = listOf(
        "تقسيم الشاشة", "نافذة عائمة", "نوافذ مرنة", "معلومات التطبيق", "ايقاف اجباري",
        "split screen", "floating window", "flexible windows", "app info"
    )
    private val LAUNCHER_LOCK_MENU_VIEW_IDS = listOf("menu_item_lock", "btn_lock", "action_lock")
    private val RECENTS_MENU_SIBLING_VIEW_IDS = listOf(
        "menu_item_multi_window", "menu_item_app_info", "menu_item_split", "menu_item_small_window"
    )
    private val LAUNCHER_CLICKABLE_LOCK_VIEW_IDS = listOf(
        "iv_lock", "lock_icon", "img_lock", "icon_lock", "task_lock",
        "recents_lock", "keep_open", "lock_task", "task_view_lock"
    )
    private val LAUNCHER_HOSTED_LOCK_MANAGER_MARKERS = listOf(
        "التطبيقات المؤمنة", "تامين التطبيقات", "ادارة التطبيقات المقفلة", "locked apps"
    )
    private val SECURITY_SCREEN_MARKERS = listOf(
        "التطبيقات المؤمنة", "تامين التطبيقات", "ادارة التطبيقات المقفلة", "قفل التطبيقات",
        "التطبيقات المقفلة", "التجميد السريع للتطبيقات", "تعزيز السرعة", "التشغيل التلقائي",
        "تشغيل التطبيق", "ادارة التطبيقات في الخلفية", "حدود استخدام الخلفية", "تطبيقات السكون",
        "locked apps", "lock apps", "app quick freeze", "boost speed", "autostart",
        "auto-launch", "app launch", "background power", "background usage limits",
        "never auto sleeping", "memory cleanup"
    )
    private val SETTINGS_STRICT_LOCK_MARKERS = listOf(
        "التطبيقات المؤمنة", "تامين التطبيقات", "ادارة التطبيقات المقفلة",
        "التجميد السريع للتطبيقات", "locked apps", "app quick freeze"
    )
    private val SAFE_ACCESSIBILITY_SETTINGS_MARKERS = listOf(
        "امكانية الوصول", "الخدمات التي تم تنزيلها", "التطبيقات التي تم تنزيلها", "استخدام الخدمة",
        "accessibility", "downloaded apps", "downloaded services", "installed services", "use service"
    )

    fun evaluate(
        packageName: String,
        isDefaultLauncher: Boolean,
        nodes: List<GuardNodeSnapshot>,
        recentHisnAnchorActive: Boolean = false,
        screenWidthPx: Int = 0,
        isClickEvent: Boolean = false
    ): RecentsGuardMatchResult {
        if (packageName.isBlank() || nodes.isEmpty()) {
            return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
        }

        val isOemSecurity = RecentsLockGuardPackages.isSecurityOrSettingsPackage(packageName)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(packageName, isDefaultLauncher)
        if (!isOemSecurity && !isLauncherOrSysUi) {
            return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
        }

        if (packageName == RecentsLockGuardPackages.SETTINGS_PACKAGE) {
            for (node in nodes) {
                val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
                if (containsAny(combinedText, SAFE_ACCESSIBILITY_SETTINGS_MARKERS)) {
                    return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
                }
            }
        }

        val isLauncherHostedLockManagerCandidate =
            !isOemSecurity && isLauncherOrSysUi && packageName != RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
        val canMatchOemSecurity = isOemSecurity || isLauncherHostedLockManagerCandidate

        var hasHisnAnchor = recentHisnAnchorActive
        var matchedUnlockSignal: String? = null
        var matchedManageSignal: String? = null
        var matchedSiblingMenuSignal: String? = null
        var matchedSecurityMarker: String? = null

        for (node in nodes) {
            val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
            val viewId = node.viewIdResourceName.lowercase(Locale.ROOT)

            if (!hasHisnAnchor && node.isInActiveWindow && matchesHisnAnchor(combinedText)) {
                val anchorValid = isOemSecurity || isNodeCenteredHorizontally(node, screenWidthPx)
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
                        } else if (isClickEvent && node.isClickable) {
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

            if (canMatchOemSecurity && matchedSecurityMarker == null) {
                val markers = when {
                    packageName == RecentsLockGuardPackages.SETTINGS_PACKAGE -> SETTINGS_STRICT_LOCK_MARKERS
                    isOemSecurity -> SECURITY_SCREEN_MARKERS
                    else -> LAUNCHER_HOSTED_LOCK_MANAGER_MARKERS
                }
                val markerHit = firstMatch(combinedText, markers)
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
            if (hasHisnAnchor && canMatchOemSecurity && matchedSecurityMarker != null) {
                return RecentsGuardMatchResult(
                    matchType = RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER,
                    matchedSignal = matchedSecurityMarker
                )
            }
        }

        return RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
    }

    /**
     * Returns true if [text] or [contentDescription] matches a normalized Hisn anchor token.
     */
    fun isPotentialHisnAnchor(text: String, contentDescription: String): Boolean {
        val combinedText = buildNormalizedLabel(text, contentDescription)
        return matchesHisnAnchor(combinedText)
    }

    /**
     * Returns true if [nodes] contain any unlock action, Recents menu item, or OEM security marker
     * that warrants inspecting background application windows for the target card.
     */
    fun hasUnlockOrMenuSignal(nodes: List<GuardNodeSnapshot>): Boolean {
        for (node in nodes) {
            val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
            val viewId = node.viewIdResourceName.lowercase(Locale.ROOT)
            if (firstMatch(combinedText, UNLOCK_ACTION_TOKENS) != null ||
                firstMatch(viewId, LAUNCHER_LOCK_MENU_VIEW_IDS) != null ||
                firstMatch(viewId, RECENTS_MENU_SIBLING_VIEW_IDS) != null ||
                (node.isClickable && firstMatch(viewId, LAUNCHER_CLICKABLE_LOCK_VIEW_IDS) != null) ||
                firstMatch(combinedText, RECENTS_MANAGE_TOKENS) != null ||
                firstMatch(combinedText, RECENTS_MENU_SIBLING_TOKENS) != null ||
                firstMatch(combinedText, SECURITY_SCREEN_MARKERS) != null
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Returns true if [nodes] contain a Recents card action menu signal (unlock token, lock or
     * sibling menu button ID, or menu sibling label), excluding always-visible card lock icons
     * and generic OEM security screen markers.
     */
    fun hasOpenRecentsMenuSignal(nodes: List<GuardNodeSnapshot>): Boolean {
        for (node in nodes) {
            val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
            val viewId = node.viewIdResourceName.lowercase(Locale.ROOT)
            if (firstMatch(combinedText, UNLOCK_ACTION_TOKENS) != null ||
                firstMatch(viewId, LAUNCHER_LOCK_MENU_VIEW_IDS) != null ||
                firstMatch(viewId, RECENTS_MENU_SIBLING_VIEW_IDS) != null ||
                firstMatch(combinedText, RECENTS_MENU_SIBLING_TOKENS) != null
            ) {
                return true
            }
        }
        return false
    }

    private val RECENTS_CONTEXT_CLASS_MARKERS = listOf(
        "recents", "overview", "task", "popup", "menu", "dialog", "bottomsheet"
    )
    private val RECENTS_CONTEXT_VIEW_ID_MARKERS = listOf(
        "overview_panel", "recents_view", "recents_container", "recents_panel",
        "clear_all", "btn_clear", "clearanimview", "clear_anim_view",
        "task_view", "task_stack", "small_window", "recent_menu", "recent_card", "recent_task",
        "menu_item_lock", "menu_item_multi_window", "menu_item_app_info",
        "menu_button", "snapshot"
    )
    private val RECENTS_CHROME_PAIR_MARKERS = listOf(
        "النوافذ المنبثقة", "floating windows", "مسح الكل", "حذف الكل", "clear all",
        "التنظيف العميق", "deep clean", "فحص الحماية", "security scan"
    )

    fun isRecentsOrPopupContext(
        packageName: String,
        className: String,
        nodes: List<GuardNodeSnapshot>
    ): Boolean {
        if (packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE) return true
        val lowerClass = className.lowercase(Locale.ROOT)
        if (RECENTS_CONTEXT_CLASS_MARKERS.any { lowerClass.contains(it) }) return true
        val matchedChrome = HashSet<String>(4)
        for (node in nodes) {
            val viewId = node.viewIdResourceName.lowercase(Locale.ROOT)
            if (viewId.isNotBlank() && RECENTS_CONTEXT_VIEW_ID_MARKERS.any { viewId.contains(it) }) {
                return true
            }
            if (matchedChrome.size < 2) {
                val normalized = buildNormalizedLabel(node.text, node.contentDescription)
                if (normalized.isNotBlank()) {
                    for (marker in RECENTS_CHROME_PAIR_MARKERS) {
                        if (normalized.contains(marker)) {
                            matchedChrome.add(marker)
                            if (matchedChrome.size >= 2) return true
                        }
                    }
                }
            }
        }
        return hasUnlockOrMenuSignal(nodes)
    }

    /**
     * Returns true if [nodes] contain a Hisn anchor that is horizontally centered (or has unknown bounds),
     * preventing peeking neighboring Recents cards from falsely refreshing the anchor TTL.
     */
    fun containsHisnAnchor(nodes: List<GuardNodeSnapshot>, screenWidthPx: Int = 0): Boolean {
        for (node in nodes) {
            if (!node.isInActiveWindow) continue
            val combinedText = buildNormalizedLabel(node.text, node.contentDescription)
            if (matchesHisnAnchor(combinedText) && isNodeCenteredHorizontally(node, screenWidthPx)) {
                return true
            }
        }
        return false
    }

    internal fun isNodeCenteredHorizontally(node: GuardNodeSnapshot, screenWidthPx: Int): Boolean {
        if (screenWidthPx <= 0) return true
        val minX = (screenWidthPx * CENTER_BAND_MIN_PERCENT) / 100
        val maxX = (screenWidthPx * CENTER_BAND_MAX_PERCENT) / 100
        if (node.right > node.left) {
            if (node.left < 0 || node.right > screenWidthPx) return false
            val edgeSliverPx = (screenWidthPx * PEEK_EDGE_SLIVER_PERCENT) / 100
            if (node.right <= edgeSliverPx || node.left >= screenWidthPx - edgeSliverPx) return false
            val edgeAbutPx = (screenWidthPx * PEEK_EDGE_ABUT_PERCENT) / 100
            val effectiveCenterX = if (node.centerX >= 0) node.centerX else (node.left + node.right) / 2
            if ((node.left <= edgeAbutPx && effectiveCenterX < minX) ||
                (node.right >= screenWidthPx - edgeAbutPx && effectiveCenterX > maxX)
            ) {
                return false
            }
            return true
        }
        if (node.centerX < 0) return true
        return node.centerX in minX..maxX
    }

    internal fun buildNormalizedLabel(text: String, contentDescription: String): String {
        val raw = when {
            text.isBlank() -> contentDescription
            contentDescription.isBlank() -> text
            else -> "$text $contentDescription"
        }
        if (raw.isBlank()) return ""
        val withoutDiacritics = ARABIC_DIACRITICS_REGEX.replace(raw.trim().lowercase(Locale.ROOT), "")
        return withoutDiacritics
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
    }

    internal fun matchesHisnAnchor(normalizedLabel: String): Boolean {
        if (normalizedLabel.isBlank() || normalizedLabel.length > MAX_ANCHOR_LABEL_LENGTH) {
            return false
        }
        if (EXCLUDED_ANCHOR_PHRASES.any { normalizedLabel.contains(it) }) {
            return false
        }
        if (HISN_WORD_BOUNDARY_REGEX.containsMatchIn(normalizedLabel)) {
            return true
        }
        return HISN_SUBSTRING_ANCHORS.any { normalizedLabel.contains(it) }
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

    private const val MAX_ANCHOR_LABEL_LENGTH = 48
    private const val CENTER_BAND_MIN_PERCENT = 15
    private const val CENTER_BAND_MAX_PERCENT = 85
    private const val PEEK_EDGE_SLIVER_PERCENT = 5
    private const val PEEK_EDGE_ABUT_PERCENT = 4
}
