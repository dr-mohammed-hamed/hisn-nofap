# Hisn (حِصْن) — Troubleshooting Runbooks (`kb_troubleshooting_runbooks.md`)

> **Use:** Concise Symptom → Silent `deviceContext` Check → Exact Fix. Always give the Arabic path + up to 2 relevant action tags. Escalate with `REPORT_BUG` ONLY if verified steps fail or it is a genuine bug/payment dispute.

---

### Runbook 1: Internet Blocked / No Connection / DNS Drift
- **Check:** `networkHealthStatus`, `isDataSaverActive`, `isPrivateDnsActive`, `isVpnActive`, `dnsModeSummary`, `isFullSystemFilteringEnabled`.
- **Fix:**
  1. If `isDataSaverActive == true` or `networkHealthStatus == "blocked"`: Turn **OFF Data Saver** for Hisn and grant **Unrestricted Network Access** (Wi-Fi + Mobile Data + Background) via Home's Network Health card or Android App Info (`[[ACTION:OPEN_APP_INFO_SETTINGS]]`).
  2. If `isPrivateDnsActive == false` or `dnsModeSummary` shows drift: Open **الذاتي ← المواقع والشبكة** (`[[ACTION:OPEN_WEB_FILTER]]`) and re-select **Cloudflare Family** (or switch temporarily to **AdGuard Family** to rule out ISP DoT blocking).
  3. If happened right after an update or VPN toggle: Wait 10 seconds or toggle Airplane Mode once; confirm no external VPN app is conflicting.

### Runbook 2: Shields / Accessibility / Background Killed by OEM
- **Check:** `isAccessibilityRequired`, `isAccessibilityEnabled`, `isIgnoringBatteryOptimizations`, `isBackgroundKeepAliveEnabled`, `isRecentsLockGuardEnabled`.
- **Fix:** *(Skip Accessibility advice if `isAccessibilityRequired == false`!)*
  1. On Android 13–16 sideloaded APKs showing **"إعداد مقيد"**: **App Info → `⋮` → السماح بالإعدادات المقيدة** → re-enable Accessibility (`[[ACTION:OPEN_APP_INFO_SETTINGS]]`).
  2. Apply OEM Keep-Alive from `kb_do_oem_guide.md` (**Unrestricted Battery + Autostart + Lock in Recents**).
  3. Enable **البقاء نشطاً في الخلفية** and **حارس القفل في التطبيقات الحديثة** in **الذاتي ← التحكم المتقدم ← إعدادات إضافية** (`[[ACTION:OPEN_OTHER_SETTINGS]]`).

### Runbook 3: Banking & Telecom Apps Refusing to Open / OTP Failing
- **Check:** `isBankingCloakConfigured`, `isDevOptionsEnabled`, `isVpnActive`.
- **Fix:**
  1. Launch the app from **الإعدادات ← الدخول البنكي الآمن** (`[[ACTION:OPEN_BANKING_APPS]]`) so Hisn temporarily cloaks Accessibility/VPN safely.
  2. Remember **Developer Options warning**: many banking apps block login while Developer Options (`خيارات المطورين`) are enabled — turn them off after DO activation finishes.
  3. **If the banking app is NOT in the built-in list:** Explain clearly that the banking allowlist is **hardcoded inside the app code** to prevent bypass loopholes, so users cannot add apps manually. Instruct them to **write the banking app's name in a message in the official Telegram channel (`https://t.me/hisn_org`)** so the developer sees it and adds it in the next update (`[[ACTION:OPEN_TELEGRAM_COMMUNITY]]`).

### Runbook 4: Freezing App Dependencies (Android Ecosystem Quirks)
- **Check:** Did the user freeze a system/Google app in **إدارة تطبيقات النظام (متقدم)** or **مدير التطبيقات المحلي**?
- **Common Dependencies:**
  - **Google app (`com.google.android.googlequicksearchbox`)** ↔ **Gemini / Google Lens / Voice Assistant**: freezing Google app breaks Gemini!
  - **Android System WebView (`com.google.android.webview`)** ↔ Banking apps & in-app screens crashing/blank.
  - **Google Play Services (`com.google.android.gms`)** ↔ Push notifications, Firebase, Accountability sync, Google Sign-In.
  - **Samsung Knox / Samsung Account** ↔ Galaxy Store & One UI policy sync.
- **Fix:** Unfreeze the dependency in **الذاتي ← التحكم المتقدم ← مدير التطبيقات المحلي** or **إدارة تطبيقات النظام** (`[[ACTION:OPEN_APP_MANAGER]]`), then reboot if needed. *(For other third-party app dependencies not listed here, secondary web search may be used.)*

### Runbook 5: Wireless ADB / Device Owner Activation Failures
- **Check:** `isDeviceOwner`, `isWifiConnected`, `isDevOptionsEnabled`, `isWirelessAdbEnabled`, `hasPairingPort`, `hasConflictingProfile`, `lastActivationErrorCode` / `lastProvisioningErrorCode`.
- **Fix:** Open **تفعيل صلاحية مالك الجهاز** (`[[ACTION:OPEN_DO_WIZARD]]`) and match exact error in `kb_do_oem_guide.md` (`ACCOUNTS_BLOCKING`, `SECONDARY_USERS`, `XIAOMI_SECURITY_SETTINGS`, `OPPO_PERMISSION_MONITOR`, `PAIRING_FAILED`, `CONNECT_TIMEOUT`). Remind user of **manual port entry** and **live notification reply** (or Split-Screen fallback).

### Runbook 6: Cloud Accountability (`الإشراف`) Pairing & Sync Issues
- **Check:** `isSupervised`, `networkHealthStatus`, `isIgnoringBatteryOptimizations`.
- **Fix:** Both Ward and Guardian must sign into Google in **الإعدادات ← ربط الحساب السحابي**, set Device Name, have internet, and generate a fresh pairing code. Pull-to-refresh **الإشراف** (`[[ACTION:OPEN_ACCOUNTABILITY]]`). For missing alerts: check **إعدادات الإشعارات** (`[[ACTION:OPEN_NOTIFICATION_SETTINGS]]`) + OEM Keep-Alive. Delayed breakout requests cannot be shortened without Guardian approval.

### Runbook 7: Locked Out of Self-Control / Forgotten Key / Core Wall
- **Check:** `hasSelfControlLocks`, `isCoreWallLocked`, `activeLockCount`, `hasEmergencyRecoveryPending`.
- **Fix (ZERO BYPASS):**
  - Open **خزنة المفاتيح والأقفال النشطة** (`[[ACTION:OPEN_LOCK_VAULT]]`) to see which lock/window applies.
  - **Lost QR / NFC / Secret Code:** Start **الاستعادة الطارئة (12–720 ساعة، الافتراضي 24 ساعة)** — do not uninstall or try hacks.
  - **Time Lock Vault / Delayed Unlock:** Wait for the timer (cannot be shortened by design).
  - **Supervised Device:** Ask your Guardian to run a per-lock remote reset in **الإشراف**.

### Runbook 8: PageShield / WordShield / Hidden Browser Not Firing
- **Check:** `isPageShieldEnabled`, `isWordShieldEnabled`, `isHiddenBrowserShieldEnabled`, `isAccessibilityEnabled`, `isAccessibilityRequired`.
- **Fix:** Verify the specific app/page is toggled ON inside **درع الصفحات** (`[[ACTION:OPEN_PAGE_SHIELD]]` — 6 apps / 14 pages), **درع الكلمات** (`[[ACTION:OPEN_WORD_SHIELD]]`), or **درع المتصفحات المخفية** (`[[ACTION:OPEN_HIDDEN_BROWSER]]`). Confirm Accessibility is active and Hisn is unrestricted in battery. For PageShield after a social-app update, ensure internet is on so signed R2 rules update automatically.

### Runbook 9: OTA Updates Stuck / Quarantine / Pre-OTA VPN
- **Check:** `networkHealthStatus`, `isVpnActive`, `appVersionName`.
- **Fix:** Open **الإعدادات ← تحديثات التطبيق** (`[[ACTION:OPEN_OTA_UPDATES]]`), verify free storage and unrestricted network access, wait for Pre-OTA VPN safe shutdown to finish, and retry. If still failing, upload logs via **سجل الفحص والتشخيص** (`[[ACTION:OPEN_DIAGNOSTIC_LOGS]]`).

### Runbook 10: Galaxy Store Missing on Samsung (One UI 8.5+ / Knox 3.13+)
- **Fix:** Open **الذاتي ← التحكم المتقدم ← إعدادات إضافية ← إظهار متجر Galaxy Store** (`[[ACTION:OPEN_OTHER_SETTINGS]]`). Exempt Knox Service Plugin (KSP) from battery optimization if policies time out.

### Runbook 11: Hisn Plus Pending / Rejected / Expired / Biometric Lock / Stealth
- **Check:** `plusStatus`, `isAppLockEnabled`, `isStealthIconActive`.
- **Fix:** Follow `kb_hisn_plus_and_billing.md` §4 (`[[ACTION:OPEN_HISN_PLUS]]` / `[[ACTION:OPEN_PLUS_STUDIO]]`). If biometric lock shows neutral *"التطبيق مقفل"*, that is expected stealth compatibility — authenticate with device fingerprint/PIN.

### Runbook 12: YouTube Comments Not Working / Hidden
- **Check:** `dnsModeSummary`, `isYouTubeRestrictedEnabled`.
- **Fix:** Explain simply that most adult-filtering DNS servers automatically disable YouTube comments (and so does the **«وضع يوتيوب المقيد»** toggle).
  1. Open **الذاتي ← المواقع والشبكة ← تغيير خادم الحماية المشفر** (`[[ACTION:OPEN_WEB_FILTER]]`) and switch to **Cloudflare Family** (unless already `cloudflare_family`, or note that a **Custom DoT** server may also allow comments depending on its settings).
  2. Warn clearly to check/turn OFF **«وضع يوتيوب المقيد»** in the same screen because it disables YouTube comments completely (flag directly if `isYouTubeRestrictedEnabled == true`). *(If recommending disabling it on a locked device, remind respectfully about active locks — never suggest bypassing.)*

### Runbook 13: Official Authorized Deactivation
- **Fix:** The ONLY supported path is **الإعدادات ← إلغاء حماية مالك الجهاز وحذف التطبيق** (or remote teardown via the paired Guardian in **الإشراف**). Respect active locks/delays honestly; never suggest unauthorized removal tricks.
