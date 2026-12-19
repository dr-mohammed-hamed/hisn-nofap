# Hisn (حِصْن) — Device Owner Provisioning, Wireless ADB & OEM Keep-Alive Guide (`kb_do_oem_guide.md`)

> **Scope:** Android 10–16 (API 29–36) | Wireless ADB (Android 11+ without PC), Silent Activation Upgrade, USB ADB, and QR OOBE Provisioning.  
> **UI Entry in Hisn:** **الرئيسية ← تفعيل صلاحية مالك الجهاز** or **الإعدادات ← صلاحية مسؤول الجهاز** (`ProvisioningWizardActivity`).

---

## 1. Ways to Activate Device Owner (DO) in Hisn

1. **التفعيل اللاسلكي بدون كمبيوتر (Wireless ADB — Android 11+ Recommended):**
   - Requires Android 11+ and active **Wi-Fi** (mobile data cannot turn on Wireless Debugging).
   - Done inside Hisn's **معالج التفعيل (`ProvisioningWizardActivity`)** using **تقسيم الشاشة (`Split-Screen`)** with **خيارات المطور ← تصحيح الأخطاء اللاسلكي (`Wireless debugging`)** and the 6-digit pairing code.
   - Includes **loopback port probing**, **atomic setup bypass**, **secondary-profile risk warnings**, and an **animated Split-Screen guide** inside the app.
   - On supported upgrades where Hisn already holds privileges or is upgrading its activation state, the wizard provides a **Silent Activation Upgrade** path automatically.
2. **التفعيل عبر الكمبيوتر (USB ADB — Android 7–16):**
   - Enable USB Debugging, connect phone to PC, remove all accounts and secondary users, and run:
     ```bash
     adb shell dpm set-device-owner com.drmohammed.antiporn/.AdminReceiver
     ```
     *(Verify exact receiver name shown inside Hisn's Provisioning Wizard.)*
3. **التفعيل بعد الفورمات عبر QR Code (QR OOBE Provisioning):**
   - Best fallback if a strict OEM ROM (e.g., some Huawei EMUI builds) refuses post-setup ADB provisioning.
   - After Factory Reset, on the Welcome screen ("مرحباً"), tap **6 times** to launch the QR scanner, connect to Wi-Fi, and scan Hisn's provisioning QR code.

---

## 2. Common `dpm set-device-owner` & Wireless ADB Errors (Exact Fixes)

### Error 1: Existing Accounts on Device
- **Error:** `Not allowed to set the device owner because there are already some accounts on the device`
- **Why:** Android blocks DO if **any** account exists on User 0 (Google, Samsung, Mi, Huawei ID, WhatsApp, Telegram, Facebook, Exchange, or hidden SIM/OEM accounts).
- **Fix:**
  1. Remove all accounts from **الإعدادات ← الحسابات / كلمات المرور والحسابات**.
  2. Sign out of OEM accounts (Samsung Account, Mi Account, Huawei ID).
  3. On PC ADB, confirm zero accounts remain with `adb shell dumpsys account`.
  4. If a stubborn account stays, temporarily eject the SIM and reboot, or temporarily uninstall the app holding it.
  5. **Reassurance:** Immediately after DO activates, sign back into Google, WhatsApp, and all accounts normally!

### Error 2: Secondary Users, Dual Apps, Work Profile, Private Space, or Secure Folder
- **Error:** `Not allowed to set the device owner because there are already several users on the device`
- **Why:** Device Owner requires **only User 0**. Common blockers:
  - **User `10` / `11`:** Guest user, Work Profile (Island/Shelter), Xiaomi **Second Space (`الواجهة الثانية`)**, or Android 15+ **Private Space (`المساحة الخاصة`)**.
  - **User `150`:** Samsung **Secure Folder (`المجلد الآمن`)**.
  - **User `999`:** Xiaomi **Dual Apps (`التطبيقات المزدوجة`)** or OPPO/Realme/OnePlus **App Cloner (`استنساخ التطبيقات`)**.
- **Fix:**
  1. Delete Dual Apps / App Cloner / Second Space / Private Space / Secure Folder / Work Profile / Guest User from Android Settings. (Hisn's wizard also shows a dedicated risk warning dialog for secondary profiles and Private Space.)
  2. On Samsung, **Secure Folder (`User 150`)** must be uninstalled from inside **المجلد الآمن ← الإعدادات ← المزيد من الإعدادات ← إلغاء التثبيت**.
  3. On Xiaomi/OPPO/Stock Android, if a ghost profile remains, check `adb shell pm list users` and remove any ID other than `0` via `adb shell pm remove-user <ID>`.

### Error 3: `SecurityException: Neither user 2000 nor current process has MANAGE_DEVICE_ADMINS`
- **Xiaomi/Redmi/POCO:** Enable **تصحيح أخطاء USB (إعدادات الأمان)** (`USB debugging (Security settings)`).
- **OPPO/Realme/OnePlus:** Enable **تعطيل مراقبة الأذونات** (`Disable permission monitoring`) at the bottom of Developer Options.

### Error 4: `device owner is already set`
- Another MDM/parental app (e.g., Google Family Link, corporate MDM, OwnDroid, Dhizuku) is already DO. Remove supervision from that app first (or Factory Reset if locked).

### Error 5: `device is already provisioned` / `user_setup_complete`
- Double-check zero accounts & zero secondary users; if the ROM still blocks post-setup ADB DO, use **QR OOBE Provisioning** after Factory Reset.

### Error 6: Wireless Debugging Pairing Failures (Android 11–16)
| Symptom | Cause | Exact Fix |
| :--- | :--- | :--- |
| عالق على **"جاري البحث عن خدمة الاقتران"** | Battery saver pauses mDNS when Hisn leaves foreground | Set Hisn battery to **غير مقيد (`Unrestricted`)** and use **تقسيم الشاشة (`Split-Screen`)** following Hisn's animated visual guide. |
| **`Unable to start pairing client`** | Wrong port (used connect port instead of 6-digit pairing port), VPN active, or router AP Isolation | Turn OFF any VPN; use the **temporary port** under **"إقران الجهاز باستخدام رمز الإقران"**; switch Wi-Fi MAC to Phone MAC if needed. |
| **`protocol fault`** | Stale ADB TLS keys | Turn Wireless Debugging OFF → tap **إبطال أذونات تصحيح أخطاء USB** → Reboot → Retry. |
| فشل إدخال الرمز على **شاومي** | MIUI/HyperOS custom notification shade breaks inline reply | Change **الإعدادات ← الإشعارات ومركز التحكم ← ستارة الإشعارات** to **Android (`أندرويد`)** style before pairing. |
| انقطاع الاقتران عند قفل الشاشة على **سامسونج** | One UI kills child processes on lock | Set Hisn battery to **Unrestricted**, keep screen awake during pairing, and enable **Disable child process restrictions** in Developer Options if present. |
| **حِصْن لا يتصل بالإنترنت بعد التحديث/التفعيل** | OEM background network restriction or Data Saver | Follow Home's **Network Health** card and Hisn's animated **Unrestricted Network Access** guide (`NETWORK_ACCESS_UNRESTRICTED`). |

---

## 3. Universal Android 13–16 Step: Allow Restricted Settings (For Accessibility)

Sideloaded APKs outside Google Play cannot enable **إمكانية الوصول (`Accessibility`)** until manually unlocked. **Even Device Owner cannot bypass this silently on OPPO/ColorOS and Android 14+.**

1. First, try enabling Hisn in **الإعدادات ← إمكانية الوصول ← التطبيقات المثبتة ← حِصْن** until the **"إعداد مقيد / Restricted setting"** popup appears *(the unlock menu appears only after this attempt)*.
2. Open **الإعدادات ← التطبيقات ← حِصْن**.
3. Tap **`⋮`** at the top corner → **السماح بالإعدادات المقيدة / المحظورة** (`Allow restricted settings`) → confirm PIN/fingerprint.
4. Return to **إمكانية الوصول** and enable Hisn.
*(Hisn also ships an animated visual guide `ANDROID13_RESTRICTED_SETTINGS` showing these exact taps.)*

---

## 4. OEM-Specific Setup, Network & Keep-Alive Guides

### 4.1 Samsung (One UI 6, 7, 8 / Knox)
- **Disable Auto Blocker (`الحظر التلقائي`) FIRST:** **الإعدادات ← الحماية والخصوصية ← الحظر التلقائي ← إيقاف** (and turn OFF **أقصى قدر من القيود / Maximum restrictions**). *One UI 8.5+:* If auto-reenable is active, complete setup within 30 minutes.
- **Before DO:** Sign out of Samsung + Google Accounts; uninstall **Secure Folder (`المجلد الآمن`)**.
- **Galaxy Store Missing After DO (One UI 8.5+ / Knox 3.13+):** Open Hisn → **الذاتي ← إعدادات إضافية ← إظهار متجر Galaxy Store**. Exempt **Knox Service Plugin (KSP)** from battery optimization if policies time out.
- **Keep-Alive:**
  1. **التطبيقات ← حِصْن ← البطارية ← غير مقيد (`Unrestricted`)**.
  2. **البطارية ← حدود استخدام الخلفية ← التطبيقات التي لا تدخل في وضع السكون مطلقاً ← `+` ← حِصْن**.
  3. **التطبيقات ← حِصْن ← إزالة الأذونات في حال عدم استخدام التطبيق ← إيقاف**.

### 4.2 Xiaomi / Redmi / POCO (MIUI 14 & HyperOS 1–3)
- **Developer Options:** **حول الهاتف ← اضغط 7 مرات على إصدار HyperOS / MIUI**.
- **Critical Order for `USB debugging (Security settings)`:** (1) Insert SIM + sign into Mi Account → (2) Enable **تصحيح أخطاء USB** AND **تصحيح أخطاء USB (إعدادات الأمان)** → (3) Sign out of Mi & Google Accounts → (4) Delete Dual Apps & Second Space → (5) Activate DO in Hisn.
- **Remove Dual Apps (`User 999`) & Second Space (`User 10`):** Delete both from Settings before DO.
- **Keep-Alive (Crucial against `PeriodicCleaner` / `PowerKeeper`):**
  1. **التطبيقات ← إدارة التطبيقات ← حِصْن ← التشغيل التلقائي (`Autostart`) ← تفعيل**.
  2. **توفير البطارية ← بلا قيود (`No restrictions`)**.
  3. **قفل في التطبيقات الحديثة (`Lock in Recents`) 🔒** — Hisn also includes **حارس القفل في التطبيقات الحديثة**.
  4. **تطبيق الحماية (`Security`) ← تعزيز السرعة ← مسح الذاكرة المؤقتة عند قفل الجهاز ← أبداً (`Never`)**.
  5. تأكد من السماح بالوصول الكامل للشبكة (**بيانات الهاتف + Wi-Fi + الخلفية**) لحِصْن حتى لا تُحجب خدمات الـ DNS/OTA.
  6. داخل حِصْن: فعّل **الذاتي ← إعدادات إضافية ← البقاء نشطاً في الخلفية**.

### 4.3 OPPO / Realme / OnePlus (ColorOS / Realme UI / OxygenOS)
- **Mandatory ADB Toggle:** **خيارات المطور ← تعطيل مراقبة الأذونات (`Disable permission monitoring`) ← تفعيل** *(some Realme builds: `Disable system optimisation`)*.
- **Remove App Cloner (`User 999`)** before DO.
- **Restricted Settings:** Mandatory manual step (`⋮` → Allow restricted settings) or ColorOS immediately strips Accessibility.
- **Keep-Alive:**
  1. **إدارة التطبيقات ← حِصْن ← استخدام البطارية ←** فعّل **السماح بالنشاط في الخلفية** + **السماح بالتشغيل التلقائي**.
  2. اقفل حِصْن في التطبيقات الحديثة (`⋮` → **قفل**).
  3. Allow **Unrestricted Network Access** if ColorOS restricts background data.

### 4.4 Huawei / Honor (EMUI / MagicOS)
- Sign out of **Huawei/Honor ID**, remove all accounts, delete **PrivateSpace** & **App Twin**. If `accounts_ce.db` still reports a phantom account on EMUI 10/12, eject SIM + reboot, or use **Factory Reset + QR OOBE**.
- **Keep-Alive (Power Genie):**
  1. **البطارية ← تشغيل التطبيق (`App launch`)** → حِصْن → أوقف الإدارة تلقائياً ← فعّل **التشغيل التلقائي + الثانوي + الخلفية**.
  2. **المزيد من إعدادات البطارية ← البقاء متصلاً عند سكون الجهاز ← تفعيل**.
  3. اسحب بطاقة حِصْن للأسفل في التطبيقات الحديثة لقفلها.

### 4.5 Vivo / iQOO (FuntouchOS / OriginOS)
- Remove all accounts + **App Clone**; grant **Allow restricted settings**.
- **Keep-Alive:** **البطارية ← إدارة استهلاك الطاقة في الخلفية ← حِصْن ← استهلاك طاقة عالٍ / غير مقيد** + **التشغيل التلقائي (`Autostart`)** + قفل التطبيق في الحديثة.

### 4.6 Infinix / Tecno / itel (XOS / HiOS)
- Remove all accounts + **App Twin / XClone**; grant **Allow restricted settings**.
- **Keep-Alive:** **مدير الهاتف (`Phone Master`) ← إدارة التشغيل التلقائي ← حِصْن** + **تحسين البطارية ← غير مقيد** + قفل في الحديثة.

### 4.7 Google Pixel / Motorola / Stock Android
- Remove all accounts & Guest users, run Wireless ADB Wizard, set battery to **غير مقيد (`Unrestricted`)**, allow unrestricted background data, and grant **Allow restricted settings** on Android 13–16.
