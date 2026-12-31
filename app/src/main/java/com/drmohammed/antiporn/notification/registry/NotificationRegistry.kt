package com.drmohammed.antiporn.notification.registry

/**
 * Centralized Single-Source-of-Truth for all Android Notification Channels,
 * Foreground Service IDs, and Event Notification IDs.
 *
 * Guarantees zero ID collision across disparate foreground services
 * (specifically resolving Curfew VPN vs AI MediaProjection collision).
 */
object NotificationRegistry {

    // ==========================================
    // Notification Channel Identifiers
    // ==========================================

    /** Legacy persistent background watchdog channel (deleted upon HisnDeviceAdminService binding). */
    const val CHANNEL_ID_WATCHDOG = "antiporn_watchdog"

    /** Legacy IMPORTANCE_LOW watchdog fallback channel (deleted on v2 migration). */
    const val LEGACY_CHANNEL_ID_WATCHDOG_FALLBACK = "antiporn_watchdog_fallback"

    /** Legacy IMPORTANCE_LOW protection VPN channel (deleted on v2 migration). */
    const val LEGACY_CHANNEL_ID_PROTECTION_VPN = "antiporn_curfew_vpn"

    /** Silent-but-visible (IMPORTANCE_DEFAULT, no sound/vibration) watchdog keep-alive/fallback channel. */
    const val CHANNEL_ID_WATCHDOG_FALLBACK = "antiporn_watchdog_fallback_v2"

    /** Silent-but-visible (IMPORTANCE_DEFAULT, no sound/vibration) persistent protection and curfew VPN channel. */
    const val CHANNEL_ID_PROTECTION_VPN = "antiporn_curfew_vpn_v2"

    /** Low-priority persistent Modesty AI media projection channel. */
    const val CHANNEL_ID_AI = "antiporn_ai_channel"

    /** Low-priority OTA self-update progress and status channel. */
    const val CHANNEL_ID_OTA = "antiporn_ota_updates"

    /** High-priority alert channel for curfew warnings, approvals, and guardian requests. */
    const val CHANNEL_ID_PROTECTION_EVENTS = "antiporn_protection_events"

    /** High-priority alert channel for security tampering and system protection violations. */
    const val CHANNEL_ID_CRITICAL_ALERTS = "antiporn_critical_alerts"

    /** High-priority interactive channel for wireless ADB pairing and DO provisioning. */
    const val CHANNEL_ID_PAIRING = "anti_porn_pairing_channel"

    /** Low-priority silent channel for the optional floating Activation Coach bubble. */
    const val CHANNEL_ID_ACTIVATION_COACH = "antiporn_activation_coach"

    /** Low-priority persistent live countdown channel for active Waqfa sessions. */
    const val CHANNEL_ID_WAQFA_ONGOING = "antiporn_waqfa_ongoing"

    /** Silent informational channel without sound or vibration. */
    const val CHANNEL_ID_INFO_QUIET = "antiporn_info_quiet"

    /** High-priority channel for developer broadcast announcements and important notices. */
    const val CHANNEL_ID_ANNOUNCEMENTS = "antiporn_announcements"

    /** Default-priority channel for ward self-control policy modification alerts. */
    const val CHANNEL_ID_WARD_SELF_CONTROL = "antiporn_ward_self_control"

    // ==========================================
    // Foreground Service Notification Identifiers (Unique per service)
    // ==========================================

    /** DnsWatchdogService ongoing foreground service ID. */
    const val FGS_WATCHDOG_ID = 1001

    /** CurfewBlackholeVpnService ongoing foreground service ID. */
    const val FGS_CURFEW_VPN_ID = 2001

    /** ScreenAiProjectionService ongoing foreground service ID (replaces conflicting 2001). */
    const val FGS_AI_PROJECTION_ID = 3001

    /** OtaNotificationManager download and install ongoing progress notification ID. */
    const val OTA_PROGRESS_ID = 4001

    /** AdbPairingNotificationService ongoing pairing radar notification ID. */
    const val ADB_PAIRING_ID = 5001

    /** Legacy overlay coach notification ID (kept reserved to avoid ID reuse). */
    const val FGS_ACTIVATION_COACH_OVERLAY_ID = 5101

    /** CoachScreenCaptureService ongoing one-shot screen capture session notification ID. */
    const val FGS_ACTIVATION_COACH_CAPTURE_ID = 5102

    // ==========================================
    // Dynamic Event Notification Identifiers
    // ==========================================

    /** Nap ended notification ID. */
    const val EVENT_NAP_ENDED_ID = 2002

    /** 15-minute advance warning before curfew start notification ID. */
    const val EVENT_CURFEW_PRE_WARNING_ID = 2003

    /** Curfew morning wakeup notification ID. */
    const val EVENT_CURFEW_ENDED_ID = 2004

    /** Curfew start notification ID. */
    const val EVENT_CURFEW_STARTED_ID = 2005

    /** Nap start notification ID. */
    const val EVENT_NAP_STARTED_ID = 2006

    /** System security and DNS/Time tampering alert notification ID. */
    const val EVENT_SYSTEM_TAMPER_ID = 7001

    /** Guardian alert notification ID (new pending approval or emergency breakout). */
    const val EVENT_GUARDIAN_REQUEST_ID = 8001

    /** Ward request alert notification ID. */
    const val EVENT_WARD_REQUEST_ID = 8002

    /** Approval decision notification ID. */
    const val EVENT_APPROVAL_DECISION_ID = 8003

    /** Emergency breakout request notification ID. */
    const val EVENT_BREAKOUT_REQUEST_ID = 8004

    /** Guardian notification ID confirming ward Device Owner teardown completed. */
    const val EVENT_GUARDIAN_TEARDOWN_COMPLETED_ID = 8005

    /** Ward notification ID confirming Device Owner teardown completed by guardian. */
    const val EVENT_WARD_TEARDOWN_COMPLETED_ID = 8006

    /** Ward self-control policy modification alert notification ID. */
    const val EVENT_SELF_CONTROL_ALERT_ID = 8500

    /** Base ID for Guardian alert when a ward initiates self-control lock emergency recovery. */
    const val EVENT_WARD_LOCK_EMERGENCY_ID = 8200

    /** Modesty AI violation detection notification ID. */
    const val EVENT_AI_DETECTION_ID = 3002

    /** OTA update completion or failure notification ID. */
    const val EVENT_OTA_FAILED_ID = 4002

    /** Interactive tap-to-install notification when silent OTA requires user confirmation or OEM fallback. */
    const val EVENT_OTA_ACTION_REQUIRED_ID = 4003

    /** Ongoing live Waqfa session countdown notification ID. */
    const val NOTIF_WAQFA_ONGOING_ID = 6001

    /** Pre-timeout 60-second warning notification ID. */
    const val NOTIF_WAQFA_WARNING_ID = 6002

    /** Base ID for per-app Waqfa cooldown notifications. */
    const val NOTIF_WAQFA_COOLDOWN_BASE_ID = 6100

    /** Page Shield freeze started event notification ID. */
    const val EVENT_PAGE_SHIELD_FROZEN_ID = 9001

    /** Page Shield unfreeze event notification ID. */
    const val EVENT_PAGE_SHIELD_UNFROZEN_ID = 9002

    /** Word Shield freeze started event notification ID. */
    const val EVENT_WORD_SHIELD_FROZEN_ID = 9003

    /** Word Shield unfreeze event notification ID. */
    const val EVENT_WORD_SHIELD_UNFROZEN_ID = 9004

    /** Hidden Browser Shield freeze started event notification ID. */
    const val EVENT_HIDDEN_BROWSER_FROZEN_ID = 9005

    /** Hidden Browser Shield unfreeze event notification ID. */
    const val EVENT_HIDDEN_BROWSER_UNFROZEN_ID = 9006

    /** Base ID for per-app daily quota warning notifications (5m / 1m). */
    const val NOTIF_APP_TIMER_WARN_BASE_ID = 9200

    /** Base ID for per-app daily quota exhausted freeze notifications. */
    const val EVENT_APP_TIMER_FROZEN_BASE_ID = 9300

    /** Base ID for per-app daily quota reset/unfrozen notifications. */
    const val EVENT_APP_TIMER_UNFROZEN_BASE_ID = 9400

    /** Notification ID alerting that daily timer tracking is paused (Accessibility & UsageStats missing). */
    const val EVENT_APP_TIMER_PAUSED_ID = 9501

    /** Base ID for per-app schedule block active notifications. */
    const val EVENT_APP_SCHEDULE_FROZEN_BASE_ID = 9600

    /** Base ID for per-app schedule block ended/unfrozen notifications. */
    const val EVENT_APP_SCHEDULE_UNFROZEN_BASE_ID = 9700

    /** Ongoing notification shown while Banking Cloak temporarily pauses Accessibility. */
    const val EVENT_BANKING_CLOAK_ACTIVE_ID = 9101

    /** High-priority prompt when Accessibility must be manually re-enabled after banking (QR OOBE / no WRITE_SECURE_SETTINGS). */
    const val EVENT_BANKING_MANUAL_RESTORE_ID = 9102

    /** High-priority prompt when a guardian-pushed policy requires Accessibility activation on the ward device. */
    const val EVENT_REMOTE_A11Y_REQUIRED_ID = 9103

    /** High-priority prompt when a guardian-pushed policy requires Usage Access permission on the ward device. */
    const val EVENT_REMOTE_USAGE_ACCESS_REQUIRED_ID = 9104

    /** High-priority recovery prompt when apps remain disabled after an interrupted freeze-based promotion. */
    const val EVENT_FREEZE_RECOVERY_ID = 9105

    /** High-priority prompt requesting one-time consent to activate Local DNS VPN fallback when Private DNS stalls. */
    const val EVENT_DNS_FALLBACK_CONSENT_ID = 9106

    /** High-priority alert when Android Data Saver or OEM data restriction blocks Hisn sockets (EACCES). */
    const val EVENT_DATA_SAVER_BLOCKED_ID = 9107

    /** High-priority 1-tap prompt to resume MediaProjection Vision Guard AI after a banking session (Android 11-13). */
    const val EVENT_BANKING_VISION_AI_RESUME_ID = 9108

    /** Base ID for broadcast announcement notifications. */
    const val EVENT_BROADCAST_ANNOUNCEMENT_BASE_ID = 9800

    // ==========================================
    // Provisioning PendingIntent Request Codes (Isolated from 1002 AI Resume)
    // ==========================================

    const val REQUEST_CODE_PAIRING_REPLY = 9901
    const val REQUEST_CODE_ACK_WIZARD = 9902
    const val REQUEST_CODE_PROVISIONING_SUCCESS = 9903
    const val REQUEST_CODE_BLOCKING_USERS = 9904
    const val REQUEST_CODE_PROVISIONING_FAILURE = 9905
    const val REQUEST_CODE_OEM_PERMISSION = 9906
    const val REQUEST_CODE_FREEZE_RECOVERY = 9907
    const val REQUEST_CODE_ACCOUNTS_BLOCKING = 9908
    const val REQUEST_CODE_DNS_FALLBACK_CONSENT = 9909
    const val REQUEST_CODE_OTA_USER_ACTION = 9910
    const val REQUEST_CODE_OTA_MANUAL_FALLBACK = 9911
    const val REQUEST_CODE_DATA_SAVER_SETTINGS = 9912
    const val REQUEST_CODE_BANKING_VISION_AI_RESUME = 9913
    const val REQUEST_CODE_PAIRING_REPLY_SILENT_UPGRADE = 9914
    const val REQUEST_CODE_DEV_OPTIONS_REVIEW = 9915
    const val REQUEST_CODE_BUSY_SILENT_UPGRADE = 9916
    const val REQUEST_CODE_REOPEN_SILENT_UPGRADE = 9917
    const val REQUEST_CODE_REOPEN_DEVICE_OWNER = 9918
    const val REQUEST_CODE_BUSY_DEVICE_OWNER = 9919
    const val REQUEST_CODE_PARTIAL_SUCCESS = 9920
    const val EVENT_DEV_OPTIONS_REVIEW_ID = 9109
    const val EVENT_STALE_PAIRING_REPLY_ID = 9110
    const val EVENT_PAIRING_TEST_HEADS_UP_ID = 9111
    const val EVENT_COACH_AI_REPLY_ID = 9112
    const val EVENT_PLUS_ACTIVATED_ID = 9113
    const val REQUEST_CODE_COACH_ASK_TEXT = 9921
    const val REQUEST_CODE_TEST_HEADS_UP = 9922
    const val REQUEST_CODE_REOPEN_PAIRING_PROMPT = 9923
    const val REQUEST_CODE_PAIRING_PROMPT_DISMISSED = 9924
    const val REQUEST_CODE_MANUAL_ENTRY_DEVICE_OWNER = 9925
    const val REQUEST_CODE_MANUAL_ENTRY_SILENT_UPGRADE = 9926
    const val REQUEST_CODE_CONNECT_RECOVERY_DEVICE_OWNER = 9927
    const val REQUEST_CODE_CONNECT_RECOVERY_SILENT_UPGRADE = 9928

    /** Base ID for Guardian alerts on pending per-option unlock requests (10000..10499). */
    const val EVENT_GUARDIAN_LOCK_UNLOCK_REQ_ID = 10000

    /** Base ID for Ward notifications on Guardian lock-unlock decisions (10500..10999). */
    const val EVENT_WARD_LOCK_UNLOCK_DECISION_ID = 10500

    /** Base ID for local alerts when a self-control Delayed Unlock countdown becomes Ready (11000..11499). */
    const val EVENT_DELAYED_UNLOCK_READY_BASE_ID = 11000

    /** Base ID for local alerts when an Emergency Recovery countdown completes (11500..11549). */
    const val EVENT_EMERGENCY_RECOVERY_READY_BASE_ID = 11500

}
