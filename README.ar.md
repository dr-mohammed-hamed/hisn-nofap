# «حِصْن» (Hisn) - Enterprise Zero-Trust AntiPorn Device Owner 🛡️

<p align="center">
  <a href="README.md"><strong>🇬🇧 Read the Full Technical Documentation in English</strong></a>
  <br />
  <a href="ARCHITECTURE.md"><strong>🏗️ معمارية الأنظمة الشاملة (ARCHITECTURE.md)</strong></a> · <a href="llms.txt"><strong>🤖 فهرس الذكاء الاصطناعي (llms.txt)</strong></a>
</p>

<p align="center">
  <img src="art/hisn_brand_logo.png" alt="Hisn Brand Logo" width="160" style="border-radius: 28px; box-shadow: 0 8px 24px rgba(0,0,0,0.18);" />
</p>

<p align="center">
  <strong>نظام حماية ذاتية متقدم وسياسات أمان رقمية صارمة بصلاحية مسؤول الجهاز المالك (Device Owner) ونماذج الذكاء الاصطناعي على الجهاز لنظام أندرويد</strong>
  <br />
  <em>On-Device Vision AI (LiteRT + KLT) + Kernel-Level Device Owner Enforcement + Zero-Cloud by Default</em>
</p>

<p align="center">
  <a href="version.json"><img src="https://img.shields.io/badge/Main-V2.0%20RC%20(v1.99.7--beta.7%20%7C%20Stable%20v1.99.6)-0D9488.svg?style=for-the-badge" alt="Version: V2.0 RC / Stable v1.99.6" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg?style=for-the-badge&logo=gnu" alt="License: GPL-3.0" /></a>
  <a href="https://developer.android.com/about/versions/16"><img src="https://img.shields.io/badge/Platform-Android%207.0--16%20(API%2024--36)-brightgreen.svg?style=for-the-badge&logo=android" alt="Platform: Android" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.4.10%20(KSP%202.2)-7F52FF.svg?style=for-the-badge&logo=kotlin" alt="Kotlin" /></a>
  <a href="app/src/test/java"><img src="https://img.shields.io/badge/Tests-2%2C960%2B%20Android%20%2B%2035%20Worker%20Tests-success.svg?style=for-the-badge&logo=testinglibrary" alt="Automated Tests" /></a>
  <a href="docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md"><img src="https://img.shields.io/badge/Vision%20AI-100%25%20On--Device%20(LiteRT%20%2B%20KLT)-purple.svg?style=for-the-badge&logo=tensorflow" alt="Vision AI" /></a>
  <a href="ARCHITECTURE.md"><img src="https://img.shields.io/badge/Privacy-Zero--Cloud%20by%20Default-0284C7.svg?style=for-the-badge&logo=securityscorecard" alt="Privacy: Zero-Cloud by Default" /></a>
  <a href="docs/OTA_DISTRIBUTION.md"><img src="https://img.shields.io/badge/OTA-Cloudflare%20R2%20%7C%20v2%2Fv3%20Lineage-orange.svg?style=for-the-badge&logo=cloudflare" alt="OTA Distribution" /></a>
  <a href="#-دعم-المطور-واستمرار-حصن-support-the-developer"><img src="https://img.shields.io/badge/Support-💖%20ادعم_تطوير_حصن-ff69b4.svg?style=for-the-badge&logo=githubsponsors" alt="دعم تطوير حصن" /></a>
</p>

---

## 📑 فهرس المحتويات (Table of Contents)

1. [مصفوفة القدرات الكاملة (نظرة شاملة)](#-مصفوفة-القدرات-الكاملة-نظرة-شاملة)
2. [نظرة عامة والرؤية الطبية والهندسية (Executive Vision)](#-نظرة-عامة-والرؤية-الطبية-والهندسية-executive-vision)
3. [معرض الواجهات والتجربة الحية (Visual Product Showcase)](#-معرض-الواجهات-والتجربة-الحية-visual-product-showcase)
4. [دعم المطور واستمرار حصن (Support the Developer)](#-دعم-المطور-واستمرار-حصن-support-the-developer)
5. [المحدد الهندسي الصارم لحماية بيئة المطور (Core Developer Invariant)](#-المحدد-الهندسي-الصارم-لحماية-بيئة-المطور-core-developer-invariant)
6. [المعمارية الهندسية الشاملة للنظام (High-Level System Topology)](#-المعمارية-الهندسية-الشاملة-للنظام-high-level-system-topology)
7. [منظومة دروع النواة الستة + طبقة الدفاع السلوكي](#-منظومة-دروع-النواة-الستة--طبقة-الدفاع-السلوكي)
8. [خط أنابيب الرؤية العصبية المحلية (On-Device Vision AI Pipeline)](#-خط-أنابيب-الرؤية-العصبية-المحلية-on-device-vision-ai-pipeline)
9. [محرك «وقفة» السلوكي لكسر تدفق الدوبامين (The Waqfa Behavioral Circuit Breaker)](#-محرك-وقفة-السلوكي-لكسر-تدفق-الدوبامين-the-waqfa-behavioral-circuit-breaker)
10. [دليل التثبيت وتفعيل الصلاحية دون حذف الحسابات (Zero-Account-Loss Activation Guide)](#-دليل-التثبيت-وتفعيل-الصلاحية-دون-حذف-الحسابات-zero-account-loss-activation-guide)
11. [المقاييس الهندسية وأجنحة الاختبار المؤتمتة (Verified Engineering Metrics)](#-المقاييس-الهندسية-وأجنحة-الاختبار-المؤتمتة-verified-engineering-metrics)
12. [بوابة التوثيق المعماري الموسع (Documentation Portal)](#-بوابة-التوثيق-المعماري-الموسع-documentation-portal)
13. [البناء والتطوير المحلي وبوابة الأمان (Local Build, CI/CD & Security)](#-البناء-والتطوير-المحلي-وبوابة-الأمان-local-build-cicd--security)
14. [المساهمة والمسؤولية الأمنية (Contributing & Security)](#-المساهمة-والمسؤولية-الأمنية-contributing--security)
15. [الترخيص والملكية الفكرية (License & Attribution)](#-الترخيص-والملكية-الفكرية-license--attribution)

---

## ⚡ مصفوفة القدرات الكاملة (نظرة شاملة)

| النظام الفرعي | القدرات والآليات الهندسية | الكود والتوثيق |
| :--- | :--- | :--- |
| **1. مالك الجهاز، ملفات المصنّعين، والمرشد العائم** | ترقية لاسلكية دون حاسوب أو حذف حسابات (`AdbMdnsDiscovery`، و`SPAKE2` مع تصفير الذاكرة، وتجميد 3 طبقات، ومحقق 7 خطوات)، وسجل ملفات تفعيل لـ 7 عائلات مصنّعين (`ActivationProfileRegistry`)، وقائمة تفعيل تنطوي تلقائياً (`WizardChecklistPlanner`)، ومرشد صورة-داخل-صورة أصلي (`CoachPipController`) مع إشعارات الرد المباشر، والتهيئة عبر QR. | [`provisioning/`](app/src/main/java/com/drmohammed/antiporn/provisioning), [دليل DO](docs/device-owner-guide.md) |
| **2. دروع النواة الستة والحارس** | `SystemTamperShield`, `DnsShield`, `VpnShield`, `CurfewShield`, `BrowserShield`, `AppSuspensionShield`، وخدمة `HisnDeviceAdminService` (`BIND_DEVICE_ADMIN`) و`DnsFastHealEngine` (1–3 مللي ثانية). | [`shields/`](app/src/main/java/com/drmohammed/antiporn/shields), [`watchdog/`](app/src/main/java/com/drmohammed/antiporn/watchdog) |
| **3. محرك VPN وDNS الهجين** | قاعدة بيانات ثنائية `hisn_dns_filter.bin` (`MappedByteBuffer`, FNV-1a)، و30+ مسار DoH، وحقن `TCP RST` (RFC 9293) على منافذ `853/443/53`، وتبديل DoT/DoH ثلاثي المستويات، وSafeSearch. | [`core/network/`](app/src/main/java/com/drmohammed/antiporn/core/network), [`curfew/`](app/src/main/java/com/drmohammed/antiporn/curfew) |
| **4. الرؤية الحاسوبية المحلية 100%** | نموذج `halalify_v2.tflite` (`YOLO26n-P2`, 2.85 MB) عبر LiteRT 1.4.0 GPU/XNNPACK، وتتبع `KltOpticalFlowTracker` (60 FPS)، والتقاط `takeScreenshotOfWindow` (أندرويد 14+)، و`FrameDifferencer` (0% CPU عند السكون). | [`ai/`](app/src/main/java/com/drmohammed/antiporn/ai), [مواصفة AI](docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md) |
| **5. وضع الحصون ووضع الكشك (`Fortress` & `Kiosk`)** | إغلاق تركيز وطوارئ غير قابل للالتفاف بساعة مزدوجة (`elapsedRealtime` + `TrustedTime`) وتقاطع سياسات جبري (`EffectiveRestrictionResolver`) مع وضع كشك قابل لإعادة الاستخدام (`HisnKioskController` / `HisnKioskHostActivity`) لقفل الجهاز على تطبيقات مسموحة فقط. | [`fortress/`](app/src/main/java/com/drmohammed/antiporn/fortress), [`core/kiosk/`](app/src/main/java/com/drmohammed/antiporn/core/kiosk) |
| **6. قاطع الدائرة «وقفة» وعدّاد الذكر (`Waqfa`)** | بوابة نية ومؤقت قبل فتح التطبيقات المشتتة (`WaqfaGateActivity`) مع حدود جلسة وتبريد متصاعد، وعدّاد ذكر موجّه بضابط وتيرة وتنبيهات لمسية (`HisnHaptics`). | [`waqfa/`](app/src/main/java/com/drmohammed/antiporn/waqfa) |
| **7. درع الصفحات (`PageShield`)** | رصد وحظر مقاطع YouTube Shorts وFacebook Reels داخل التطبيقات مع منع مصيدة زر الرجوع. | [`pageshield/`](app/src/main/java/com/drmohammed/antiporn/pageshield) |
| **8. درع الكلمات (`WordShield`)** | مطابقة Aho-Corasick بزمن $O(n)$ مع تطبيع التشكيل والحروف العربية وحماية Scunthorpe عبر أشرطة العناوين والتطبيقات دون أي تسجيل للنصوص. | [`wordshield/`](app/src/main/java/com/drmohammed/antiporn/wordshield) |
| **9. مؤقت التطبيقات (`AppTimer`)** | حصص يومية مدفوعة بالأحداث عبر `TrustedTimeProvider` (SNTP + `ELAPSED_REALTIME_WAKEUP` + `BOOT_COUNT`) ومعالجة فجوات UsageStats. | [`apptimer/`](app/src/main/java/com/drmohammed/antiporn/apptimer) |
| **10. قفل التثبيتات الجديدة والمتصفحات** | `PackageChangeHandler` يجمّد أي تطبيق جديد تلقائياً حتى الموافقة؛ و`BrowserShield` يقفل التصفح الخفي والـ DoH الداخلي في متصفحات Chromium. | [`appmanager/`](app/src/main/java/com/drmohammed/antiporn/appmanager), [سجل السياسات](docs/APP_POLICY_REGISTRY.md) |
| **11. تخفي البنوك والاتصالات (`Banking`)** | `BankingCloakManager` يخفي طبقة الوصول/التغطية مؤقتاً لتطبيقات البنوك (InstaPay، الأهلي، الراجحي...) مع استعادة مزدوجة الآمان وتمرير التطبيقات الصفرية. | [`banking/`](app/src/main/java/com/drmohammed/antiporn/banking) |
| **12. تحصين 7 واجهات مصنّعين (OEMs)** | استعادة Galaxy Store على Samsung One UI 8.5+ / Knox 3.13+ (`KspPolicySchemaMapper`)، وحل Xiaomi Dual Apps وMIUI، ومنع Private Space في أندرويد 15/16. | [`kb_do_oem_guide.md`](cloudflare/ai-assistant-worker/kb/kb_do_oem_guide.md), [`kb_loopholes_catalog.md`](cloudflare/ai-assistant-worker/kb/kb_loopholes_catalog.md) |
| **13. المساءلة والمزامنة السحابية** | صفر سحابة افتراضياً (`is_cloud_sync_enabled = false`). اقتران اختياري بشريك مساءلة واحد، و`firestore.rules` (780 سطراً) بمهل 24/48 ساعة وFCM صامت. | [`accountability/`](app/src/main/java/com/drmohammed/antiporn/accountability), [`firestore.rules`](firestore.rules) |
| **14. المساعد الذكي المدمج** | عامل Cloudflare عديم الحالة (`Gemini 2.5 Flash` + بديل، Zero-Log)، و4 طبقات حماية OWASP LLM، وتجاوز أزمات محلي، وقائمة بيضاء من 14 إجراء تنقل آمن. | [`assistant/`](app/src/main/java/com/drmohammed/antiporn/assistant), [`ai-assistant-worker`](cloudflare/ai-assistant-worker/README.md) |
| **15. التحديثات الموقعة والتشخيص** | توزيع مباشر موقّع عبر Cloudflare R2 وGitHub Releases (خارج متجر Google Play لتوافق صلاحيات Device Owner والتفعيل اللاسلكي)، واستئناف Range، والتحقق بـ SHA-256 وسلسلة توقيع `v2/v3`، وسجل `BlackBoxRecorder`، ورفع تقارير منقحة عبر `TelemetryRedactor`. | [`ota/`](app/src/main/java/com/drmohammed/antiporn/ota), [`telemetry/`](app/src/main/java/com/drmohammed/antiporn/telemetry) |
| **16. نظام التصميم v2.0 وتجربة UX V2** | رموز ألوان دلالية `?attr/*`، ونظام خطوط `@style/TextAppearance.Hisn.*`، ودعم RTL منطقي صارم، وقاموس عربي موحّد، و5 بوابات تدقيق `rg` مفعّلة آلياً في الـ CI. | [`docs/DESIGN_SYSTEM.md`](docs/DESIGN_SYSTEM.md), [`AGENTS.md`](AGENTS.md) |

> **ملاحظة حول التوزيع المباشر:** يُوزَّع تطبيق «حِصْن» مباشرةً عبر تحديثات **Cloudflare R2** الموقّعة و**GitHub Releases** (خارج متجر Google Play)، لأن تفعيل صلاحية مسؤول الجهاز (Device Owner) والترقية اللاسلكية دون حذف الحسابات تتطلب قدرات نظامية لا تتوافق مع سياسات متجر Play.

---

## 📖 نظرة عامة والرؤية الطبية والهندسية (Executive Vision)

تم تصميم وهندسة مشروع **«حِصْن» (AntiPorn Device Owner)** كمنظومة دفاعية وسيادية متكاملة على مستوى نواة نظام أندرويد (AOSP)، تجمع بين **الرؤية الطبية والفسيولوجية للإدمان الرقمي** و**الهندسة البرمجية فائقة الأمان (Defense-in-Depth & Zero-Trust)**.

### الركائز الفلسفية والتقنية:
* **كسر النشوة الدوبامينية (Dopamine Circuit Breaker):** بدلاً من الاعتماد الهش على "الإرادة اللحظية" التي تنهار أمام الاندفاع، يفرض النظام احتكاكاً إجبارياً وتأخيراً زمنياً مدروساً (Frictional Barriers) لتمكين العقل الواعي من استعادة السيطرة (Urge Surfing).
* **معمارية انعدام الثقة بنظام التشغيل (Zero-Trust Enforcement):** استغلال صلاحيات **مسؤول الجهاز المالك (Device Owner)** لتطبيق سياسات غير قابلة للالتفاف، أو الإيقاف الإجباري، أو الحذف، مع إغلاق الوضع الآمن وحسابات الضيوف.
* **الخصوصية المطلقة وحماية البيانات (100% Zero-Cloud AI):** كافة عمليات معالجة وتحليل إطارات الشاشة تتم محلياً بالكامل عبر معالجات الجهاز العصبية (NPU/CPU) دون إرسال أي بايت أو لقطة شاشة خارج الهاتف.
* **استدامة التطوير لمهندسي النظم:** صُمم النظام ليوفر أقصى درجات الحماية السلوكية دون إعاقة عمل المهندسين والمطورين عبر ضمان بقاء أدوات ADB وتصحيح الأخطاء نشطة دائماً.

---

## 📸 معرض الواجهات والتجربة الحية (Visual Product Showcase)

<div align="center">

### 1. منظومة الحماية والدروع الأساسية
| الشاشة الرئيسية ومستوى الالتزام | دروع الحماية السبعة النشطة | بوابة التحكم الذاتي وأقفال الإرادة |
|:---:|:---:|:---:|
| <img src="art/screenshots/01_home_screen.jpg" width="240" alt="الشاشة الرئيسية" style="border-radius: 14px;" /> | <img src="art/screenshots/02_active_shields.jpg" width="240" alt="دروع الحماية النشطة" style="border-radius: 14px;" /> | <img src="art/screenshots/03_self_control_panel.jpg" width="240" alt="بوابة التحكم الذاتي" style="border-radius: 14px;" /> |
| **لوحة قياس الثبات والدرع الفعال** | **مراقبة وحالة الدروع اللحظية** | **مهلات التأخير وأقفال الطوارئ** |

### 2. الانضباط الزمني وشبكة الـ DNS المشفرة
| فك القفل بالـ QR المؤقت | حظر التجوال الليلي والنوم والقيلولة | إعدادات الـ DNS المشفر (DoT) |
|:---:|:---:|:---:|
| <img src="art/screenshots/04_qr_scanner_delay.jpg" width="240" alt="فك القفل بالـ QR" style="border-radius: 14px;" /> | <img src="art/screenshots/05_night_curfew.jpg" width="240" alt="حظر التجوال الليلي" style="border-radius: 14px;" /> | <img src="art/screenshots/06_network_and_dns_settings.jpg" width="240" alt="إعدادات الـ DNS" style="border-radius: 14px;" /> |
| **مسح رمز فعلي مع تأخير مدروس** | **جدولة ساعات النوم وعزل التطبيقات** | **فرض خوادم DoT العائلية المشفرة** |

### 3. إدارة التطبيقات وبوابة التدبر والمساءلة
| إدارة سياسات التطبيقات (SSOT) | بوابة «وقفة» للتدبر النفسي | لوحة متابعة المكفول عن بُعد |
|:---:|:---:|:---:|
| <img src="art/screenshots/07_app_policy_manager.jpg" width="240" alt="إدارة سياسات التطبيقات" style="border-radius: 14px;" /> | <img src="art/screenshots/08_waqfa_mindful_gate.jpg" width="240" alt="بوابة وقفة" style="border-radius: 14px;" /> | <img src="art/screenshots/09_remote_ward_control.jpg" width="240" alt="لوحة المشرف عن بعد" style="border-radius: 14px;" /> |
| **تجميد وحظر التطبيقات ديناميكياً** | **تمارين تنفس وتريث قبل الفتح** | **مراقبة التزام المكفول وتحديث السياسات** |

### 4. مركز رفيق المساءلة والتحكم المشترك
| مركز رفيق المساءلة والتحقق المشترك المشفر |
|:---:|
| <img src="art/screenshots/10_accountability_supervision.jpg" width="260" alt="مركز رفيق المساءلة" style="border-radius: 14px;" /> |
| **المشرفون المعتمدون، وقوائم المكفولين، ومزامنة السحابة المشفرة** |

</div>

---

## 💖 دعم المطور واستمرار حصن (Support the Developer)

> ### 🌿 قال رسول الله ﷺ: «مَنْ صَنَعَ إِلَيْكُمْ مَعْرُوفاً فَكَافِئُوهُ، فَإِنْ لَمْ تَجِدُوا مَا تُكَافِئُونَهُ فَادْعُوا لَهُ»
> 
> بُني تطبيق **«حِصْن»** بجهدٍ فرديّ خالص، ليكون خلاصةَ سنواتٍ من الدراسة الطبية والتجربة العملية الواقعية في مواجهة الإدمان الرقمي، تُوّجت بعملٍ برمجيّ متواصل لإخراج **الحماية الأساسية مجاناً للجميع وبلا أي إعلانات**، عوناً لكل من يسعى لحفظ وقته وقلبه وأسرته من مخاطر الإباحية والإدمان الرقمي.
> 
> **استمرار هذا التطبيق قوياً ومتجدداً يتطلب وقتاً ونفقةً تشغيلية مستمرة** (استضافة خوادم التحديثات الهوائية السحابية عبر Cloudflare R2، وعتاد فحص وتدريب نماذج الذكاء الاصطناعي على الجهاز، وساعات البحث والتطوير المتواصلة).
> 
> **إن وجدت في «حِصْن» أثراً حقيقياً في حياتك، وأردت أن تشكر الله على هذه النعمة وتُكافئ مطور التطبيق على جهده، فدعمك المادي الاختياري هو رسالة تقدير عملية تُعينني على الاستمرار في تطويره وإبقائه مجانياً للجميع. وإن لم يتيسر لك ذلك اليوم، فدعوةٌ صادقةٌ بظهر الغيب ومشاركة التطبيق مع من يحتاجه هما أثمنُ مكافأة.**
>
> **توضيح شفاف:** «حِصْن» مشروع برمجي مفتوح المصدر يطوّره ويديره مطوّر فردي بصفة شخصية، وليس جمعية خيرية أو مؤسسة أهلية أو صندوق تبرعات أو وقفاً رسمياً. أي تحويل مالي هو **مكافأة تقديرية ودعم شخصي اختياري مباشر للمطوّر** مقابل جهده ولتغطية تكاليف التشغيل والتطوير، ولا يؤثر بأي شكل على مجانية التطبيق الكاملة للجميع.

<div align="center">

<a href="https://paypal.me/mh22887565" target="_blank">
  <img src="https://img.shields.io/badge/PayPal-Sponsor_Hisn-00457C?style=for-the-badge&logo=paypal&logoColor=white" alt="PayPal Developer Support" />
</a>
&nbsp;&nbsp;
<a href="https://ko-fi.com/dr_mohammed_hamed" target="_blank">
  <img src="https://img.shields.io/badge/Ko--fi-Support_Hisn-FF5E5B?style=for-the-badge&logo=kofi&logoColor=white" alt="Ko-fi Developer Support" />
</a>
&nbsp;&nbsp;
<a href="https://ipn.eg/S/mh22887565/instapay/4zd31u" target="_blank">
  <img src="https://img.shields.io/badge/InstaPay-Egypt_Direct-0A6C74?style=for-the-badge&logo=cashapp&logoColor=white" alt="InstaPay Developer Support" />
</a>

</div>

<br/>

<div dir="rtl">

| قنوات دعم المطور | آلية التحويل والوصول |
| :--- | :--- |
| **🌐 عبر منصة PayPal (الخليج وكافة الدول)** | 🔗 **[paypal.me/mh22887565](https://paypal.me/mh22887565)** — دعم شخصي اختياري ببطاقات الائتمان والحسابات البنكية الدولية |
| **☕ عبر منصة Ko-fi (دولي — حِصْن بلس)** | 🔗 **[ko-fi.com/dr_mohammed_hamed](https://ko-fi.com/dr_mohammed_hamed)** — دفعة واحدة بدون تجديد تلقائي: **\$5** (3 شهور) • **\$15** (سنة) • **\$30** (حزمة الراعي: سنة + قسيمة إهداء سنة) |
| **🇪🇬 عبر تطبيق InstaPay (داخل مصر)** | 🔗 **[رابط التحويل الفوري المباشر (ipn.eg)](https://ipn.eg/S/mh22887565/instapay/4zd31u)** — أو عنوان الدفع اللحظي: `mh22887565` *(يفضل ترك ملاحظة التحويل فارغة أو كتابة: دعم تطوير تطبيق)* |

### ✨ حِصْن بلس (مزايا تخصيص اختيارية للداعمين)
تبقى **الحماية الأساسية** في حِصْن مجانية بالكامل ومفتوحة المصدر للجميع. **حِصْن بلس** هو مسار دعم اختياري يفتح مزايا تخصيص الواجهة — بما في ذلك **خزانة الثيمات (Theme Closet)** — ويُسهم مباشرةً في تغطية تكاليف الخوادم والذكاء الاصطناعي وتطوير التطبيق.

* **لمن خارج مصر (بطاقة بنكية / PayPal عبر Ko-fi):** اختر الباقة المناسبة على [ko-fi.com/dr_mohammed_hamed](https://ko-fi.com/dr_mohammed_hamed) (**\$5** لـ 3 شهور، أو **\$15** لسنة كاملة، أو **\$30** لحزمة الراعي: سنة + قسيمة إهداء سنة لصديق)، ثم ارجع إلى تطبيق حِصْن وأدخل الاسم أو الإيميل المستخدم في الدفع لتأكيد التفعيل.

</div>

---

## 📌 المحدد الهندسي الصارم لحماية بيئة المطور (Core Developer Invariant)

> [!IMPORTANT]
> ### 🛡️ إبقاء تصحيح أخطاء USB (USB Debugging / ADB) متاحاً بشكل دائم للمطور:
> * صاحب ومطور هذا المشروع وجمهور مستهدف واسع منه يعملون في **مجال هندسة وتطوير برمجيات الهواتف الذكية (Mobile Software Engineering)**.
> * ولذلك، فإن المعمارية تفرض **قيداً صارماً وغير قابل للتفاوض (Strict Invariant)** يمنع منعاً باتاً استدعاء أو فرض أي من القيود التالية برمجياً:
>   - ❌ `UserManager.DISALLOW_DEBUGGING_FEATURES`
>   - ❌ `UserManager.DISALLOW_CONFIG_DEVELOPER_OPTIONS`
> * **الهدف المعماري:** إحكام غلق كافة الثغرات السلوكية والمباشرة أثناء الاستخدام الفردي للجهاز (الـ DNS، قفل الـ VPN، حظر متصفحات التصفح الخفي، التعتيم البصري الفوري للشاشة، وتجميد التطبيقات المشتتة) مع الاحتفاظ بالهاتف كبيئة عمل واختبار وتطوير برمجية متكاملة عبر الحاسوب دون أي تعارض.

---

## 🏗️ المعمارية الهندسية الشاملة للنظام (High-Level System Topology)

يعتمد «حِصْن» على تصميم معماري متعدد الطبقات (Clean Architecture) يفصل بصرامة بين العرض، المنطق، الدروع الدفاعية، وواجهات النظام الخام:

```mermaid
graph TD
    subgraph UI_Layer ["1. طبقة واجهة المستخدم (UX V2 / DESIGN_SYSTEM v2.0)"]
        UI1["تبويبات التنقل الخمسة: الرئيسية، المساعد، الذاتي، الإشراف، الإعدادات"]
        UI2["بوابة وقفة الذهنية وإغلاقات الحصون"]
        UI3["ScreenBlurOverlayManager (TYPE_ACCESSIBILITY_OVERLAY)"]
    end

    subgraph Domain_State ["2. طبقة المنطق والسياسات (Koin 3.5.6)"]
        VM["ViewModels & StateFlow & EffectiveRestrictionResolver"]
        AP_REG["AppPolicyRegistry (SSOT 5-Tier) + PackageChangeHandler"]
        BEH["WordShield · PageShield · AppTimer · BankingCloak"]
        TT["TrustedTimeProvider (SNTP Quorum + ELAPSED_REALTIME + BOOT_COUNT)"]
    end

    subgraph Defense_Shields ["3. دروع النواة الستة والشبكة الهجينة"]
        S1["SystemTamperShield (منع الوضع الآمن، المساحة الخاصة، وتعدد المستخدمين)"]
        S2["AppSuspensionShield (التجميد الصامت والقائمة السوداء)"]
        S3["DnsShield + DnsFastHealEngine (تعافي DoT في 1–3ms)"]
        S4["VpnShield + Local VPN (hisn_dns_filter.bin + TcpRstPacketBuilder)"]
        S5["CurfewShield (جداول أيام الأسبوع/العطلة + الثقب الأسود)"]
        S6["BrowserShield (سياسات Chromium، منع التصفح الخفي وDoH)"]
        A11Y["HisnAccessibilityService (وضع الاستعداد OnDemandA11yController)"]
    end

    subgraph Local_Edge_AI ["4. خط أنابيب الرؤية الحاسوبية المحلية 100% (صفر رفع سحابي)"]
        CAP["Android 14+ takeScreenshotOfWindow / MediaProjection"]
        FD["FrameDifferencer (تخطي الإطار الساكن 0% CPU)"]
        HLF["Halalify v2 (halalify_v2.tflite / YOLO26n-P2 / LiteRT GPU+XNNPACK)"]
        KLT["تتبع KLT الهرمي من 5 مستويات (60 FPS)"]
    end

    subgraph OS_Kernel ["5. طبقة مالك الجهاز والتخزين المحلي"]
        DPM["DevicePolicyManager عبر SafeDpmGateway + HisnDeviceAdminService"]
        ADB_G["محدد الحفاظ الدائم على تصحيح أخطاء USB (ADB)"]
        ROOM["Room 2.7.0 WAL (مخطط v11، 11 كياناً، 9 DAOs) + BlackBoxRecorder"]
    end

    subgraph OptIn_Cloud ["6. الطبقة السحابية والحافة الاختيارية (صفر سحابة افتراضياً)"]
        FS["Firebase Firestore (قواعد 780 سطراً) + FCM صامت"]
        AIW["Cloudflare AI Assistant Worker (Zero-Log + OWASP Guardrails)"]
        TEL["Cloudflare Telemetry Worker (تقارير منقحة على R2)"]
        R2["Cloudflare R2 OTA (تدوير مفاتيح v2/v3 Lineage)"]
    end

    UI1 --> VM
    VM --> AP_REG
    VM --> BEH
    AP_REG --> Defense_Shields
    Defense_Shields --> DPM
    DPM --> ADB_G
    CAP --> FD
    FD --> HLF
    HLF --> KLT
    KLT --> UI3
    DPM --> ROOM
    R2 --> DPM
    VM -. "اختياري فقط" .-> FS
    UI1 -. "اختياري فقط" .-> AIW
    ROOM -. "منقح اختيارياً" .-> TEL
```

---

## 🛡️ منظومة دروع النواة الستة + طبقة الدفاع السلوكي

تُدار سياسات النظام مركزياً عبر [`AppPolicyRegistry`](docs/APP_POLICY_REGISTRY.md) وتُنفذ عبر 6 دروع نواة معيارية في [`shields/`](app/src/main/java/com/drmohammed/antiporn/shields):

| الدرع الدفاعي | ناقل الحماية (Target Vector) | واجهات النظام الخام (AOSP Enforcement APIs) | آلية الصمود والتعافي (Resilience & Fail-safe) |
| :--- | :--- | :--- | :--- |
| **1. `SystemTamperShield`** | منع العبث، المساحة الخاصة، تعدد المستخدمين، الوضع الآمن | `DISALLOW_SAFE_BOOT`, `DISALLOW_ADD_USER`, `DISALLOW_USER_SWITCH`, `DISALLOW_ADD_MANAGED_PROFILE`, `DISALLOW_ADD_PRIVATE_PROFILE`, `DISALLOW_FACTORY_RESET` | رصد محاولات العبث أو إنشاء ملفات تعريف وإعادة فرض القيود عبر `HisnDeviceAdminService` (`BIND_DEVICE_ADMIN`). |
| **2. `AppSuspensionShield`** | عزل وتجميد التطبيقات المشتتة وأدوات التجاوز | `setPackagesSuspended`, `setApplicationHidden` | تجميد فوري وصامت للتطبيقات المحظورة قطعياً (Telegram وتفريعاته، Reddit، X، TikTok، Tor/Opera/Firefox، LADB/Termux) + قفل التثبيتات الجديدة. |
| **3. `DnsShield`** | تشفير الـ DNS، منع DoH، وتعافي الانحراف | `setGlobalPrivateDnsModeSpecifiedHost`, `DISALLOW_CONFIG_PRIVATE_DNS` | فرض DoT (افتراضياً `family.cloudflare-dns.com`) مع `PrivateDnsDriftWatcher` و`DnsFastHealEngine` (**1–3 مللي ثانية**)، مدعوماً بـ Local VPN (`hisn_dns_filter.bin` + `TcpRstPacketBuilder`). |
| **4. `VpnShield`** | منع كسر التصفية عبر تطبيقات VPN خارجية | `UserManager.DISALLOW_CONFIG_VPN` | قيد على مستوى نواة أندرويد يمنع أي تطبيق خارجي من إنشاء نفق `VpnService`. |
| **5. `CurfewShield`** | حظر التجوال الليلي وجلسات التركيز | `CurfewVpnTunnelHandler`, تعليق `ALLOW_LIST` / `BLOCK_LIST` | جداول مرنة منفصلة لأيام الأسبوع وعطلة نهاية الأسبوع مع خيار الثقب الأسود، إضافةً لإغلاق الحصون (`Fortress`) ثنائي الساعة. |
| **6. `BrowserShield`** | إلغاء التصفح الخفي، فرض البحث الآمن، تعطيل DoH الداخلي | `setApplicationRestrictions` لمتصفحات Chromium | يقفل `IncognitoModeAvailability = 1` و`ForceGoogleSafeSearch = true` و`BrowserGuestModeEnabled = false` و`BuiltInDnsClientEnabled = false` و`DnsOverHttpsMode = "off"`. |

### محركات إمكانية الوصول والدفاع السلوكي المعيارية
* **`OnDemandA11yController`:** بنية `Zero-Accessibility-When-Unused` في وضع الاستعداد مع استثناء صارم لحقول كلمات المرور.
* **`WordShield` (`wordshield/`):** خوارزمية Aho-Corasick ثابتة بزمن $O(n)$ مع تطبيع التشكيل والحروف العربية وحماية Scunthorpe دون تسجيل أي نصوص.
* **`PageShield` (`pageshield/`):** حظر مقاطع YouTube Shorts وFacebook Reels داخل التطبيقات مع حماية من مصيدة زر الرجوع.
* **`Waqfa` و`AppTimer` و`Fortress`:** بوابات النية والمؤقت، والحصص اليومية (`TrustedTimeProvider`)، وإغلاقات التركيز غير القابلة للتجاوز.
* **`BankingCloakManager` (`banking/`):** إخفاء مؤقت لطبقة الوصول والتغطية لتطبيقات البنوك المصرية والخليجية مع استعادة مزدوجة الأمان.

---

## 🧠 خط أنابيب الرؤية العصبية المحلية (On-Device Vision AI Pipeline)

يعمل محرك الرؤية الحاسوبية محلياً بنسبة 100% دون رفع أي لقطة شاشة إلى السحابة:

```
[Android 14+ takeScreenshotOfWindow / MediaProjection]
                 ↓
[FrameDifferencer (<0.2ms)] ──(لا يوجد تغيير في الشاشة)──> تخطي المعالجة تماماً (0% CPU)
                 ↓ (رصد حركة أو تغيير)
[Halalify v2 (halalify_v2.tflite — YOLO26n-P2, LiteRT 1.4.0 GPU/XNNPACK, Zero-GC)]
                 ↓ (صناديق الكشف)
[تتبع KLT الهرمي من 5 مستويات (KltOpticalFlowTracker — 60 FPS, ~1.2–1.8ms)]
                 ↓
[ScreenBlurOverlayManager] ──> طبقة تعتيم فورية عبر TYPE_ACCESSIBILITY_OVERLAY
```

* **التقاط خالٍ من التعتيم الذاتي:** يعتمد على `takeScreenshotOfWindow` في أندرويد 14+ (API 34+) حتى لا تحجب طبقة التعتيم الرصد، مع بديل `MediaProjection` للإصدارات الأقدم.
* **النموذج المؤرشف (`NudeNet v3`):** تم أرشفة `nudenet_320.onnx` في [`features_archive/nudenet/`](features_archive/nudenet/RESTORE_GUIDE.md) مع دليل استعادة من 4 خطوات لتقليص حجم APK الإنتاج بنحو 37 MB. راجع [`LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md`](docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md) للاطلاع على اختبارات الأداء (51.2 FPS وانحراف ذاكرة 0.11 MB) وFMEA.

---

## ⏳ محرك «وقفة» السلوكي لكسر تدفق الدوبامين (The Waqfa Behavioral Circuit Breaker)

استناداً إلى الأبحاث الطبية في علم الأعصاب وعلاج الإدمان السلوكي، فإن الرغبة الملحة تتبع منحنى موجي (Urge Curve) يبلغ ذروته في أول 90 ثانية.  
صُممت **بوابة «وقفة» (Waqfa Gate)** كقاطع دائرة سلوكي (Behavioral Circuit Breaker):

* **الاحتكاك الإيجابي الموجه:** عند محاولة فتح تطبيق خاضع للتدبر (مثل منصات التسوق أو المحتوى المشتت)، تُفتح واجهة ملء الشاشة تجبر المستخدم على التوقف والتريث.
* **تمارين التنفس والتدبر:** عد تنازلي غير قابل للتخطي مصحوب بتمارين تنفس منظمة وإرشادات نفسية لكسر دائرة الاندفاع واستعادة السيطرة الواعية.
* **منع التكرار الاندفاعي:** تتبع الجلسات عبر `WaqfaSessionManager` لفرض قيود متزايدة في حال تكرار الفتح خلال فترات زمنية قصيرة.

---

## ⚡ دليل التثبيت وتفعيل الصلاحية دون حذف الحسابات (Zero-Account-Loss Activation Guide)

> [!TIP]
> ### 🔓 تجاوز حاجز الحسابات في أندرويد (The Zero-Account Bypass Breakthrough)
> في نظام أندرويد الخام (AOSP)، تمنع دالة `enforceCanSetDeviceOwnerLocked` تفعيل مسؤول الجهاز المالك إذا كانت هناك حسابات مسجلة (جوجل، واتساب، بنوك...).  
> ومع ذلك، توجد **نقطة تخطي ذهبية معمارية داخل كود أندرويد**: إذا كانت قيمة `user_setup_complete = 0`، يتخطى النظام كافة فحوصات الحسابات فوراً!  
> يدعم «حِصْن» تطبيق هذه الخوارزمية تلقائياً دون الحاجة لمسح الهاتف أو حذف أي حساب، كما هو مشروح بالتفصيل في **[المرجع الهندسي لتفعيل Device Owner دون حذف الحسابات](docs/device-owner-guide.md)**.

```mermaid
graph TD
    Start["تثبيت التطبيق على الجهاز"] --> Choice{"طريقة التفعيل المفضلة"}
    
    Choice -->|بدون كمبيوتر إطلاقاً| AdbWay["الطريقة 1: التفعيل الذاتي الداخلي المباشر<br/>عبر Local Wireless ADB (TLS 1.3 / SPAKE2)"]
    Choice -->|باستخدام كمبيوتر متصل| PCWay["الطريقة 2: أداة الكمبيوتر السريعة بنقرة واحدة<br/>تصفير user_setup_complete وتحديث الكاش"]
    Choice -->|جهاز جديد أو بعد ضبط مصنع| QRWay["الطريقة 3: مسح رمز الـ QR المؤسسي<br/>(Android Enterprise Zero-Touch)"]
    
    AdbWay --> Success["تم تفعيل Device Owner بنجاح مع الاحتفاظ بكافة الحسابات!"]
    PCWay --> Success
    QRWay --> Success
```

### الطريقة 1: التفعيل الذاتي من داخل التطبيق (دون كمبيوتر إطلاقاً ودون حذف حسابات)
1. قم بتثبيت ملف الـ APK: `adb install -r app-release.apk` (أو حمّله وثبّته مباشرة على الهاتف).
2. فعّل **تصحيح الأخطاء اللاسلكي (Wireless Debugging)** من خيارات المطورين.
3. افتح تطبيق «حِصْن» وتوجّه إلى **معالج التهيئة (Provisioning Wizard)**:
   - يدعم التطبيق داخلياً الاقتران اللاسلكي المباشر عبر بروتوكول TLS 1.3 / SPAKE2 (`DeviceOwnerPromoter.kt`) من شاشة الهاتف مباشرة دون الحاجة لأي تطبيقات وسيطة.
4. اضغط على زر **"تأكيد وتفعيل أقصى درجات الحماية"**؛ سيقوم التطبيق بتصفير مؤشر الإعداد وتحديث كاش النظام وتعيين الصلاحية لنفسه في ثوانٍ معدودة دون مسح أي حساب.

---

### الطريقة 2: التفعيل السريع عبر موجه أوامر الحاسوب (ADB دون حذف حسابات)
إذا كان هاتفك متصلاً بالكمبيوتر عبر كابل USB:

#### لأجهزة أندرويد 12 فما فوق (Android 12 to 16):
```cmd
:: 1. تصفير مؤشر اكتمال إعداد الهاتف مؤقتاً لتخطي فحص الحسابات
adb shell settings put secure user_setup_complete 0

:: 2. تعيين التطبيق كمسؤول الجهاز المالك فوراً
adb shell dpm set-device-owner com.drmohammed.antiporn/.AdminReceiver

:: 3. استعادة مؤشر الإعداد فوراً لحالته الطبيعية
adb shell settings put secure user_setup_complete 1
```

> [!NOTE]
> على بعض واجهات أندرويد 12+ (مثل OneUI وHyperOS) حيث يحتفظ DPM بالحالة في الذاكرة المؤقتة، يقوم **مُرَقّي الـ ADB اللاسلكي المدمج داخل حِصْن (`AdbPromotionExecutor`)** بتضمين حزمة `SetupStateHelper` DEX تلقائياً مع التراجع الآمن إلى التجميد المؤقت ثلاثي الطبقات للحسابات—دون الحاجة لأي ملف `.jar` خارجي.

#### لأجهزة أندرويد القديمة (Android 7 إلى 11):
يتم تجميد خدمات الحسابات مؤقتاً لمدة ثانيتين ثم تعيين الصلاحية وإعادة تفعيلها:
```cmd
adb shell pm disable-user com.google.android.gms
adb shell dpm set-device-owner com.drmohammed.antiporn/.AdminReceiver
adb shell pm enable com.google.android.gms
```

---

### الطريقة 3: التهيئة المؤسسية للأجهزة الجديدة أو بعد الفورمات (Android Enterprise QR)
1. عند تشغيل هاتف جديد أو بعد ضبط المصنع، انقر 6 مرات متتالية على شاشة الترحيب لتفعيل كاميرا مسح الـ QR.
2. امسح رمز الاستجابة السريعة المولد عبر سكربت المشروع:
   ```powershell
   .\scripts\generate_qr_payload.ps1
   ```
3. سيتولى نظام أندرويد تنزيل التطبيق وتفعيله كمالك حصري للجهاز بصورة مؤسسية كاملة.

---

### 🛡️ معمارية مقاومة التلاعب والإلغاء الآمن (Tamper Resistance & Safe Deactivation)
لحماية المتعافي من القرارات الاندفاعية في لحظات الضعف النفسي، لا يتيح تطبيق "حصن" أزرار إلغاء فورية. تتم إدارة إلغاء التفعيل وسحب صلاحية مسؤول الجهاز بأمان كامل من داخل التطبيق عبر محرك `DeviceOwnerTeardownManager`:
* **في الوضع الفردي المستقل (Standalone):** يلزم انقضاء مهلة تهدئة زمنية صارمة مدتها 48 ساعة (Cooling-off Period) قبل إتاحة سحب الصلاحية.
* **في الوضع الخاضع للإشراف (Supervised):** يتطلب الإلغاء موافقة الشريك أو تفعيل عداد الطوارئ المشروط بمرور 24 ساعة ومحكوم بتوقيت خوادم المزامنة.

> 🛠️ **مرجع المطورين للاختبار البرمجي:**  
> للمطورين والباحثين الأمنيين الذين يجرون تجاربهم على أجهزة الاختبار، يمكن الاطلاع على [دليل إلغاء الصلاحية للمطورين في docs/device-owner-guide.md](docs/device-owner-guide.md#developer-de-provisioning) لمعرفة أوامر سطر أوامر ADB.

---

## 📊 المقاييس الهندسية وأجنحة الاختبار المؤتمتة (Verified Engineering Metrics)

تم إخضاع المشروع لفحص دقيق وشامل لكافة أجنحة الاختبار ومكونات البناء عبر Gradle:

| المقياس الهندسي (Engineering Metric) | القيمة الحالية المؤكدة | التفاصيل البرمجية والملاحظات |
| :--- | :---: | :--- |
| **إصدار الفرع الرئيسي / القناة المستقرة** | **`v1.99.7-beta.7` (`versionCode = 67`، مرشح V2.0)** | نسخة التطوير الحالية على `main`، بينما يتتبع [`version.json`](version.json) الإصدار المستقر المنشور حالياً (`v1.99.6`). |
| **حجم كود الإنتاج والواجهات** | **`+780` ملف Kotlin/Java و`+130` تخطيط XML** | موزعة على حزم أندرويد معيارية + `spake2` المدمجة، ملتزمة بـ [`PROJECT_CONSTITUTION.md`](PROJECT_CONSTITUTION.md) (صفر `!!`) و[`docs/DESIGN_SYSTEM.md`](docs/DESIGN_SYSTEM.md) v2.0. |
| **أجنحة الاختبار المؤتمتة** | **`+320` جناح أندرويد + `2` جناح لـ Cloudflare** | **`+2,960`** اختبار `@Test` في أندرويد + **`35`** اختباراً لخوادم Cloudflare تغطي الدروع، AI، الشبكة، التهيئة، والترحيل. |
| **البنية السحابية والحافة** | **عاملا Cloudflare Workers + Firestore** | `ai-assistant-worker` و`telemetry-worker` وملف [`firestore.rules`](firestore.rules) مع تشغيل اختبارات Node 20+ تلقائياً في الـ CI. |
| **إصدار أندرويد المستهدف** | **Android 16 (API 36)** | متوافق تراجعياً حتى Android 7.0 (API 24 - Nougat). |
| **المكتبات وبيئة التشغيل** | **Kotlin 2.4.10 / AGP 9.0.1 / KSP 2.2.0** | **Koin 3.5.6**، **Jetpack Room 2.7.0** (WAL، **المخطط `v11`**، **11 كياناً**، **9 DAOs**)، **LiteRT 1.4.0**، **WorkManager 2.9.1**. |

---

## 📚 بوابة التوثيق المعماري الموسع (Documentation Portal)

يحتوي مجلد [`docs/`](docs/README.md) و[`ARCHITECTURE.md`](ARCHITECTURE.md) و[`llms.txt`](llms.txt) و[`scripts/`](scripts/README.md) على أدلة فنية متخصصة:

* 🏗️ **[معمارية الأنظمة الشاملة (ARCHITECTURE.md)](ARCHITECTURE.md):**  
  المرجع الإنجليزي الموحد لجميع الحزم الـ 26، الشبكة والـ VPN، الرؤية الحاسوبية، مصفوفة 7 واجهات OEM، وCloudflare/Firestore.
* 🤖 **[فهرس الذكاء الاصطناعي السريع (llms.txt)](llms.txt):**  
  ملخص هيكلي سريع للأنظمة الفرعية الـ 15+ والمقاييس الموثقة.
* 🧠 **[مواصفة واختبارات الرؤية الحاسوبية (LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md)](docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md):**  
  تفاصيل `halalify_v2.tflite` واختبار ضغط KLT بسرعة 51.2 FPS (انحراف 0.11 MB) وFMEA.
* 🛡️ **[كتالوج الثغرات الـ 33 وإغلاقها (kb_loopholes_catalog.md)](cloudflare/ai-assistant-worker/kb/kb_loopholes_catalog.md):**  
  توثيق دفاعي لـ 33 ثغرة تجاوز على أندرويد 10–16 وكيفية إغلاقها داخل حِصْن.
* 📲 **[دليل Device Owner لـ 7 واجهات مصنّعين (kb_do_oem_guide.md)](cloudflare/ai-assistant-worker/kb/kb_do_oem_guide.md):**  
  إعدادات البقاء نشطاً وتجاوز قيود البطارية لـ Samsung وXiaomi وOPPO/Realme وHuawei وVivo وTranssion وAOSP.
* 🤖 **[عامل المساعد الذكي (cloudflare/ai-assistant-worker/README.md)](cloudflare/ai-assistant-worker/README.md):**  
  عامل Cloudflare عديم الحالة (`Gemini 2.5 Flash` + بديل، Zero-Log) مع 4 طبقات حماية OWASP LLM.
* 🎨 **[دليل نظام التصميم v2.0 وحوكمة الواجهة (docs/DESIGN_SYSTEM.md)](docs/DESIGN_SYSTEM.md) و[AGENTS.md](AGENTS.md):**  
  المصدر الوحيد للحقيقة لرموز الألوان والخطوط وقواعد RTL والقاموس العربي الموحّد وبوابات `rg` الخمس الإلزامية.
* 📜 **[دستور التطوير الهندسي (PROJECT_CONSTITUTION.md)](PROJECT_CONSTITUTION.md) و[اتفاقية المساهمة (CLA.md)](CLA.md):**  
  القوانين الهندسية الملزمة (الحفاظ الدائم على ADB، حظر `!!`، عزل `SafeDpmGateway`).
* 📱 **[المرجع الهندسي لتفعيل Device Owner دون حذف الحسابات (device-owner-guide.md)](docs/device-owner-guide.md):**  
  تشريح عميق في كود أندرويد الخام (AOSP) لطرق التفعيل الخمس دون مسح بيانات الجهاز.
* 📘 **[دليل المعمارية الموحدة لسياسات التطبيقات (APP_POLICY_REGISTRY.md)](docs/APP_POLICY_REGISTRY.md):**  
  شرح معمارية المصدر الموحد للحقيقة (SSOT) والهرم الأمني من 5 مستويات.
* 📡 **[دليل التحديثات الهوائية وتدوير المفاتيح (OTA_DISTRIBUTION.md)](docs/OTA_DISTRIBUTION.md):**  
  شرح منظومة التوزيع المستقلة عبر Cloudflare R2 وتدوير مفاتيح APK Signature Scheme v2/v3 Lineage Rotation.
* 🗺️ **[خارطة الطريق الجيلية ورؤية المشروع (GENERATIONAL_ANTIPORN_ROADMAP.md)](docs/GENERATIONAL_ANTIPORN_ROADMAP.md) `[رؤية مؤرشفة]`:**  
  الوثيقة الفلسفية والاستراتيجية التأسيسية الأولى للمشروع.
* 🛠️ **[أدوات وأدلة الأتمتة المساعدة والنشر (scripts/README.md)](scripts/README.md):**  
  دليل سكربتات PowerShell للبناء التلقائي، النسخ الاحتياطي، توليد حمولات الـ QR، والنشر الفوري.
* 📸 **[معرض لقطات الشاشة وفهرس الواجهات (art/screenshots/README.md)](art/screenshots/README.md):**  
  الفهرس الكامل لكافة الواجهات والشاشات وتجربة المستخدم.

---

## 💻 البناء والتطوير المحلي وبوابة الأمان (Local Build, CI/CD & Security)

### استنساخ المستودع والبناء الفوري (Zero-Setup Clone)
1. استنسخ المستودع:
   ```bash
   git clone https://github.com/dr-mohammed-hamed/hisn-nofap.git
   cd hisn-nofap
   ```
2. **ملف Firebase التجريبي التلقائي:**  
   تم تجهيز بيئة البناء بحيث تقوم تلقائياً بإنشاء ملف `app/google-services.json` تجريبي وهمي صالح فور تشغيل مهام Gradle إذا لم يكن الملف موجوداً، مما يتيح تجميع وبناء المشروع وتشغيل كافة الاختبارات بنقرة واحدة دون الحاجة لأي إعدادات يدوية مسبقة.
3. **تشغيل الاختبارات الأحادية:**
   ```bash
   # Windows (PowerShell)
   .\gradlew.bat testDebugUnitTest

   # Linux / macOS
   ./gradlew testDebugUnitTest
   ```

### بوابات الجودة ومنع التسريب في الـ CI
يتضمن مسار التكامل المستمر ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) فحصاً دستورياً صارماً يمنع دمج أي كود يحتوي على ملفات المفاتيح الإنتاجية (`antiporn-release.jks`) أو ملفات التكوين الحساسة (`local.properties`)، كما يفرض تلقائياً بوابات التصميم الخمس (`rg`)، وتطابق ملفات النصوص العربية، وحظر `!!` في كود الإنتاج، وفحص `lintDebug`، واختبارات أندرويد وخوادم Cloudflare Workers على Node 20+.

---

## 🤝 المساهمة والمسؤولية الأمنية (Contributing & Security)

نرحب بكافة المساهمات والمقترحات البرمجية لتعزيز قوة وثبات المنظومة:
* 🔒 **الإبلاغ عن الثغرات الأمنية:** يرجى مراجعة [سياسة الأمان (SECURITY.md)](SECURITY.md) للإبلاغ المسؤول والسري.
* 🛠️ **إرشادات التطوير والكود النظيف:** يرجى قراءة [دليل المساهمة (CONTRIBUTING.md)](CONTRIBUTING.md) وقواعد الفحص الصارم.
* 📜 **الملكية الفكرية والتبعيات:** تفاصيل التبعيات والمشاريع الحرة الشقيقة مسجلة في ملف [NOTICE](NOTICE).

---

## 📜 الترخيص والملكية الفكرية (License & Attribution)

مشروع **«حِصْن» (AntiPorn DO)** برمجية حرة ومفتوحة المصدر مرخصة بموجب **[رخصة جنو العمومية الإصدار 3.0 (GNU General Public License v3.0 - GPL-3.0)](LICENSE)**.  
متاح مجاناً لخدمة المجتمع وحماية الشباب والأسر من الإدمان الرقمي والمحتوى المشتت.

---

<p align="center">
  صُنع بفضل الله بعناية طبية وهندسية فائقة لحماية الأمة 🛡️
</p>
