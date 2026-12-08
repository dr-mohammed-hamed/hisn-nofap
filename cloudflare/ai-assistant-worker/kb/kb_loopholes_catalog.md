# Hisn (حِصْن) — Exhaustive Android Loopholes & Closing Playbook (`kb_loopholes_catalog.md`)

> **Scope:** 33 real-world Android content-blocker / parental-control / MDM bypass vectors (Android 10–16) mapped directly to **Hisn `v1.99.6-beta.9`** shields, exact UI paths, and honest OS/hardware boundaries.  
> **Guardrail Reminder:** Use this catalog strictly to **diagnose and close loopholes** for the user. Never provide exploit instructions or names of adult/proxy websites.

---

## Status Legend (حالة الثغرة في حِصْن)
- **[AUTO-DO]** مغلقة تلقائياً بمجرد تفعيل مالك الجهاز (Device Owner).
- **[IN-APP]** تُغلق بضبط إعداد جاهز داخل حِصْن (يوجّه الـ Agent المستخدم للمسار الصحيح).
- **[PARTIAL]** تُغلق جزئياً برمجياً وتحتاج دمج أكثر من درع أو خطوة يدوية من المستخدم.
- **[OS-LIMIT]** قيد نظام/هاردوير في أندرويد لا يمكن لأي تطبيق إغلاقه وحده — تُعالج بالمساءلة السحابية أو قفل الـ QR.

---

## Category 1: Network, DNS & VPN Bypasses (ثغرات الشبكة والـ DNS والـ VPN)

### 1.1 Browser Built-in DNS-over-HTTPS (DoH / "Secure DNS")
- **How it works:** Chrome, Brave, Edge, Vivaldi, and Firefox send DNS queries over HTTPS port `443` directly to external resolvers (`1.1.1.1`, `8.8.8.8`), bypassing system DNS.
- **Status in Hisn:** **[AUTO-DO]**
- **How Hisn Closes It:** `BrowserShield` automatically pushes `BuiltInDnsClientEnabled = false` and `DnsOverHttpsMode = "off"` to all managed Chromium browsers; Firefox and unmanaged browsers are permanently suspended in `AppPolicyRegistry`; Local VPN (`CurfewVpnTunnelHandler`) sends TCP RST on bypass ports `853`/`443`/`53`.

### 1.2 Private DNS Switching (تعطيل أو تغيير الـ DNS الخاص)
- **How it works:** User switches Android's `Private DNS` to Off, Automatic, or `dns.google`.
- **Status in Hisn:** **[AUTO-DO]**
- **How Hisn Closes It:** `DnsShield` locks system Private DNS via Device Owner (`setGlobalPrivateDnsModeSpecifiedHost`) + `PrivateDnsDriftWatcher` & `DnsFastHealEngine` auto-heal any drift. **Path:** **الذاتي ← المواقع والشبكة ← مزود الـ DNS المشفر**.

### 1.3 QUIC / HTTP3 & Encrypted Client Hello (ECH)
- **How it works:** UDP port `443` (QUIC) and TLS 1.3 ECH bypass legacy TCP-only inspection.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** System-wide Private DNS (`DnsShield`) filters domains before QUIC handshakes occur; enabling **الفلترة الشاملة للنظام / الـ VPN المحلي** in **الذاتي ← المواقع والشبكة** enforces local filtering (`hisn_dns_filter.bin`) across all apps.

### 1.4 IPv6 DNS Leak (تسريب الـ IPv6 على باقة الموبايل)
- **How it works:** Cellular carriers using IPv6/NAT64 bypass IPv4-only blockers.
- **Status in Hisn:** **[AUTO-DO]**
- **How Hisn Closes It:** System Private DNS (DoT) applies to both IPv4 (`A`) and IPv6 (`AAAA`) queries across Wi-Fi and Mobile Data.

### 1.5 Hardcoded DNS in Apps (تطبيقات تستخدم DNS ثابت داخلياً)
- **How it works:** Certain apps query `8.8.8.8:53` directly instead of Android's `DnsResolver`.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** Enable **الـ VPN المحلي (`isLocalVpnFallbackEnabled`)** in **الذاتي ← المواقع والشبكة** so `CurfewVpnTunnelHandler` intercepts outbound ports `53`/`853`.

### 1.6 Third-Party VPNs, Tor, Orbot, Psiphon, V2Ray, Shadowsocks, WireGuard & Cloudflare WARP
- **How it works:** User installs a VPN or tunneling app to replace the blocker's VPN and bypass DNS filtering.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:**
  1. `VpnShield` enforces `DISALLOW_CONFIG_VPN` (ON by default — prevents any external app from creating a VPN tunnel).
  2. `AppPolicyRegistry` permanently suspends Tor Browser and high-risk bypass tools.
  3. **Extra Hardening:** Enable **تجميد التطبيقات الجديدة (`lockNewInstallsUntilApproved`)** in **الذاتي ← مدير التطبيقات المحلي** so no new VPN/proxy APK can ever open without approval!

### 1.7 Cloud-Proxy & Compression Browsers (Opera Mini, Opera VPN, Puffin, UC, Aloha, Kiwi, Yandex)
- **How it works:** Server-side proxy browsers resolve DNS remotely on vendor servers, bypassing local DNS completely.
- **Status in Hisn:** **[AUTO-DO]**
- **How Hisn Closes It:** `AppPolicyRegistry` permanently blacklists & freezes Opera (all variants), Puffin, UC, Aloha, Kiwi, Firefox, Tor, DuckDuckGo, and Yandex. Only managed Chromium browsers (Chrome, Brave, Edge, Samsung Internet, Vivaldi) are permitted.

### 1.8 Tethering / Wi-Fi Hotspot / USB & Bluetooth Sharing
- **How it works:** Sharing unfiltered mobile data via hotspot to another unmanaged device.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** `TetheringRestrictionHelper` enforces `DISALLOW_CONFIG_TETHERING` + `DISALLOW_WIFI_TETHERING` (Android 13+). **Path:** **الذاتي ← إعدادات إضافية ← منع نقطة الاتصال ومشاركة الإنترنت**.

### 1.9 Work-Profile Dual-VPN Bypass (e.g., Island/Shelter + Speedify)
- **How it works:** Android gives each Work Profile its own separate `VpnService` slot, letting a secondary VPN run inside Island/Shelter alongside Hisn's User-0 VPN (observed in the wild on Realme/ColorOS Android 14).
- **Status in Hisn:** **[AUTO-DO]** (for new profiles) / **[PARTIAL]** (if created before DO)
- **How Hisn Closes It:** `SystemTamperShield` blocks creating new Work Profiles (`DISALLOW_ADD_MANAGED_PROFILE`). If a Work Profile already existed before DO, Hisn warns via `SecondaryProfileResolutionDialogFragment` and the user must delete it (see `kb_do_oem_guide.md`).

---

## Category 2: Multi-User, Work Profile & Cloned Spaces (المساحات المستنسخة والمستخدمين)

### 2.1 Android 15/16 Private Space (المساحة الخاصة)
- **How it works:** Isolated hidden profile with its own Play Store and browser invisible to User-0 Accessibility/VPN.
- **Status in Hisn:** **[AUTO-DO]**
- **How Hisn Closes It:** `SystemTamperShield` enforces `DISALLOW_ADD_PRIVATE_PROFILE` (API 35+).

### 2.2 Xiaomi Second Space (`User 10`) & Dual Apps (`User 999`)
- **How it works:** Cloned browsers/social apps in `User 999` or Second Space run outside User-0 Accessibility & VPN.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:** `SystemTamperShield` applies `DISALLOW_ADD_USER` + `DISALLOW_ADD_MANAGED_PROFILE` + `no_add_clone_profile`; `XiaomiDualAppsHelper` detects existing Dual Apps. Turn OFF **السماح بالتطبيقات المزدوجة** in **الذاتي ← إعدادات إضافية**.

### 2.3 Samsung Secure Folder (`User 150` — المجلد الآمن)
- **How it works:** Knox encrypted container with isolated Play Store & browser.
- **Status in Hisn:** **[AUTO-DO]** (prevents creation after DO; must be uninstalled prior to DO provisioning).
- **How Hisn Closes It:** `OemProvisioningHelper` detects Secure Folder before DO and requires uninstalling it; `DISALLOW_ADD_MANAGED_PROFILE` prevents recreating it.

### 2.4 Work Profile & App Cloner Tools (Island, Shelter, Insular, Parallel Space, Dual Space, GBox)
- **How it works:** Spins up unmanaged sandboxed containers for blocked apps.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:** `DISALLOW_ADD_MANAGED_PROFILE` blocks Work Profile creation. For user-space virtualizers (Parallel Space/GBox), freeze them in **الذاتي ← مدير التطبيقات المحلي** and enable **تجميد التطبيقات الجديدة**.

### 2.5 Guest User & Multiple Users (المستخدم الضيف)
- **How it works:** Switching to Guest User removes all blockers and Accessibility services.
- **Status in Hisn:** **[AUTO-DO]**
- **How Hisn Closes It:** `SystemTamperShield` enforces `DISALLOW_ADD_USER` and `DISALLOW_USER_SWITCH`.

---

## Category 3: In-App Browsers & Hidden WebViews (المتصفحات المدمجة)

### 3.1 Social & Messaging In-App Browsers (Telegram, Reddit, X, Instagram, TikTok, Facebook, Gmail)
- **How it works:** Embedded `WebView` opens external links without launching Chrome.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:**
  1. Telegram, Reddit, X, Tumblr, VK, and TikTok are **permanently blacklisted** in `AppPolicyRegistry`.
  2. System-wide Private DNS (`DnsShield`) + Local VPN filters **all** embedded WebViews automatically.
  3. Enable **درع الكلمات (`WordShield`)** and **فحص الشاشة بالذكاء الاصطناعي (`Screen Vision AI`)** for extra coverage on allowed apps (e.g., Facebook/Instagram/Gmail).

### 3.2 System Settings Escape WebViews ("Help & Feedback", "Legal", "Licenses", Privacy Policy)
- **How it works:** Opening links inside Android Settings, Legal info, or Google Account opens a system WebView (`com.android.htmlviewer` / `com.google.android.gms`) that can reach Google Search even when Chrome is blocked.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** System Private DNS (`DnsShield`) filters all traffic from system WebViews; add **درع الكلمات (`WordShield`)** on system search/browser packages + **فحص الشاشة بالذكاء الاصطناعي** for visual protection.

### 3.3 Captive Portal Login Browser (`com.android.captiveportallogin`)
- **How it works:** Android launches a privileged Wi-Fi login WebView that intentionally bypasses VPN tunnels; a rogue hotspot can serve unfiltered pages inside it.
- **Status in Hisn:** **[PARTIAL]**
- **How Hisn Closes It:** System Private DNS + **فحص الشاشة بالذكاء الاصطناعي** mitigate visual exposure; avoid connecting to unknown open hotspots during vulnerable times. *(Note: `DISALLOW_CONFIG_WIFI` is not enabled by default to avoid locking users out of normal Wi-Fi.)*

### 3.4 Chrome Custom Tabs, Google App In-App Browser & Play Store Links
- **How it works:** Links opened from Google Discover, Gmail, or Play Store open Chrome Custom Tabs (CCT) or Google App WebView.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:** Chrome Custom Tabs automatically inherit all `BrowserShield` policies (`ForceGoogleSafeSearch`, `URLBlocklist`, `DnsOverHttpsMode = off`). Google App WebView is filtered by `DnsShield` + Local VPN SafeSearch VIP (`216.239.38.120`).

### 3.5 Mini-Apps & Google Play Instant Apps (تطبيقات تليجرام المصغرة)
- **How it works:** WebApps running inside host apps without installing an APK.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:** Stock Telegram clients are permanently suspended (use **HisnGram** instead); DNS filtering blocks adult mini-app web origins.

---

## Category 4: Search Engines, Images, Social & AI Bypasses (محركات البحث والصور والذكاء الاصطناعي)

### 4.1 Disabling SafeSearch & Alternative Search Engines (Yandex, Qwant, Startpage, SearXNG)
- **How it works:** Turning off SafeSearch or using unfiltered search engines shows explicit thumbnails directly on the search results page.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:**
  1. `BrowserShield` locks `ForceGoogleSafeSearch = true` in Chromium browsers; Family DNS providers (Cloudflare Family / CleanBrowsing / AdGuard Family) enforce SafeSearch VIPs.
  2. **Close Remaining Search Engines:** Go to **الذاتي ← المواقع والشبكة ← قواعد المواقع** and block `yandex.com`, `yandex.ru`, `startpage.com`, `qwant.com`, or switch to **وضع القائمة البيضاء فقط (Whitelist-Only)** for maximum strictness.

### 4.2 Google Images, Google Lens & Cached Thumbnails (`gstatic.com`)
- **How it works:** Explicit previews served via Google's own CDN when SafeSearch isn't strict.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:** SafeSearch VIP filters Google Images server-side; **فحص الشاشة بالذكاء الاصطناعي (`Settings → Screen Vision AI`)** blurs explicit thumbnails on-device in real time; **درع الكلمات (`WordShield`)** blocks trigger search queries.

### 4.3 Web Proxies, Google Translate Proxy (`translate.goog`), Web Archive (`web.archive.org`, `archive.ph`) & Online PDF Converters
- **How it works:** Pasting a blocked URL into a translation/archive/proxy site fetches it under an allowed domain.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** Add proxy/archive domains (`translate.goog`, `web.archive.org`, `archive.ph`, `archive.today`, `archive.is`, `12ft.io`, `croxyproxy.com`) to **الذاتي ← المواقع والشبكة ← قواعد المواقع (القائمة السوداء)**, or use **CleanBrowsing Adult/Family** DNS which blocks proxy/filter-avoidance categories.

### 4.4 Uncensored AI Chatbots, Roleplay & Image Generators
- **How it works:** Web or Play Store AI companion/roleplay/image-gen apps produce explicit content outside traditional adult domains.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** Freeze any AI companion app in **الذاتي ← مدير التطبيقات المحلي**, add trigger domains to **قواعد المواقع**, and enable **درع الكلمات (`WordShield`)** + **فحص الشاشة بالذكاء الاصطناعي**.

### 4.5 Mixed-Content Platforms (YouTube Shorts, Facebook Reels, Instagram, Discord)
- **How it works:** Mainstream platforms host softcore/explicit triggers over the same allowed CDN.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:**
  - **YouTube Shorts & Facebook Reels:** Enable **الذاتي ← درع الصفحات (`PageShield`)**.
  - **YouTube Restricted Mode:** Enable in **الذاتي ← المواقع والشبكة ← وضع تقييد يوتيوب**.
  - **Instagram / Discord / Other Social:** Use **الذاتي ← وَقْفَة (`Waqfa`)** for mindful friction, **مؤقت التطبيق (`AppTimer`)**, **الحظر الليلي (`Curfew`)**, or suspend them completely in **مدير التطبيقات المحلي**.
  - **Visual Layer:** Enable **فحص الشاشة بالذكاء الاصطناعي** on those specific apps.

### 4.6 Cloud Gaming & Remote Desktop (AnyDesk, TeamViewer, Parsec, Chrome Remote Desktop, GeForce NOW, Shadow)
- **How it works:** Streaming an unfiltered remote PC as a video feed bypasses all local DNS/URL filters.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** Suspend remote-desktop/cloud-PC apps in **الذاتي ← مدير التطبيقات المحلي** + enable **تجميد التطبيقات الجديدة** so they cannot be installed later without approval.

---

## Category 5: System, Permission & Hardware Attacks (ثغرات النظام والصلاحيات)

### 5.1 Safe Mode Boot (الوضع الآمن)
- **How it works:** Booting into Safe Mode disables all third-party blockers/VPNs/Accessibility.
- **Status in Hisn:** **[AUTO-DO]**
- **How Hisn Closes It:** `SystemTamperShield` enforces `DISALLOW_SAFE_BOOT`.

### 5.2 Force Stop, Clear Data & Uninstall Attempts
- **How it works:** Killing Hisn or clearing its data via Android Settings → Apps.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:** `setUninstallBlocked(true)` blocks uninstall automatically. To block **Clear Data / Force Stop**, turn OFF **السماح بمسح بيانات التطبيقات (`isClearAppDataAllowed = false`)** in **الذاتي ← إعدادات إضافية** (applies `DISALLOW_APPS_CONTROL`).

### 5.3 OEM Background Killers Killing VPN or Accessibility (`PeriodicCleaner`, `PowerKeeper`, Battery Optimization)
- **How it works:** Xiaomi/OPPO/Samsung/Huawei kill Hisn in the background, silently dropping VPN or Accessibility.
- **Status in Hisn:** **[IN-APP]** (OEM Keep-Alive + Watchdog)
- **How Hisn Closes It:** Follow the OEM Keep-Alive checklist in `kb_do_oem_guide.md` (Unrestricted Battery + Autostart + Lock in Recents) AND enable **البقاء نشطاً في الخلفية** in **الذاتي ← إعدادات إضافية** (`WatchdogOrchestrator` + `AccessibilityDriftWatcher`).

### 5.4 Date & Time Manipulation (تغيير الساعة لتجاوز الحظر الليلي أو المؤقت)
- **How it works:** Manually changing the system clock/timezone to escape Night Curfew or reset App Timers.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:** Enable **قفل الوقت والتاريخ (`isDateTimeLocked`)** in **الذاتي ← إعدادات إضافية** (applies `DISALLOW_CONFIG_DATE_TIME`).

### 5.5 Split-Screen, Picture-in-Picture (PiP) & Overlay Tricks
- **How it works:** Running a restricted app in split-screen or PiP to evade foreground-only app detectors.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:** `AppSuspensionShield` suspends blocked apps at the OS package level (`setPackagesSuspended`), so they **cannot launch at all** (not even in Split-Screen or PiP). `ScreenBlurOverlayManager` renders above all windows for visual AI protection.

### 5.6 Sideloading APKs, Third-Party App Stores (Galaxy Store, GetApps, AppGallery, F-Droid) & Local ADB (LADB, Termux, Shizuku)
- **How it works:** Installing banned browsers/VPNs from outside Play Store, or using local ADB shells to tamper with policies.
- **Status in Hisn:** **[AUTO-DO]** + **[IN-APP]**
- **How Hisn Closes It:**
  1. `AppPolicyRegistry` permanently blacklists LADB, aShell, Termux, App Manager, and Brevent.
  2. **Crucial Setting:** Enable **تجميد التطبيقات الجديدة (`lockNewInstallsUntilApproved`)** in **الذاتي ← مدير التطبيقات المحلي** — any APK installed from ANY store or sideloaded is **instantly frozen** until approved!
  3. You can also suspend third-party stores (GetApps, AppGallery, etc.) inside **مدير التطبيقات المحلي**.

### 5.7 Impulsive Late-Night Editing of Hisn Settings
- **How it works:** During a strong urge, the user opens Hisn's Self-Control tab and turns off their own shields.
- **Status in Hisn:** **[IN-APP]**
- **How Hisn Closes It:**
  1. **درع تأخير الاندفاعية (قفل رمز الـ QR):** Enable in **الذاتي ← درع تأخير الاندفاعية (رمز الـ QR)** and keep the QR printed in another room or with a trusted friend.
  2. **شريك المساءلة السحابي (`الإشراف`):** Pair with a trusted Guardian who locks your Self-Control sections remotely.
  3. **الحصن (`Fortress`):** Activate a timed Fortress before vulnerable hours (cannot be cancelled mid-session).

### 5.8 Hardware Recovery Mode Factory Reset (فورمات من أزرار الهاردوير)
- **How it works:** Powering off and holding Power + Volume keys to wipe the phone from hardware Recovery Mode.
- **Status in Hisn:** **[OS-LIMIT]** *(Cannot be blocked by any Android app or Device Owner alone.)*
- **How Hisn Mitigates It:** `DISALLOW_FACTORY_RESET` blocks reset from Settings UI. For hardware Recovery Reset, pair with **شريك المساءلة (`الإشراف`)** (who sees when the device goes silent/disconnected) and address the psychological trigger using **وَقْفَة** and recovery habits (`kb_recovery_and_guardrails.md`).

---

## Category 6: Media & Offline Loopholes (الثغرات المحلية بدون إنترنت)

### 6.1 Hidden Vaults, Fake Calculators, Bluetooth/Nearby Share, USB OTG & Offline HTML Files
- **How it works:** Storing explicit media offline inside calculator vault apps, transferring files via Bluetooth/USB OTG, or opening saved `.html`/`.mhtml` files in a file viewer.
- **Status in Hisn:** **[IN-APP]** + **[PARTIAL]**
- **How Hisn Closes It:**
  - Suspend vault/calculator-hide apps in **الذاتي ← مدير التطبيقات المحلي** and enable **تجميد التطبيقات الجديدة**.
  - Enable **فحص الشاشة بالذكاء الاصطناعي (`Screen Vision AI`)** — because it runs **100% offline on-device**, it continues blurring explicit visuals even with Wi-Fi and Mobile Data turned OFF!
  - *(Note: Hisn does not block USB file transfer by default so users can back up normal files/photos.)*
