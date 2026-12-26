# Hisn (حِصْن) — Complete App Features & Architecture Map (`kb_features_map.md`)

> **Source of Truth:** Verified directly from `dr-mohammed-hamed/hisn-nofap` (`com.drmohammed.antiporn`, `v1.99.7-beta.7`, `versionCode = 67`, KB `v3`).  
> **Purpose:** Enables the Hisn AI Agent to explain any screen, shield, lock, or toggle accurately using the exact Arabic and English UI labels.

---

## 1. Main Navigation Structure (5 Bottom Tabs)

| Tab ID | Arabic Label | English Label | Main Purpose |
| :--- | :--- | :--- | :--- |
| `nav_home` | **الرئيسية** | Home | Protection health overview, Device Owner status (with localized Device Owner branding), **Client Network Health diagnosis card**, quick entry to DO Wizard (`ProvisioningWizardActivity`), Active Shields sheet (`ActiveShieldsBottomSheet`), Accessibility/Battery/Network animated visual guides, App Guide (`AppGuideActivity`), Telegram community link, and Notification Center. |
| `nav_assistant` | **الخادم / AI** *(tab label: **الخادم**)* | AI Assistant | In-app Hisn AI Assistant with multi-session history, **private chat mode** (in-memory only), automatic intent detection (with internal routing for `chat`, `urge`, `loophole_audit`, `do_setup`, `recovery_coach`), response preferences (`verbosity`, `tone`), local memory notes & cumulative summaries, and safe one-tap navigation chips. |
| `nav_self_control` | **الذاتي** | Self-Control | Organized into **4 clear groups** (matching Guardian control parity): Web & Network filter, Grouped Website Rules, Night Curfew, Fortresses (with **Kiosk / Full Power** mode), Local App Manager & System Apps Manager, Pending Apps, App Timers & Schedules, **Shared App Groups**, **Screen Time Analytics**, Waqfa, Page Shield, Word Shield, **Hidden Browser Shield**, **Multi-Lock Self-Control Gate** (9 lock types + per-option locks), and Other Settings. *(Can be partially or fully locked by an Accountability Partner.)* |
| `nav_accountability` | **الإشراف** | Accountability | Firebase-backed Cloud Accountability Hub (`AccountabilityFragment`). Pair with a trusted Guardian/Partner to approve new apps (`GuardianApprovalsHubActivity`), manage apps remotely (`RemoteAppManagerActivity`), control all Self-Control section permissions including lock settings (`GuardianSelfControlSettingsActivity`), run per-lock remote resets, inspect ward lock/capability telemetry, and approve deactivation/breakout. |
| `nav_settings` | **الإعدادات** | Settings | Modernized Material 3 Settings Hub with **in-settings Search (`ابحث في الإعدادات…`)** and **Theme Picker (`مظهر التطبيق`: تلقائي / فاتح / داكن)**. Includes Device Owner details, Cloud Google Account link, Device Name for partners, **Notification Settings (`إعدادات الإشعارات`)**, Banking Apps (`BankingAppsBottomSheet`), Screen Vision AI settings & sensitivity diagnostics, OTA Updates (`OtaRepository`), App Language (Arabic/English), Diagnostic Logs (`DiagnosticLogsBottomSheet`), Hisn Plus (`HisnPlusActivity`), and Device Owner Deactivation (`إلغاء حماية مالك الجهاز وحذف التطبيق`). |

---

## 2. Core Protection Shields (What Hisn Actually Does Under the Hood)

### 2.1 Device Owner & Anti-Tamper (`SystemTamperShield`)
Requires **Device Owner (DO)** activation. Automatically enforces OS-level restrictions:
- **Anti-Uninstall:** `setUninstallBlocked(com.drmohammed.antiporn, true)` — prevents uninstalling Hisn.
- **Safe Mode Block:** `DISALLOW_SAFE_BOOT`.
- **Factory Reset Block (Settings UI):** `DISALLOW_FACTORY_RESET` *(cannot block hardware Recovery Mode reset)*.
- **Multi-User & Profile Block:** `DISALLOW_ADD_USER`, `DISALLOW_USER_SWITCH`, `DISALLOW_ADD_MANAGED_PROFILE`, `no_add_clone_profile`, `DISALLOW_ADD_PRIVATE_PROFILE` (Android 15+ Private Space).
- **Optional Anti-Tamper Locks (in `الذاتي ← إعدادات إضافية` / `OtherSettingsActivity`):**
  - **قفل الوقت والتاريخ (`isDateTimeLocked`):** `DISALLOW_CONFIG_DATE_TIME` (prevents clock/timezone manipulation).
  - **منع مسح بيانات التطبيقات (`isClearAppDataAllowed = false`):** `DISALLOW_APPS_CONTROL` (blocks Clear Data / Force Stop).
  - **منع نقطة الاتصال (`isTetheringBlocked`):** `TetheringRestrictionHelper` (`DISALLOW_CONFIG_TETHERING` + `DISALLOW_WIFI_TETHERING` on Android 13+).
  - **التطبيقات المزدوجة (`isDualAppsAllowed`):** Controls Dual Apps / Clone profile handling (`XiaomiDualAppsHelper`).
  - **إظهار متجر Galaxy Store (`isGalaxyStoreVisible`):** Restores Galaxy Store on Samsung DO devices (`SamsungGalaxyStoreHelper` / KSP).
  - **البقاء نشطاً في الخلفية (`isBackgroundKeepAliveEnabled`):** Runs background keep-alive watchdog (`DnsWatchdogService` / `WatchdogOrchestrator`) for aggressive OEMs.
  - **حارس القفل في التطبيقات الحديثة (`isRecentsLockGuardEnabled`):** Guides and monitors Recents Lock status on aggressive OEMs.
- **Developer Safety Rule:** Hisn intentionally **NEVER** applies `DISALLOW_DEBUGGING_FEATURES` or `DISALLOW_CONFIG_DEVELOPER_OPTIONS` so users are never bricked out of ADB recovery.

### 2.2 Web, DNS, Browser & Network Filter (`WebFilterSettingsActivity` — `المواقع والشبكة`)
Combines multiple coordinated layers:
1. **Encrypted Private DNS (`DnsShield`):**
   - Enforces system-wide DNS-over-TLS (DoT) via DO (`setGlobalPrivateDnsModeSpecifiedHost`).
   - Verified presets in `DnsPickerBottomSheet`: **Cloudflare Family** (`family.cloudflare-dns.com`, default), **AdGuard Family**, **ControlD**, **CleanBrowsing Family**, and **Custom DoT** (validated live via `DnsFilteringValidator`).
   - Auto-healed by `DnsFastHealEngine` and `PrivateDnsDriftWatcher`.
2. **Local DNS-Only VPN Fallback & Full System Filtering:**
   - Local filtering DB (`hisn_dns_filter.bin`) + TCP RST on bypass ports (`853`, `443`, `53`) when system Private DNS is insufficient or custom domain blocking / SafeSearch VIP / ad blocking is enabled.
   - **الفلترة الشاملة للنظام (`isFullSystemFilteringEnabled`):** Gates **حجب الإعلانات (`isAdBlockingEnabled`)** so ad blocking operates cleanly across the whole device.
   - **وضع تقييد يوتيوب (`isYouTubeRestrictedModeEnabled`)** and **حجب تيليجرام ويب (`isTelegramWebBlocked`)**.
   - Hardened with `VpnSocketProtector`, `DataSaverGuard`, `SocketBlockClassifier`, and `VpnProcessResilienceGuard` for Xiaomi/low-RAM devices.
3. **External VPN Blocker (`VpnShield` — `isBlockExternalVpnEnabled`, ON by default):**
   - Enforces `DISALLOW_CONFIG_VPN` so no third-party VPN app can open a tunnel to bypass filtering.
4. **Managed Browser Restrictions (`BrowserShield`):**
   - Pushes Chromium Enterprise Policies (`setApplicationRestrictions`) to **Google Chrome (Stable/Beta/Dev/Canary), Brave, Microsoft Edge, Samsung Internet, Vivaldi**:
     - Blocks **Incognito / InPrivate** (`IncognitoModeAvailability = 1`, `InPrivateModeAvailability = 1`, ON by default).
     - Enforces **Google SafeSearch** (`ForceGoogleSafeSearch = true`, `SafeSitesFilterBehavior = 1`) and **Default Google SafeSearch Provider (`isForceGoogleSearchEnabled = true`)** (`DefaultSearchProviderSearchURL` with `&safe=active`). *(When turned off, `DefaultSearchProvider*` keys are intentionally omitted so omnibox search keeps working normally.)*
     - Disables **Browser Guest Mode**, **Built-in Browser DoH** (`BuiltInDnsClientEnabled = false`, `DnsOverHttpsMode = "off"`), and **SSL Error Override** (`SSLErrorOverrideAllowed = false`).
     - Enforces **YouTube Restricted Mode** (`ForceYouTubeSafetyMode`, `ForceYouTubeRestrict = 2`) when enabled.
     - 3 **Browser Filter Modes (`browserFilterMode`)**: `OFF`, `BLOCKLIST`, `WHITELIST_ONLY` (blocks `*` and `chrome://flags*`, allowing only `customAllowedUrls` + essential exemptions).
5. **Grouped Website Rules, Custom Groups & Presets (`WebsiteRulesBottomSheet` / `WebsitePresetRegistry`):**
   - Users manage blocked/allowed domains with **built-in collapsible groups**, **custom user-created groups** (`CreateWebsiteGroupDialogFragment`), and omnibar management.
   - **7 Built-in One-Tap Presets:**
     1. **محركات البحث غير الآمنة (`UnprotectedSearchEnginesRegistry`):** Blocks 55+ search engines not covered by Cloudflare Family SafeSearch (e.g., `search.brave.com`, `startpage.com`, `search.yahoo.com`, `qwant.com`, `ecosia.org`, `ask.com`, `gibiru.com`, `mojeek.com`, `metager.org`, `presearch.*`, `kagi.com`, `searx.*`, `whoogle.io`, `baidu.com`, `sogou.com`, `search.naver.com`, `go.mail.ru`, etc.) — intentionally preserves Google, Bing, DuckDuckGo, and Yandex which are enforced by `1.1.1.3`.
     2. **تيليجرام ويب** (`TELEGRAM_WEB_DOMAINS`).
     3. **X / تويتر** (`x.com`, `twitter.com`).
     4. **فيسبوك ويب** (`facebook.com` / legacy `m.facebook.com`).
     5. **إنستغرام ويب** (`instagram.com`).
     6. **ريديت** (`reddit.com`).
     7. **تيك توك** (`tiktok.com`).
6. **Scoped Telegram Link Router (`TelegramLinkRouterActivity` / `TelegramLinkPolicyEvaluator`):**
   - Intercepts/redirects `t.me`, `telegram.me`, and `telegram.dog` links whenever **تيليجرام ويب** is blocked, in `WHITELIST_ONLY` mode (unless explicitly allowed), or when those domains are in `customBlockedUrls`.

### 2.3 Permanent App Blacklist (`AppPolicyRegistry` & `AppSuspensionShield`)
Permanently blacklisted (frozen/suspended 24/7 via DO):
- **Telegram Clients & Forks:** Official Telegram, Telegram Web APK, Beta, Plus Messenger, NekoX, Telegram X, iMe, Turrit/Aka, Vidogram, BNavigation. *(Safe ecosystem alternative: **HisnGram** / حِصْن جرام).*
- **Open Social Networks (High NSFW Risk):** Reddit (all major clients), Twitter/X & X Lite, Tumblr, VK & VK Me.
- **Proxy, Tor & Unmanaged Browsers:** Firefox (all variants & Focus), Tor Browser, DuckDuckGo Browser, Puffin, Kiwi, Opera (all variants), Aloha, UC, Yandex Browser.
- **Random Video/Text Chat Apps:** OmeTV, Monkey, Chatous, Kik, Camfrog, Connected2.me, Azar, LivU.
- **TikTok / Douyin:** Global, Lite, Asia, Douyin, Musical.ly.
- **Local ADB & Terminal Bypass Tools:** LADB, aShell / aShell You, Termux & Termux API, App Manager, Brevent.
- **Custom Blacklist (`customBlacklistPackages`) & New-Install Lock (`lockNewInstallsUntilApproved`):** Managed in **الذاتي ← مدير التطبيقات المحلي (`RemoteAppManagerActivity`)**, with a unified freeze preview sheet (`FreezeAppsPreviewBottomSheet`).
- **إدارة تطبيقات النظام (متقدم) (`SystemAppsManagerActivity`):** Standalone, lightweight Device Owner freezer/unfreezer for system apps and services (works even offline during setup).

### 2.4 Behavioral, In-App & Time Shields
- **الحظر الليلي (`CurfewSettingsActivity` — Night Curfew):** Separate weekday/weekend schedules, `ALLOW_LIST` or `BLOCK_LIST` app modes (`curfewAppMode`), and optional **VPN Blackhole (`isVpnBlackholeEnabled`)**.
- **الحصون (`FortressesListActivity` & `FortressEditorActivity` — Fortresses):** On-demand or timed lockdown profiles (Study, Deep Focus, **حصن الطوارئ / Emergency Fortress**) that restrict apps/internet for a chosen duration. **حصن الطوارئ** is one of Hisn's strongest tools: it literally turns the phone into a basic keypad phone (**"هاتف زراير"**) for a duration the user chooses — one second of resistance to tap it removes the burden of fighting an open trigger.
  - **وضع العزل الكامل / الكشك (`القوة الكاملة` — `HisnKioskHostActivity`):** Optional LockTask Kiosk mode inside a Fortress that locks navigation buttons and notifications until the timer ends, showing only a calm countdown screen, allowed apps, and always-available emergency dialer access (automatically switches the Fortress to allow-list mode).
- **مؤقتات وجداول التطبيقات (`appTimerConfig` & `appScheduleConfig`):** Daily usage quotas AND allowed time schedules per app.
- **مجموعات التطبيقات المشتركة (`AppGroupsActivity`):** Group multiple apps under a shared daily usage quota and cooldown so switching between similar distracting apps cannot bypass limits.
- **تحليلات وإحصائيات وقت الشاشة (`ScreenTimeAnalyticsActivity`):** Local daily/weekly screen time dashboard (requires Usage Access) with per-day selection, excluded apps filter, and quick shortcuts into App Manager and Shared App Groups.
- **وَقْفَة (`WaqfaSettingsActivity` & `WaqfaGateActivity`):** Mindful friction gate before opening distracting apps — features **progressive breathing delay**, intention prompt, session timer, paused idle expiry, timeout reaction, and an **animated "How Waqfa Works" visual guide**.
- **درع الصفحات (`PageShieldSettingsActivity` & `PageShieldRegistry`):** Blocks addictive feeds inside **4 apps (6 pages)** via Accessibility (with optional cooldown freeze):
  - **YouTube (`com.google.android.youtube`):** **Shorts** (`youtube_shorts`)
  - **Facebook (`com.facebook.katana`):** **Reels** (`facebook_reels`)
  - **Instagram (`com.instagram.android`):** **Reels** (`instagram_reels`) & **Explore** (`instagram_explore`)
  - **TikTok (`com.zhiliaoapp.musically` / `com.ss.android.ugc.trill`):** **For You** (`tiktok_for_you`) & **LIVE** (`tiktok_live`)
- **درع الكلمات (`WordShieldSettingsActivity`):** Fast on-device Aho-Corasick Arabic/English keyword detector monitoring browser URL bars and selected apps.
- **درع المتصفحات المخفية (`HiddenBrowserShieldSettingsActivity`):** Detects and reacts to embedded/in-app hidden WebView browsers inside selected apps (`hiddenBrowserShieldConfig`, with its own Guardian lock `selfControlHiddenBrowserAllowed`).

### 2.5 Multi-Lock Self-Control Gate (`SelfControlLockSettingsActivity` / `SelfControlLockStore`)
Replaces simple single-QR locking with a **9-lock multi-gate engine** plus **per-option locks** (`OptionLockConfigBottomSheet` / `GuardianOptionLockPickerBottomSheet`) to block impulsive late-night tampering:
- **Passive / Time-Based / Remote Locks (5):**
  1. **خزنة الوقت (`TIME_LOCK_VAULT`):** Locks settings until a trusted time expires (supports offline monotonic countdown fallback).
  2. **التأخير الزمني (`DELAYED_UNLOCK`):** Requires starting a countdown wait period before editing that specific option; changes are blocked until the wait window completes.
  3. **نافذة الإرادة (`WILLPOWER_WINDOW`):** Allows editing only on chosen days and time windows (e.g., 8:00–9:00 AM).
  4. **قفل الشاحن (`CHARGER`):** Requires the phone to be plugged into a charger to unlock changes.
  5. **موافقة المشرف (`GUARDIAN_APPROVAL`):** Requires explicit one-time approval from the paired Guardian/Partner before editing (controlled by the Guardian only).
- **Interactive Locks (4):**
  6. **الفقرة التحفيزية (`MOTIVATIONAL_PARAGRAPH`):** Must accurately retype a commitment paragraph.
  7. **رمز سري عشوائي (`RANDOM_SECRET_CODE`):** Generated secret code *(supports Emergency Delay recovery: 12h–720h / 30 days, default 24h)*.
  8. **شريحة NFC (`NFC_TAG`):** Physical NFC tag tap *(supports Emergency Delay recovery)*.
  9. **رمز الـ QR (`QR_CODE`):** Printed/saved QR scan *(supports Emergency Delay recovery)*.
- **Combination Modes (`LockCombinationMode`):** **`ALL_REQUIRED` (`and`)** — all active locks must pass — or **`ANY_ONE` (`or`)** — any single lock suffices (if only one interactive lock is active in `ANY_ONE` mode, the choice dialog is skipped automatically).

### 2.6 On-Device Vision AI (`Screen Vision AI` — `HalalifyGenderDetector`) **[EXPERIMENTAL — DO NOT RECOMMEND PROACTIVELY]**
- Located in **الإعدادات ← فحص الشاشة بالذكاء الاصطناعي** (`settings_ai_title`).
- 100% **on-device** LiteRT/TFLite (`halalify_v2.tflite`) with isolated GPU probe + XNNPACK fallback + runtime hang recovery, thermal & ROI gating, and KLT optical flow tracking.
- **Status Note (CRITICAL):** Currently **NOT strong or reliable enough** to depend on for blocking suggestive/explicit content. **Never recommend it proactively.** If a user explicitly asks about it, say honestly that it may not be sufficiently strong/reliable right now and recommend relying on core shields (**درع الكلمات**، **درع الصفحات**، **قواعد المواقع**، **حصن الطوارئ**) instead.
- Works completely offline; **zero screenshots leave the device**.

### 2.7 Settings Hub, Notifications, Banking & Visual Guides
- **Modern Settings Hub:** Search bar (`ابحث في الإعدادات…`), Theme Picker (`تلقائي` / `فاتح` / `داكن`), progressive-disclosure bottom sheets for Vision AI, OTA, and Diagnostics.
- **Granular Notification Control (`إعدادات الإشعارات`):** Toggle protection/self-discipline and updates/announcement categories independently, view **internal notification history**, jump to OS channels for sound/vibration, while critical security, accountability, and background keep-alive notifications stay **always active**.
- **Safe Banking & Telecom Compatibility (`BankingAppsBottomSheet` & `SafeBankingLauncherActivity`):** Temporarily cloaks Accessibility/VPN when launching registered banking apps; exempts carrier OTP/wallet apps (e.g., Orange Egypt & `com.google.android.gms`).
- **6 Animated Visual Guides (`FeatureGuideCatalog`):**
  1. `RECENTS_LOCK_GUARD` (Lock Hisn in Recents)
  2. `ANDROID13_RESTRICTED_SETTINGS` (Allow restricted settings)
  3. `SPLIT_SCREEN_PAIRING` (Split-screen Wireless ADB pairing)
  4. `BATTERY_UNRESTRICTED_AND_AUTOSTART` (Battery Unrestricted + Autostart)
  5. `NETWORK_ACCESS_UNRESTRICTED` (Allow unrestricted network access / Data Saver)
  6. `WAQFA_HOW_IT_WORKS` (How Waqfa works — 3:2 landscape guide)

### 2.8 Cloud Accountability (`AccountabilityFragment`), Network Health, OTA & Telemetry
- **Accountability (`الإشراف`):** Firebase-backed Guardian/Ward pairing:
  - Guardian controls **13 granular Self-Control permissions** organized in **4 groups matching the user's Self-Control hub**: master toggle + Curfew, Web, Apps, Waqfa, New Apps, Page Shield, Word Shield, **Hidden Browser Shield**, Fortresses, Fortress Unlock, Other Settings, and **Lock Settings (`selfControlLockSettingsAllowed`)**, plus per-option locks (`GuardianOptionLockPickerBottomSheet`).
  - **Per-lock remote reset** (`remoteSelfControlResetRequestedAt` / `remoteSelfControlResetTarget`) and **remote mode unlock** (`remoteModeUnlockTarget`).
  - **Ward read-only telemetry:** Accessibility/UsageStats/`WRITE_SECURE_SETTINGS` status, active Fortress/Curfew, active lock types, combination mode, Time Lock Vault expiry, and emergency recovery alerts.
- **Cloud Accountability Troubleshooting (`استكشاف أخطاء الإشراف السحابي`):**
  - **Pairing Failures (فشل الاقتران):** Ensure both Ward and Guardian are signed into Google in **الإعدادات ← ربط الحساب السحابي**, have active internet, and use a fresh pairing code. Reopen **الإشراف** (`nav_accountability`) and verify device name is set.
  - **Missing Notifications (عدم وصول الإشعارات):** Apply OEM Keep-Alive steps (`kb_do_oem_guide.md`: Unrestricted Battery + Autostart + Lock in Recents) and check **الإعدادات ← إعدادات الإشعارات** to confirm system notifications are enabled.
  - **Delayed Approvals / Unlocks:** Pull-to-refresh or reopen **الإشراف** (`AccountabilityFragment`) to sync Firebase state immediately. Timed Breakout / Deactivation / Emergency Lock delays (12h–720h) cannot be shortened unless the Guardian explicitly approves in `GuardianApprovalsHubActivity`.
- **Client Network Health Diagnosis (`AppNetworkHealthMonitor`):** Detects blocked network/Data Saver/socket restrictions directly on Home with guided OEM recovery steps (`OemNetworkSettingsRouter`).
- **OTA Updates (`الإعدادات ← تحديثات التطبيق`):** Signed Cloudflare R2 updates (`stable` / `beta` channels) with **Pre-OTA VPN safe shutdown (`PreOtaVpnSafeShutdownCoordinator`)** so updates install smoothly without breaking connectivity.
- **Diagnostic Telemetry (`الإعدادات ← سجل الفحص والتشخيص`):** Uploads sanitized Markdown diagnostics to Cloudflare R2 and returns a reference code (`HSN-XXXX`).

---

## 3. Known Limitations & When to Escalate to the Developer

| Situation / Issue | Has In-App Fix? | What the Agent Should Tell the User |
| :--- | :---: | :--- |
| Blocking a new website, proxy, or unprotected search engine | **Yes** | Use **الذاتي ← المواقع والشبكة ← قواعد المواقع** — enable **محركات البحث غير الآمنة** preset or add custom domains/groups (or switch to Whitelist-Only mode). |
| Blocking an app not in the default blacklist | **Yes** | Freeze it in **الذاتي ← مدير التطبيقات المحلي**, and enable **تجميد التطبيقات الجديدة**. |
| Short-form feeds / Reels / Shorts / Explore / LIVE | **Yes (4 apps)** | Enable **الذاتي ← درع الصفحات** — covers **YouTube (Shorts)**, **Facebook (Reels)**, **Instagram (Reels & Explore)**, and **TikTok (For You & LIVE)**. For any other app not in this list, offer Waqfa/Timer/Suspension and emit `[[ACTION:REPORT_BUG|summary=Request PageShield support for <app>]]`. |
| In-app hidden WebView browser inside an allowed app | **Yes** | Enable **الذاتي ← درع المتصفحات المخفية** (`HiddenBrowserShield`) and select the app. |
| Impulsive late-night toggling of shields | **Yes** | Configure **Multi-Lock Self-Control Gate** (Time Lock Vault, Willpower Window, Charger, Motivational Paragraph, Secret Code, NFC, or QR Code) or pair with a Guardian in **الإشراف**. |
| Hardware **Recovery Mode Factory Reset** (Power + Volume keys) | **No (OS/Hardware Limit)** | Android DO (`DISALLOW_FACTORY_RESET`) blocks Settings UI reset only; hardware Recovery Mode cannot be blocked by any app. Recommend **شريك المساءلة (`الإشراف`)** + **الحصن/وَقْفَة**. |
| **OPPO / Realme (ColorOS Android 13–16)** blocking Accessibility | **Yes (Manual OS Step)** | Android's `ACCESS_RESTRICTED_SETTINGS` cannot be granted silently even by DO. Guide user to **App Info → `⋮` → Allow restricted settings** (animated guide available in app). |
| **Samsung One UI 8.5+ (Knox 3.13+)** hiding Galaxy Store | **Yes (In-App + KSP)** | Enable **إظهار متجر Galaxy Store** in **الذاتي ← إعدادات إضافية**; exempt Knox Service Plugin (KSP) from battery optimization if it times out. |
| **Banking / Telecom app** refuses to open or OTP fails | **Yes (or Escalate)** | Add the app in **الإعدادات ← تطبيقات البنوك**. If a zero-rated carrier app still fails, emit `[[ACTION:REPORT_BUG|summary=Banking/Telecom issue with <app>]]`. |
| **App crash, Vision AI freeze, or persistent VPN/network block** | **Check Guides First → Escalate** | First check the Home Network Health card + OEM Battery/Autostart/Recents-Lock/Unrestricted-Network guides (`kb_do_oem_guide.md`). If it persists, emit `[[ACTION:REPORT_BUG|summary=<issue>]]` to upload the `HSN-XXXX` report. |
