# Hisn (حِصْن) — Complete App Features & Architecture Map (`kb_features_map.md`)

> **Source of Truth:** Extracted directly from `dr-mohammed-hamed/hisn-nofap` (`com.drmohammed.antiporn`, `v1.99.6-beta.9`, `versionCode = 59`, KB `v2`).  
> **Purpose:** Enables the Hisn AI Agent to explain any screen, shield, or toggle accurately using the exact Arabic and English UI labels.

---

## 1. Main Navigation Structure (5 Bottom Tabs)

| Tab ID | Arabic Label | English Label | Main Purpose |
| :--- | :--- | :--- | :--- |
| `nav_home` | **الرئيسية** | Home | Overall protection health status, Device Owner status, quick entry to DO Wizard (`ProvisioningWizardActivity`), Active Shields overview (`ActiveShieldsBottomSheet`), Accessibility onboarding, App Guide (`AppGuideActivity`), and Notification Center. |
| `nav_assistant` | **الخادم / AI** | AI Assistant | In-app Hisn AI Assistant tab (positioned between Home and Self-Control) for instant setup guidance, loophole closing, recovery support, and one-tap navigation chips. |
| `nav_self_control` | **الذاتي** | Self-Control | Direct control over all protection shields, active modes (Fortress / Curfew), Web & Network filter, Local App Manager, Pending Apps, Waqfa, Page Shield, Word Shield, Fortresses, QR Delay Lock, and Other Settings. *(Can be locked partially or fully by an Accountability Partner.)* |
| `nav_accountability` | **الإشراف** | Accountability | Cloud Accountability Hub (`AccountabilityFragment`) powered by Firebase. Pair with a trusted Guardian/Partner so they can approve new apps (`GuardianApprovalsHubActivity`), manage apps remotely (`RemoteAppManagerActivity`), lock Self-Control sections (`GuardianSelfControlSettingsActivity`), or approve deactivation/breakout. |
| `nav_settings` | **الإعدادات** | Settings | Device Owner details, Cloud Google account link, Device Name for partners, Banking Apps list (`BankingAppsBottomSheet`), Screen Vision AI settings, OTA Updates (`OtaRepository`), App Language (Arabic/English), Diagnostic Logs & Telemetry upload (`DiagnosticLogsBottomSheet`), Waqf/Support, and Device Owner Deactivation (`إلغاء حماية مالك الجهاز وحذف التطبيق`). |

---

## 2. Core Protection Shields (What Hisn Actually Does Under the Hood)

### 2.1 Device Owner & Anti-Tamper (`SystemTamperShield`)
Requires **Device Owner (DO)** activation. Automatically enforces OS-level restrictions:
- **Anti-Uninstall:** `setUninstallBlocked(com.drmohammed.antiporn, true)` — prevents uninstalling Hisn.
- **Safe Mode Block:** `DISALLOW_SAFE_BOOT` — blocks booting into Android Safe Mode.
- **Factory Reset Block (Settings UI):** `DISALLOW_FACTORY_RESET` — blocks factory reset from Android Settings *(Note: cannot block hardware Recovery Mode reset)*.
- **Multi-User & Profile Block:** `DISALLOW_ADD_USER`, `DISALLOW_USER_SWITCH`, `DISALLOW_ADD_MANAGED_PROFILE`, `no_add_clone_profile`, `DISALLOW_ADD_PRIVATE_PROFILE` (Android 15+ Private Space).
- **Optional Anti-Tamper Locks (in `إعدادات إضافية` / `OtherSettingsActivity`):**
  - **قفل الوقت والتاريخ (`isDateTimeLocked`):** Applies `DISALLOW_CONFIG_DATE_TIME` so the user cannot change clock/timezone to bypass Curfew or App Timers.
  - **منع مسح بيانات التطبيقات (`isClearAppDataAllowed = false`):** Applies `DISALLOW_APPS_CONTROL` to block clearing app data/force-stopping.
  - **منع نقطة الاتصال (`isTetheringBlocked`):** `TetheringRestrictionHelper` applies `DISALLOW_CONFIG_TETHERING` + `DISALLOW_WIFI_TETHERING` (Android 13+) to block Wi-Fi/USB/Bluetooth hotspot sharing.
  - **التطبيقات المزدوجة (`isDualAppsAllowed`):** Controls Dual Apps / Clone profile handling (`XiaomiDualAppsHelper`).
  - **إظهار متجر Galaxy Store (`isGalaxyStoreVisible`):** Uses Samsung Knox / `enableSystemApp` / KSP (`SamsungGalaxyStoreHelper`, `KspFeedbackService`) to restore Galaxy Store on Samsung DO devices.
  - **البقاء نشطاً في الخلفية (`isBackgroundKeepAliveEnabled`):** Runs background keep-alive watchdog (`DnsWatchdogService` / `WatchdogOrchestrator`) for aggressive OEMs like Xiaomi/MIUI.
- **Developer Safety Rule:** Hisn intentionally **NEVER** applies `DISALLOW_DEBUGGING_FEATURES` or `DISALLOW_CONFIG_DEVELOPER_OPTIONS` so users are never permanently bricked out of ADB recovery.

### 2.2 Web, DNS & Network Filter (`WebFilterSettingsActivity` — `المواقع والشبكة`)
Combines three layers of network & browser protection:
1. **Encrypted Private DNS (`DnsShield`):**
   - Enforces system-wide DNS-over-TLS (DoT) via DO (`setGlobalPrivateDnsModeSpecifiedHost`).
   - Default provider: **Cloudflare Family DNS** (`family.cloudflare-dns.com`), with selectable presets (e.g., CleanBrowsing, AdGuard Family, NextDNS, custom DoT) via `DnsPickerBottomSheet`.
   - Includes **DNS Fast-Heal Engine (`DnsFastHealEngine`)** and `PrivateDnsDriftWatcher` to detect and restore Private DNS tampering.
2. **Local DNS-Only VPN Fallback (`isLocalVpnFallbackEnabled` / `CurfewVpnTunnelHandler`):**
   - Uses local filtering database (`hisn_dns_filter.bin`) + TCP RST on bypass ports (`853`, `443`, `53`) when system Private DNS is insufficient or when custom domain blocking/ad-blocking/SafeSearch VIP is needed.
   - Supports **Full System Filtering (`isFullSystemFilteringEnabled`)** and **Ad Blocking (`isAdBlockingEnabled`)**.
   - Supports **YouTube Restricted Mode (`isYouTubeRestrictedModeEnabled`)** and **Block Telegram Web (`isTelegramWebBlocked`)**.
   - Includes **VpnProcessResilienceGuard** for low-RAM MIUI devices.
3. **External VPN Blocker (`VpnShield` — `isBlockExternalVpnEnabled`, ON by default):**
   - Enforces `DISALLOW_CONFIG_VPN` so no third-party VPN app can start a `VpnService` tunnel to bypass DNS filtering.
4. **Managed Browser Restrictions (`BrowserShield`):**
   - Automatically pushes Chromium Enterprise Policies (`setApplicationRestrictions`) to supported Chromium browsers (**Google Chrome, Chrome Beta/Dev/Canary, Brave, Microsoft Edge, Samsung Internet, Vivaldi**):
     - Locks **Incognito / InPrivate Mode** (`IncognitoModeAvailability = 1`, `isIncognitoBlocked` ON by default).
     - Forces **Google SafeSearch** (`ForceGoogleSafeSearch = true`) and **SafeSitesFilterBehavior = 1**.
     - Disables **Browser Guest Mode** (`BrowserGuestModeEnabled = false`).
     - Disables **Built-in Browser DoH** (`BuiltInDnsClientEnabled = false`, `DnsOverHttpsMode = "off"`) so browsers cannot bypass system DNS!
     - Enforces **YouTube Restricted Mode** (`ForceYouTubeSafetyMode`, `ForceYouTubeRestrict = 2`) when enabled.
     - Supports 3 **Browser Filter Modes (`browserFilterMode`)**:
       - `OFF`: Only DNS + SafeSearch + No Incognito.
       - `BLOCKLIST`: Blocks `customBlockedUrls` (+ Telegram Web domains if enabled).
       - `WHITELIST_ONLY`: Blocks `*` and `chrome://flags*`, allowing **only** `customAllowedUrls` + essential captive portal/educational/technical exemptions.

### 2.3 Automatic Permanent App Blacklist (`AppPolicyRegistry` & `AppSuspensionShield`)
Hisn enforces a strict 5-tier app security hierarchy (`AppPolicyRegistry.kt`). The following high-risk categories are **permanently blacklisted** (frozen/suspended 24/7):
- **Telegram Clients & Forks:** Official Telegram, Telegram Web APK, Beta, Plus Messenger, NekoX, Telegram X, iMe, Turrit/Aka, Vidogram, BNavigation. *(Safe alternative in ecosystem: **HisnGram** / حِصْن جرام).*
- **Open Social Networks (High NSFW Risk):** Reddit (Official, Boost, Sync, Infinity, Relay, RIF), Twitter/X & X Lite, Tumblr, VK & VK Me.
- **Proxy, Tor & Unmanaged Browsers:** Firefox (All variants & Focus), Tor Browser, DuckDuckGo Browser, Puffin / Puffin Free, Kiwi Browser, Opera (Standard, Beta, Touch, Mini, GX), Aloha & Aloha Lite, UC Browser, Yandex Browser.
- **Random Video/Text Chat Apps:** OmeTV, Monkey, Chatous, Kik, Camfrog, Connected2.me, Azar, LivU.
- **TikTok / Douyin:** Global, Lite, Asia, China/Douyin, Musical.ly.
- **Local ADB & Terminal Bypass Tools:** LADB, aShell / aShell You, Termux & Termux API, App Manager, Brevent.
- **Custom User Blacklist (`customBlacklistPackages`) & New-Install Lock (`lockNewInstallsUntilApproved`):**
  - Users (or Guardians) can suspend any additional app from **مدير التطبيقات المحلي (`RemoteAppManagerActivity`)**.
  - Enabling **تجميد التطبيقات الجديدة (`lockNewInstallsUntilApproved`)** automatically freezes every newly installed app until approved (via Pending Apps or Guardian).

### 2.4 Behavioral & Time Shields
- **الحظر الليلي (`CurfewSettingsActivity` — Night Curfew):**
  - Schedules automatic nightly lockdown (separate schedules for weekdays and weekends: `isCurfewEnabled`, `isWeekendCurfewEnabled`).
  - Supports `ALLOW_LIST` (suspend all apps except whitelisted essentials) or `BLOCK_LIST` mode, plus optional **VPN Blackhole (`isVpnBlackholeEnabled`)** to cut internet for non-exempt apps during curfew.
- **الحصون (`FortressesListActivity` & `FortressEditorActivity` — Fortresses):**
  - On-demand or timed lockdown profiles (e.g., Study Fortress, Deep Focus, Emergency Fortress) that immediately restrict apps/internet for a chosen duration and cannot be easily cancelled once active (unless Guardian unlocks remotely or QR lock is satisfied).
- **مؤقتات التطبيقات (`AppTimer`):**
  - Daily usage limits per app (`AppDailyUsageEntity` + UsageStats sync) that automatically suspend the app once the daily quota expires.
- **وَقْفَة (`WaqfaSettingsActivity` & `WaqfaGateActivity`):**
  - Mindful friction gate before opening distracting/triggering apps: forces a pause, asks the user's intention (`WaqfaIntentType`), sets a short session timer, and executes a chosen timeout reaction (`WaqfaTimeoutReaction`) when time runs out.
- **درع الصفحات (`PageShieldSettingsActivity` & `PageShieldRegistry`):**
  - Uses Accessibility (`PageShieldAccessibilityHook`) to detect and block addictive short-form feeds **inside** otherwise allowed apps—currently supporting **YouTube Shorts** (`com.google.android.youtube`) and **Facebook Reels** (`com.facebook.katana`)—with optional cooldown freeze (`PageShieldFreezeStore`).
- **درع الكلمات (`WordShieldSettingsActivity`):**
  - Fast on-device Aho-Corasick text matcher (`WordAhoCorasickMatcher` + Arabic/English `WordTextNormalizer`) via Accessibility that monitors browser URL bars (`BrowserUrlBarExtractor`) and chosen apps for trigger keywords and immediately backs out / reacts (`WordShieldReactionExecutor`).
- **درع تأخير الاندفاعية — رمز الـ QR (`QrExportDialog` & `QrScannerBottomSheet`):**
  - Locks Self-Control changes behind a printed/saved QR code (kept in another room or with a friend) so impulsive late-night edits are impossible without physically scanning the QR.

### 2.5 On-Device Vision AI (`Screen Vision AI` — `HalalifyGenderDetector`)
- Located in **الإعدادات ← فحص الشاشة بالذكاء الاصطناعي** (`settings_ai_title`).
- 100% **on-device** LiteRT/TFLite (`halalify_v2.tflite` with GPU delegate + XNNPACK fallback) + KLT Optical Flow tracker (`KltOpticalFlowTracker`) that detects and blurs immodest/explicit regions in real time (`ScreenBlurOverlayManager`).
- Supports `OnDemandStandby` (Contextual Gating so it only runs inside selected/non-exempt apps), Standalone Accessibility capture or MediaProjection fallback, and custom include/exclude app lists (`customAiScanPackages`, `excludedAiScanPackages`).
- Works completely offline; **zero screenshots leave the device**.

### 2.6 Safe Banking & Telecom Compatibility (`BankingCloakManager` & `TelecomZeroRatedBypassManager`)
- Located in **الإعدادات ← تطبيقات البنوك** (`BankingAppsBottomSheet`) & `SafeBankingLauncherActivity`.
- Some banking apps (e.g., InstaPay, local bank apps) refuse to open if Accessibility Service or VPN is active. Hisn automatically cloaks/pauses Accessibility or VPN momentarily when launching a registered banking app and restores protection immediately upon exit.
- **Zero-Rated Telecom Bypass:** Exempts official carrier apps (e.g., Orange Egypt `com.orange.mobinilandme`, `com.orange.eg.money`, `io.paysky.orange`, and `com.google.android.gms` for SMS OTP prompts) from VPN tunnel interference so mobile wallet/OTP flows keep working.

### 2.7 Cloud Accountability (`AccountabilityFragment`), OTA & Telemetry
- **Accountability (`الإشراف`):** Firebase-backed Guardian/Ward pairing. Supports:
  - Remote app approval/suspension (`GuardianApprovalsHubActivity`, `RemoteAppManagerActivity`).
  - Locking individual Self-Control categories (`Curfew`, `Web`, `Apps`, `Waqfa`, `NewApps`, `PageShield`, `WordShield`, `Fortresses`, `OtherSettings`).
  - Timed Breakout / Deactivation cooldowns (24h/delayed unlock or Guardian approval).
- **Cloud Accountability Troubleshooting (`استكشاف أخطاء الإشراف السحابي`):**
  - **Pairing Failures (فشل الاقتران):** Ensure both Ward and Guardian are signed into Google in **الإعدادات ← الحساب السحابي** (`Cloud Google Account`), have active internet, and use a fresh pairing code (codes expire quickly). If pairing hangs, reopen **الإشراف** (`nav_accountability`) and verify the device name is set.
  - **Missing Notifications (عدم وصول الإشعارات):** Aggressive OEM battery savers (Xiaomi, Samsung, OPPO, Huawei) kill background FCM listeners. Apply the OEM Keep-Alive steps in `kb_do_oem_guide.md` (Unrestricted Battery + Autostart + Lock in Recents) and ensure notifications are enabled for Hisn in Android Settings.
  - **Guardian Approvals & Unlocks Delayed (تأخر موافقات المشرف أو فك القفل):** Have the Ward pull-to-refresh or reopen **الإشراف** (`AccountabilityFragment`) so Firebase state syncs immediately; remind users that timed Breakout / Deactivation cooldowns (e.g., 24h delay) cannot be shortened unless the Guardian explicitly approves the request in `GuardianApprovalsHubActivity`.
- **OTA Updates (`الإعدادات ← تحديثات التطبيق`):** Independent signed updates via Cloudflare R2 (`OtaRepository`, `OtaIntegrityVerifier`), supporting `stable` and `beta` channels.
- **Diagnostic Telemetry (`الإعدادات ← سجل الفحص والتشخيص`):** `AiTelemetryReporter` + `TelemetryRedactor` + `TelemetryCloudUploader` uploads sanitized Markdown diagnostics to Cloudflare R2 and returns a reference code (`HSN-XXXX`) for the developer.

---

## 3. Known Limitations & When to Escalate to the Developer

Use this table to answer *"Does Hisn solve this now, or does the developer need to update the code?"*:

| Situation / Issue | Has In-App Fix? | What the Agent Should Tell the User |
| :--- | :---: | :--- |
| User wants to block a new website, search engine, or proxy domain | **Yes** | Add it in **الذاتي ← المواقع والشبكة ← قواعد المواقع** (Blocklist mode) or use a stricter DNS provider. |
| User wants to block an app not in the default blacklist | **Yes** | Freeze/suspend it in **الذاتي ← مدير التطبيقات المحلي**, and enable **تجميد التطبيقات الجديدة** so new installs are locked automatically. |
| Shorts / Reels inside YouTube or Facebook | **Yes** | Enable **الذاتي ← درع الصفحات** (`PageShield`). |
| Shorts / Reels inside **Instagram** or another app not yet in `PageShieldRegistry` | **No (Code Update Needed)** | Currently `PageShieldRegistry` covers **YouTube** and **Facebook** only. Offer **وَقْفَة** / **مؤقت التطبيق** / **حظر التطبيق** as immediate workarounds, and emit `[[ACTION:REPORT_BUG|summary=Request PageShield support for <app>]]`. |
| Hardware **Recovery Mode Factory Reset** (Power + Volume buttons) | **No (OS/Hardware Limit)** | Android Device Owner (`DISALLOW_FACTORY_RESET`) blocks reset from Settings UI only; hardware Recovery Mode cannot be blocked by any Android app. Recommend **شريك المساءلة** (who gets alerted on disconnect) + **الحصن/وَقْفَة**. |
| **OPPO / Realme (ColorOS Android 13–15)** disabling Accessibility automatically | **Yes (Manual OS Step)** | Android's `ACCESS_RESTRICTED_SETTINGS` cannot be granted silently even by Device Owner. Guide user to **App Info → `⋮` → Allow restricted settings** (see `kb_do_oem_guide.md`). |
| **Samsung One UI 8.5+ (Knox 3.13+)** hiding Galaxy Store | **Yes (In-App + KSP)** | Enable **إظهار متجر Galaxy Store** in **الذاتي ← إعدادات إضافية**; if Knox Service Plugin (KSP) times out, ensure KSP is exempted from battery optimization. |
| **Banking / Telecom app** refuses to open or OTP fails | **Yes (or Escalate if new bank)** | Add the app in **الإعدادات ← تطبيقات البنوك**. If it's a zero-rated telecom app not yet exempted in `TelecomZeroRatedBypassManager`, emit `[[ACTION:REPORT_BUG|summary=Banking/Telecom compatibility issue with <app>]]`. |
| **App crash, VPN dropping repeatedly on specific OEM, or Vision AI crash/freeze** | **Check Keep-Alive First → Escalate** | First walk through OEM battery/Autostart/Lock-in-Recents (`kb_do_oem_guide.md`) and enable **البقاء نشطاً في الخلفية**. If it still crashes or drops, emit `[[ACTION:REPORT_BUG|summary=<crash_or_oem_issue>]]` so the developer receives the `HSN-XXXX` diagnostic log. |
