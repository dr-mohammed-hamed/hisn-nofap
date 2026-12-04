package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
    const val ACTION_RESTORE_BANKING_CLOAK = "com.drmohammed.antiporn.action.RESTORE_BANKING_CLOAK"
    const val ACTION_OPEN_A11Y_AFTER_BANKING = "com.drmohammed.antiporn.action.OPEN_A11Y_AFTER_BANKING"
    private const val CLOAK_LAUNCH_GRACE_MS = 2_500L
    private const val TELECOM_RESTORE_RETRY_DELAY_MS = 15_000L
    private val fallbackMonoOriginNanos: Long = System.nanoTime()
    private val pendingTelecomBeginCount = AtomicInteger(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val telecomIoScope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.IO.limitedParallelism(1) +
            CoroutineExceptionHandler { _, t ->
                Timber.tag(TAG).e(t, "Uncaught exception in telecomIoScope")
            }
    )

    @Volatile
    private var cachedMainHandler: Handler? = null

    @Volatile
    private var cloakGeneration: Long = 0L

    @Volatile
    private var latestTelecomLaunchGeneration: Long = 0L

    @Volatile
    private var cancelledGeneration: Long = 0L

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
    internal var viewUriIntentFactory: (Uri) -> Intent = { uri ->
        Intent(Intent.ACTION_VIEW, uri)
    }

    @VisibleForTesting
    @Volatile
    internal var isMainThreadOverride: (() -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var beginTelecomSessionAction: (Context, String, Long) -> Boolean = { ctx, pkg, timeoutMs ->
        TelecomZeroRatingSessionManager.beginSessionBlocking(ctx, pkg, timeoutMs)
    }

    @VisibleForTesting
    @Volatile
    internal var restoreTelecomSessionAction: (Context) -> Boolean = { ctx ->
        TelecomZeroRatingSessionManager.restoreSessionBlocking(ctx)
    }

    private fun isRunningOnMainThread(): Boolean {
        return isMainThreadOverride?.invoke()
            ?: runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
    }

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
        latestTelecomLaunchGeneration = 0L
        cancelledGeneration = cloakGeneration
        cloakGraceUntilElapsedMs = 0L
        pendingTelecomBeginCount.set(0)
        cancelPendingLaunch()
        activeTargetPackage = INSTAPAY_PACKAGE
        disableCleanlyAction = { ctx, durationMs ->
            AccessibilitySelfActivator.disableCleanly(ctx, isTemporaryCloak = true, cloakDurationMs = durationMs)
        }
        accessibilityActiveCheckOverride = null
        viewUriIntentFactory = { uri -> Intent(Intent.ACTION_VIEW, uri) }
        isMainThreadOverride = null
        beginTelecomSessionAction = { ctx, pkg, timeoutMs ->
            TelecomZeroRatingSessionManager.beginSessionBlocking(ctx, pkg, timeoutMs)
        }
        restoreTelecomSessionAction = { ctx ->
            TelecomZeroRatingSessionManager.restoreSessionBlocking(ctx)
        }
    }

    /**
     * الحزم النظامية المستثناة من إيقاف وضع التخفي عند ظهورها كواجهات عابرة أو لوحة مفاتيح.
     * تشمل واجهات النظام، وأذونات أندرويد، وكافة لوحات المفاتيح الآمنة لمصنعي الأجهزة الأصلية (OEMs):
     * ريلمي/أوبو (ColorOS)، شاومي (MIUI/HyperOS)، سامسونج (One UI)، وهواوي.
     */
    val DEFAULT_IGNORED_PACKAGES: Set<String>
        get() = BankingLaunchHelper.DEFAULT_IGNORED_PACKAGES

    @Volatile
    var activeTargetPackage: String = INSTAPAY_PACKAGE
        private set

    val isCloaked: Boolean
        get() = AccessibilitySelfActivator.isTemporarilyCloaked

    fun isCloaked(context: Context): Boolean = AccessibilitySelfActivator.isCloaked(context)

    /**
     * يتحقق مما إذا كانت الحزمة تنتمي لقائمة الحزم المستثناة العابرة.
     */
    fun isIgnoredPackage(packageName: String): Boolean {
        return packageName in DEFAULT_IGNORED_PACKAGES
    }

    /**
     * يتحقق مما إذا كانت خيارات المطورين (Developer Options) أو تصحيح أخطاء USB مفعلة على الهاتف.
     */
    fun isDeveloperOptionsEnabled(context: Context): Boolean =
        BankingLaunchHelper.isDeveloperOptionsEnabled(context)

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
            try {
                Toast.makeText(appContext, R.string.banking_app_not_installed, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Could not display Toast (headless/test environment)")
            }
            Timber.tag(TAG).w("Target banking package not installed or unlaunchable: $targetPackage")
            return false
        }

        dismissOverlaysSafely()
        if (isDeveloperOptionsEnabled(appContext)) {
            Timber.tag(TAG).d("Developer options or ADB enabled on device")
        }

        try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not add flags to launchIntent")
        }

        val canonicalTelecomPackage = BankingAppRegistry.resolveCanonicalTelecomPackage(targetPackage)
        if (canonicalTelecomPackage == null) {
            if (hasInFlightOrPersistedTelecomSession(appContext)) {
                return restoreTelecomBeforeStandardLaunch(appContext, "banking launch") {
                    launchStandardBankingPath(
                        context = contextRefOrApp(context, appContext),
                        appContext = appContext,
                        launchIntent = launchIntent,
                        targetPackage = targetPackage,
                        settlingDelayMs = settlingDelayMs
                    )
                }
            }
            return launchStandardBankingPath(
                context = context,
                appContext = appContext,
                launchIntent = launchIntent,
                targetPackage = targetPackage,
                settlingDelayMs = settlingDelayMs
            )
        }

        // مسار تطبيقات شركات الاتصالات (Zero-Rating): فحص الشروط المسبقة قبل إخفاء خدمة الوصول أو حجز الإشعار
        when (TelecomZeroRatingSessionManager.evaluatePreFlight(appContext)) {
            TelecomZeroRatingSessionManager.PreFlightDecision.REJECT_BLACKHOLE -> {
                Timber.tag(TAG).w("Telecom zero-rating pre-flight rejected due to active Curfew Blackhole for $canonicalTelecomPackage")
                return false
            }
            TelecomZeroRatingSessionManager.PreFlightDecision.FALLBACK_STANDARD_BANKING,
            TelecomZeroRatingSessionManager.PreFlightDecision.REJECT_TEARDOWN -> {
                Timber.tag(TAG).i("Telecom zero-rating unavailable; falling back to standard banking path for $canonicalTelecomPackage")
                return launchStandardBankingPath(
                    context = context,
                    appContext = appContext,
                    launchIntent = launchIntent,
                    targetPackage = canonicalTelecomPackage,
                    settlingDelayMs = settlingDelayMs
                )
            }
            TelecomZeroRatingSessionManager.PreFlightDecision.ALLOW_ZERO_RATING -> Unit
        }

        val needsA11yCloak = !OnDemandA11yController.isStandbyHealthy(appContext) &&
            (isAccessibilityActive(appContext) || isCloaked(appContext))
        if (needsA11yCloak) {
            if (!engageCloakSession(appContext, canonicalTelecomPackage)) {
                return false
            }
        } else {
            OnDemandA11yController.cancelPendingStandby()
            activeTargetPackage = canonicalTelecomPackage
            persistActiveTargetPackage(appContext, canonicalTelecomPackage)
            showCloakActiveNotification(appContext)
            scheduleRestoreAlarm(appContext)
        }

        val effectiveTelecomDelayMs = if (needsA11yCloak) settlingDelayMs else 0L
        val isMainThread = isRunningOnMainThread()
        val contextRef = WeakReference(context)
        if (!isMainThread) {
            cloakGraceUntilElapsedMs = safeElapsedRealtime() + CLOAK_LAUNCH_GRACE_MS + 2_500L
            val sessionOk = beginTelecomSessionAction(
                appContext,
                canonicalTelecomPackage,
                CLOAK_TIMEOUT_MS
            )
            if (!sessionOk) {
                return handleTelecomBeginFailure(
                    context = context,
                    appContext = appContext,
                    launchIntent = launchIntent,
                    canonicalTelecomPackage = canonicalTelecomPackage,
                    needsA11yCloak = needsA11yCloak,
                    settlingDelayMs = settlingDelayMs
                )
            }
            notifyWaqfaWatcherSafely(appContext)
            return dispatchActivityLaunch(
                context = context,
                appContext = appContext,
                intent = launchIntent,
                targetPackage = canonicalTelecomPackage,
                settlingDelayMs = effectiveTelecomDelayMs
            )
        }

        cancelPendingLaunch()
        val generation = ++cloakGeneration
        latestTelecomLaunchGeneration = generation
        cloakGraceUntilElapsedMs = safeElapsedRealtime() + CLOAK_LAUNCH_GRACE_MS + 2_500L
        pendingTelecomBeginCount.incrementAndGet()
        telecomIoScope.launch {
            val sessionOk = try {
                beginTelecomSessionAction(
                    appContext,
                    canonicalTelecomPackage,
                    CLOAK_TIMEOUT_MS
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed activating telecom zero-rating session for $canonicalTelecomPackage")
                false
            } finally {
                pendingTelecomBeginCount.decrementAndGet()
            }
            val mainHandler = getMainHandlerOrNull()
            val onResult = Runnable {
                synchronized(this@BankingCloakManager) {
                    if (cloakGeneration != generation) {
                        val supersededByNewerTelecom = latestTelecomLaunchGeneration > generation &&
                            latestTelecomLaunchGeneration > cancelledGeneration
                        Timber.tag(TAG).d(
                            "Skipping stale telecom launch after beginSessionBlocking (superseded=$supersededByNewerTelecom)"
                        )
                        if (sessionOk && !supersededByNewerTelecom) {
                            telecomIoScope.launch {
                                try {
                                    restoreTelecomSessionAction(appContext)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Timber.tag(TAG).w(e, "Failed restoring stale telecom session")
                                }
                            }
                        }
                        return@synchronized
                    }
                    if (!sessionOk) {
                        handleTelecomBeginFailure(
                            context = contextRef.get() ?: appContext,
                            appContext = appContext,
                            launchIntent = launchIntent,
                            canonicalTelecomPackage = canonicalTelecomPackage,
                            needsA11yCloak = needsA11yCloak,
                            settlingDelayMs = settlingDelayMs
                        )
                        return@synchronized
                    }
                    notifyWaqfaWatcherSafely(appContext)
                    dispatchActivityLaunch(
                        context = contextRef.get() ?: appContext,
                        appContext = appContext,
                        intent = launchIntent,
                        targetPackage = canonicalTelecomPackage,
                        settlingDelayMs = effectiveTelecomDelayMs
                    )
                }
            }
            if (mainHandler != null) {
                mainHandler.post(onResult)
            } else {
                onResult.run()
            }
        }
        return true
    }

    private fun launchStandardBankingPath(
        context: Context,
        appContext: Context,
        launchIntent: Intent,
        targetPackage: String,
        settlingDelayMs: Long
    ): Boolean {
        if (OnDemandA11yController.isStandbyHealthy(appContext) ||
            (!isAccessibilityActive(appContext) && !isCloaked(appContext))
        ) {
            cloakGeneration++
            cancelledGeneration = cloakGeneration
            cancelPendingLaunch()
            OnDemandA11yController.cancelPendingStandby()
            Timber.tag(TAG).i("Accessibility is inactive or in OnDemand standby; launching banking app $targetPackage directly without cloaking")
            return startActivityDirect(context, launchIntent, appContext, targetPackage)
        }

        if (!engageCloakSession(appContext, targetPackage)) {
            return false
        }

        return dispatchActivityLaunch(
            context = context,
            appContext = appContext,
            intent = launchIntent,
            targetPackage = targetPackage,
            settlingDelayMs = settlingDelayMs
        )
    }

    private fun handleTelecomBeginFailure(
        context: Context,
        appContext: Context,
        launchIntent: Intent,
        canonicalTelecomPackage: String,
        needsA11yCloak: Boolean,
        settlingDelayMs: Long
    ): Boolean {
        if (TelecomZeroRatingSessionManager.evaluatePreFlight(appContext) ==
            TelecomZeroRatingSessionManager.PreFlightDecision.REJECT_BLACKHOLE
        ) {
            rollbackTelecomLaunchFailure(appContext, needsA11yCloak)
            return false
        }
        Timber.tag(TAG).w("beginSessionBlocking failed for $canonicalTelecomPackage; falling back to standard banking path")
        return if (needsA11yCloak) {
            dispatchActivityLaunch(
                context = context,
                appContext = appContext,
                intent = launchIntent,
                targetPackage = canonicalTelecomPackage,
                settlingDelayMs = settlingDelayMs
            )
        } else {
            rollbackTelecomLaunchFailure(appContext, didEngageA11yCloak = false)
            startActivityDirect(context, launchIntent, appContext, canonicalTelecomPackage)
        }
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

        if (hasInFlightOrPersistedTelecomSession(appContext)) {
            return restoreTelecomBeforeStandardLaunch(appContext, "banking URI launch") {
                launchUriStandardPath(
                    context = contextRefOrApp(context, appContext),
                    appContext = appContext,
                    viewIntent = viewIntent,
                    targetPackage = targetPackage,
                    settlingDelayMs = settlingDelayMs
                )
            }
        }

        return launchUriStandardPath(
            context = context,
            appContext = appContext,
            viewIntent = viewIntent,
            targetPackage = targetPackage,
            settlingDelayMs = settlingDelayMs
        )
    }

    private fun launchUriStandardPath(
        context: Context,
        appContext: Context,
        viewIntent: Intent,
        targetPackage: String,
        settlingDelayMs: Long
    ): Boolean {

        val isAllowedTarget = BankingAppRegistry.isAllowed(targetPackage)
        val isInstalled = isAllowedTarget && resolveLaunchIntent(appContext, targetPackage) != null
        val a11yActive = isAccessibilityActive(appContext)

        if (!isInstalled || !a11yActive) {
            Timber.tag(TAG).i(
                "Launching URI directly without cloak (allowed=$isAllowedTarget, installed=$isInstalled, a11yActive=$a11yActive)"
            )
            return startActivityDirect(context, viewIntent, appContext, targetPackage)
        }

        dismissOverlaysSafely()
        if (isDeveloperOptionsEnabled(appContext)) {
            Timber.tag(TAG).d("Developer options or ADB enabled on device")
        }

        if (!isCloaked(appContext)) {
            if (!engageCloakSession(appContext, targetPackage)) {
                return false
            }
        } else {
            activeTargetPackage = targetPackage
            persistActiveTargetPackage(appContext, targetPackage)
            showCloakActiveNotification(appContext)
            scheduleRestoreAlarm(appContext)
        }

        return dispatchActivityLaunch(
            context = context,
            appContext = appContext,
            intent = viewIntent,
            targetPackage = targetPackage,
            settlingDelayMs = settlingDelayMs
        )
    }

    private fun hasInFlightOrPersistedTelecomSession(appContext: Context): Boolean {
        return pendingTelecomBeginCount.get() > 0 ||
            TelecomZeroRatingSessionManager.hasPendingOrActiveSession(appContext)
    }

    private fun contextRefOrApp(context: Context, appContext: Context): Context {
        return if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) appContext else context
    }

    private fun restoreTelecomBeforeStandardLaunch(
        appContext: Context,
        launchLabel: String,
        onRestoredLaunch: () -> Boolean
    ): Boolean {
        val generation = ++cloakGeneration
        cancelledGeneration = generation
        cloakGraceUntilElapsedMs = safeElapsedRealtime() + CLOAK_LAUNCH_GRACE_MS + 2_500L
        cancelPendingLaunch()
        if (isRunningOnMainThread()) {
            telecomIoScope.launch {
                val restored = try {
                    restoreTelecomSessionAction(appContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed restoring telecom session before $launchLabel")
                    false
                }
                val mainHandler = getMainHandlerOrNull()
                val onRestored = Runnable {
                    synchronized(this@BankingCloakManager) {
                        if (cloakGeneration != generation) {
                            Timber.tag(TAG).d("Skipping stale $launchLabel after telecom restore")
                            return@synchronized
                        }
                        if (!restored) {
                            Timber.tag(TAG).e("Aborting $launchLabel because telecom session restore failed")
                            scheduleRestoreAlarm(appContext, TELECOM_RESTORE_RETRY_DELAY_MS)
                            return@synchronized
                        }
                        onRestoredLaunch()
                    }
                }
                if (mainHandler != null) {
                    mainHandler.post(onRestored)
                } else {
                    onRestored.run()
                }
            }
            return true
        }
        val restored = try {
            restoreTelecomSessionAction(appContext)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed blocking telecom session restore before $launchLabel")
            false
        }
        if (!restored) {
            Timber.tag(TAG).e("Aborting $launchLabel because blocking telecom session restore failed")
            scheduleRestoreAlarm(appContext, TELECOM_RESTORE_RETRY_DELAY_MS)
            return false
        }
        return onRestoredLaunch()
    }

    private fun isValidHttpsUri(uri: Uri): Boolean = BankingLaunchHelper.isValidHttpsUri(uri)

    private fun resolveLaunchIntent(appContext: Context, targetPackage: String): Intent? =
        BankingLaunchHelper.resolveLaunchIntent(appContext, targetPackage)

    private fun dismissOverlaysSafely() = BankingLaunchHelper.dismissOverlaysSafely()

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
        OnDemandA11yController.cancelPendingStandby()
        activeTargetPackage = targetPackage
        persistActiveTargetPackage(appContext, targetPackage)

        val cloaked = disableCleanlyAction(appContext, CLOAK_TIMEOUT_MS)
        if (!cloaked) {
            Timber.tag(TAG).e("Banking cloak activation failed for target: $targetPackage; aborting launch")
            resetCloakTrackingState(appContext)
            cancelRestoreAlarm(appContext)
            cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)
            return false
        }
        Timber.tag(TAG).i("Banking cloak activated (result=$cloaked) for target: $targetPackage")

        showCloakActiveNotification(appContext)
        scheduleRestoreAlarm(appContext)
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
                        val stillValid = isCloaked(appContext) ||
                            (BankingAppRegistry.isTelecomZeroRatingApp(targetPackage) &&
                                TelecomZeroRatingSessionManager.isSessionActive(appContext))
                        if (cloakGeneration != generation || !stillValid) {
                            Timber.tag(TAG).d(
                                "Skipping stale delayed banking launch (gen=$generation, currentGen=$cloakGeneration)"
                            )
                            pendingLaunchRunnable = null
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
    ): Boolean = BankingLaunchHelper.startActivityDirect(context, launchIntent, appContext, targetPackage)

    private fun startActivityInternal(
        context: Context,
        launchIntent: Intent,
        appContext: Context,
        targetPackage: String
    ): Boolean = BankingLaunchHelper.startActivityInternal(context, launchIntent, appContext, targetPackage) {
        restoreProtection(appContext)
    }

    private fun resetCloakTrackingState(appContext: Context) {
        cloakGeneration++
        cancelledGeneration = cloakGeneration
        cloakGraceUntilElapsedMs = 0L
        cancelPendingLaunch()
        activeTargetPackage = INSTAPAY_PACKAGE
        clearPersistedActiveTargetPackage(appContext)
    }

    private fun notifyWaqfaWatcherSafely(appContext: Context) {
        try {
            WaqfaForegroundWatcher.getInstance(appContext).notifyConfigChanged()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "WaqfaForegroundWatcher unavailable while notifying config change")
        }
    }

    private fun rollbackTelecomLaunchFailure(appContext: Context, didEngageA11yCloak: Boolean) {
        resetCloakTrackingState(appContext)
        if (TelecomZeroRatingSessionManager.hasPendingOrActiveSession(appContext)) {
            scheduleRestoreAlarm(appContext, TELECOM_RESTORE_RETRY_DELAY_MS)
        } else {
            cancelRestoreAlarm(appContext)
        }
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)
        if (didEngageA11yCloak) {
            val result = AccessibilityPolicyCoordinator.reconcile(appContext, forceUncloak = true)
            if (result is AccessibilityReconcileResult.NeedsManualActivation) {
                showManualRestoreNotification(appContext)
            }
        }
        Timber.tag(TAG).w("Telecom zero-rating session failed to activate; rolled back state")
    }

    /**
     * يتم استدعاؤها عند تغير التطبيق المتواجد في الواجهة (من خلال ForegroundAppEventBus أو Fallback Watcher).
     */
    fun onForegroundPackageChanged(
        context: Context,
        newForegroundPackage: String,
        targetPackage: String = resolveActiveTargetPackage(context)
    ) {
        val telecomActive = TelecomZeroRatingSessionManager.isSessionActive(context)
        if (!isCloaked(context) && !telecomActive) return

        // عند بقاء المستخدم متفاعلاً داخل تطبيق البنك، نخرج من مهلة الإقلاع ونجدد مؤقت الأمان الزمني لمنع المقاطعة
        if (newForegroundPackage == targetPackage) {
            cloakGraceUntilElapsedMs = 0L
            if (isCloaked(context)) {
                AccessibilitySelfActivator.refreshCloakExpiry(context, CLOAK_TIMEOUT_MS)
            }
            if (telecomActive) {
                TelecomZeroRatingSessionManager.refreshExpiry(context, CLOAK_TIMEOUT_MS)
            }
            scheduleRestoreAlarm(context, CLOAK_TIMEOUT_MS)
            return
        }

        if (safeElapsedRealtime() < cloakGraceUntilElapsedMs) {
            Timber.tag(TAG).d(
                "Within banking launch grace window; ignoring transient foreground package=$newForegroundPackage while waiting for $targetPackage"
            )
            return
        }

        if (newForegroundPackage.isNotBlank() &&
            newForegroundPackage != targetPackage &&
            newForegroundPackage != context.packageName &&
            !isIgnoredPackage(newForegroundPackage)
        ) {
            Timber.tag(TAG).i("Foreground switched to $newForegroundPackage while cloaked for $targetPackage; restoring protection")
            restoreProtection(context)
        }
    }

    /**
     * إلغاء جميع منبهات وإشعارات وحالة التخفي البنكي أثناء تفكيك صلاحيات مالك الجهاز
     * دون إعادة تفعيل خدمة إمكانية الوصول.
     */
    @Synchronized
    fun clearForTeardown(context: Context) {
        val appContext = context.applicationContext ?: context
        resetCloakTrackingState(appContext)
        cancelRestoreAlarm(appContext)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID)
        AccessibilitySelfActivator.clearCloakState(appContext)
        TelecomZeroRatingSessionManager.clearForTeardown(appContext)
        Timber.tag(TAG).i("Cleared BankingCloak state, alarms, and notifications during teardown")
    }

    /**
     * استعادة حماية خدمة الوصول وجلسة الاتصالات المؤقتة وفق السياسة النشطة بشكل متزامن (Blocking على خيط IO).
     * يُستدعى داخل goAsync() في المستقبلات لضمان اكتمال استعادة Private DNS وإيقاف الـ VPN قبل انتهاء الـ Broadcast.
     */
    fun restoreProtectionBlocking(context: Context) {
        val appContext = context.applicationContext ?: context
        if (ProtectionTransitionGuard.isTeardownInProgress) {
            clearForTeardown(appContext)
            return
        }
        val telecomRestored = if (TelecomZeroRatingSessionManager.hasPendingOrActiveSession(appContext)) {
            try {
                restoreTelecomSessionAction(appContext)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed restoreSessionBlocking in restoreProtectionBlocking")
                false
            }
        } else {
            true
        }
        if (telecomRestored) {
            restoreAccessibilityAndCleanup(appContext)
        } else if (!ProtectionTransitionGuard.isTeardownInProgress) {
            scheduleRestoreAlarm(appContext, TELECOM_RESTORE_RETRY_DELAY_MS)
        }
    }

    /**
     * استعادة حماية خدمة الوصول وفق السياسة النشطة وإلغاء المنبه وإشعار التخفي فوراً.
     */
    fun restoreProtection(context: Context) {
        val appContext = context.applicationContext ?: context
        if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
            clearForTeardown(appContext)
            return
        }
        if (TelecomZeroRatingSessionManager.hasPendingOrActiveSession(appContext)) {
            if (isRunningOnMainThread()) {
                telecomIoScope.launch {
                    val telecomRestored = try {
                        restoreTelecomSessionAction(appContext)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed async restoreSessionBlocking in restoreProtection")
                        false
                    }
                    if (telecomRestored) {
                        restoreAccessibilityAndCleanup(appContext)
                    } else if (!com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                        scheduleRestoreAlarm(appContext, 15_000L)
                    }
                }
                return
            }
            val telecomRestored = try {
                restoreTelecomSessionAction(appContext)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed restoreSessionBlocking in restoreProtection")
                false
            }
            if (!telecomRestored) {
                scheduleRestoreAlarm(appContext, 15_000L)
                return
            }
        }
        restoreAccessibilityAndCleanup(appContext)
    }

    @Synchronized
    private fun restoreAccessibilityAndCleanup(appContext: Context) {
        resetCloakTrackingState(appContext)

        cancelRestoreAlarm(appContext)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)

        val result = AccessibilityPolicyCoordinator.reconcile(appContext, forceUncloak = true)

        if (result is AccessibilityReconcileResult.NeedsManualActivation) {
            showManualRestoreNotification(appContext)
        } else {
            cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID)
        }

        Timber.tag(TAG).i("Safe banking session concluded; reconcile result=$result")
    }

    /**
     * يُستدعى عند نقر المستخدم على إشعار الوضع البنكي في أجهزة QR OOBE (بدون WRITE_SECURE_SETTINGS)
     * لمسح حالة التخفي وفتح إعدادات إمكانية الوصول مباشرة.
     */
    @Synchronized
    fun handleOpenAccessibilityAfterBanking(context: Context) {
        val appContext = context.applicationContext ?: context
        resetCloakTrackingState(appContext)
        cancelRestoreAlarm(appContext)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID)
        cancelNotification(appContext, NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID)
        AccessibilitySelfActivator.clearCloakState(appContext)
        if (TelecomZeroRatingSessionManager.hasPendingOrActiveSession(appContext)) {
            if (isRunningOnMainThread()) {
                telecomIoScope.launch {
                    val restored = try {
                        restoreTelecomSessionAction(appContext)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed async restoreSessionBlocking in handleOpenAccessibilityAfterBanking")
                        false
                    }
                    if (!restored && !ProtectionTransitionGuard.isTeardownInProgress) {
                        scheduleRestoreAlarm(appContext, TELECOM_RESTORE_RETRY_DELAY_MS)
                    }
                }
            } else {
                val restored = try {
                    restoreTelecomSessionAction(appContext)
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed restoreSessionBlocking in handleOpenAccessibilityAfterBanking")
                    false
                }
                if (!restored && !ProtectionTransitionGuard.isTeardownInProgress) {
                    scheduleRestoreAlarm(appContext, TELECOM_RESTORE_RETRY_DELAY_MS)
                }
            }
        }

        try {
            val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            val launchContext = if (context is android.app.Activity && !context.isFinishing && !context.isDestroyed) {
                context
            } else {
                settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext
            }
            launchContext.startActivity(settingsIntent)
            Timber.tag(TAG).i("Opened Android Accessibility Settings after banking session")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening Android Accessibility Settings after banking session")
        }
    }

    /**
     * جدولة منبه استعادة الحماية النظامي عبر AlarmManager.
     */
    fun scheduleRestoreAlarm(context: Context, timeoutMs: Long = CLOAK_TIMEOUT_MS) {
        val appContext = context.applicationContext ?: context
        BankingCloakSupport.scheduleRestoreAlarm(appContext, safeElapsedRealtime() + timeoutMs, timeoutMs)
    }

    /**
     * إلغاء منبه استعادة الحماية.
     */
    fun cancelRestoreAlarm(context: Context) {
        val appContext = context.applicationContext ?: context
        BankingCloakSupport.cancelRestoreAlarm(appContext)
    }

    private fun showCloakActiveNotification(appContext: Context) =
        BankingCloakSupport.showCloakActiveNotification(appContext)

    private fun showManualRestoreNotification(appContext: Context) =
        BankingCloakSupport.showManualRestoreNotification(appContext)

    private fun cancelNotification(appContext: Context, notificationId: Int) =
        BankingCloakSupport.cancelNotification(appContext, notificationId)

    private fun resolveActiveTargetPackage(context: Context): String {
        val inMemory = activeTargetPackage
        if (inMemory != INSTAPAY_PACKAGE) return inMemory
        val telecomActivePkg = TelecomZeroRatingSessionManager.getActiveBypassedPackage(context)
        if (!telecomActivePkg.isNullOrBlank()) {
            activeTargetPackage = telecomActivePkg
            return telecomActivePkg
        }
        val appContext = context.applicationContext ?: context
        val persisted = BankingCloakSupport.readPersistedActiveTargetPackage(appContext)
        if (persisted != null) {
            activeTargetPackage = persisted
            return persisted
        }
        return inMemory
    }

    private fun persistActiveTargetPackage(appContext: Context, targetPackage: String) =
        BankingCloakSupport.persistActiveTargetPackage(appContext, targetPackage)

    private fun clearPersistedActiveTargetPackage(appContext: Context) =
        BankingCloakSupport.clearPersistedActiveTargetPackage(appContext)
}
