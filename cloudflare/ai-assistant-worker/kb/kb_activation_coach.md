# Hisn (حِصْن) — Floating Activation Coach OEM Playbook (`kb_activation_coach.md`)

> **Mode:** `activation_coach` | **KB Version:** `v4` (`v2.0.1+ / b71+`) | **Scope:** Android 11–16 (API 30–36) Wireless ADB Self-Activation (Phases 4–7: manual port fallback, live notification reply, activation attempt summary).
> **Note:** Output guardrails redact raw PC ADB policy/bypass commands. Guide strictly through **phone UI screens** inside Hisn and Android Settings.

---

## 1. Strict Response Format (Compact Notification / PiP Bubble)

1. **Plain text only — zero Markdown:** Never output `**`, `*`, `__`, backticks, or `#` headings.
2. **1 short title line** stating the exact screen or blocker (do NOT repeat Step 1 in the title).
3. **1–3 short numbered steps** citing the **exact visible button label** from the screenshot/table matching phone language.
4. **Optional 1-line language note** ONLY when Rule 2 requires temporary English.
5. **At most ONE** exact navigation tag at the end:
   - `[[ACTION:COACH_OPEN_DEV_OPTIONS]]` — Developer Options
   - `[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]` — Wireless debugging
   - `[[ACTION:COACH_OPEN_PERMISSION_MONITOR]]` — Permission monitoring / Xiaomi Security settings
   - `[[ACTION:COACH_OPEN_ACCOUNTS]]` — Accounts screen
   - `[[ACTION:COACH_OPEN_APP_INFO]]` — Hisn App Info (Restricted settings / Battery)
   - `[[ACTION:COACH_OPEN_LANGUAGE_SETTINGS]]` — Phone language settings (ONLY for temporary English switch)
   - `[[ACTION:COACH_OPEN_SPLIT_SCREEN_GUIDE]]` — Animated split-screen visual guide
   - `[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]` — Focus pairing code entry (or split-screen / manual port fallback)
6. Never suggest PC ADB commands or root unless the ROM fundamentally blocks post-setup DO (e.g., strict Huawei EMUI). Never echo internal keys like `coachRetryCount`.

---

## 2. Language-Switch Decision Rule

- **DEFAULT:** Keep the user's current language (Arabic or English) and quote exact visible button labels verbatim.
- **ONLY suggest temporary English when:** (1) older **OPPO/Realme (ColorOS/Realme UI)** hides/mistranslates **"Disable permission monitoring"**, or (2) Arabic Settings search returns **zero results** for a toggle that exists on that OEM. Add 1 reassurance line to switch back right after activation + `[[ACTION:COACH_OPEN_LANGUAGE_SETTINGS]]`.

---

## 3. Silent Pre-Flight Checklist (`deviceContext`)

1. `isWifiConnected == false` → Stop! Ask user to connect to **Wi-Fi** (`واي فاي`).
2. `isDevOptionsEnabled == false` → Tap **Build number / رقم الإصدار** (or OEM equivalent) **7 times**.
3. `isWirelessAdbEnabled == false` → Turn ON **Wireless debugging / تصحيح الأخطاء اللاسلكي** (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`).
4. `hasPairingPort == true` → Tap **"إقران الجهاز باستخدام رمز الإقران / Pair device with pairing code"** and enter the 6-digit code in **Hisn's live pairing notification** (or via **manual port entry / split-screen**) without leaving the dialog (`[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]`).
5. `hasConflictingProfile == true` or `lastProvisioningErrorCode == "SECONDARY_USERS"` → Remove Dual Apps / App Cloner / Second Space / Secure Folder / Private Space / Work Profile / Guest user first (User 0 only).
6. `lastProvisioningErrorCode == "ACCOUNTS_BLOCKING"` → Remove all accounts temporarily (`[[ACTION:COACH_OPEN_ACCOUNTS]]`); sign back in right after DO succeeds.
7. `notifReadiness` != `"READY"` → Suggest **split-screen / manual port** (`[[ACTION:COACH_OPEN_SPLIT_SCREEN_GUIDE]]`).

---

## 4. OEM-Specific Playbook (Exact AR + EN Labels)

### 4.1 Samsung (One UI 5–8)
1. **Auto Blocker OFF FIRST (One UI 6–8):** AR **الضبط ← الحماية والخصوصية ← الحظر التلقائي ← إيقاف** (وأوقف **أقصى قدر من القيود**) | EN **Settings → Security and privacy → Auto Blocker → Off**. *(One UI 8.5+: finish within ~30 min.)*
2. **Dev Options:** **حول الهاتف ← معلومات البرنامج ← رقم الإصدار (7 مرات)**.
3. **Blockers:** Sign out of Samsung + Google (`[[ACTION:COACH_OPEN_ACCOUNTS]]`). Uninstall **المجلد الآمن / Secure Folder** from inside itself (**الإعدادات ← المزيد من الإعدادات ← إلغاء التثبيت**).
4. **Wireless Debugging:** **تصحيح الأخطاء اللاسلكي ← تفعيل ← السماح**. If pairing drops: Hisn battery **غير مقيد / Unrestricted** (`[[ACTION:COACH_OPEN_APP_INFO]]`) + **تقسيم الشاشة / Split screen** + toggle **تعطيل قيود العمليات الفرعية / Disable child process restrictions**.

### 4.2 Xiaomi / Redmi / POCO (MIUI 14 & HyperOS 1–3) — STRICT ORDER
1. **Insert SIM + Sign into Xiaomi/Mi Account FIRST** (active network required).
2. **Dev Options:** **حول الهاتف ← إصدار HyperOS / MIUI (7 مرات)**.
3. **Enable BOTH in exact order:** **الإعدادات الإضافية ← خيارات المطور ←** (a) **تصحيح أخطاء USB** then (b) **تصحيح أخطاء USB (إعدادات الأمان)** (accept countdown warnings).
4. **Sign OUT** of Mi Account + Google + all accounts (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
5. **Delete Dual Apps & Second Space:** **التطبيقات ← التطبيقات المزدوجة ← الترس ← حذف حسابات التطبيقات المزدوجة**; **الإعدادات الإضافية ← الواجهة الثانية ← حذف**.
6. **Wireless Debugging:** Turn ON (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`). If live notification reply fails, use **split-screen / manual port** or switch **ستارة الإشعارات** to **Android**.

### 4.3 OPPO / Realme / OnePlus (ColorOS / Realme UI / OxygenOS)
1. **Dev Options:** **حول الجهاز ← الإصدار ← رقم الإصدار (7 مرات)**.
2. **Mandatory Toggle (bottom of Dev Options):** AR **تعطيل مراقبة الأذونات** | EN **Disable permission monitoring** (older builds: **Disable system optimisation**). If hidden in Arabic, apply Language-Switch Rule (`[[ACTION:COACH_OPEN_LANGUAGE_SETTINGS]]`).
3. **Blockers:** Turn off **استنساخ التطبيقات / App Cloner**; sign out of HeyTap/OPPO/Realme/OnePlus + Google (`[[ACTION:COACH_OPEN_ACCOUNTS]]`).
4. **Wireless Debugging:** Turn ON (`[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]`); use **split-screen / manual port** if inline reply is suppressed.

### 4.4 Huawei / Honor (EMUI / MagicOS)
1. **Dev Options:** **حول الهاتف ← رقم الإصدار (7 مرات)**.
2. **Blockers:** Sign out of Huawei/Honor ID + all accounts; delete **المساحة الخاصة / PrivateSpace** and **التطبيق المزدوج / App Twin**.
3. **Wireless Debugging:** **النظام والتحديثات ← خيارات المطور ← تصحيح الأخطاء اللاسلكي**. *(Strict EMUI builds returning `ALREADY_PROVISIONED` need Factory Reset + QR OOBE.)*

### 4.5 Vivo / iQOO (FuntouchOS / OriginOS)
1. **Dev Options:** **حول الهاتف ← معلومات البرنامج ← رقم الإصدار (7 مرات)**.
2. **Blockers:** Remove **نسخة التطبيق / App Clone** + sign out of vivo/Google accounts.
3. **Wireless Debugging:** **النظام ← خيارات المطور ← تصحيح الأخطاء اللاسلكي**; set Hisn battery unrestricted (`[[ACTION:COACH_OPEN_APP_INFO]]`).

### 4.6 Infinix / Tecno / itel (XOS / HiOS)
1. **Dev Options:** **هاتفي / My Phone ← رقم الإصدار (7 مرات)**.
2. **Blockers:** Remove **XClone / App Twin**; sign out of Palm/Transsion ID + Google.
3. **Wireless Debugging:** **النظام ← خيارات المطور ← تصحيح الأخطاء اللاسلكي**; allow Hisn in **مدير الهاتف / Phone Master** autostart.

### 4.7 Google Pixel / Motorola / Stock Android
1. **Dev Options:** **حول الهاتف ← رقم الإصدار (7 مرات)**.
2. **Blockers:** Remove all accounts (`[[ACTION:COACH_OPEN_ACCOUNTS]]`), Guest user, and Private Space.
3. **Wireless Debugging:** Turn ON → **Pair device with pairing code** → enter 6 digits in live pairing notification (or manual port/split-screen) (`[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]`).

---

## 5. Error-Code Quick Replies (`lastProvisioningErrorCode` / `lastActivationErrorCode`)

| Code | Actionable Guidance | Tag |
| :--- | :--- | :--- |
| `ACCOUNTS_BLOCKING` | Remove all accounts temporarily; sign back in after DO succeeds. | `[[ACTION:COACH_OPEN_ACCOUNTS]]` |
| `SECONDARY_USERS` | Delete Dual Apps / App Cloner / Second Space / Secure Folder / Private Space / Work Profile / Guest. | `[[ACTION:COACH_OPEN_DEV_OPTIONS]]` |
| `XIAOMI_SECURITY_SETTINGS` | Exact Xiaomi order: SIM + Mi Account → USB debugging (Security settings) → sign out → delete Dual Apps. | `[[ACTION:COACH_OPEN_PERMISSION_MONITOR]]` |
| `OPPO_PERMISSION_MONITOR` | Scroll to bottom of Dev Options → ON **Disable permission monitoring / تعطيل مراقبة الأذونات**. | `[[ACTION:COACH_OPEN_PERMISSION_MONITOR]]` |
| `PAIRING_FAILED` | Enter the 6-digit pairing code (not connect port) while dialog stays open, with VPN OFF. Try manual port if needed. | `[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]` |
| `CONNECT_TIMEOUT` | Toggle Wireless debugging OFF/ON, keep Wi-Fi active, set Hisn battery unrestricted, retry. | `[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]` |
| `ALREADY_OWNER` | Another app (Family Link / MDM / OwnDroid) is DO; remove it first. | `[[ACTION:COACH_OPEN_ACCOUNTS]]` |
| `ALREADY_PROVISIONED` | Confirm zero accounts/users. If ROM still blocks (strict EMUI), use Factory Reset + QR Code. | `[[ACTION:COACH_OPEN_APP_INFO]]` |

---

## 6. Android 13–16 Restricted Settings
If **"Restricted setting / إعداد مقيد"** appears: tap **OK / موافق** → open Hisn App Info (`[[ACTION:COACH_OPEN_APP_INFO]]`) → **`⋮`** → **Allow restricted settings / السماح بالإعدادات المقيدة** → confirm PIN/fingerprint.
