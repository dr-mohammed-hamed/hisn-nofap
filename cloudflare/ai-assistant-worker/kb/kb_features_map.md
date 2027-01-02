# Hisn (حِصْن) — App Features & Architecture Map (`kb_features_map.md`)

> **Source of Truth:** `dr-mohammed-hamed/hisn-nofap` (`com.drmohammed.antiporn`, `v2.0.1`, `versionCode = 71`, KB `v4`).  
> **Note:** For Hisn Plus pricing, Studio, stealth, biometric lock, and billing, see `kb_hisn_plus_and_billing.md`.

---

## 1. Main Navigation (5 Bottom Tabs)

| Tab | Arabic Label | Key Screens & Purpose |
| :--- | :--- | :--- |
| `nav_home` | **الرئيسية** | Protection health overview, DO status, **Client Network Health card**, DO Wizard entry, Active Shields sheet, 6 animated visual guides, App Guide, Telegram link (`https://t.me/hisn_org`), Notification Center. |
| `nav_assistant` | **الخادم** | In-app AI Support Engine with multi-session history, **private chat mode** (in-memory only), image diagnostics, auto-intent detection, local memory, and safe 1-tap navigation chips. |
| `nav_self_control` | **الذاتي** | **2-tab UX:** **(1) الخيارات الأساسية** (core shields, timers, Waqfa, Curfew, Fortresses, Page/Word/Hidden Browser shields) & **(2) التحكم المتقدم** (Lock Vault, Core Protection Wall, App Manager, System Apps Manager, Freeze Catalog, App Groups, Screen Time, Other Settings). |
| `nav_accountability` | **الإشراف** | Firebase Cloud Accountability Hub: Guardian pairing, 13 granular Self-Control permissions, remote app approvals/management, per-lock remote resets, ward read-only lock telemetry, and breakout approvals. |
| `nav_settings` | **الإعدادات** | Searchable Material 3 hub (`ابحث في الإعدادات…`), Theme Picker (`تلقائي`/`فاتح`/`داكن`), DO details, Google Cloud link, Device Name, **إعدادات الإشعارات**, **الدخول البنكي الآمن**, Vision AI, **تحديثات التطبيق (OTA)**, Language, **سجل الفحص والتشخيص**, **حِصْن بلس** (and **قفل التطبيق بالبصمة**), and **إلغاء حماية مالك الجهاز وحذف التطبيق**. |

---

## 2. Core Anti-Tamper & Network Protection

### 2.1 Device Owner & Anti-Tamper (`SystemTamperShield`)
- Always enforced with DO: Anti-Uninstall (`setUninstallBlocked`), `DISALLOW_SAFE_BOOT`, `DISALLOW_FACTORY_RESET` (Settings UI only — cannot block hardware Recovery Mode), `DISALLOW_ADD_USER`, `DISALLOW_USER_SWITCH`, `DISALLOW_ADD_MANAGED_PROFILE`, `no_add_clone_profile`, `DISALLOW_ADD_PRIVATE_PROFILE` (Android 15+).
- Optional locks in **الذاتي ← التحكم المتقدم ← إعدادات إضافية**: **قفل الوقت والتاريخ**, **منع مسح بيانات التطبيقات**, **منع نقطة الاتصال**, **التطبيقات المزدوجة**, **إظهار متجر Galaxy Store** (Samsung One UI 8.5+ / Knox 3.13+), **البقاء نشطاً في الخلفية**, **حارس القفل في التطبيقات الحديثة**.
- **Developer Safety Rule:** Hisn NEVER applies `DISALLOW_DEBUGGING_FEATURES` or `DISALLOW_CONFIG_DEVELOPER_OPTIONS`.

### 2.2 Web, DNS, Browser & Network Filter (`الذاتي ← المواقع والشبكة`)
- **Private DNS (DoT) — verified presets:**
  - **Cloudflare Family** (`family.cloudflare-dns.com`, default): الأسرع (موصى به)، حجب الإباحية والروابط الضارة، لا يغلق تعليقات يوتيوب.
  - **AdGuard Family**: سرعة متوسطة، حجب الإباحية والإعلانات، مناسب لمنصات الكورسات والمنصات التعليمية.
  - **Control D (خفيف)**: أبطأ قليلاً، حجب الإباحية والإعلانات، لا يغلق تعليقات يوتيوب.
  - **CleanBrowsing Family (`ضد البروكسي`)**: سرعة جيدة، حجب الإباحية **والبروكسي** + يفرض البحث الآمن (وقد يقيّد/يغلق تعليقات يوتيوب أو بعض مواقع الترجمة/البحث).
  - **Custom DoT**: خوادم مخصصة مشفرة مثل NextDNS (تُفحص حياً وتُرمّم تلقائياً).
- **Built-in Automatic Web Proxy Blocker (`WebProxyBypassRegistry`):** Automatically blocks **50+ verified web proxy portals** at **two layers**: Chromium `URLBlocklist` (even in Standalone Private DNS mode without VPN) AND Tier 5 inside the Local DNS VPN. *(Never recite raw proxy URLs/names to users!)*
- **Local DNS-Only VPN Fallback & Full System Filtering:** Local DB (`hisn_dns_filter.bin`), TCP RST on bypass ports (`853`/`443`/`53`), **الفلترة الشاملة للنظام** (gates **حجب الإعلانات**), **وضع تقييد يوتيوب**, **حجب تيليجرام ويب** (with scoped `t.me` / `telegram.me` / `telegram.dog` link router).
- **External VPN Blocker:** `DISALLOW_CONFIG_VPN` (ON by default).
- **Managed Browser Policies** (Chrome, Brave, Edge, Samsung Internet, Vivaldi): blocks Incognito/InPrivate, Guest Mode, Built-in DoH, SSL error override; enforces Google SafeSearch + default safe Google search provider; 3 modes (`OFF` / `BLOCKLIST` / `WHITELIST_ONLY`).
- **7 One-Tap Website Presets:** (1) **محركات البحث غير الآمنة** (55+ unprotected engines while keeping Google/Bing/DuckDuckGo/Yandex), (2) **تيليجرام ويب**, (3) **X / تويتر**, (4) **فيسبوك ويب**, (5) **إنستغرام ويب**, (6) **ريديت**, (7) **تيك توك**, plus custom user groups.

---

## 3. Page Shield — 6 Apps / 14 Pages (`الذاتي ← درع الصفحات`)

Verified against `PageShieldDefaultCatalog.kt`. Supports **automatic signed R2 cloud rules updates** (so page detection stays accurate after app updates) and quick freeze presets (**5 / 15 / 30 / 60 دقيقة**):

| App | Package | Blocked Pages |
| :--- | :--- | :--- |
| **YouTube (يوتيوب)** | `com.google.android.youtube` | **Shorts** (`youtube_shorts`) |
| **Facebook (فيسبوك)** | `com.facebook.katana` | **Reels** (`facebook_reels`), **Watch / الفيديو** (`facebook_watch`), **Marketplace / المتجر** (`facebook_marketplace`) |
| **Instagram (إنستغرام)** | `com.instagram.android` | **Reels** (`instagram_reels`), **Explore / الاستكشاف** (`instagram_explore`), **Stories / القصص** (`instagram_stories`) |
| **TikTok (تيك توك)** | `com.zhiliaoapp.musically` / `trill` | **For You / لك** (`tiktok_for_you`), **LIVE / البث المباشر** (`tiktok_live`) |
| **Snapchat (سناب شات)** | `com.snapchat.android` | **Spotlight / منصة الأضواء** (`snapchat_spotlight`), **Discover / اكتشف** (`snapchat_discover`), **Stories / القصص** (`snapchat_stories`) |
| **WhatsApp (واتساب)** | `com.whatsapp` / `w4b` | **Channels / القنوات** (`whatsapp_channels`), **Status / الحالة** (`whatsapp_status`) |

---

## 4. Dynamic New-Install Freeze Catalog (`الذاتي ← التحكم المتقدم ← مدير التطبيقات المحلي`)

Verified against `NewInstallFreezeCatalog.kt`. Signed R2 auto-updates, unified preview sheet, and per-app exclusions (**استثناء**).

| Category ID | Arabic Label | Examples |
| :--- | :--- | :--- |
| `adult_dating` | **تطبيقات 18+ والمواعدة** | Tinder, Bumble, Hinge, Badoo, Grindr, OkCupid, Tantan, Litmatch, MeetMe, Skout, POF, Happn |
| `proxy_browsers` | **متصفحات البروكسي** | Firefox, Tor Browser, DuckDuckGo, Puffin, Kiwi, Opera, Aloha, UC, Yandex |
| `vpn` | **تطبيقات VPN** | ProtonVPN, NordVPN, ExpressVPN, Surfshark, WARP, Psiphon, SuperVPN, Thunder, Turbo, Orbot, Windscribe, X-VPN |
| `telegram` | **تطبيقات تيليجرام** | Telegram, Direct/Web, Plus, NekoX, Telegram X, iMe, Turrit, Vidogram *(safe alt: **HisnGram**)* |
| `tiktok` | **تيك توك** | TikTok Global, Lite, Asia, Douyin |
| `open_social` | **الشبكات المفتوحة** | Reddit, X/Twitter, Tumblr, VK |
| `random_chat` | **الدردشة العشوائية** | OmeTV, Monkey, Chatous, Kik, Camfrog, Connected2.me, Azar, LivU |
| `local_adb` | **أدوات ADB والطرفية** | LADB, aShell, Termux, App Manager, Brevent |
| `high_risk_platforms` | **منصات يُساء استخدامها** | TeraBox / DuBox (`com.dubox.drive`, `com.terabox.*`) |

Also includes **إدارة تطبيقات النظام (متقدم)** for freezing/unfreezing system apps offline (see dependency warnings in `kb_troubleshooting_runbooks.md`!).

---

## 5. Behavioral Shields, Locks & Core Protection Wall

- **الحظر الليلي (`Curfew`):** Weekday/weekend schedules, allow/block list, optional VPN Blackhole.
- **الحصون (`Fortresses`):** On-demand/timed lockdowns + **وضع العزل الكامل / الكشك (القوة الكاملة)**. **حصن الطوارئ** turns the phone into a basic keypad phone (**هاتف زراير**) for a chosen duration.
- **مؤقتات وجداول التطبيقات + مجموعات التطبيقات المشتركة + تحليلات وقت الشاشة:** Per-app daily quotas, allowed schedules, shared cross-app quota groups, and daily/weekly usage dashboard.
- **وَقْفَة (`Waqfa`):** Progressive breathing delay, intention prompt, session timer, animated guide.
- **درع الكلمات (`WordShield`):** Fast on-device Arabic/English keyword detector in browsers and selected apps.
- **درع المتصفحات المخفية (`HiddenBrowserShield`):** Redesigned UI with animated **"How it works" sheet** and **one-tap recommended apps picker** to catch embedded WebView browsers.
- **خزنة المفاتيح والأقفال النشطة (`Lock Vault` — `الذاتي ← التحكم المتقدم`):** Manage reusable keys and inspect all active page/option locks in one place. **9 Lock Types** (5 passive: **خزنة الوقت** with hold-to-confirm extend, **التأخير الزمني**, **نافذة الإرادة** with apply-now feedback, **قفل الشاحن**, **موافقة المشرف**; 4 interactive: **الفقرة التحفيزية**, **رمز سري عشوائي** 12-char auto-formatted, **شريحة NFC**, **رمز QR**). Modes: `ALL_REQUIRED` (`AND`) or `ANY_ONE` (`OR`). Emergency recovery delay: **12h–720h** (default 24h) for QR/NFC/Secret Code.
- **حائط الصد الأساسي (`Core Protection Wall` — `الذاتي ← التحكم المتقدم`):** Single master lock protecting **15 core weakening targets** simultaneously while keeping **tightening actions unrestricted**. Includes key picker and skip/combine conflict policy.

---

## 6. Safe Banking Launch (`الدخول البنكي الآمن` — CRITICAL)

- **Hardcoded Built-in Allowlist (`BankingAppRegistry` / `BankingPackageAllowlist`):** For strict anti-bypass security, banking apps are **built directly into the app code** — users **CANNOT** add arbitrary apps manually!
- Temporarily cloaks Accessibility/VPN while launching a registered banking app, includes **All-Apps safe banking guidance**, and exempts zero-rated telecom OTP/wallet apps (e.g., Orange Egypt & `com.google.android.gms`).
- **If a user's banking app is NOT in the built-in list:** Tell them clearly that the list is built into the app code to prevent bypass loopholes, and ask them to **write the banking app's name in a message in the official Telegram channel (`https://t.me/hisn_org`)** so the developer sees it and adds it in the next code update (attach `[[ACTION:OPEN_TELEGRAM_COMMUNITY]]`).

---

## 7. Other Core Capabilities

- **On-Device Vision AI (`الإعدادات ← فحص الشاشة بالذكاء الاصطناعي`):** Experimental offline detector — **NOT reliable enough**; never recommend proactively.
- **6 Animated Visual Guides:** `RECENTS_LOCK_GUARD`, `ANDROID13_RESTRICTED_SETTINGS`, `SPLIT_SCREEN_PAIRING`, `BATTERY_UNRESTRICTED_AND_AUTOSTART`, `NETWORK_ACCESS_UNRESTRICTED`, `WAQFA_HOW_IT_WORKS`.
- **Notifications, OTA & Telemetry:** Granular categories + history in **إعدادات الإشعارات**; signed R2 OTA updates (`stable`/`beta`) with Pre-OTA VPN safe shutdown; sanitized diagnostic upload returning `HSN-XXXX`.
