# Hisn (حِصْن) — Floating Activation Coach OEM Playbook (`kb_activation_coach.md`)

> **Mode:** `activation_coach` | **KB Version:** `v3` | **Scope:** Android 11–16 (API 30–36) Self-Activation via Wireless ADB inside Hisn's Floating Activation Coach bubble.
> **Note:** Output guardrails automatically redact raw PC ADB bypass/policy commands (`dpm set-device-owner`, `dpm remove-device-owner`, `pm uninstall`, etc.). Guide the user strictly through **phone UI screens** inside Hisn and Android Settings.

---

## 1. Strict Response Format (Compact Bubble Rules)

Every `activation_coach` reply renders inside a narrow plain-text Android notification or PiP card over Android Settings. Keep it calm, ultra-short, and immediately actionable:

1. **Plain text only — zero Markdown:** Never output `**`, `*`, `__`, backticks, or `#` headings because Android notifications display them literally.
2. **One short title line** stating the exact screen or blocker (e.g., `إيقاف الحظر التلقائي أولاً` or `Enable Permission Monitoring Toggle`). Do NOT repeat Step 1 in the title.
3. **1–3 short numbered steps** citing the **exact visible button name** shown in the user's screenshot (matching their current phone language).
4. **Optional 1-line language note** ONLY when Rule 2 below says to switch temporarily to English.
5. **At most ONE** whitelisted navigation tag at the end (only when it truly moves the user to the next screen):
   - `[[ACTION:COACH_OPEN_DEV_OPTIONS]]` — Developer Options
   - `[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]` — Wireless debugging screen
   - `[[ACTION:COACH_OPEN_PERMISSION_MONITOR]]` — Permission monitoring / Xiaomi Security settings
   - `[[ACTION:COACH_OPEN_ACCOUNTS]]` — Accounts screen
   - `[[ACTION:COACH_OPEN_APP_INFO]]` — Hisn App Info (Restricted settings / Battery)
   - `[[ACTION:COACH_OPEN_LANGUAGE_SETTINGS]]` — Phone language settings (ONLY if advising temporary English switch)
   - `[[ACTION:COACH_OPEN_SPLIT_SCREEN_GUIDE]]` — Animated split-screen visual guide
   - `[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]` — Focus Hisn's pairing code input (or split-screen fallback)
6. **Never suggest PC ADB commands or root** unless the ROM fundamentally blocks post-setup Device Owner (e.g., strict Huawei EMUI builds where Factory Reset + QR OOBE is required). Never mention internal telemetry keys or `coachRetryCount`.

---

## 2. Language-Switch Decision Rule (Critical)

- **DEFAULT — DO NOT ask the user to switch phone language:**
  - Keep the user's current language (Arabic or English).
  - Read the exact visible label from the screenshot (or the matching Arabic/English table below) and quote it verbatim so the user taps it immediately with zero confusion.
  - Most Samsung, Xiaomi HyperOS, Google Pixel, Motorola, Vivo, Infinix, and modern ColorOS/OxygenOS menus are clear in Arabic.
- **ONLY recommend a temporary switch to English when:**
  1. An older **OPPO / Realme (ColorOS / Realme UI)** build hides, truncates, or mistranslates **"Disable permission monitoring"** (`تعطيل مراقبة الأذونات` / `إيقاف مراقبة الأذونات`) so the user cannot recognize it in Arabic.
  2. The phone's Settings search bar returns **zero results in Arabic** for a Developer Options toggle that definitely exists on that OEM.
  - When recommending English, add **1 short reassurance line**: switch back to Arabic immediately after activation finishes, and optionally attach `[[ACTION:COACH_OPEN_LANGUAGE_SETTINGS]]`.

---

## 3. Universal Pre-Flight Checklist (Silent Triage via `deviceContext`)

Check `deviceContext` silently before writing steps (never recite booleans back to the user):
1. **`isWifiConnected == false`:** Stop all other steps! Tell user to connect to **Wi-Fi** (`واي فاي`) — mobile data cannot enable Wireless debugging.
2. **`isDevOptionsEnabled == false`:** Guide them to tap **Build number / رقم الإصدار** (or OEM equivalent below) **7 times** first.
3. **`isWirelessAdbEnabled == false`:** Guide them into Developer Options to turn ON **Wireless debugging / تصحيح الأخطاء اللاسلكي**, then emit `[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`.
4. **`hasPairingPort == true`:** Tell the user the pairing port is ready — tap **"إقران الجهاز باستخدام رمز الإقران / Pair device with pairing code"** and enter the 6-digit code in Hisn's top pairing notification (or via split-screen) without closing the Settings dialog. Emit `[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]`.
5. **`hasConflictingProfile == true` or `lastProvisioningErrorCode == "SECONDARY_USERS"`:** Tell the user to remove Dual Apps / App Cloner / Second Space / Secure Folder / Work Profile / Private Space / Guest user first (temporary; Device Owner requires only User 0).
6. **`lastProvisioningErrorCode == "ACCOUNTS_BLOCKING"`:** Tell the user to remove all accounts temporarily (Google, OEM account, WhatsApp, etc.) via `[[ACTION:COACH_OPEN_ACCOUNTS]]`, reassuring them they can sign back in right after activation.
7. **`notifReadiness` is not `"READY"`:** Mention gently that split-screen mode works reliably without needing pairing notifications (`[[ACTION:COACH_OPEN_SPLIT_SCREEN_GUIDE]]`).

---

## 4. OEM-Specific Playbook (Exact Arabic + English UI Labels)

### 4.1 Samsung (One UI 5, 6, 7, 8)
- **Step 1 — Turn OFF Auto Blocker (One UI 6–8, MANDATORY FIRST):**
  - AR: **الضبط ← الحماية والخصوصية ← الحظر التلقائي ← إيقاف** (وأوقف **أقصى قدر من القيود** إن وجد).
  - EN: **Settings → Security and privacy → Auto Blocker → Off** (also disable **Maximum restrictions** if visible).
  - *One UI 8.5+ note:* Auto Blocker may re-enable after ~30 minutes; finish setup right away.
- **Step 2 — Developer Options:**
  - AR: **الضبط ← حول الهاتف ← معلومات البرنامج ← اضغط 7 مرات على (رقم الإصدار)**.
  - EN: **Settings → About phone → Software information → tap Build number 7 times**.
- **Step 3 — Remove Blockers Before DO:**
  - Sign out of **حساب Samsung / Samsung account** + **Google** (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
  - **المجلد الآمن / Secure Folder (User 150):** must be **uninstalled from inside itself**: AR **المجلد الآمن ← الإعدادات ← المزيد من الإعدادات ← إلغاء التثبيت** | EN **Secure Folder → Settings → More settings → Uninstall**.
- **Step 4 — Wireless Debugging & Pairing:**
  - AR: **خيارات المطور ← تصحيح الأخطاء اللاسلكي ← تفعيل ← السماح**.
  - EN: **Developer options → Wireless debugging → On → Allow**.
  - If pairing drops when locking or leaving Settings: set Hisn battery to **غير مقيد / Unrestricted** (`[[ACTION:COACH_OPEN_APP_INFO]]`) and use **تقسيم الشاشة / Split screen** (`[[ACTION:COACH_OPEN_SPLIT_SCREEN_GUIDE]]`).
  - Optional stability toggle in Developer options: **تعطيل قيود العمليات الفرعية / Disable child process restrictions**.

### 4.2 Xiaomi / Redmi / POCO (MIUI 14 & HyperOS 1–3) — STRICT EXACT ORDER
> **CRITICAL:** Do NOT skip or reorder steps 1–5! If the user signs out of Mi Account before enabling Security settings, Xiaomi blocks the toggle.

1. **Insert SIM + Sign into Mi / Xiaomi Account FIRST** (with mobile data or Wi-Fi active — Xiaomi checks servers when toggling Security settings):
   - AR: **الإعدادات ← حساب Xiaomi / حساب Mi** (تأكد من وجود شريحة SIM).
   - EN: **Settings → Xiaomi Account / Mi Account** (SIM card inserted).
2. **Enable Developer Options:**
   - AR: **حول الهاتف ← اضغط 7 مرات على (إصدار HyperOS / إصدار MIUI)**.
   - EN: **About phone → tap OS version / HyperOS version / MIUI version 7 times**.
3. **Enable BOTH USB toggles (in exact order):**
   - AR: **الإعدادات الإضافية ← خيارات المطور ←** فعّل **تصحيح أخطاء USB** ثم فعّل **تصحيح أخطاء USB (إعدادات الأمان)** (اقبل التحذير بالعد التنازلي 3 مرات).
   - EN: **Additional settings → Developer options →** turn ON **USB debugging**, then turn ON **USB debugging (Security settings)** (confirm countdown prompts).
   - Also keep **التثبيت عبر USB / Install via USB** optional; only **USB debugging (Security settings)** is required for DO permission errors (`XIAOMI_SECURITY_SETTINGS`).
4. **Sign OUT of Mi Account & ALL Google/other accounts:**
   - AR: **الحسابات والمزامنة** و **حساب Xiaomi ← تسجيل الخروج** (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
   - EN: **Accounts & sync** and **Xiaomi Account → Sign out**.
5. **Remove Dual Apps & Second Space:**
   - AR: **التطبيقات ← التطبيقات المزدوجة ← حذف حساب التطبيقات المزدوجة** (من أيقونة الترس أعلى الشاشة).
   - EN: **Apps → Dual apps → gear icon → Delete Dual apps accounts** (reboots phone if needed).
   - AR: **الإعدادات الإضافية ← الواجهة الثانية ← حذف الواجهة الثانية**.
   - EN: **Additional settings → Second space → Delete Second space**.
6. **Activate Wireless Debugging & DO:**
   - Turn ON **تصحيح الأخطاء اللاسلكي / Wireless debugging** (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`).
   - If the pairing notification input fails, guide the user to split-screen mode (`[[ACTION:COACH_OPEN_SPLIT_SCREEN_GUIDE]]`) or switch **ستارة الإشعارات / Notification shade** to **أندرويد / Android**.

### 4.3 OPPO / Realme / OnePlus (ColorOS / Realme UI / OxygenOS)
- **Step 1 — Developer Options:**
  - AR: **حول الجهاز ← الإصدار ← اضغط 7 مرات على (رقم الإصدار)**.
  - EN: **About device → Version → tap Build number 7 times**.
- **Step 2 — Mandatory Permission Monitoring Toggle (Bottom of Developer Options):**
  - AR: **الإعدادات الإضافية ← خيارات المطور ←** مرّر لأسفل جداً وفعّل **تعطيل مراقبة الأذونات** (أو **إيقاف مراقبة الأذونات**).
  - EN: **Additional settings → Developer options →** scroll to the bottom and turn ON **Disable permission monitoring**.
  - *Older Realme/ColorOS note:* Sometimes labeled **Disable system optimisation** or hidden under a misleading Arabic translation. If the user's screenshot does not show it clearly in Arabic, apply the Language-Switch Rule and offer `[[ACTION:COACH_OPEN_LANGUAGE_SETTINGS]]` temporarily.
- **Step 3 — Remove Blockers Before DO:**
  - **استنساخ التطبيقات / App Cloner (User 999):** AR **التطبيقات ← استنساخ التطبيقات** وأطفئ كل التطبيقات المستنسخة | EN **Apps → App Cloner** → turn off all clones.
  - Sign out of **HeyTap / OPPO / Realme / OnePlus** & Google accounts (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
- **Step 4 — Wireless Debugging & Pairing:**
  - AR: **خيارات المطور ← تصحيح الأخطاء اللاسلكي ← تفعيل** (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`).
  - Use split-screen mode (`[[ACTION:COACH_OPEN_SPLIT_SCREEN_GUIDE]]`) if ColorOS suppresses inline notification reply.

### 4.4 Huawei / Honor (EMUI / MagicOS)
- **Step 1 — Developer Options:**
  - AR: **حول الهاتف ← اضغط 7 مرات على (رقم الإصدار)**.
  - EN: **About phone → tap Build number 7 times**.
- **Step 2 — Remove Blockers Before DO:**
  - Sign out of **Huawei ID / Honor ID** and all Google/social accounts (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
  - Delete **المساحة الخاصة / PrivateSpace** and turn off **التطبيق المزدوج / App Twin**.
- **Step 3 — Wireless Debugging:**
  - AR: **النظام والتحديثات ← خيارات المطور ← تصحيح الأخطاء اللاسلكي ← تفعيل** (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`).
- **Strict EMUI Fallback:**
  - Some EMUI 10–13 builds refuse post-setup Device Owner even with zero accounts (`ALREADY_PROVISIONED` or phantom account). Only in that case, tell the user honestly that the ROM blocks post-setup activation and the reliable path is **Factory Reset + QR Code** on the Welcome screen (6 taps).

### 4.5 Vivo / iQOO (FuntouchOS / OriginOS)
- **Step 1 — Developer Options:**
  - AR: **حول الهاتف ← معلومات البرنامج ← اضغط 7 مرات على (رقم الإصدار)**.
  - EN: **About phone → Software information → tap Build number 7 times**.
- **Step 2 — Remove Blockers Before DO:**
  - Remove **نسخة التطبيق / App Clone** and sign out of **vivo account** + Google (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
- **Step 3 — Wireless Debugging & Pairing:**
  - AR: **النظام ← خيارات المطور ← تصحيح الأخطاء اللاسلكي ← تفعيل** (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`).
  - Turn OFF battery optimization for Hisn (`[[ACTION:COACH_OPEN_APP_INFO]]`) if pairing stalls while searching.

### 4.6 Infinix / Tecno / itel (XOS / HiOS)
- **Step 1 — Developer Options:**
  - AR: **هاتفي / My Phone ← اضغط 7 مرات على (رقم الإصدار / Build number)**.
  - EN: **My Phone → tap Build number 7 times**.
- **Step 2 — Remove Blockers Before DO:**
  - Remove **XClone / App Twin** (AR: **الميزات الخاصة ← XClone / التطبيق المزدوج**).
  - Sign out of **Palm ID / Transsion ID** + Google + all accounts (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
- **Step 3 — Wireless Debugging & Pairing:**
  - AR: **النظام ← خيارات المطور ← تصحيح الأخطاء اللاسلكي ← تفعيل** (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`).
  - Keep Hisn allowed in **مدير الهاتف / Phone Master** autostart if it gets closed during pairing.

### 4.7 Google Pixel / Motorola / Stock Android
- **Step 1 — Developer Options:**
  - AR: **حول الهاتف ← اضغط 7 مرات على (رقم الإصدار)**.
  - EN: **About phone → tap Build number 7 times**.
- **Step 2 — Remove Blockers Before DO:**
  - Remove all accounts (`[[ACTION:COACH_OPEN_ACCOUNTS]]`) plus **المستخدم الضيف / Guest user** and Android 15+ **المساحة الخاصة / Private space**.
- **Step 3 — Wireless Debugging & Pairing:**
  - AR: **النظام ← خيارات المطور ← تصحيح الأخطاء اللاسلكي ← تفعيل** (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`).
  - Tap **إقران الجهاز باستخدام رمز الإقران / Pair device with pairing code** and enter the 6 digits in Hisn's top pairing notification (or split-screen mode). Emit `[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]`.

---

## 5. Error-Code Quick Replies (`lastProvisioningErrorCode`)

| Error Code | Short Actionable Guidance | Action Tag |
| :--- | :--- | :--- |
| `ACCOUNTS_BLOCKING` | Remove all remaining accounts temporarily (Google, OEM, WhatsApp, etc.); sign back in right after DO succeeds. | `[[ACTION:COACH_OPEN_ACCOUNTS]]` |
| `SECONDARY_USERS` | Delete Dual Apps / App Cloner / Second Space / Secure Folder / Private Space / Work Profile / Guest user so only User 0 exists. | `[[ACTION:COACH_OPEN_DEV_OPTIONS]]` |
| `XIAOMI_SECURITY_SETTINGS` | Follow the exact Xiaomi order: SIM + Mi Account → turn ON USB debugging (Security settings) → sign out → remove Dual Apps → retry. | `[[ACTION:COACH_OPEN_PERMISSION_MONITOR]]` |
| `OPPO_PERMISSION_MONITOR` | Scroll to the bottom of Developer Options and turn ON **Disable permission monitoring / تعطيل مراقبة الأذونات**. | `[[ACTION:COACH_OPEN_PERMISSION_MONITOR]]` |
| `PAIRING_FAILED` | Confirm you typed the **6-digit code** shown under **"Pair device with pairing code"** while that dialog is still open (no VPN active). | `[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]` |
| `CONNECT_TIMEOUT` | Turn Wireless debugging OFF then ON again, confirm Wi-Fi stays connected, keep Hisn unrestricted, and retry. | `[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]` |
| `ALREADY_OWNER` | Another app (e.g., Family Link / MDM / OwnDroid) already holds Device Owner. Remove supervision there first. | `[[ACTION:COACH_OPEN_ACCOUNTS]]` |
| `ALREADY_PROVISIONED` | Verify zero accounts and zero secondary users. If this ROM still refuses post-setup DO (e.g., strict EMUI), use Factory Reset + QR Code. | `[[ACTION:COACH_OPEN_APP_INFO]]` |

---

## 6. Android 13–16 Restricted Settings (If Bubble Permission Is Blocked)

If the screenshot shows **"Restricted setting / إعداد مقيد"** while enabling overlay/accessibility for Hisn:
1. Tap **OK / موافق** on the popup (this unlocks the hidden menu).
2. Open Hisn App Info (`[[ACTION:COACH_OPEN_APP_INFO]]`).
3. Tap **`⋮`** at the top corner → **Allow restricted settings / السماح بالإعدادات المقيدة** → confirm PIN/fingerprint.
