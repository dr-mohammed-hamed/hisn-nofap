package com.drmohammed.antiporn.ui.control.gate.model

import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import java.util.Calendar

enum class SelfControlLockType(
    val storageKey: String,
    val isInteractive: Boolean,
    val supportsEmergencyDelay: Boolean
) {
    TIME_LOCK_VAULT("time_lock_vault", isInteractive = false, supportsEmergencyDelay = false),
    DELAYED_UNLOCK("delayed_unlock", isInteractive = false, supportsEmergencyDelay = false),
    WILLPOWER_WINDOW("willpower_window", isInteractive = false, supportsEmergencyDelay = false),
    CHARGER("charger", isInteractive = false, supportsEmergencyDelay = false),
    MOTIVATIONAL_PARAGRAPH("motivational_paragraph", isInteractive = true, supportsEmergencyDelay = false),
    RANDOM_SECRET_CODE("random_secret_code", isInteractive = true, supportsEmergencyDelay = true),
    NFC_TAG("nfc_tag", isInteractive = true, supportsEmergencyDelay = true),
    QR_CODE("qr_code", isInteractive = true, supportsEmergencyDelay = true),
    GUARDIAN_APPROVAL("guardian_approval", isInteractive = false, supportsEmergencyDelay = false);

    companion object {
        fun fromKey(raw: String?): SelfControlLockType? =
            entries.firstOrNull { it.storageKey == raw }
    }
}

enum class GuardianTargetLockMode(val wireValue: String) {
    APPROVAL_REQUIRED("approval"),
    HARD_LOCKED("hard");

    companion object {
        fun fromWireValue(raw: String?): GuardianTargetLockMode? =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) }
    }
}

object GuardianApprovalBounds {
    const val READY_WINDOW_MS = 2 * 60 * 60_000L // 2 hours
    const val MAX_LOCKED_TARGETS = 100
    const val MAX_CONSUMED_NONCES = 200
}

enum class LockCombinationMode(val storageKey: String) {
    ALL_REQUIRED("and"),
    ANY_ONE("or");

    companion object {
        fun fromKey(raw: String?): LockCombinationMode =
            entries.firstOrNull { it.storageKey == raw } ?: ALL_REQUIRED
    }
}

sealed interface UnlockSessionPolicy {
    /** Default active policy: every protected action requires a fresh unlock. */
    data object SingleAction : UnlockSessionPolicy

    /** Architecture-ready for future timed unlock sessions without refactoring call sites. */
    data class TimedWindow(val durationMs: Long) : UnlockSessionPolicy
}

data class WillpowerWindowConfig(
    val allowedDays: Set<Int> = ALL_DAYS,
    val startMinuteOfDay: Int = 12 * 60,
    val endMinuteOfDay: Int = 13 * 60
) {
    companion object {
        val ALL_DAYS: Set<Int> = setOf(
            Calendar.SUNDAY,
            Calendar.MONDAY,
            Calendar.TUESDAY,
            Calendar.WEDNESDAY,
            Calendar.THURSDAY,
            Calendar.FRIDAY,
            Calendar.SATURDAY
        )
    }
}

data class TimeLockVaultConfig(
    val unlockAtTrustedMs: Long = 0L,
    val startedAtElapsedMs: Long = 0L,
    val durationMs: Long = 0L,
    val isOfflineMonotonic: Boolean = false,
    val accumulatedElapsedMs: Long = 0L
) {
    val isConfigured: Boolean
        get() = durationMs > 0L && (unlockAtTrustedMs > 0L || startedAtElapsedMs > 0L || accumulatedElapsedMs > 0L)
}

object EmergencyDelayBounds {
    const val MIN_HOURS = 12
    const val MAX_HOURS = 720 // 30 days (1 month)
    const val DEFAULT_HOURS = 24
    val PRESET_HOURS: List<Int> = listOf(12, 24, 48, 72, 168, 336, 720)
}

object DelayedUnlockBounds {
    const val MIN_HOURS = 1
    const val MAX_HOURS = 168 // 7 days
    const val DEFAULT_HOURS = 24
    val PRESET_HOURS: List<Int> = listOf(1, 3, 6, 12, 24, 48, 72, 168)
}

data class DelayedUnlockConfig(
    val delayHours: Int = DelayedUnlockBounds.DEFAULT_HOURS,
    val requestedAtTrustedMs: Long = 0L,
    val requestedAtElapsedMs: Long = 0L,
    val accumulatedElapsedMs: Long = 0L,
    val isOfflineMonotonic: Boolean = false,
    val readyWindowExpiresAtElapsedMs: Long = 0L,
    val readyWindowExpiresAtTrustedMs: Long = 0L,
    val requestId: String = ""
) {
    val isPending: Boolean
        get() = requestedAtTrustedMs > 0L || requestedAtElapsedMs > 0L || accumulatedElapsedMs > 0L

    val isConfigured: Boolean
        get() = delayHours in DelayedUnlockBounds.MIN_HOURS..DelayedUnlockBounds.MAX_HOURS
}

enum class LockScope {
    PAGE,
    CONTROL
}

/**
 * Canonical identifier taxonomy for per-page (`page:*`) and per-control (`opt:*`) v3 lock targets.
 */
object LockTargetIds {
    // Pages (10)
    const val PAGE_WEB_FILTER = "page:web_filter"
    const val PAGE_HIDDEN_BROWSER = "page:hidden_browser"
    const val PAGE_CURFEW = "page:curfew"
    const val PAGE_FORTRESSES = "page:fortresses"
    const val PAGE_APP_MANAGER = "page:app_manager"
    const val PAGE_APP_GROUPS = "page:app_groups"
    const val PAGE_WAQFA = "page:waqfa"
    const val PAGE_WORD_SHIELD = "page:word_shield"
    const val PAGE_PAGE_SHIELD = "page:page_shield"
    const val PAGE_OTHER_SETTINGS = "page:other_settings"

    val ALL_PAGES: List<String> = listOf(
        PAGE_WEB_FILTER,
        PAGE_HIDDEN_BROWSER,
        PAGE_CURFEW,
        PAGE_FORTRESSES,
        PAGE_APP_MANAGER,
        PAGE_APP_GROUPS,
        PAGE_WAQFA,
        PAGE_WORD_SHIELD,
        PAGE_PAGE_SHIELD,
        PAGE_OTHER_SETTINGS
    )

    // Web Filter (10)
    const val WEB_DNS = "opt:web_dns"
    const val WEB_SITE_MODE = "opt:web_site_mode"
    const val WEB_SITE_RULES = "opt:web_site_rules"
    const val WEB_EXTERNAL_VPN = "opt:web_external_vpn"
    const val WEB_INCOGNITO = "opt:web_incognito"
    const val WEB_YOUTUBE_RESTRICTED = "opt:web_youtube_restricted"
    const val WEB_FORCE_GOOGLE = "opt:web_force_google"
    const val WEB_FULL_SYSTEM = "opt:web_full_system"
    const val WEB_BLOCK_ADS = "opt:web_block_ads"
    const val WEB_LOCAL_VPN_FALLBACK = "opt:web_local_vpn_fallback"

    // Curfew (7)
    const val CURFEW_MASTER = "opt:curfew_master"
    const val CURFEW_SCHEDULE = "opt:curfew_schedule"
    const val CURFEW_WEEKEND = "opt:curfew_weekend"
    const val CURFEW_APP_MODE = "opt:curfew_app_mode"
    const val CURFEW_INTERNET_KILL = "opt:curfew_internet_kill"
    const val CURFEW_APPS = "opt:curfew_apps"
    const val CURFEW_EARLY_UNLOCK = "opt:curfew_early_unlock"

    // Fortresses
    const val FORTRESS_EMERGENCY = "opt:fortress:emergency"
    const val FORTRESS_EARLY_UNLOCK = "opt:fortress_early_unlock"
    fun fortress(id: String): String = "opt:fortress:$id"

    // Apps & Groups
    const val APP_NEW_INSTALLS = "opt:app_new_installs"
    const val APP_UNFREEZE_GLOBAL = "opt:app_unfreeze_global"
    const val APP_SESSION_COOLDOWN = "opt:app_session_cooldown"
    fun appGroup(id: String): String = "opt:app_group:$id"
    fun appFreeze247(pkg: String): String = "opt:app:$pkg:freeze_247"
    fun appDailyTimer(pkg: String): String = "opt:app:$pkg:daily_timer"
    fun appSessionLimit(pkg: String): String = "opt:app:$pkg:session_limit"
    fun appSchedule(pkg: String): String = "opt:app:$pkg:schedule"
    fun appCurfewAllow(pkg: String): String = "opt:app:$pkg:curfew_allow"
    fun appProtect(pkg: String): String = "opt:app:$pkg:protect"

    // Waqfa (8)
    const val WAQFA_MASTER = "opt:waqfa_master"
    const val WAQFA_APPS = "opt:waqfa_apps"
    const val WAQFA_PAUSE_MODE = "opt:waqfa_pause_mode"
    const val WAQFA_PROGRESSIVE_DELAY = "opt:waqfa_progressive_delay"
    const val WAQFA_REASON_REQUIRED = "opt:waqfa_reason_required"
    const val WAQFA_CUSTOM_DURATION = "opt:waqfa_custom_duration"
    const val WAQFA_OPEN_SESSION = "opt:waqfa_open_session"
    const val WAQFA_REACTION_COOLDOWN = "opt:waqfa_reaction_cooldown"

    // Hidden Browser (3)
    const val HB_MASTER = "opt:hb_master"
    const val HB_APPS = "opt:hb_apps"
    const val HB_REACTION = "opt:hb_reaction"

    // Word Shield (4)
    const val WS_MASTER = "opt:ws_master"
    const val WS_WORDS = "opt:ws_words"
    const val WS_REACTION = "opt:ws_reaction"
    const val WS_SCOPE = "opt:ws_scope"

    // Other Settings (7)
    const val OTHER_DATETIME = "opt:other_datetime"
    const val OTHER_TIMEZONE = "opt:other_timezone"
    const val OTHER_CLEAR_DATA = "opt:other_clear_data"
    const val OTHER_DUAL_APPS = "opt:other_dual_apps"
    const val OTHER_TETHERING = "opt:other_tethering"
    const val OTHER_KEEP_ALIVE = "opt:other_keep_alive"
    const val OTHER_RECENTS_GUARD = "opt:other_recents_guard"

    fun scopeOf(targetId: String): LockScope =
        if (targetId.startsWith("page:")) LockScope.PAGE else LockScope.CONTROL

    fun pageTargetForSection(section: SelfControlSection): String? = when (section) {
        SelfControlSection.WEB_FILTER -> PAGE_WEB_FILTER
        SelfControlSection.HIDDEN_BROWSER_SHIELD -> PAGE_HIDDEN_BROWSER
        SelfControlSection.CURFEW -> PAGE_CURFEW
        SelfControlSection.FORTRESSES -> PAGE_FORTRESSES
        SelfControlSection.APP_MANAGER -> PAGE_APP_MANAGER
        SelfControlSection.APP_GROUPS -> PAGE_APP_GROUPS
        SelfControlSection.WAQFA -> PAGE_WAQFA
        SelfControlSection.WORD_SHIELD -> PAGE_WORD_SHIELD
        SelfControlSection.PAGE_SHIELD -> PAGE_PAGE_SHIELD
        SelfControlSection.OTHER_SETTINGS -> PAGE_OTHER_SETTINGS
        SelfControlSection.NEW_APPS -> APP_NEW_INSTALLS
        SelfControlSection.FORTRESS_UNLOCK -> FORTRESS_EARLY_UNLOCK
        SelfControlSection.GENERAL,
        SelfControlSection.LOCK_SETTINGS -> null
    }

    /**
     * Suggests companion controls that close known bypass loopholes when [targetId] is locked.
     */
    fun advisoryLoopholeTargetsFor(targetId: String): List<String> = when (targetId) {
        WEB_DNS -> listOf(WEB_EXTERNAL_VPN, APP_NEW_INSTALLS)
        WEB_SITE_RULES -> listOf(WEB_SITE_MODE, WEB_INCOGNITO)
        WEB_INCOGNITO -> listOf(HB_MASTER, APP_NEW_INSTALLS)
        CURFEW_MASTER -> listOf(CURFEW_SCHEDULE, CURFEW_EARLY_UNLOCK, OTHER_DATETIME)
        CURFEW_SCHEDULE -> listOf(OTHER_DATETIME, OTHER_TIMEZONE, CURFEW_EARLY_UNLOCK)
        FORTRESS_EMERGENCY -> listOf(FORTRESS_EARLY_UNLOCK, OTHER_DATETIME)
        OTHER_DATETIME -> listOf(OTHER_TIMEZONE)
        WAQFA_MASTER -> listOf(WAQFA_APPS, OTHER_CLEAR_DATA)
        WS_MASTER -> listOf(WS_WORDS, WS_SCOPE)
        HB_MASTER -> listOf(HB_APPS, APP_NEW_INSTALLS)
        else -> emptyList()
    }
}

data class TargetLockRule(
    val activeLocks: Set<SelfControlLockType> = emptySet(),
    val combinationMode: LockCombinationMode = LockCombinationMode.ALL_REQUIRED,
    val timeLockConfig: TimeLockVaultConfig? = null,
    val delayedUnlockConfig: DelayedUnlockConfig? = null,
    val customWillpowerConfig: WillpowerWindowConfig? = null
) {
    val isLocked: Boolean
        get() = activeLocks.isNotEmpty()
}

enum class LockBadgeState {
    UNLOCKED,
    LOCKED_STANDARD,
    LOCKED_TIMELOCK,
    DELAY_IDLE,
    DELAY_PENDING,
    DELAY_READY,
    EMERGENCY_PENDING,
    GUARDIAN_LOCKED,
    GUARDIAN_APPROVAL_IDLE,
    GUARDIAN_APPROVAL_PENDING,
    GUARDIAN_APPROVAL_READY,
    GUARDIAN_HARD_LOCKED
}
