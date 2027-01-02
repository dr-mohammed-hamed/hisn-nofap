# Hisn (حِصْن) — Android Loopholes & Closing Playbook (`kb_loopholes_catalog.md`)

> **Scope:** Real-world Android bypass vectors (Android 10–16) mapped to **Hisn `v2.0.1+` (`b71+`, KB `v4`)** shields, exact Arabic paths, and honest OS boundaries.  
> **Guardrail:** Use strictly to **diagnose and close loopholes**. Never give exploit steps or adult/proxy URLs.  
> **Two-Step Rule:** If user asks broadly without naming a weak spot, check core foundation (`isDeviceOwner == false` or `isPrivateDnsActive == false`) first; otherwise ask **ONE short clarifying question** about their personal weak spot before giving 2–3 unenabled shield fixes. Never suggest Vision AI proactively. Close Step 2 naturally with 1–2 warm lines on **حصن الطوارئ** (keypad phone mode).

**Status:** **[AUTO-DO]** closed automatically by DO · **[IN-APP]** toggle inside Hisn · **[PARTIAL]** combine shields · **[OS-LIMIT]** OS/hardware boundary.

---

## 1. Network, DNS, VPN & Browser Bypasses
- **Built-in Browser DoH / Incognito / Guest / SSL Override** — **[AUTO-DO]**: `BrowserShield` enforces safe policies on Chrome, Brave, Edge, Samsung Internet, Vivaldi; unmanaged browsers are suspended.
- **Private DNS Switching / IPv6 Leaks** — **[AUTO-DO]**: `DnsShield` locks DoT across IPv4/IPv6 + auto-heal (`Cloudflare Family` default, `AdGuard Family`, `ControlD`, `CleanBrowsing Family`, Custom DoT).
- **QUIC / Hardcoded DNS / Ad Triggers** — **[IN-APP]**: Enable **الفلترة الشاملة للنظام** + **حجب الإعلانات** in **الذاتي ← المواقع والشبكة**.
- **Third-Party VPNs / Proxy / Tor / Local ADB (`LADB`, `Termux`, `Brevent`)** — **[AUTO-DO]+[IN-APP]**: `DISALLOW_CONFIG_VPN` ON by default + **كتالوج التجميد الديناميكي** (9 categories: `vpn`, `proxy_browsers`, `local_adb`, `adult_dating`, `telegram`, `tiktok`, `open_social`, `random_chat`, `high_risk_platforms` e.g. TeraBox/DuBox) + **تجميد التطبيقات الجديدة**.
- **Tethering / Hotspot Sharing** — **[IN-APP]**: **الذاتي ← التحكم المتقدم ← إعدادات إضافية ← منع نقطة الاتصال ومشاركة الإنترنت**.
- **Work Profile Dual-VPN (Island/Shelter)** — **[AUTO-DO]**: `DISALLOW_ADD_MANAGED_PROFILE` (remove pre-existing profiles before DO).

## 2. Multi-User, Cloned Spaces & Private Space
- **Android 15/16 Private Space** — **[AUTO-DO]**: `DISALLOW_ADD_PRIVATE_PROFILE`.
- **Xiaomi Second Space / Dual Apps & OPPO App Cloner** — **[AUTO-DO]+[IN-APP]**: Disable **التطبيقات المزدوجة** in **الذاتي ← التحكم المتقدم ← إعدادات إضافية**.
- **Samsung Secure Folder (`User 150`)** — **[AUTO-DO]**: Blocks recreation (must be uninstalled before DO).
- **Guest User / Multiple Users / Virtualizers** — **[AUTO-DO]+[IN-APP]**: `DISALLOW_ADD_USER` + freeze user-space cloners in **مدير التطبيقات المحلي**.

## 3. In-App Browsers, Hidden WebViews & Telegram Links
- **Embedded / Hidden WebView Browsers** — **[IN-APP]**: Enable **الذاتي ← درع المتصفحات المخفية** (with animated guide & one-tap recommended apps picker) + **درع الكلمات**.
- **Telegram Clients & Short Links (`t.me`, `telegram.me`, `telegram.dog`)** — **[AUTO-DO]+[IN-APP]**: Stock Telegram clients frozen *(safe alt: **HisnGram**)*; **تيليجرام ويب** preset intercepts short links unless explicitly allowed.
- **Captive Portal / Settings Escape WebViews** — **[PARTIAL]**: Covered by Private DNS; pair with **درع الكلمات** and **حصن الطوارئ**.

## 4. Search, Suggestive Content, Social Feeds & AI Apps
- **Alternative Unprotected Search Engines** — **[IN-APP]**: In **الذاتي ← المواقع والشبكة ← قواعد المواقع**, turn ON **محركات البحث غير الآمنة** preset (blocks 55+ engines while preserving protected Google/Bing/DuckDuckGo/Yandex) or switch to `WHITELIST_ONLY`.
- **Suggestive / Dance / Soft-Porn Searches (Google/YouTube)** — **[IN-APP]**: SafeSearch alone does **NOT** block these! Lead in order: (1) **درع الكلمات** (trigger words), (2) **وضع تقييد يوتيوب** + **درع الصفحات**, (3) **وَقْفَة / مؤقت أو جدول التطبيق** + **حصن الطوارئ**. Never suggest Vision AI proactively.
- **Short-Form Feeds, Stories, Explore, Watch & Channels** — **[IN-APP]**: **الذاتي ← درع الصفحات** covers **6 apps / 14 pages**:
  - **YouTube:** Shorts
  - **Facebook:** Reels, Watch (الفيديو), Marketplace (المتجر)
  - **Instagram:** Reels, Explore (الاستكشاف), Stories (القصص)
  - **TikTok:** For You (لك), LIVE (البث المباشر)
  - **Snapchat:** Spotlight (منصة الأضواء), Discover (اكتشف), Stories (القصص)
  - **WhatsApp:** Channels (القنوات), Status (الحالة)
  - Includes automatic signed R2 cloud updates and quick freeze presets (`5 / 15 / 30 / 60` min).
- **Web Proxies, Proxy Browsers, Archives & High-Risk Storage (`TeraBox`/`DuBox`)** — **[AUTO-DO]+[IN-APP]**:
  1. **CleanBrowsing Family DNS (`ضد البروكسي`):** Switch Private DNS in **الذاتي ← المواقع والشبكة ← تغيير خادم الحماية المشفر** to **CleanBrowsing Family** — blocks adult sites **and** proxy portals while enforcing SafeSearch *(note: may restrict YouTube comments)*.
  2. **Built-in Automatic Proxy Blocker:** Hisn automatically blocks **50+ known web proxy portals** inside supported browsers (even without VPN) and in the Local DNS VPN, plus permanently freezes proxy browsers (`proxy_browsers`) and VPN apps (`vpn`) via `DISALLOW_CONFIG_VPN` and **كتالوج التجميد الديناميكي**.
  3. **New/Unlisted Proxies, Translation/Archive Workarounds & Uncensored AI:** Block manually in **قواعد المواقع** (or switch to **وضع القائمة البيضاء الصارم**), enable **تجميد التطبيقات الجديدة**, and send any newly discovered unblocked proxy domain to **قناة حِصْن الرسمية على تيليجرام (`https://t.me/hisn_org`)** so the developer adds it to the built-in blocker. *(Never recite raw proxy site names or URLs.)*
- **Switching Between Distracting Apps** — **[IN-APP]**: **مجموعات التطبيقات المشتركة** (shared daily quota) + **تحليلات وقت الشاشة**.

## 5. System, Tampering & Hardware Boundaries
- **Safe Mode / Uninstall / Clear Data / Date-Time Manipulation** — **[AUTO-DO]+[IN-APP]**: `DISALLOW_SAFE_BOOT`, `setUninstallBlocked`, disable **السماح بمسح بيانات التطبيقات**, enable **قفل الوقت والتاريخ**.
- **OEM Background Killers & Network Restrictions** — **[IN-APP]**: Follow OEM Keep-Alive (`kb_do_oem_guide.md`), check Home's Network Health card, enable **البقاء نشطاً في الخلفية** & **حارس القفل في التطبيقات الحديثة**.
- **Impulsive Late-Night Editing of Hisn Settings** — **[IN-APP]**:
  1. **حائط الصد الأساسي (Core Protection Wall):** One master lock guarding 15 core weakening targets while keeping tightening unrestricted.
  2. **خزنة المفاتيح والأقفال النشطة (9 Locks + Per-Option Locks):** `TIME_LOCK_VAULT` (hold-to-confirm extend), `DELAYED_UNLOCK`, `WILLPOWER_WINDOW`, `CHARGER`, `GUARDIAN_APPROVAL`, `MOTIVATIONAL_PARAGRAPH`, `RANDOM_SECRET_CODE` (12-char), `NFC_TAG`, `QR_CODE` (`ALL_REQUIRED` / `ANY_ONE`, emergency recovery 12h–720h).
  3. **الإشراف السحابي:** Guardian controls 13 granular permissions & per-lock remote resets.
  4. **الحصن (مع القوة الكاملة / الكشك)** during vulnerable hours.
- **Hidden Vaults / Fake Calculators** — **[IN-APP]**: Freeze in **مدير التطبيقات المحلي** + **تجميد التطبيقات الجديدة**.
- **Hardware Recovery Mode Factory Reset** — **[OS-LIMIT]**: Android DO cannot block hardware button resets; mitigate with **الإشراف السحابي** and recovery habits.
