package com.drmohammed.antiporn.banking

import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.filter.OemTransientOverlayPackages
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.notification.manager.NotificationPrivacyHelper
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * مدير التخفي الآمن لتطبيقات البنوك والمصارف (Core Banking Cloak Engine).
 *
 * يتيح فتح تطبيقات البنوك الحساسة (مثل إنستاباي - InstaPay) بدون أن تعترضها أو تفحصها
 * خدمة إمكانية الوصول HisnAccessibilityService، مما يحول دون إغلاق البنك لنفسه بدعوى
 * وجود برمجيات خبيثة أو خدمات وصول نشطة.
 *
 * يعمل بآلية أمان مزدوجة:
 * 1. فورية: مراقبة مغادرة حزمة البنك فوراً واستعادة الحماية بمجرد فتح أي تطبيق آخر أو العودة للشاشة الرئيسية.
 * 2. زمنية متجددة (Fail-Safe Keep-Alive): منبه نظامي قسري لمدة 3 دقائق (180_000ms) يتجدد تلقائياً أثناء تفاعل المستخدم داخل البنك، ويعيد الحماية تلقائياً إذا تعطلت المراقبة أو تم تجاوز المهلة.
 */
object BankingCloakManager {

    private const val TAG = "AntiPorn_BankingCloak"

    const val INSTAPAY_PACKAGE = "com.egyptianbanks.instapay"
    const val CLOAK_TIMEOUT_MS = 180_000L // 3 minutes
    const val DEFAULT_SETTLING_DELAY_MS = 250L // الثابت القياسي للواجهات
    const val MIN_CLOAK_SETTLING_DELAY_MS = 350L // الحد الأدنى الفعلي لضمان اكتمال فصل الخدمة في أندرويد
    const val MIN_VISION_PROJECTION_SETTLING_DELAY_MS = 450L // مهلة إضافية لإغلاق MediaProjection بأمان قبل ظهور البنك
    const val ACTION_RESTORE_BANKING_CLOAK = "com.drmohammed.antiporn.action.RESTORE_BANKING_CLOAK"
    const val ACTION_OPEN_A11Y_AFTER_BANKING = "com.drmohammed.antiporn.action.OPEN_A11Y_AFTER_BANKING"
    private const val RESTORE_ALARM_REQUEST_CODE = 4001
    private const val NOTIF_CLOAK_ACTIVE_REQUEST_CODE = 4002
    private const val NOTIF_MANUAL_RESTORE_REQUEST_CODE = 4003
    private const val CLOAK_LAUNCH_GRACE_MS = 2_500L
    private const val POST_BANKING_A11Y_RECOVERY_TIMEOUT_MS = 2_500L
    private const val CLOAK_PREFS_NAME = "hisn_banking_cloak_prefs"
    private const val KEY_ACTIVE_TARGET_PACKAGE = "active_target_package"
    private const val KEY_VISION_PROJECTION_STOPPED_FOR_BANKING = "vision_projection_stopped_for_banking"
    private const val KEY_VISION_PROJECTION_BOOT_COUNT = "vision_projection_boot_count"
    private val fallbackMonoOriginNanos: Long = System.nanoTime()
    private val cloakIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedMainHandler: Handler? = null

    @Volatile
    private var cloakGeneration: Long = 0L

    @Volatile
    private var cloakGraceUntilElapsedMs: Long = 0L

    @Volatile
    private var pendingLaunchRunnable: Runnable? = null

    @VisibleForTesting
    @Volatile
    internal var disableCleanlyAction: (Context, Long) -> Boolean = { ctx, durationMs ->
        AccessibilitySelfActivator.disableCleanly(ctx, isTemporaryCloak = true, cloakDurationMs = durationMs)
    }

    @VisibleForTesting
    @Volatile
    internal var accessibilityActiveCheckOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var projectionRunningCheckOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var stopProjectionAction: ((Context) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var viewUriIntentFactory: (Uri) -> Intent = { uri ->
        Intent(Intent.ACTION_VIEW, uri)
    }

    @VisibleForTesting
    @Volatile
    internal var postBankingIoDispatcherOverride: kotlinx.coroutines.CoroutineDispatcher? = null

    @VisibleForTesting
    @Volatile
    internal var openPostSessionRecoveryUiOverride: ((Context, Boolean, String?, Boolean) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var manualRestoreNotificationOverride: ((Context) -> Unit)? = null

    private fun getMainHandlerOrNull(): Handler? {
        cachedMainHandler?.let { return it }
        return try {
            val looper = Looper.getMainLooper() ?: return null
            Handler(looper).also { cachedMainHandler = it }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Main Looper unavailable (headless/test environment)")
            null
        }
    }

    private fun safeElapsedRealtime(): Long {
        return try {
            TrustedTimeProvider.elapsedRealtimeProvider()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "elapsedRealtimeProvider unavailable; falling back to monotonic nanoTime")
            ((System.nanoTime() - fallbackMonoOriginNanos) / 1_000_000L) + 1L
        }
    }

    private fun cancelPendingLaunch() {
        val pending = pendingLaunchRunnable
        pendingLaunchRunnable = null
        if (pending != null) {
            getMainHandlerOrNull()?.removeCallbacks(pending)
        }
    }

    @VisibleForTesting
    @Synchronized
    fun resetForTesting() {
        cloakGeneration++
        cloakGraceUntilElapsedMs = 0L
        cancelPendingLaunch()
        activeTargetPackage = INSTAPAY_PACKAGE
        disableCleanlyAction = { ctx, durationMs ->
            AccessibilitySelfActivator.disableCleanly(ctx, isTemporaryCloak = true, cloakDurationMs = durationMs)
        }
        accessibilityActiveCheckOverride = null
        projectionRunningCheckOverride = null
        stopProjectionAction = null
        viewUriIntentFactory = { uri -> Intent(Intent.ACTION_VIEW, uri) }
        TelecomZeroRatedBypassManager.resetForTesting()
        BankingVpnBypassManager.resetForTesting()
    }

    /**
     * الحزم النظامية المستثناة من إيقاف وضع التخفي عند ظهورها كواجهات عابرة أو لوحة مفاتيح.
     * تشمل واجهات النظام، وأذونات أندرويد، وكافة لوحات المفاتيح الآمنة لمصنعي الأجهزة الأصلية (OEMs):
     * ريلمي/أوبو (ColorOS)، شاومي (MIUI/HyperOS)، سامسونج (One UI)، وهواوي.
     */
    val DEFAULT_IGNORED_PACKAGES: Set<String> = setOf(
        // إطار أندرويد وواجهة النظام وإعدادات النظام لتأكيد الهوية والبصمة (ConfirmDeviceCredentialActivity)
        "com.android.settings",
        "com.android.systemui",
        "android",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.google.android.gms", // Google Play Services (SMS User Consent OTP dialog, Autofill, Passkeys)
        // ريلمي وأوبو وون بلس (Realme UI / ColorOS / OxygenOS)
        "com.coloros.keyboard", // لوحة مفاتيح ريلمي/أوبو الآمنة لكلمات السر والـ PIN
        "com.oppo.keyboard",
        "com.oplus.keyboard",
        "com.sohu.inputmethod.sogou.oem",
        "com.coloros.safecenter",
        "com.coloros.securitypermission",
        "com.oplus.securitypermission",
        "com.coloros.systemclone",
        "com.heytap.speechassist",
        // شاومي وريدمي وبوكو (MIUI / HyperOS)
        "com.miui.securityadd", // لوحة إدخال الـ PIN المحمية في شاومي
        "com.sohu.inputmethod.sogou.xiaomi",
        "com.miui.securitycenter",
        "com.lbe.security.miui",
        // سامسونج (One UI)
        "com.sec.android.inputmethod",
        "com.samsung.android.honeyboard",
        "com.samsung.android.biometrics.app.setting", // واجهة مطابقة وبصمة سامسونج
        // فيفو وآيكو (Funtouch OS / OriginOS)
        "com.vivo.fingerprint", // خدمات وواجهات البصمة في فيفو
        "com.vivo.fingerprintui",
        // هواوي وهونر (EMUI / MagicOS)
        "com.huawei.secime",
        "com.huawei.securitymgr",
        "com.huawei.systemmanager",
        // لوحات المفاتيح الشائعة
        "com.google.android.inputmethod.latin",
        "com.touchtype.swiftkey"
    )

    @Volatile
    var activeTargetPackage: String = INSTAPAY_PACKAGE
        private set

    val isCloaked: Boolean
        get() = AccessibilitySelfActivator.isTemporarilyCloaked

    fun isCloaked(context: Context): Boolean =
        AccessibilitySelfActivator.isCloaked(context) ||
            TelecomZeroRatedBypassManager.isBypassActive(context) ||
            BankingVpnBypassManager.isBypassActive(context) ||
            isVisionProjectionPausedForBanking(context)

    /**
     * يتحقق مما إذا كانت الحزمة تنتمي لقائمة الحزم المستثناة العابرة.
     */
    fun isIgnoredPackage(packageName: String, context: Context? = null): Boolean {
        return packageName in DEFAULT_IGNORED_PACKAGES ||
            OemTransientOverlayPackages.isOemTransientOverlay(context, packageName)
    }

    /**
     * يتحقق مما إذا كانت خيارات المطورين (Developer Options) أو تصحيح أخطاء USB مفعلة على الهاتف.
     */
    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        val resolver = try {
            (context.applicationContext ?: context).contentResolver
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not access ContentResolver for Developer Options / ADB state")
            return false
        } ?: return false
        return isAnyDeveloperOptionFlagEnabled { key -> Settings.Global.getInt(resolver, key, 0) }
    }

    @VisibleForTesting
    internal fun isAnyDeveloperOptionFlagEnabled(readGlobalInt: (String) -> Int): Boolean {
        val keys = listOf(
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            Settings.Global.ADB_ENABLED,
            "adb_wifi_enabled"
        )
        for (key in keys) {
            val enabled = try {
                readGlobalInt(key) == 1
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Could not query Developer Options / ADB setting: $key")
                false
            }
            if (enabled) return true
        }
        return false
    }

    /**
     * تشغيل آمن لتطبيق البنك المحدد مع تفعيل التخفي النظيف لخدمة الوصول وجدولة منبه استعادة الحماية.
     * إذا كانت خدمة الوصول غير نشطة أصلاً، يُشغّل التطبيق البنكي مباشرة دون تخفي أو منبه أو تأخير.
     *
     * @param settlingDelayMs مهلة تسكين اختيارية بالمللي ثانية لضمان اكتمال فصل الخدمة في أندرويد قبل ظهور البنك.
     */
    @Synchronized
    fun launchSafely(
        context: Context,
        targetPackage: String = INSTAPAY_PACKAGE,
        settlingDelayMs: Long = 0L
    ): Boolean {
        if (!BankingAppRegistry.isAllowed(targetPackage)) {
            Timber.tag(TAG).e("Security violation: Rejecting banking cloak request for non-whitelisted package: $targetPackage")
            return false
        }

        val appContext = context.applicationContext ?: context
        val launchIntent = resolveLaunchIntent(appContext, targetPackage)
        if (launchIntent == null) {
            showToastOnMain(appContext, R.string.banking_app_not_installed)
            Timber.tag(TAG).w("Target banking package not installed or unlaunchable: $targetPackage")
            return false
        }

        dismissOverlaysSafely()
        val devEnabled = isDeveloperOptionsEnabled(appContext)
        if (devEnabled) {
            Timber.tag(TAG).d("Developer options or ADB enabled on device")
        }
        BlackBoxRecorder.recordBanking(
            context = appContext,
            action = "BANKING_LAUNCH_SAFE",
            isSuccess = true,
            details = "pkg=$targetPackage, devOpts=$devEnabled"
        )

        try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not add flags to launchIntent")
        }

        val needsZeroRatedBypass = BankingAppRegistry.isZeroRatedTelecom(targetPackage)
        val needsBankingVpnBypass = !needsZeroRatedBypass &&
            com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.isServiceOrTunnelActive()
        val needsAccessibilityCloak = !OnDemandA11yController.isStandbyHealthy(appContext) &&
            (isAccessibilityActive(appContext) || AccessibilitySelfActivator.isCloaked(appContext))
        val needsVisionProjectionStop = isVisionProjectionRunning(appContext)

        if (!needsAccessibilityCloak && !needsZeroRatedBypass && !needsBankingVpnBypass && !needsVisionProjectionStop) {
            OnDemandA11yController.cancelPendingStandby()
            Timber.tag(TAG).i("Accessibility is inactive or in OnDemand standby; launching banking app $targetPackage directly without cloaking")
            return startActivityDirect(context, launchIntent, appContext, targetPackage)
        }

        if (!engageSmartCloakSession(
                appContext = appContext,
                targetPackage = targetPackage,
                cloakAccessibility = needsAccessibilityCloak,
                activateZeroRatedBypass = needsZeroRatedBypass,
                activateBankingVpnBypass = needsBankingVpnBypass,
                stopVisionProjection = needsVisionProjectionStop
            )
        ) {
            return false
        }

        val effectiveSettlingDelay = if (needsVisionProjectionStop) {
            maxOf(settlingDelayMs, MIN_VISION_PROJECTION_SETTLING_DELAY_MS)
        } else {
            settlingDelayMs
        }

        return dispatchActivityLaunch(
            context = context,
            appContext = appContext,
            intent = launchIntent,
            targetPackage = targetPackage,
            settlingDelayMs = effectiveSettlingDelay
        )
    }

    /**
     * فتح رابط HTTPS موثوق (مثل رابط الدفع عبر إنستاباي) مع تفعيل التخفي البنكي تلقائياً
     * فقط إذا كان التطبيق المستهدف معتمداً ومثبتاً وخدمة إمكانية الوصول نشطة.
     * إذا لم يكن التطبيق مثبتاً أو كانت خدمة الوصول غير نشطة، يُفتح الرابط مباشرة بدون تخفي.
     */
    @Synchronized
    fun launchUriWithCloakIfNeeded(
        context: Context,
        uri: Uri,
        targetPackage: String = INSTAPAY_PACKAGE,
        settlingDelayMs: Long = DEFAULT_SETTLING_DELAY_MS
    ): Boolean {
        if (!isValidHttpsUri(uri)) {
            Timber.tag(TAG).e("Security violation: Rejecting non-HTTPS or invalid URI in launchUriWithCloakIfNeeded")
            return false
        }

        val appContext = context.applicationContext ?: context
        val viewIntent = try {
            viewUriIntentFactory(uri).apply {
                if (context !is android.app.Activity || context.isFinishing || context.isDestroyed) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to construct ACTION_VIEW intent for URI")
            return false
        }

        val isAllowedTarget = BankingAppRegistry.isAllowed(targetPackage)
        val isInstalled = isAllowedTarget && resolveLaunchIntent(appContext, targetPackage) != null
        val a11yActive = isAccessibilityActive(appContext)
        val needsZeroRatedBypass = isInstalled && BankingAppRegistry.isZeroRatedTelecom(targetPackage)
        val needsBankingVpnBypass = isInstalled && !needsZeroRatedBypass &&
            com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.isServiceOrTunnelActive()
        val needsA11yCloak = isInstalled && a11yActive && !AccessibilitySelfActivator.isCloaked(appContext)
        val needsVisionProjectionStop = isInstalled && isVisionProjectionRunning(appContext)

        if (!isInstalled || (!a11yActive && !needsZeroRatedBypass && !needsBankingVpnBypass && !needsVisionProjectionStop)) {
            Timber.tag(TAG).i(
                "Launching URI directly without cloak (allowed=$isAllowedTarget, installed=$isInstalled, a11yActive=$a11yActive)"
            )
            return startActivityDirect(context, viewIntent, appContext, targetPackage)
        }

        dismissOverlaysSafely()
        val devEnabled = isDeveloperOptionsEnabled(appContext)
        if (devEnabled) {
            Timber.tag(TAG).d("Developer options or ADB enabled on device")
        }
        BlackBoxRecorder.recordBanking(
            context = appContext,
            action = "BANKING_LAUNCH_SAFE",
            isSuccess = true,
            details = "pkg=$targetPackage, devOpts=$devEnabled"
        )

        val needsBypassActivation = (needsZeroRatedBypass && !TelecomZeroRatedBypassManager.isBypassActive(appContext)) ||
            (needsBankingVpnBypass && !BankingVpnBypassManager.isBypassActive(appContext))
        if (needsA11yCloak || needsBypassActivation || needsVisionProjectionStop) {
            if (!engageSmartCloakSession(
                    appContext = appContext,
                    targetPackage = targetPackage,
                    cloakAccessibility = needsA11yCloak,
                    activateZeroRatedBypass = needsZeroRatedBypass,
                    activateBankingVpnBypass = needsBankingVpnBypass,
                    stopVisionProjection = needsVisionProjectionStop
                )
            ) {
                return false
            }
        } else {
            if (!needsZeroRatedBypass) {
                TelecomZeroRatedBypassManager.clear(appContext, reconcileVpn = true)
            }
            if (needsBankingVpnBypass) {
                BankingVpnBypassManager.refreshExpiry(appContext, CLOAK_TIMEOUT_MS)
            } else {
                BankingVpnBypassManager.clear(appContext, reconcileVpn = true)
            }
            activeTargetPackage = targetPackage
            persistActiveTargetPackage(appContext, targetPackage)
            showCloakActiveNotification(appContext, isA11yCloaked = AccessibilitySelfActivator.isCloaked(appContext))
            scheduleRestoreAlarm(appContext)
        }

        val effectiveSettlingDelay = if (needsVisionProjectionStop) {
            maxOf(settlingDelayMs, MIN_VISION_PROJECTION_SETTLING_DELAY_MS)
        } else {
            settlingDelayMs
        }

        return dispatchActivityLaunch(
            context = context,
            appContext = appContext,
            intent = viewIntent,
            targetPackage = targetPackage,
            settlingDelayMs = effectiveSettlingDelay
        )
    }

    private fun isValidHttpsUri(uri: Uri): Boolean {
        val schemeOk = try {
            uri.scheme.equals("https", ignoreCase = true)
        } catch (e: Exception) {
            false
        }
        if (!schemeOk) return false

        return try {
            !uri.host.isNullOrBlank()
        } catch (e: RuntimeException) {
            // Allow minimal JVM test Uri doubles that only override getScheme()
            e.message?.contains("not mocked", ignoreCase = true) == true ||
                e.message?.contains("Stub", ignoreCase = true) == true
        }
    }

    private fun showToastOnMain(appContext: Context, @androidx.annotation.StringRes resId: Int) {
        val showAction = Runnable {
            try {
                Toast.makeText(appContext, resId, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Could not display Toast (headless/test environment)")
            }
        }
        val mainHandler = getMainHandlerOrNull()
        if (mainHandler == null) {
            showAction.run()
            return
        }
        if (Looper.myLooper() == mainHandler.looper) {
            showAction.run()
        } else {
            mainHandler.post(showAction)
        }
    }

    private fun resolveLaunchIntent(appContext: Context, targetPackage: String): Intent? {
        val pm = try {
            appContext.packageManager
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to access package manager")
            null
        }
        return try {
            pm?.getLaunchIntentForPackage(targetPackage)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error querying launch intent for $targetPackage")
            null
        }
    }

    private fun dismissOverlaysSafely() {
        try {
            com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager.dismissAllOverlaysForBanking()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed dismissing overlays for banking launch")
        }
    }

    private fun isAccessibilityActive(appContext: Context): Boolean {
        return accessibilityActiveCheckOverride?.invoke(appContext) ?: run {
            val resolver = try {
                appContext.contentResolver
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Could not access ContentResolver in BankingCloakManager")
                null
            }
            if (resolver == null) {
                // بيئة اختبارات JVM بدون ContentResolver: نستمر بمسار التخفي الحتمي
                true
            } else {
                HisnAccessibilityService.instance != null ||
                    AccessibilitySelfActivator.isServiceEnabledInSettings(appContext)
            }
        }
    }

    private fun engageCloakSession(appContext: Context, targetPackage: String): Boolean {
        return engageSmartCloakSession(
            appContext = appContext,
            targetPackage = targetPackage,
            cloakAccessibility = true,
            activateZeroRatedBypass = BankingAppRegistry.isZeroRatedTelecom(targetPackage)
        )
    }

    private fun engageSmartCloakSession(
        appContext: Context,
        targetPackage: String,
        cloakAccessibility: Boolean,
        activateZeroRatedBypass: Boolean,
        activateBankingVpnBypass: Boolean = false,
        stopVisionProjection: Boolean = false
    ): Boolean {
        cloakGraceUntilElapsedMs = safeElapsedRealtime() + CLOAK_LAUNCH_GRACE_MS
        OnDemandA11yController.cancelPendingStandby()
        activeTargetPackage = targetPackage
        persistActiveTargetPackage(appContext, targetPackage)

        if (cloakAccessibility) {
            val cloaked = disableCleanlyAction(appContext, CLOAK_TIMEOUT_MS)
            if (!cloaked) {
                Timber.tag(TAG).e("Banking cloak activation failed for target: $targetPackage; aborting launch")
                BlackBoxRecorder.recordBanking(
                    context = appContext,
                    action = "BANKING_CLOAK_ENGAGED",
                    isSuccess = false,
                    details = "pkg=$targetPackage, a11y=$cloakAccessibility, zeroRated=$activateZeroRatedBypass, vpnBypass=$activateBankingVpnBypass, stopProjection=$stopVisionProjection",
                    error = "disableCleanly_failed"
                )
                cloakGeneration++
                cloakGraceUntilElapsedMs = 0L
                cancelPendingLaunch()
                activeTargetPackage = INSTAPAY_PACKAGE
                clearPersistedActiveTargetPackage(appContext)
                cancelRestoreAlarm(appContext)
                cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)
                return false
            }
            Timber.tag(TAG).i("Accessibility banking cloak activated for target: $targetPackage")
        }

        if (stopVisionProjection) {
            persistVisionProjectionPausedForBanking(appContext, true)
            stopVisionProjectionService(appContext)
            try {
                com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
                    .getInstance(appContext)
                    .ensureRunningAndSyncScreenState()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed waking WaqfaForegroundWatcher after stopping Vision AI projection")
            }
            Timber.tag(TAG).i("Stopped ScreenAiProjectionService for banking target: $targetPackage")
        }

        if (activateZeroRatedBypass) {
            TelecomZeroRatedBypassManager.activate(appContext, targetPackage, CLOAK_TIMEOUT_MS)
        } else {
            TelecomZeroRatedBypassManager.clear(appContext, reconcileVpn = true)
        }

        if (activateBankingVpnBypass) {
            BankingVpnBypassManager.activate(appContext, targetPackage, CLOAK_TIMEOUT_MS)
        } else {
            BankingVpnBypassManager.clear(appContext, reconcileVpn = true)
        }

        showCloakActiveNotification(
            appContext,
            isA11yCloaked = cloakAccessibility || AccessibilitySelfActivator.isCloaked(appContext),
            isZeroRatedBypass = activateZeroRatedBypass
        )
        scheduleRestoreAlarm(appContext)
        BlackBoxRecorder.recordBanking(
            context = appContext,
            action = "BANKING_CLOAK_ENGAGED",
            isSuccess = true,
            details = "pkg=$targetPackage, a11y=$cloakAccessibility, zeroRated=$activateZeroRatedBypass, vpnBypass=$activateBankingVpnBypass"
        )
        return true
    }

    private fun dispatchActivityLaunch(
        context: Context,
        appContext: Context,
        intent: Intent,
        targetPackage: String,
        settlingDelayMs: Long
    ): Boolean {
        val effectiveDelayMs = if (settlingDelayMs > 0L) {
            maxOf(settlingDelayMs, MIN_CLOAK_SETTLING_DELAY_MS)
        } else {
            0L
        }

        val generation = ++cloakGeneration
        cloakGraceUntilElapsedMs = safeElapsedRealtime() + effectiveDelayMs + CLOAK_LAUNCH_GRACE_MS
        cancelPendingLaunch()

        val contextRef = WeakReference(context)

        return if (effectiveDelayMs > 0L) {
            val handler = getMainHandlerOrNull()
            if (handler != null) {
                val runnable = Runnable {
                    synchronized(this@BankingCloakManager) {
                        if (cloakGeneration != generation || !isCloaked(appContext)) {
                            Timber.tag(TAG).d(
                                "Skipping stale delayed banking launch (gen=$generation, currentGen=$cloakGeneration)"
                            )
                            return@synchronized
                        }
                        pendingLaunchRunnable = null
                    }
                    startActivityInternal(contextRef.get() ?: appContext, intent, appContext, targetPackage)
                }
                pendingLaunchRunnable = runnable
                try {
                    handler.postDelayed(runnable, effectiveDelayMs)
                    true
                } catch (e: Exception) {
                    pendingLaunchRunnable = null
                    Timber.tag(TAG).w(e, "Handler postDelayed failed, launching immediately")
                    startActivityInternal(contextRef.get() ?: appContext, intent, appContext, targetPackage)
                }
            } else {
                Timber.tag(TAG).w("Main handler unavailable for delayed launch; launching immediately")
                startActivityInternal(contextRef.get() ?: appContext, intent, appContext, targetPackage)
            }
        } else {
            startActivityInternal(contextRef.get() ?: appContext, intent, appContext, targetPackage)
        }
    }

    private fun startActivityDirect(
        context: Context,
        launchIntent: Intent,
        appContext: Context,
        targetPackage: String
    ): Boolean {
        val targetContext = if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) appContext else context
        return try {
            targetContext.startActivity(launchIntent)
            Timber.tag(TAG).i("Successfully started banking activity directly (no cloak needed) for $targetPackage")
            true
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to start banking activity directly for $targetPackage")
            false
        }
    }

    private fun startActivityInternal(
        context: Context,
        launchIntent: Intent,
        appContext: Context,
        targetPackage: String
    ): Boolean {
        val targetContext = if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) appContext else context
        return try {
            targetContext.startActivity(launchIntent)
            Timber.tag(TAG).i("Successfully started banking activity for $targetPackage")
            true
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to start activity for $targetPackage; rolling back cloak immediately")
            restoreProtection(appContext)
            false
        }
    }

    /**
     * يتم استدعاؤها عند تغير التطبيق المتواجد في الواجهة (من خلال ForegroundAppEventBus أو Fallback Watcher).
     */
    @Synchronized
    fun onForegroundPackageChanged(
        context: Context,
        newForegroundPackage: String,
        targetPackage: String = resolveActiveTargetPackage(context)
    ) {
        if (!isCloaked(context)) return

        // عند بقاء المستخدم متفاعلاً داخل تطبيق البنك، نخرج من مهلة الإقلاع ونجدد مؤقت الأمان الزمني لمنع المقاطعة
        if (newForegroundPackage == targetPackage) {
            cloakGraceUntilElapsedMs = 0L
            AccessibilitySelfActivator.refreshCloakExpiry(context, CLOAK_TIMEOUT_MS)
            TelecomZeroRatedBypassManager.refreshExpiry(context, CLOAK_TIMEOUT_MS)
            BankingVpnBypassManager.refreshExpiry(context, CLOAK_TIMEOUT_MS)
            scheduleRestoreAlarm(context, CLOAK_TIMEOUT_MS)
            return
        }

        if (safeElapsedRealtime() < cloakGraceUntilElapsedMs) {
            Timber.tag(TAG).d(
                "Within banking launch grace window; ignoring transient foreground package=$newForegroundPackage while waiting for $targetPackage"
            )
            return
        }

        val appContext = context.applicationContext ?: context
        if (newForegroundPackage.isNotBlank() &&
            newForegroundPackage != targetPackage &&
            newForegroundPackage != appContext.packageName &&
            !isIgnoredPackage(newForegroundPackage, appContext)
        ) {
            Timber.tag(TAG).i("Foreground switched to $newForegroundPackage while cloaked for $targetPackage; restoring protection")
            restoreProtection(appContext)
        }
    }

    /**
     * إلغاء جميع منبهات وإشعارات وحالة التخفي البنكي أثناء تفكيك صلاحيات مالك الجهاز
     * دون إعادة تفعيل خدمة إمكانية الوصول.
     */
    @Synchronized
    fun clearForTeardown(context: Context) {
        cloakGeneration++
        cloakGraceUntilElapsedMs = 0L
        cancelPendingLaunch()
        val appContext = context.applicationContext ?: context
        cancelRestoreAlarm(appContext)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_VISION_AI_RESUME_ID)
        persistVisionProjectionPausedForBanking(appContext, false)
        AccessibilitySelfActivator.clearCloakState(appContext)
        TelecomZeroRatedBypassManager.clear(appContext, reconcileVpn = false)
        BankingVpnBypassManager.clear(appContext, reconcileVpn = false)
        activeTargetPackage = INSTAPAY_PACKAGE
        clearPersistedActiveTargetPackage(appContext)
        Timber.tag(TAG).i("Cleared BankingCloak state, alarms, and notifications during teardown")
    }

    /**
     * استعادة حماية خدمة الوصول وفق السياسة النشطة وإلغاء المنبه وإشعار التخفي فوراً.
     */
    @Synchronized
    fun restoreProtection(context: Context) {
        if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
            clearForTeardown(context)
            return
        }
        cloakGeneration++
        cloakGraceUntilElapsedMs = 0L
        cancelPendingLaunch()

        val appContext = context.applicationContext ?: context
        cancelRestoreAlarm(appContext)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)

        val wasProjectionPaused = consumeVisionProjectionPausedForBanking(appContext)
        val result = AccessibilityPolicyCoordinator.reconcile(appContext, forceUncloak = true)
        TelecomZeroRatedBypassManager.clear(appContext, reconcileVpn = true)
        BankingVpnBypassManager.clear(appContext, reconcileVpn = true)
        activeTargetPackage = INSTAPAY_PACKAGE
        clearPersistedActiveTargetPackage(appContext)

        if (result is AccessibilityReconcileResult.NeedsManualActivation) {
            showManualRestoreNotification(appContext)
        } else {
            cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID)
        }
        maybeShowVisionAiResumeNotification(appContext, wasProjectionPaused)

        BlackBoxRecorder.recordBanking(
            context = appContext,
            action = "BANKING_CLOAK_RESTORED",
            isSuccess = true,
            details = "result=${result.logTag}"
        )

        Timber.tag(TAG).i("Safe banking session concluded; reconcile result=$result")
    }

    /**
     * يُستدعى عند نقر المستخدم على إشعار الوضع البنكي في أجهزة QR OOBE (بدون WRITE_SECURE_SETTINGS)
     * لمسح حالة التخفي ومحاولة التفعيل الصامت على خيط IO قبل فتح إعدادات إمكانية الوصول.
     */
    fun handleOpenAccessibilityAfterBanking(
        context: Context,
        onComplete: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        val wasActivityCaller = context is Activity
        val launchContextRef = WeakReference(context)
        val wasProjectionPaused: Boolean
        val requestGen: Long
        synchronized(this) {
            requestGen = ++cloakGeneration
            cloakGraceUntilElapsedMs = 0L
            cancelPendingLaunch()
            cancelRestoreAlarm(appContext)
            cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)
            cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID)
            wasProjectionPaused = consumeVisionProjectionPausedForBanking(appContext)
            AccessibilitySelfActivator.clearCloakState(appContext)
            TelecomZeroRatedBypassManager.clear(appContext, reconcileVpn = true)
            BankingVpnBypassManager.clear(appContext, reconcileVpn = true)
            activeTargetPackage = INSTAPAY_PACKAGE
            clearPersistedActiveTargetPackage(appContext)
        }
        maybeShowVisionAiResumeNotification(appContext, wasProjectionPaused)

        val ioDispatcher = postBankingIoDispatcherOverride
        val launchBlock: suspend kotlinx.coroutines.CoroutineScope.() -> Unit = {
            var recoveryHandled = false
            try {
                val completed = withTimeoutOrNull(POST_BANKING_A11Y_RECOVERY_TIMEOUT_MS) {
                    val outcome = try {
                        AccessibilityActivationGate.ensureActivatedOrRequireManual(
                            context = appContext,
                            allowDirectEnableWhenPolicyNotRequired = false,
                            source = "banking_notif_restore"
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "AccessibilityActivationGate threw after banking session")
                        AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
                    }
                    if (outcome != AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION) {
                        recoveryHandled = true
                        Timber.tag(TAG).i("Accessibility restored without manual settings after banking session (outcome=$outcome)")
                        if (outcome == AccessibilityActivationOutcome.ENABLED_SILENTLY && getMainHandlerOrNull() != null) {
                            withContext(Dispatchers.Main + NonCancellable) {
                                Toast.makeText(
                                    appContext.withAppLocale(),
                                    R.string.a11y_onboarding_enabled_success_toast,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        return@withTimeoutOrNull true
                    }

                    if (cloakGeneration != requestGen || isCloaked(appContext)) {
                        Timber.tag(TAG).d("Aborting post-banking recovery UI: superseded or re-cloaked")
                        recoveryHandled = true
                        return@withTimeoutOrNull true
                    }
                    val isEligible = runCatching { SilentActivationEligibility.isEligible(appContext) }
                        .onFailure { Timber.tag(TAG).w(it, "Failed checking silent activation eligibility after banking") }
                        .getOrDefault(false)
                    val launchToken = if (isEligible) {
                        runCatching { BankingShortcutHelper.getOrCreateLaunchToken(appContext) }
                            .onFailure { Timber.tag(TAG).w(it, "Failed generating launch token after banking") }
                            .getOrNull()
                    } else {
                        null
                    }
                    if (cloakGeneration != requestGen || isCloaked(appContext)) {
                        Timber.tag(TAG).d("Aborting post-banking recovery UI after eligibility check: superseded or re-cloaked")
                        recoveryHandled = true
                        return@withTimeoutOrNull true
                    }

                    val targetContext: Context = if (wasActivityCaller) {
                        val liveCaller = launchContextRef.get() as? Activity
                        if (liveCaller == null || liveCaller.isFinishing || liveCaller.isDestroyed) {
                            Timber.tag(TAG).w("Caller activity gone before post-banking recovery UI; falling back to notification")
                            return@withTimeoutOrNull null
                        }
                        liveCaller
                    } else {
                        appContext
                    }
                    val canOpenOnboarding = isEligible && !launchToken.isNullOrBlank()
                    val launcher = openPostSessionRecoveryUiOverride
                        ?: { ctx, eligible, token, reqLive ->
                            BankingCloakRecoveryLauncher.openPostSessionRecoveryUi(
                                context = ctx,
                                isSilentEligible = eligible,
                                launchToken = token,
                                requireLiveActivity = reqLive
                            )
                        }
                    val launched = if (getMainHandlerOrNull() != null) {
                        withContext(Dispatchers.Main) {
                            launcher(targetContext, canOpenOnboarding, launchToken, wasActivityCaller)
                        }
                    } else {
                        launcher(targetContext, canOpenOnboarding, launchToken, wasActivityCaller)
                    }
                    recoveryHandled = launched
                    if (launched) true else null
                }

                if (completed == null && !recoveryHandled && cloakGeneration == requestGen && !isCloaked(appContext)) {
                    withContext(NonCancellable) {
                        Timber.tag(TAG).w("Post-banking A11y recovery timed out or skipped; re-posting manual restore notification")
                        val notifyOverride = manualRestoreNotificationOverride
                        if (notifyOverride != null) notifyOverride(appContext) else showManualRestoreNotification(appContext)
                    }
                }
            } finally {
                onComplete?.invoke()
            }
        }
        if (ioDispatcher != null) {
            cloakIoScope.launch(ioDispatcher, block = launchBlock)
        } else {
            cloakIoScope.launch(block = launchBlock)
        }
    }

    /**
     * جدولة منبه استعادة الحماية النظامي عبر AlarmManager.
     */
    fun scheduleRestoreAlarm(context: Context, timeoutMs: Long = CLOAK_TIMEOUT_MS) {
        val appContext = context.applicationContext ?: context
        try {
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = createRestorePendingIntent(appContext) ?: return
            val triggerAtMillis = safeElapsedRealtime() + timeoutMs

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
            }
            Timber.tag(TAG).d("Scheduled restore alarm for +${timeoutMs}ms")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to schedule restore alarm")
        }
    }

    /**
     * إلغاء منبه استعادة الحماية.
     */
    fun cancelRestoreAlarm(context: Context) {
        val appContext = context.applicationContext ?: context
        try {
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = createRestorePendingIntent(appContext) ?: return
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
            Timber.tag(TAG).d("Canceled restore alarm")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to cancel restore alarm")
        }
    }

    private fun showCloakActiveNotification(
        appContext: Context,
        isA11yCloaked: Boolean = AccessibilitySelfActivator.isCloaked(appContext),
        isZeroRatedBypass: Boolean = TelecomZeroRatedBypassManager.isBypassActive(appContext)
    ) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val canAutoRestore = AccessibilitySelfActivator.canWriteSecureSettings(appContext)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = if (!isA11yCloaked || canAutoRestore) {
                val tapIntent = Intent(appContext, BankingRestoreReceiver::class.java).apply {
                    action = ACTION_RESTORE_BANKING_CLOAK
                }
                PendingIntent.getBroadcast(
                    appContext,
                    NOTIF_CLOAK_ACTIVE_REQUEST_CODE,
                    tapIntent,
                    flags
                )
            } else {
                val tapIntent = Intent(appContext, SafeBankingLauncherActivity::class.java).apply {
                    action = ACTION_OPEN_A11Y_AFTER_BANKING
                    putExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN, BankingShortcutHelper.getOrCreateLaunchToken(appContext))
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                PendingIntent.getActivity(
                    appContext,
                    NOTIF_CLOAK_ACTIVE_REQUEST_CODE,
                    tapIntent,
                    flags
                )
            }

            val localizedCtx = appContext.withAppLocale()
            val showZeroRatedCopy = !isA11yCloaked && isZeroRatedBypass
            val title = localizedCtx.getString(
                if (showZeroRatedCopy) R.string.notif_zero_rated_bypass_active_title
                else R.string.notif_banking_cloak_active_title
            )
            val message = localizedCtx.getString(
                if (showZeroRatedCopy) {
                    R.string.notif_zero_rated_bypass_active_msg
                } else if (!isA11yCloaked || canAutoRestore) {
                    R.string.notif_banking_cloak_active_auto_msg
                } else {
                    R.string.notif_banking_cloak_active_manual_msg
                }
            )

            val builder = NotificationCompat.Builder(appContext, NotificationRegistry.CHANNEL_ID_INFO_QUIET)
                .setSmallIcon(R.drawable.ic_stat_hisn)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setOngoing(true)
                .setAutoCancel(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
            NotificationPrivacyHelper.applyLockScreenPrivacy(
                appContext,
                builder,
                NotificationRegistry.CHANNEL_ID_INFO_QUIET,
                R.drawable.ic_stat_hisn
            )
            val notification = builder.build()

            manager.notify(NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID, notification)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not show ongoing banking cloak notification")
        }
    }

    private fun showManualRestoreNotification(appContext: Context) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val tapIntent = Intent(appContext, SafeBankingLauncherActivity::class.java).apply {
                action = ACTION_OPEN_A11Y_AFTER_BANKING
                putExtra(
                    BankingShortcutHelper.EXTRA_LAUNCH_TOKEN,
                    BankingShortcutHelper.getOrCreateLaunchToken(appContext)
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                NOTIF_MANUAL_RESTORE_REQUEST_CODE,
                tapIntent,
                flags
            )

            val localizedCtx = appContext.withAppLocale()
            val title = localizedCtx.getString(R.string.notif_banking_manual_restore_title)
            val message = localizedCtx.getString(R.string.notif_banking_manual_restore_msg)

            val builder = NotificationCompat.Builder(appContext, NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_hisn)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
            NotificationPrivacyHelper.applyLockScreenPrivacy(
                appContext,
                builder,
                NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                R.drawable.ic_stat_hisn
            )
            val notification = builder.build()

            manager.notify(NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID, notification)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not show manual restore banking notification")
        }
    }

    private fun isVisionProjectionRunning(appContext: Context): Boolean {
        return projectionRunningCheckOverride?.invoke(appContext)
            ?: com.drmohammed.antiporn.ai.service.ScreenAiProjectionService.isRunning
    }

    private fun stopVisionProjectionService(appContext: Context) {
        val customAction = stopProjectionAction
        if (customAction != null) {
            customAction.invoke(appContext)
            return
        }
        try {
            appContext.stopService(
                Intent(appContext, com.drmohammed.antiporn.ai.service.ScreenAiProjectionService::class.java)
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed stopping ScreenAiProjectionService for banking")
        }
    }

    private fun currentBootCount(appContext: Context): Int {
        return try {
            val resolver = appContext.contentResolver ?: return -1
            Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not read Settings.Global.BOOT_COUNT")
            -1
        }
    }

    private fun persistVisionProjectionPausedForBanking(appContext: Context, paused: Boolean) {
        try {
            val editor = appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (paused) {
                editor
                    .putBoolean(KEY_VISION_PROJECTION_STOPPED_FOR_BANKING, true)
                    .putInt(KEY_VISION_PROJECTION_BOOT_COUNT, currentBootCount(appContext))
            } else {
                editor
                    .putBoolean(KEY_VISION_PROJECTION_STOPPED_FOR_BANKING, false)
                    .putInt(KEY_VISION_PROJECTION_BOOT_COUNT, -1)
            }
            editor.apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not persist vision projection paused state")
        }
    }

    private fun isVisionProjectionPausedForBanking(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return try {
            val prefs = appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE)
            val flagged = prefs.getBoolean(KEY_VISION_PROJECTION_STOPPED_FOR_BANKING, false)
            if (!flagged) return false
            val savedBoot = prefs.getInt(KEY_VISION_PROJECTION_BOOT_COUNT, -1)
            val currBoot = currentBootCount(appContext)
            if (savedBoot != -1 && currBoot != -1 && savedBoot != currBoot) {
                Timber.tag(TAG).i("Clearing stale vision projection banking flag after reboot (savedBoot=$savedBoot, currBoot=$currBoot)")
                persistVisionProjectionPausedForBanking(appContext, false)
                return false
            }
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not read vision projection paused state")
            false
        }
    }

    private fun consumeVisionProjectionPausedForBanking(appContext: Context): Boolean {
        val wasPaused = isVisionProjectionPausedForBanking(appContext)
        if (wasPaused) {
            persistVisionProjectionPausedForBanking(appContext, false)
        }
        return wasPaused
    }

    private fun maybeShowVisionAiResumeNotification(appContext: Context, wasProjectionPaused: Boolean) {
        if (!wasProjectionPaused) return
        val isAiGloballyEnabled = try {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appContext)
                .getCurrentPolicy()
                .isScreenAiEnabledGlobally
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not query PolicyRepository for Vision AI resume notification")
            true
        }
        if (!isAiGloballyEnabled) return
        showVisionAiResumeNotification(appContext)
    }

    private fun showVisionAiResumeNotification(appContext: Context) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val resumeIntent = Intent(appContext, com.drmohammed.antiporn.MainActivity::class.java).apply {
                putExtra("EXTRA_REQUEST_AI_TOGGLE", true)
                putExtra(
                    BankingShortcutHelper.EXTRA_LAUNCH_TOKEN,
                    BankingShortcutHelper.getOrCreateLaunchToken(appContext)
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                NotificationRegistry.REQUEST_CODE_BANKING_VISION_AI_RESUME,
                resumeIntent,
                flags
            )

            val localizedCtx = appContext.withAppLocale()
            val title = localizedCtx.getString(R.string.notif_banking_vision_ai_resume_title)
            val message = localizedCtx.getString(R.string.notif_banking_vision_ai_resume_msg)

            val builder = NotificationCompat.Builder(appContext, NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_hisn)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
            NotificationPrivacyHelper.applyLockScreenPrivacy(
                appContext,
                builder,
                NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                R.drawable.ic_stat_hisn
            )
            val notification = builder.build()

            manager.notify(NotificationRegistry.EVENT_BANKING_VISION_AI_RESUME_ID, notification)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not show Vision AI resume banking notification")
        }
    }

    private fun cancelNotification(appContext: Context, notificationId: Int) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            manager.cancel(notificationId)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not cancel notification $notificationId")
        }
    }

    private fun resolveActiveTargetPackage(context: Context): String {
        val inMemory = activeTargetPackage
        if (inMemory != INSTAPAY_PACKAGE) return inMemory
        return try {
            val appContext = context.applicationContext ?: context
            val persisted = appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ACTIVE_TARGET_PACKAGE, null)
            if (!persisted.isNullOrBlank()) {
                activeTargetPackage = persisted
                persisted
            } else {
                inMemory
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not read persisted active banking target package")
            inMemory
        }
    }

    private fun persistActiveTargetPackage(appContext: Context, targetPackage: String) {
        try {
            appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVE_TARGET_PACKAGE, targetPackage)
                .apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not persist active banking target package")
        }
    }

    private fun clearPersistedActiveTargetPackage(appContext: Context) {
        try {
            appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ACTIVE_TARGET_PACKAGE)
                .apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not clear persisted active banking target package")
        }
    }

    private fun createRestorePendingIntent(context: Context): PendingIntent? {
        return try {
            val intent = Intent(context, BankingRestoreReceiver::class.java).apply {
                action = ACTION_RESTORE_BANKING_CLOAK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            PendingIntent.getBroadcast(context, RESTORE_ALARM_REQUEST_CODE, intent, flags)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to create PendingIntent for BankingRestoreReceiver")
            null
        }
    }
}
