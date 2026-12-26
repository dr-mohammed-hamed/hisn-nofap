# Hisn (حِصْن) — Exhaustive Android Loopholes & Closing Playbook (`kb_loopholes_catalog.md`)

> **Scope:** Real-world Android content-blocker / MDM bypass vectors (Android 10–16) mapped directly to **Hisn `v1.99.7-beta.7` (`b67`)** shields, exact UI paths, and honest OS/hardware boundaries.  
> **Guardrail Reminder:** Use strictly to **diagnose and close loopholes**. Never provide exploit steps or names of adult/proxy websites.  
> **Diagnostic-First Rule:** When a user asks broadly about loopholes without naming their weak spot, check the core foundation first (`isDeviceOwner == false` or `isPrivateDnsActive == false`) and lead with that if missing; otherwise ask **ONE short clarifying question** about their personal weak spot first (app? search? night? editing settings?). Only after they answer, give **2–3 directly relevant** fixes for shields they don't already have enabled (per `[DEVICE_CONTEXT_JSON]`) — **NEVER** suggest Vision AI proactively and **NEVER** mention apps the user didn't bring up. Close naturally in 1–2 warm lines about **حصن الطوارئ** (turns the phone into a keypad phone for a chosen duration; 1 second to tap beats fighting an open screen) without copy-pasting a canned line.

---

## Status Legend
- **[AUTO-DO]** مغلقة تلقائياً بمجرد تفعيل مالك الجهاز (Device Owner).
- **[IN-APP]** تُغلق بضبط إعداد جاهز داخل حِصْن.
- **[PARTIAL]** تُغلق جزئياً برمجياً وتحتاج دمج أكثر من درع أو خطوة يدوية.
- **[OS-LIMIT]** قيد نظام/هاردوير لا يمكن لأي تطبيق إغلاقه وحده — تُعالج بالمساءلة أو الأقفال المتعددة.

---

## Category 1: Network, DNS & VPN Bypasses

### 1.1 Browser Built-in DoH ("Secure DNS")
- **Status:** **[AUTO-DO]** — `BrowserShield` pushes `BuiltInDnsClientEnabled = false`, `DnsOverHttpsMode = "off"`, and `SSLErrorOverrideAllowed = false` to managed Chromium browsers; Firefox and unmanaged browsers are suspended in `AppPolicyRegistry`; Local VPN sends TCP RST on bypass ports `853`/`443`/`53`.

### 1.2 Private DNS Switching
- **Status:** **[AUTO-DO]** — `DnsShield` locks system Private DNS (`setGlobalPrivateDnsModeSpecifiedHost`) + `DnsFastHealEngine` & `PrivateDnsDriftWatcher` auto-heal tampering. **Presets:** Cloudflare Family (default), AdGuard Family, ControlD, CleanBrowsing Family, or Custom DoT (**الذاتي ← المواقع والشبكة**).

### 1.3 QUIC / HTTP3, ECH & Ad-Driven Triggers
- **Status:** **[IN-APP]** — System Private DNS filters domains before QUIC handshakes; enable **الفلترة الشاملة للنظام (`isFullSystemFilteringEnabled`)** in **الذاتي ← المواقع والشبكة** to activate full local filtering (`hisn_dns_filter.bin`) and unlock **حجب الإعلانات (`isAdBlockingEnabled`)**.

### 1.4 IPv6 DNS Leak
- **Status:** **[AUTO-DO]** — System Private DNS (DoT) applies to both IPv4 (`A`) and IPv6 (`AAAA`) queries on Wi-Fi and Mobile Data.

### 1.5 Hardcoded DNS in Apps
- **Status:** **[IN-APP]** — Enable **الـ VPN المحلي (`isLocalVpnFallbackEnabled`)** in **الذاتي ← المواقع والشبكة** to intercept outbound ports `53`/`853`.

### 1.6 Third-Party VPNs, Tor, Orbot, Psiphon, V2Ray, Shadowsocks, WireGuard, WARP
- **Status:** **[AUTO-DO]** + **[IN-APP]** — `VpnShield` enforces `DISALLOW_CONFIG_VPN` (ON by default); `AppPolicyRegistry` freezes Tor and bypass tools; enable **تجميد التطبيقات الجديدة (`lockNewInstallsUntilApproved`)** in **الذاتي ← مدير التطبيقات المحلي** to block newly installed VPN/proxy APKs.

### 1.7 Cloud-Proxy & Unmanaged Browsers (Opera, Puffin, UC, Aloha, Kiwi, Firefox, DuckDuckGo, Yandex)
- **Status:** **[AUTO-DO]** — Permanently blacklisted/frozen in `AppPolicyRegistry`. Only managed Chromium browsers (Chrome, Brave, Edge, Samsung Internet, Vivaldi) are permitted.

### 1.8 Tethering / Wi-Fi Hotspot / USB & Bluetooth Sharing
- **Status:** **[IN-APP]** — `TetheringRestrictionHelper` enforces `DISALLOW_CONFIG_TETHERING` + `DISALLOW_WIFI_TETHERING` (Android 13+). **Path:** **الذاتي ← إعدادات إضافية ← منع نقطة الاتصال ومشاركة الإنترنت**.

### 1.9 Work-Profile Dual-VPN Bypass (e.g., Island/Shelter)
- **Status:** **[AUTO-DO]** (new profiles) / **[PARTIAL]** (pre-existing) — `SystemTamperShield` applies `DISALLOW_ADD_MANAGED_PROFILE`; pre-existing profiles trigger a risk warning dialog in the Provisioning Wizard and must be removed first (`kb_do_oem_guide.md`).

---

## Category 2: Multi-User, Work Profile & Cloned Spaces

### 2.1 Android 15/16 Private Space (`المساحة الخاصة`)
- **Status:** **[AUTO-DO]** — `DISALLOW_ADD_PRIVATE_PROFILE` (API 35+).

### 2.2 Xiaomi Second Space (`User 10`) & Dual Apps (`User 999`)
- **Status:** **[AUTO-DO]** + **[IN-APP]** — `DISALLOW_ADD_USER`, `DISALLOW_ADD_MANAGED_PROFILE`, `no_add_clone_profile`; turn OFF **السماح بالتطبيقات المزدوجة** in **الذاتي ← إعدادات إضافية**.

### 2.3 Samsung Secure Folder (`User 150`)
- **Status:** **[AUTO-DO]** (blocks recreation; must be uninstalled prior to DO provisioning).

### 2.4 Work Profile & App Cloners (Island, Shelter, Parallel Space, Dual Space, GBox)
- **Status:** **[AUTO-DO]** + **[IN-APP]** — `DISALLOW_ADD_MANAGED_PROFILE` blocks Work Profiles; freeze user-space virtualizers in **الذاتي ← مدير التطبيقات المحلي** and enable **تجميد التطبيقات الجديدة**.

### 2.5 Guest User & Multiple Users
- **Status:** **[AUTO-DO]** — `DISALLOW_ADD_USER` and `DISALLOW_USER_SWITCH`.

---

## Category 3: In-App Browsers, Hidden WebViews & Telegram Links

### 3.1 Social & Messaging In-App / Hidden Browsers
- **Status:** **[AUTO-DO]** + **[IN-APP]** — Telegram, Reddit, X, Tumblr, VK, and TikTok are permanently suspended in `AppPolicyRegistry`. For allowed apps (Facebook, Instagram, Gmail, etc.), enable **الذاتي ← درع المتصفحات المخفية (`HiddenBrowserShield`)** alongside system DNS and **درع الكلمات (`WordShield`)**.

### 3.2 System Settings Escape WebViews ("Help & Feedback", "Legal", "Licenses")
- **Status:** **[IN-APP]** — System Private DNS filters all system WebView traffic; add **درع الكلمات (`WordShield`)** for trigger keywords and use **حصن الطوارئ** during urges.

### 3.3 Captive Portal Login Browser (`com.android.captiveportallogin`)
- **Status:** **[PARTIAL]** — Privileged Android Wi-Fi login WebView bypasses VPN tunnels; mitigated by Private DNS; avoid unknown open hotspots during vulnerable times and trigger **حصن الطوارئ** if tempted.

### 3.4 Chrome Custom Tabs & Google App In-App Browser
- **Status:** **[AUTO-DO]** + **[IN-APP]** — Chrome Custom Tabs inherit `BrowserShield` policies (SafeSearch, Forced Google Search, `URLBlocklist`, `DnsOverHttpsMode = off`). Google App WebView is covered by `DnsShield` + Local VPN SafeSearch VIP.

### 3.5 Telegram Web & Short-Link Redirection (`t.me`, `telegram.me`, `telegram.dog`)
- **Status:** **[AUTO-DO]** + **[IN-APP]** — Stock Telegram clients are suspended (safe alternative: **HisnGram**). Enabling the **تيليجرام ويب** preset in **الذاتي ← المواقع والشبكة ← قواعد المواقع** activates both URL blocking AND the **Scoped Telegram Link Router (`TelegramLinkRouterActivity`)** to intercept `t.me` / `telegram.me` / `telegram.dog` links unless explicitly whitelisted.

---

## Category 4: Search Engines, Images, Social & AI Bypasses

### 4.1 Disabling SafeSearch & Alternative Unprotected Search Engines
- **Status:** **[AUTO-DO]** + **[IN-APP]** —
  1. `BrowserShield` enforces `ForceGoogleSafeSearch = true` AND **Forced Default Google SafeSearch Provider (`isForceGoogleSearchEnabled = true`)** (`&safe=active`).
  2. In **الذاتي ← المواقع والشبكة ← قواعد المواقع**, activate the one-tap preset **محركات البحث غير الآمنة (`UnprotectedSearchEnginesRegistry`)** to block **55+ unprotected engines** (Brave Search, Startpage, Yahoo Search, Qwant, Ecosia, Gibiru, Mojeek, MetaGer, Presearch, Kagi, SearX/SearXNG, Whoogle, Baidu, Sogou, Naver Search, Mail.ru Search, etc.) while keeping Cloudflare-protected Google/Bing/DuckDuckGo/Yandex SafeSearch working.
  3. For maximum strictness, switch Browser Filter Mode to **WHITELIST_ONLY**.

### 4.2 Suggestive / Dance / Soft-Porn Searches (Google Images, YouTube Search, Cached Thumbnails)
- **Status:** **[IN-APP]** — **IMPORTANT:** SafeSearch / Family DNS blocks **explicit** adult sites, NOT suggestive/dance/soft-porn search results! Do **NOT** recommend unprotected-search-engines preset as a fix for Google itself, and do **NOT** recommend local Vision AI (not reliable enough yet).
- **How Hisn Closes It (lead in this order):**
  1. **درع الكلمات (`WordShield`):** Add the trigger words (e.g., رقص ومشتقاتها) so typing them in YouTube/Google immediately backs out/blocks.
  2. **وضع تقييد يوتيوب** (**الذاتي ← المواقع والشبكة**) + **درع الصفحات** for Shorts/Reels/Explore/LIVE.
  3. **وَقْفَة / مؤقت أو جدول التطبيق** (or suspend the app during weak hours) + **حصن الطوارئ** in moments of weakness.

### 4.3 Web Proxies, Google Translate Proxy (`translate.goog`) & Web Archives
- **Status:** **[IN-APP]** — Add proxy/archive domains (`translate.goog`, `web.archive.org`, `archive.ph`, `archive.today`, `archive.is`, `12ft.io`, `croxyproxy.com`) via **الذاتي ← المواقع والشبكة ← قواعد المواقع** (can be organized inside a custom user group), and/or select **CleanBrowsing Family** DNS.

### 4.4 Uncensored AI Chatbots, Roleplay & Image Generators
- **Status:** **[IN-APP]** — Freeze AI companion apps in **مدير التطبيقات المحلي**, add trigger domains to **قواعد المواقع**, and enable **درع الكلمات**.

### 4.5 Mixed-Content Platforms & Short-Form Feeds (YouTube, Facebook, Instagram, TikTok, Discord)
- **Status:** **[IN-APP]** —
  - **درع الصفحات (`PageShield`):** Now covers **4 apps / 6 feeds**: **YouTube Shorts**, **Facebook Reels**, **Instagram Reels & Explore**, and **TikTok For You & LIVE**.
  - **YouTube Restricted Mode:** **الذاتي ← المواقع والشبكة ← وضع تقييد يوتيوب**.
  - **Website Presets:** One-tap blocking of **X / تويتر**, **فيسبوك ويب**, **إنستغرام ويب**, **ريديت**, and **تيك توك**.
  - **Friction & Scheduling:** Combine **وَقْفَة** (progressive breathing delay), **مؤقتات وجداول التطبيقات (`AppTimer` / `AppSchedule`)**, **مجموعات التطبيقات المشتركة (`AppGroupsActivity`)** (shared daily quota across similar apps), and **الحظر الليلي (`Curfew`)**.

### 4.6 Cloud Gaming & Remote Desktop (AnyDesk, TeamViewer, Parsec, Chrome Remote Desktop, GeForce NOW)
- **Status:** **[IN-APP]** — Suspend in **مدير التطبيقات المحلي** + enable **تجميد التطبيقات الجديدة**.

---

## Category 5: System, Permission & Hardware Attacks

### 5.1 Safe Mode Boot
- **Status:** **[AUTO-DO]** — `DISALLOW_SAFE_BOOT`.

### 5.2 Force Stop, Clear Data & Uninstall Attempts
- **Status:** **[AUTO-DO]** + **[IN-APP]** — `setUninstallBlocked(true)` prevents uninstall; disable **السماح بمسح بيانات التطبيقات (`isClearAppDataAllowed = false`)** in **الذاتي ← إعدادات إضافية** (`DISALLOW_APPS_CONTROL`).

### 5.3 OEM Background Killers & Network Restrictions
- **Status:** **[IN-APP]** — Follow OEM Keep-Alive + Unrestricted Network Access guides (`kb_do_oem_guide.md`), monitor Home's **Network Health** card, and enable **البقاء نشطاً في الخلفية** + **حارس القفل في التطبيقات الحديثة**.

### 5.4 Date & Time Manipulation
- **Status:** **[IN-APP]** — Enable **قفل الوقت والتاريخ (`isDateTimeLocked`)** in **الذاتي ← إعدادات إضافية** (`DISALLOW_CONFIG_DATE_TIME`).

### 5.5 Split-Screen, PiP & Overlay Tricks
- **Status:** **[AUTO-DO]** + **[IN-APP]** — OS-level `setPackagesSuspended` prevents launching blocked apps even in Split-Screen/PiP.

### 5.6 Sideloading APKs, Third-Party Stores & Local ADB (LADB, Termux, Brevent)
- **Status:** **[AUTO-DO]** + **[IN-APP]** — Local ADB/terminal bypass apps are permanently suspended; enable **تجميد التطبيقات الجديدة (`lockNewInstallsUntilApproved`)** to instantly freeze every new APK from any store or sideload; optionally suspend third-party app stores.

### 5.7 Impulsive Late-Night Editing of Hisn Settings
- **Status:** **[IN-APP]** —
  1. **Multi-Lock Self-Control Gate (9 Locks + Per-Option Locks):** Combine **خزنة الوقت (`TIME_LOCK_VAULT` with offline monotonic timer)**, **التأخير الزمني (`DELAYED_UNLOCK`)**, **نافذة الإرادة (`WILLPOWER_WINDOW`)**, **قفل الشاحن (`CHARGER`)**, **موافقة المشرف (`GUARDIAN_APPROVAL`)**, **الفقرة التحفيزية**, **رمز سري عشوائي**, **NFC**, and/or **QR Code** in **`ALL_REQUIRED`** or **`ANY_ONE`** mode (emergency recovery delay: 12h–720h, default 24h), and lock individual sensitive toggles directly.
  2. **شريك المساءلة السحابي (`الإشراف`):** Guardian locks Self-Control sections remotely including **lock settings (`selfControlLockSettingsAllowed`)** and per-option locks.
  3. **الحصن (`Fortress`):** Activate a timed Fortress (optionally with **وضع العزل الكامل / الكشك `القوة الكاملة`** to lock navigation buttons and notifications) before vulnerable hours.

### 5.8 Hardware Recovery Mode Factory Reset
- **Status:** **[OS-LIMIT]** — Android DO (`DISALLOW_FACTORY_RESET`) blocks Settings UI reset only. Mitigate with **شريك المساءلة (`الإشراف`)**, **وَقْفَة**, and recovery habits (`kb_recovery_and_guardrails.md`).

---

## Category 6: Media & Offline Loopholes

### 6.1 Hidden Vaults, Fake Calculators, Bluetooth/USB OTG & Offline HTML Files
- **Status:** **[IN-APP]** + **[PARTIAL]** — Suspend vault/calculator-hide apps in **مدير التطبيقات المحلي** + enable **تجميد التطبيقات الجديدة** + use **حصن الطوارئ** during urges. *(USB file transfer is not blocked by default so users can back up normal files.)*
