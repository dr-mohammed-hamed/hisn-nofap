# 🛠️ أدوات وأدلة الأتمتة المساعدة (Hisn Automation & Deployment Hub)

يحتوي هذا المجلد على مجموعة السكربتات المساعدة لإدارة دورة حياة المشروع، والتوقيع الرقمي للشهادات، والنشر السحابي الهوائي، والنسخ الاحتياطي.

---

> [!NOTE]  
> ### 🪟 تنبيه بيئة التشغيل (Windows PowerShell Environment Notice)
> **كافة سكربتات الأتمتة والنشر والتوقيع المرفقة في هذا المجلد مطورة ومختبرة لتعمل أصلياً في بيئة نظام ويندوز (Windows PowerShell).**  
> * إذا كنت تعمل على نظام **macOS** أو **Linux (Ubuntu)**، يمكنك تشغيل هذه السكربتات مباشرة عبر تثبيت [PowerShell Core (`pwsh`)](https://github.com/PowerShell/PowerShell)، أو تنفيذ المهام المكافئة لها باستخدام أدوات Gradle الرسمية وأدوات Android SDK Platform-Tools مباشرة.

---

## 🧭 الفهرس العام للسكربتات والوظائف

| السكربت | لغة التشغيل | الوصف والوظيفة |
| :--- | :---: | :--- |
| **`publish_new_release.ps1`** | PowerShell | السكربت الشامل الكل-في-واحد لبناء إصدار إنتاجي جديد: يقوم بتحديث رقم الإصدار، بناء الـ APK عبر Gradle، توقيعه بشجرة التدوير، ورفعه تلقائياً إلى Cloudflare R2 (مع خيار النشر إلى GitHub Releases). |
| **`publish_github_release.ps1`** | PowerShell | التحقق المسبق من التوقيع الرقمي (v2/v3) والبصمات وبوابة عدم التسريب، وتوليد `checksums.txt` وملاحظات الإصدار، ثم نشر الإصدار على GitHub Releases. |
| **`deploy_r2_distribution.ps1`** | PowerShell | رفع حزمة التطبيق الموقعة وبيانات الإصدار الوصفية (`version.json`) إلى حاوية Cloudflare R2 المستقلة عبر أداة Wrangler. |
| **`sign_rotated_release.ps1`** | PowerShell | توقيع حزمة الـ APK باستخدام معيار التوقيع v2/v3 Lineage Rotation لربط المفتاح الجديد بالمفتاح القديم وضمان الترقية الآمنة. |
| **`create_backup.bat`** | Windows Batch | مشغل نقرة واحدة سريع للمطورين على ويندوز لتشغيل سكربت النسخ الاحتياطي الشامل بسهولة. |
| **`create_backup.ps1`** | PowerShell | إنشاء أرشيف مضغوط كامل ونظيف لكافة ملفات الكود والوثائق داخل مجلد `backups/` مع استبعاد مخلفات البناء المؤقتة. |
| **`generate_qr_payload.ps1`** | PowerShell | توليد حمولة بيانات رمز الاستجابة السريعة (QR Provisioning Payload) لتهيئة أجهزة أندرويد المؤسسية فورياً عبر مسح الكاميرا. |
| **`generate_hisn_assets.py`** | Python 3 | توليد أصول الهوية البصرية الحتمية لتطبيق «حِصْن»: تصدير الشعار الرسمي المتجه والرقمي (`art/hisn_brand_logo.svg` و`art/hisn_brand_logo.png`) وتوليد ملفات `VectorDrawable` التكيفية وشاشة البداية وأيقونة شريط الحالة (`ic_stat_hisn.xml`) وكافة أحجام أيقونات `mipmap` بصيغة WebP لنظام أندرويد. |

---

### 🚀 أمثلة سريعة للاستخدام:

#### 1. نشر إصدار جديد بنقرة واحدة:
```powershell
.\scripts\publish_new_release.ps1 -NewVersionCode 19 -NewVersionName "1.80" -ReleaseNotes "تحسينات في الأداء وثبات النظام"
```
وللنشر على Cloudflare R2 و GitHub Releases معاً:
```powershell
.\scripts\publish_new_release.ps1 -NewVersionCode 36 -NewVersionName "1.97" -ReleaseNotes "..." -PublishToGitHub
```

#### 2. نشر الإصدار الحالي إلى GitHub Releases (أو المعاينة التجريبية):
```powershell
# معاينة آمنة بدون تعديل Git أو GitHub
.\scripts\publish_github_release.ps1 -DryRun

# النشر الفعلي مع إرفاق الحزمة القياسية antiporn-release.apk
.\scripts\publish_github_release.ps1 -IncludeCanonicalAsset
```

#### 3. إنشاء نسخة احتياطية محلية سريعة:
```cmd
.\scripts\create_backup.bat
```
أو عبر PowerShell:
```powershell
.\scripts\create_backup.ps1
```
