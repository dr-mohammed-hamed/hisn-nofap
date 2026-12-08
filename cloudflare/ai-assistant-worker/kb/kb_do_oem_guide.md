# Hisn (حِصْن) — Device Owner Provisioning, Wireless ADB & OEM Keep-Alive Guide (`kb_do_oem_guide.md`)

> **Scope:** Android 10–16 (API 29–36) | Wireless ADB (Android 11+ without PC), USB ADB, and QR OOBE Provisioning.  
> **UI Entry in Hisn:** **الرئيسية ← تفعيل صلاحية مالك الجهاز** or **الإعدادات ← صلاحية مسؤول الجهاز** (`ProvisioningWizardActivity`).

---

## 1. The 3 Ways to Activate Device Owner (DO) in Hisn

1. **التفعيل اللاسلكي بدون كمبيوتر (Wireless ADB — Android 11+ Recommended):**
   - Requires Android 11+ and an active **Wi-Fi** connection (mobile data cannot turn on Wireless Debugging).
   - Done directly inside Hisn's **معالج التفعيل (`ProvisioningWizardActivity`)** using Split-Screen (`تقسيم الشاشة`) with **خيارات المطور ← تصحيح الأخطاء اللاسلكي (`Wireless debugging`)** and entering the 6-digit pairing code.
2. **التفعيل عبر الكمبيوتر (USB ADB — Works on Android 7–16):**
   - Enable USB Debugging, connect phone to PC, remove all accounts and secondary users, and run:
     ```bash
     adb shell dpm set-device-owner com.drmohammed.antiporn/.AdminReceiver
     ```
     *(Verify exact receiver name shown inside Hisn's Provisioning Wizard.)*
3. **التفعيل بعد الفورمات عبر QR Code (QR OOBE Provisioning):**
   - Best fallback if an OEM ROM (e.g., strict Huawei EMUI) refuses post-setup ADB provisioning.
   - After Factory Reset, on the Welcome screen ("مرحباً"), tap the screen **6 times** to launch the QR scanner, connect to Wi-Fi, and scan Hisn's provisioning QR code.

---

## 2. Common `dpm set-device-owner` & Wireless ADB Errors (Exact Fixes)

### Error 1: Existing Accounts on Device
- **Error:** `Not allowed to set the device owner because there are already some accounts on the device`
- **Why:** Android blocks DO activation if **any** account exists on User 0 (Google, Samsung, Xiaomi/Mi, Huawei ID, WhatsApp, Telegram, Facebook, Exchange, or hidden SIM/OEM accounts).
- **Fix:**
  1. Remove all accounts from **الإعدادات ← الحسابات / كلمات المرور والحسابات** (`Settings → Accounts / Passwords & accounts`).
  2. Sign out of OEM accounts (Samsung Account, Mi Account, Huawei ID).
  3. On PC ADB, verify zero accounts remain with `adb shell dumpsys account`.
  4. If a stubborn account remains, temporarily eject the SIM card and reboot, or temporarily uninstall the app holding the account (e.g., WhatsApp/Messenger).
  5. **Important reassurance for users:** Right after DO is activated, you can sign back into Google, WhatsApp, and all your accounts normally!

### Error 2: Secondary Users, Dual Apps, Work Profile, or Secure Folder
- **Error:** `Not allowed to set the device owner because there are already several users on the device`
- **Why:** Device Owner requires **only User 0** to exist. Hidden secondary users block activation:
  - **User `10` / `11`:** Guest user, Work Profile (Island/Shelter), or Xiaomi **Second Space (`الواجهة الثانية`)**.
  - **User `150`:** Samsung **Secure Folder (`المجلد الآمن`)**.
  - **User `999`:** Xiaomi **Dual Apps (`التطبيقات المزدوجة`)** or OPPO/Realme/OnePlus **App Cloner (`استنساخ التطبيقات`)**.
- **Fix:**
  1. Delete Dual Apps / App Cloner / Second Space / Secure Folder / Work Profile / Guest User from Android Settings.
  2. On Samsung, **Secure Folder** (`User 150`) **must** be uninstalled from inside **المجلد الآمن ← الإعدادات ← المزيد من الإعدادات ← إلغاء التثبيت** (ADB `pm remove-user 150` fails with permission error).
  3. On Xiaomi/OPPO/Stock Android, if a ghost profile remains, check `adb shell pm list users` and remove any ID other than `0` via `adb shell pm remove-user <ID>` (e.g., `pm remove-user 999`).

### Error 3: `SecurityException: Neither user 2000 nor current process has MANAGE_DEVICE_ADMINS`
- **Why:** OEM ADB security lock is still ON.
- **Fix:**
  - **Xiaomi/Redmi/POCO:** Enable **تصحيح أخطاء USB (إعدادات الأمان)** (`USB debugging (Security settings)`).
  - **OPPO/Realme/OnePlus:** Enable **تعطيل مراقبة الأذونات** (`Disable permission monitoring`) at the bottom of Developer Options.

### Error 4: `device owner is already set`
- **Why:** Another MDM/parental app (e.g., Google Family Link, corporate MDM, OwnDroid, Dhizuku) is already Device Owner.
- **Fix:** Deactivate/remove supervision inside that app first (or perform a Factory Reset if it cannot be removed).

### Error 5: `device is already provisioned` / `user_setup_complete`
- **Why:** Rare strict OEM builds reject post-setup ADB DO even with zero accounts.
- **Fix:** Double-check zero accounts & zero secondary users first; if it still fails, use **QR OOBE Provisioning** after Factory Reset.

### Error 6: Wireless Debugging Pairing Failures (Android 11–16)
| Symptom | Cause | Exact Fix |
| :--- | :--- | :--- |
| عالق على **"جاري البحث عن خدمة الاقتران"** (`Searching for pairing service`) | Battery saver blocks background mDNS when Hisn leaves foreground | Set Hisn battery to **غير مقيد (`Unrestricted`)** and use **تقسيم الشاشة (`Split-Screen`)** so Hisn and Settings are both visible together. |
| **`Unable to start pairing client`** | Wrong port (used main connect port instead of 6-digit pairing port), active VPN, or router AP Isolation | Turn OFF any VPN; use the **temporary port** shown inside **"إقران الجهاز باستخدام رمز الإقران"**; switch Wi-Fi MAC to Phone MAC if needed. |
| **`protocol fault`** | Stale ADB TLS keys | Turn Wireless Debugging OFF → tap **إبطال أذونات تصحيح أخطاء USB** (`Revoke USB debugging authorizations`) → Reboot phone → Try again. |
| فشل إدخال الرمز على **شاومي** | MIUI/HyperOS custom notification shade breaks inline reply | Change **الإعدادات ← الإشعارات ومركز التحكم ← ستارة الإشعارات** to **Android (`أندرويد`)** style before pairing. |
| انقطاع الاقتران عند قفل الشاشة على **سامسونج** | One UI kills child processes on screen lock | Set Hisn battery to **Unrestricted**, keep screen awake during pairing, and enable **Disable child process restrictions** in Developer Options if available. |

---

## 3. Universal Android 13–16 Step: Allow Restricted Settings (For Accessibility)

On Android 13–16, sideloaded APKs (installed outside Google Play) are blocked from enabling **إمكانية الوصول (`Accessibility`)** until unlocked manually. **Even Device Owner cannot bypass this silently on OPPO/ColorOS and Android 14+.**

**Exact Steps:**
1. First, try to enable Hisn in **الإعدادات ← إمكانية الوصول ← التطبيقات المثبتة ← حِصْن** until the **"إعداد مقيد / Restricted setting"** popup appears *(the unlock option only appears AFTER this first attempt)*.
2. Open **الإعدادات ← التطبيقات ← حِصْن** (`Settings → Apps → Hisn`).
3. Tap the **3 dots (`⋮`)** at the top corner → **السماح بالإعدادات المقيدة / المحظورة** (`Allow restricted settings`) → confirm with PIN/fingerprint.
4. Return to **إمكانية الوصول** and enable Hisn.

---

## 4. OEM-Specific Setup & Keep-Alive Guides

### 4.1 Samsung (One UI 6, 7, 8 / Knox)
- **Disable Auto Blocker (`الحظر التلقائي`) FIRST:**
  - **الإعدادات ← الحماية والخصوصية ← الحظر التلقائي ← إيقاف** (`Settings → Security and privacy → Auto Blocker → OFF`). Also turn OFF **أقصى قدر من القيود (`Maximum restrictions`)** which blocks Device Admin & sideloading.
  - *One UI 8.5+ Gotcha:* If *"Turn On Automatically"* is enabled, Auto Blocker turns itself back ON after 30 minutes—complete installation within that window.
- **Before DO:** Sign out of **حساب Samsung** + Google Account, and **uninstall المجلد الآمن (`Secure Folder`)** completely.
- **Galaxy Store Missing After DO (One UI 8.5+ / Knox 3.13+):**
  - Open Hisn → **الذاتي ← إعدادات إضافية ← إظهار متجر Galaxy Store**.
  - If using **Knox Service Plugin (KSP)** and policies time out, set KSP battery to **غير مقيد (`Unrestricted`)**.
- **Keep-Alive (Prevent Samsung from killing Hisn):**
  1. **الإعدادات ← التطبيقات ← حِصْن ← البطارية ← غير مقيد** (`Unrestricted`).
  2. **الإعدادات ← البطارية ← حدود استخدام الخلفية ← التطبيقات التي لا تدخل في وضع السكون مطلقاً ← `+` ← حِصْن** (`Never auto sleeping apps`).
  3. **الإعدادات ← التطبيقات ← حِصْن ← إزالة الأذونات في حال عدم استخدام التطبيق ← إيقاف**.

### 4.2 Xiaomi / Redmi / POCO (MIUI 14 & HyperOS 1–3)
- **Unlock Developer Options:** **الإعدادات ← حول الهاتف ← اضغط 7 مرات على إصدار HyperOS / MIUI**.
- **Critical Order for `USB debugging (Security settings)`:**
  - Toggling **تصحيح أخطاء USB (إعدادات الأمان)** requires a **SIM card** + **Mi Account** temporarily.
  - **Exact Order:** (1) Insert SIM + sign into Mi Account → (2) Enable **تصحيح أخطاء USB** AND **تصحيح أخطاء USB (إعدادات الأمان)** (it stays ON even after signing out!) → (3) Sign out of Mi Account & Google Account → (4) Delete Dual Apps & Second Space → (5) Activate DO in Hisn.
- **Remove Dual Apps (`User 999`) & Second Space (`User 10`):**
  - **الإعدادات ← التطبيقات ← التطبيقات المزدوجة ← أيقونة الترس ← حذف حسابات التطبيقات المزدوجة**.
  - **الإعدادات ← الإعدادات الإضافية ← الواجهة الثانية ← حذف الواجهة الثانية**.
- **Keep-Alive (Crucial against `PeriodicCleaner` / `PowerKeeper`):**
  1. **الإعدادات ← التطبيقات ← إدارة التطبيقات ← حِصْن ← التشغيل التلقائي (`Autostart`) ← تفعيل**.
  2. **توفير البطارية ← بلا قيود (`No restrictions`)**.
  3. **قفل في التطبيقات الحديثة (`Lock in Recents`):** افتح التطبيقات الحديثة ← اضغط مطولاً على بطاقة حِصْن ← اضغط أيقونة **القفل 🔒**.
  4. **تطبيق الحماية (`Security`) ← الترس ← تعزيز السرعة ← مسح الذاكرة المؤقتة عند قفل الجهاز ← أبداً (`Never`)**.
  5. داخل حِصْن: فعّل **الذاتي ← إعدادات إضافية ← البقاء نشطاً في الخلفية**.

### 4.3 OPPO / Realme / OnePlus (ColorOS / Realme UI / OxygenOS)
- **Mandatory ADB Toggle:** **الإعدادات ← إعدادات النظام / الإعدادات الإضافية ← خيارات المطور ← انزل للأسفل ← تعطيل مراقبة الأذونات (`Disable permission monitoring`) ← تفعيل**. *(On some Realme devices: `Disable system optimisation`.)*
- **Remove App Cloner (`User 999`):** **الإعدادات ← التطبيقات ← استنساخ التطبيقات (`App Cloner`)** → delete all cloned apps.
- **Accessibility Restricted Settings:** Mandatory manual step on Android 13–15 (**الإعدادات ← التطبيقات ← إدارة التطبيقات ← حِصْن ← `⋮` ← السماح بالإعدادات المقيدة**). Without this, ColorOS strips Accessibility within milliseconds.
- **Keep-Alive:**
  1. **الإعدادات ← التطبيقات ← إدارة التطبيقات ← حِصْن ← استخدام البطارية ←** فعّل **السماح بالنشاط في الخلفية (`Allow background activity`)** + **السماح بالتشغيل التلقائي (`Allow auto-launch`)**.
  2. افتح التطبيقات الحديثة ← اضغط `⋮` على حِصْن ← **قفل (`Lock`)**.

### 4.4 Huawei / Honor (EMUI / MagicOS)
- **Before DO (`accounts_ce.db` Quirk):** Sign out of **Huawei ID / Honor ID**, remove all accounts under **المستخدمون والحسابات**, and delete **المساحة الخاصة (`PrivateSpace`)** و**التطبيق التوأم (`App Twin`)**. If `dpm` still complains about accounts on EMUI 10/12 (phantom HMS entry in `accounts_ce.db`), eject SIM + reboot, or use **Factory Reset + QR OOBE**.
- **Keep-Alive (Power Genie):**
  1. **الإعدادات ← البطارية ← تشغيل التطبيق (`App launch`)** → اختر حِصْن ← أوقف **الإدارة تلقائياً** ← فعّل الثلاثة يدوياً: **التشغيل التلقائي (`Auto-launch`)** + **التشغيل الثانوي (`Secondary launch`)** + **التشغيل في الخلفية (`Run in background`)**.
  2. **الإعدادات ← البطارية ← المزيد من إعدادات البطارية ← البقاء متصلاً عند سكون الجهاز ← تفعيل**.
  3. اسحب بطاقة حِصْن للأسفل في التطبيقات الحديثة لظهور أيقونة القفل.

### 4.5 Vivo / iQOO (FuntouchOS / OriginOS)
- Remove all accounts + **App Clone** before DO; grant **Allow restricted settings** for Accessibility.
- **Keep-Alive:**
  1. **الإعدادات ← البطارية ← إدارة استهلاك الطاقة في الخلفية** → حِصْن ← **استهلاك طاقة عالٍ في الخلفية / غير مقيد**.
  2. **i Manager / الإعدادات ← التطبيقات ← التشغيل التلقائي (`Autostart`)** → فعّل حِصْن.
  3. اقفل حِصْن في التطبيقات الحديثة.

### 4.6 Infinix / Tecno / itel (XOS / HiOS)
- Remove all accounts + **App Twin / XClone** before DO; grant **Allow restricted settings**.
- **Keep-Alive:**
  1. **مدير الهاتف (`Phone Master`) ← صندوق الأدوات ← إدارة التشغيل التلقائي (`Auto-start management`)** → فعّل حِصْن.
  2. **الإعدادات ← البطارية (`Battery Lab` / `Power Marathon`) ← إعدادات متقدمة ← تحسين البطارية** → استثنِ حِصْن (**عدم التحسين / غير مقيد**).
  3. اقفل حِصْن في التطبيقات الحديثة.

### 4.7 Google Pixel / Motorola / Stock Android
- Enable Developer Options (**الإعدادات ← حول الهاتف ← الضغط 7 مرات على رقم الإصدار**), remove all accounts/Guest users, and run Hisn Wireless ADB Wizard.
- **Keep-Alive:** **الإعدادات ← التطبيقات ← حِصْن ← استخدام بطارية التطبيق ← غير مقيد (`Unrestricted`)** + **السماح بالإعدادات المقيدة** من `⋮` في Android 13–16.
