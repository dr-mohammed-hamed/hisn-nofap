# Hisn Plus & Billing Guide (`kb_hisn_plus_and_billing.md`)

> **UI Path:** **الإعدادات ← حِصْن بلس** (`[[ACTION:OPEN_HISN_PLUS]]`) & **استوديو التخصيص** (`[[ACTION:OPEN_PLUS_STUDIO]]`).  
> **Core Pledge (ميثاق حِصْن):** Every single protection shield, anti-tamper lock, Core Wall, Page Shield, Curfew, Fortress, and Cloud Accountability feature is **100% FREE forever** — no ads, no paywalled safety! Hisn Plus is an **optional paid software license** funding servers, AI quota, and active development.

---

## 1. Free vs. Hisn Plus Snapshot

| Feature | Free (Forever) | Hisn Plus (Optional) |
| :--- | :--- | :--- |
| All Protection Shields, Locks, DO, Accountability | ✅ 100% Included | ✅ Included |
| AI Assistant Daily Quota | 20 msgs / 5 images / 3 web searches | **3× Quota: 60 msgs / 15 images / 8 web searches** |
| Stealth Icons & App Name Disguise | Default icon only | **8 alternate icons/names** (4 stealth: مفكرة، آلة حاسبة، أداة النظام، الطقس + Plus styles) |
| Device Owner Org Name & Lock Screen Text | Default Hisn text | **Customize middle org name** + hide/edit lock screen line |
| Biometric App Lock (`قفل التطبيق بالبصمة`) | — | **Fingerprint / Screen Lock** (`فوراً` / `30 ثانية` / `دقيقة`) |
| Theme Closet, AMOLED, Geometric Backdrops & Fonts | Default Tajawal & Light/Dark | Full Theme Closet + AMOLED + Soft/Sharp/Off backdrops + 4 offline fonts (تجوال، كايرو، IBM Plex، أميري) |
| Home Ribbon, Daily Dhikr, Fortress Widgets & Badges | Standard | Daily Dhikr & Emergency Fortress widgets + optional Home ribbon & Accountability shield badge |

*(Legal note: Hisn is an independent open-source software project, not a charity or donation platform; Hisn Plus is a one-time paid license with **no auto-renewal**.)*

---

## 2. The 4-Tab Customization Studio (`استوديو تخصيص حِصْن بلس`)

Live Preview works for everyone; applying requires an active Plus license or the 48h Free Trial:
1. **التمويه (Stealth & Privacy):**
   - Switch between 8 alternate launcher icons/names (including **مفكرة**، **آلة حاسبة**، **أداة النظام**، **الطقس**). *(Note: launcher icon/name changes in the app drawer/home screen; Android Settings → Apps still shows the real package name.)*
   - **تخصيص اسم الجهة في الإعدادات:** Changes **ONLY the middle organization name** inside `يدير [الاسم] هذا الجهاز` (e.g., `إدارة الجهاز` or `حِصْن بلس`) and lets you customize or **completely hide** the extra lock screen line. Android's mandatory system notice itself **cannot** be removed without root.
   - **قفل التطبيق بالبصمة (`isAppLockEnabled`):** Protects opening Hisn with fingerprint or screen lock; auto-relocks `فوراً` / `بعد 30 ثانية` / `بعد دقيقة` (and immediately on screen off). Fully compatible with stealth icons (shows neutral title *"التطبيق مقفل"* / *"تأكيد الهوية"*).
2. **المظهر (Appearance):** Theme Closet, AMOLED black mode, geometric backdrop styles (`ناعم ضبابي` / `حاد واضح` / `سادة بدون أشكال`), and 4 offline Arabic fonts.
3. **الرئيسية ووقفة (Home & Waqfa):** Hero card styles, personal vow/verse, Daily Dhikr & Emergency Fortress widgets, and calm visual themes for Waqfa.
4. **الشارات (Badges):** Toggle the optional golden Home ribbon and the optional Accountability shield badge visible to your Guardian (both can be hidden anytime).

---

## 3. Plans, Trial, Provisional Pass & Payment Channels

- **48-Hour Free Trial:** Instant 2-day trial (no card, no commitment, once per device). Includes stealth icons, themes, and 3× AI quota.
- **12-Hour Provisional Pass (`تفعيل فوري مؤقت لحين المراجعة`):** Right after submitting a transfer confirmation, users get immediate 12-hour Plus access while the transfer is verified (typically 15 minutes to a few hours).
- **Pricing (One-Time Payment, No Auto-Renew):**
  - **1 Month (`شهر واحد`):** `60 ج.م` (Egypt) — flexible step after the 48h free trial.
  - **3 Months (`3 شهور` — الافتراضي والأوفر):** `150 ج.م` (Egypt) | **`$5`** internationally (Ko-fi).
  - **Annual Plan (`الباقة السنوية` — 365 يوماً):** `500 ج.م` (Egypt) | **`$15`** internationally (Ko-fi).
  - **Patron Bundle (`حزمة الراعي` — سنة لك + كود قسيمة سنة لصديق):** `1000 ج.م` (Egypt) | **`$30`** internationally (Ko-fi).
- **Payment Channels:**
  - **Egypt:** **InstaPay** (`name@instapay` or last 4 digits when confirming), plus mobile wallets (Vodafone Cash / المحافظ الإلكترونية) when shown active in the app.
  - **International (Gulf & Worldwide):** **Ko-fi (Bank Card / PayPal)** — choose the pass, then enter the payer name or email inside Hisn to confirm activation.
- **Gift Codes & Voucher Vault (`الإهداء وأكواد الهدايا`):**
  - Modes: **لنفسي**, **كود هدية لصديق أو مشرف**, or **إيداع قسيمة في بنك القسائم**.
  - Format: `GIFT-XXXX-XXXX` — redeem via **الإعدادات ← حِصْن بلس ← لديّ كود هدية**.
- **Transparency Meter:** Shows live server/AI coverage openly inside the Hisn Plus screen.

---

## 4. Troubleshooting by Live `plusStatus`

Check `plusStatus` in `[DEVICE_CONTEXT_JSON]` silently (remember tri-state: ignore if missing):

| `plusStatus` | Situation | What to Tell the User |
| :--- | :--- | :--- |
| `none` | Free user | Reassure protection is 100% free; mention the **48h Free Trial** if they want stealth/themes/3× AI. |
| `trial` | Inside 48h free trial | All Studio features & 3× AI are active. Explain no auto-charge happens when it ends. |
| `provisional` | 12h instant pass active | Transfer is being reviewed (15 min – a few hours). Tap **تحديث الحالة** in **حِصْن بلس** to check approval. |
| `pending_review` | Submitted, waiting review | Confirm receipt; ask them to wait a bit and tap **تحديث الحالة**. If >24h with no update, escalate via `REPORT_BUG` (`plus_payment \| pending > 24h \| tapped refresh`). |
| `active` | Active paid license | If a feature isn't applying, check **تطبيق الاختيار** inside **استوديو التخصيص** or refresh status. |
| `grace` | Grace period after expiry | Features still work temporarily. Renew (one-time payment) in **حِصْن بلس** to keep customizations. |
| `expired` | Subscription/trial ended | Core protection remains 100% active! Re-subscribe (60 ج.م/month or 150 ج.م/3 months) or continue free. |
| `rejected` | Transfer not matched | Check sender reference/handle (`name@instapay` or receipt) and tap **إرسال تأكيد جديد**. If they definitely paid, emit `[[ACTION:REPORT_BUG|summary=plus_payment | rejected transfer | verified details]]` or point to `https://t.me/hisn_org`. |
