# Hisn (حِصْن) — Device Owner Provisioning & OEM Keep-Alive Guide (`kb_do_oem_guide.md`)

> **Scope:** Android 10–16 (API 29–36) | Wireless ADB (Phases 4–7: manual port entry, live notification reply, activation attempt summary), Silent Activation Upgrade, USB ADB, QR OOBE.  
> **UI Entry:** **الرئيسية ← تفعيل صلاحية مالك الجهاز** or **الإعدادات ← صلاحية مسؤول الجهاز**.

---

## 1. Activation Methods
1. **التفعيل اللاسلكي بدون كمبيوتر (Wireless ADB — Android 11+ Recommended):** Requires Wi-Fi (not mobile data). Uses Split-Screen + 6-digit pairing code in Hisn's **live pairing notification** or **manual port entry** inside the wizard, plus Silent Activation Upgrade when eligible.
2. **التفعيل عبر الكمبيوتر (USB ADB — Android 7–16):** Follow the exact command shown inside Hisn's Provisioning Wizard after removing all accounts and secondary users.
3. **التفعيل بعد الفورمات عبر QR Code (QR OOBE):** Best fallback for strict ROMs (e.g., some Huawei EMUI builds): Factory Reset → tap Welcome screen 6 times → scan Hisn QR.

## 2. Common DO & Wireless ADB Errors
| Error / Symptom | Cause | Exact Fix |
| :--- | :--- | :--- |
| `already some accounts` | Any account exists on User 0 (Google, OEM, WhatsApp, etc.) | Remove all accounts in Settings temporarily; sign back in right after DO succeeds. |
| `several users` | Guest, Work Profile, Second Space (`10`), Private Space (`15+`), Secure Folder (`150`), Dual Apps/Cloner (`999`) | Delete all secondary profiles (Samsung Secure Folder must be uninstalled from inside itself). |
| `MANAGE_DEVICE_ADMINS` | Missing OEM ADB security toggle | **Xiaomi:** `USB debugging (Security settings)`. **OPPO/Realme:** `Disable permission monitoring`. |
| `device owner is already set` | Family Link / MDM / OwnDroid holds DO | Remove supervision from that app first (or Factory Reset). |
| `already provisioned` | Strict OEM blocks post-setup ADB DO | Confirm zero accounts/users; if blocked, use Factory Reset + QR OOBE. |
| Stuck searching mDNS | Battery saver pauses Hisn | Set Hisn battery **Unrestricted** + use **Split-Screen** or **manual port entry**. |
| `Unable to start pairing client` | Wrong port (connect vs pairing), VPN active, or AP isolation | Turn VPN OFF; use temporary **pairing port**; try Phone MAC. |
| `protocol fault` | Stale ADB TLS keys | Wireless Debugging OFF → revoke USB debugging authorizations → reboot → retry. |
| Xiaomi notification input fails | Custom shade breaks inline reply | Switch **ستارة الإشعارات** to **Android** style or use **Split-Screen / manual port**. |

## 3. Android 13–16 Restricted Settings (For Accessibility)
1. Try enabling Hisn in **الإعدادات ← إمكانية الوصول ← حِصْن** until **"إعداد مقيد"** appears.
2. Open **الإعدادات ← التطبيقات ← حِصْن → `⋮` → السماح بالإعدادات المقيدة** → confirm PIN/fingerprint.
3. Return to **إمكانية الوصول** and enable Hisn. *(Animated guide built into app.)*

## 4. OEM Setup, Network & Keep-Alive Matrix

| OEM | Before DO (Mandatory) | Keep-Alive After DO (Unrestricted Battery + Autostart + Recents Lock) |
| :--- | :--- | :--- |
| **Samsung (One UI 6–8)** | Turn OFF **الحظر التلقائي (Auto Blocker)** + Maximum restrictions (finish in ~30 min on One UI 8.5+). Sign out Samsung+Google. Uninstall **Secure Folder**. | Battery **Unrestricted** → **Never sleeping apps** → Disable *Remove permissions if unused*. **Galaxy Store missing (One UI 8.5+ / Knox 3.13+):** enable **إظهار متجر Galaxy Store** in **إعدادات إضافية**; exempt KSP from battery optimization. |
| **Xiaomi / Redmi / POCO (MIUI 14 / HyperOS 1–3)** | Strict order: SIM + Mi Account → Dev Options → **USB debugging** + **USB debugging (Security settings)** → Sign out Mi/Google → Delete **Dual Apps** & **Second Space**. | **Autostart ON** + Battery **No restrictions** + **Lock in Recents** + Security → *Clear cache when locked: Never* + Unrestricted Network (Wi-Fi/Mobile/Background) + Hisn **البقاء نشطاً في الخلفية**. |
| **OPPO / Realme / OnePlus (ColorOS / Realme UI / OxygenOS)** | Bottom of Dev Options: **Disable permission monitoring** (`تعطيل مراقبة الأذونات`). Delete **App Cloner**. Grant **Restricted Settings**. | Battery: **Allow background activity** + **Allow autostart** + Lock in Recents + Unrestricted Network Access. |
| **Huawei / Honor (EMUI / MagicOS)** | Sign out Huawei/Honor ID; delete **PrivateSpace** & **App Twin**. *(If phantom account persists, eject SIM + reboot or QR OOBE.)* | **App launch** → Manual (Auto + Secondary + Background) + **Stay connected when asleep** + Lock in Recents. |
| **Vivo / iQOO (FuntouchOS / OriginOS)** | Remove **App Clone** + accounts; grant **Restricted Settings**. | Battery **High background power / Unrestricted** + **Autostart** + Lock in Recents. |
| **Infinix / Tecno / itel (XOS / HiOS)** | Remove **XClone / App Twin** + accounts; grant **Restricted Settings**. | **Phone Master → Autostart ON** + Battery **Unrestricted** + Lock in Recents. |
| **Pixel / Motorola / Stock** | Remove accounts, Guest user, Private Space. | Battery **Unrestricted** + Unrestricted background data + **Restricted Settings**. |
