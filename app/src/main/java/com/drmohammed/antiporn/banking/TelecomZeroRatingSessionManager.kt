package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.AlwaysOnVpnConsentHelper
import com.drmohammed.antiporn.curfew.AlwaysOnVpnPolicyBridge
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
import com.drmohammed.antiporn.curfew.DnsFastHealEngine
import com.drmohammed.antiporn.curfew.PrivateDnsSettingsBridge
import com.drmohammed.antiporn.curfew.StandaloneDotEnforcer
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import timber.log.Timber

/**
 * يدير جلسة الـ Zero-Rating المؤقتة لتطبيقات شركات الاتصالات المصرية بشكل معزول ومستمر (Persistent).
 *
 * الضمانات الأمنية (Fail-Closed Invariants):
 * 1. عند البدء: لا يُحوَّل Private DNS إلى "off" إلا بعد التحقق الفعلي من جاهزية نفق DNS_FILTERING_ONLY.
 * 2. عند الانتهاء: في وضع STANDALONE_DOT لا يُوقف الـ VPN المؤقت إلا بعد إعادة Private DNS إلى hostname
 *    (أو تأمينه via preArmStandaloneDotFailClosed عند انقطاع الإنترنت)، ما لم يُفعل حظر التجوال أو LOCAL_VPN.
 * 3. فصل isSessionActive عن انتهاء المهلة: يُستخدم expiresAtWallMs في isSessionExpired و needsAuditRecovery
 *    لإطلاق restoreSessionBlocking بالترتيب الآمن، ولا يُسمح بإغلاق الـ VPN قبل إتمام الاستعادة.
 */
object TelecomZeroRatingSessionManager {

    private const val TAG = "AntiPorn_TelecomSession"
    private const val PREFS_NAME = "hisn_telecom_zero_rating_prefs"

    private const val KEY_SESSION_STATE = "session_state"
    private const val KEY_TARGET_PACKAGE = "target_package"
    private const val KEY_ORIGIN_MODE = "origin_mode"
    private const val KEY_PREV_ALWAYS_ON_PKG = "prev_always_on_pkg"
    private const val KEY_PREV_ALWAYS_ON_LOCKDOWN = "prev_always_on_lockdown"
    private const val KEY_PREV_DNS_HOST = "prev_dns_host"
    private const val KEY_EXPIRES_AT_WALL_MS = "expires_at_wall_ms"
    private const val KEY_BOOT_COUNT = "boot_count"
    private const val EXPIRY_REFRESH_THROTTLE_MS = 5_000L
    private const val MAX_SESSION_TIMEOUT_MS = 3_600_000L

    private val sessionLock = ReentrantLock()
    private val prefsLock = Any()
    private val activeInProcessOps = AtomicInteger(0)

    enum class SessionState {
        IDLE,
        ACTIVATING,
        ACTIVE,
        RESTORING_DNS,
        RESTORING_VPN,
        RESTORING
    }

    enum class OriginMode {
        STANDALONE_DOT,
        LOCAL_VPN
    }

    private data class Snapshot(
        val state: SessionState,
        val targetPackage: String,
        val originMode: OriginMode,
        val prevAlwaysOnPkg: String?,
        val prevAlwaysOnLockdown: Boolean,
        val prevDnsHost: String,
        val expiresAtWallMs: Long,
        val bootCount: Int
    )

    @VisibleForTesting
    internal data class PlatformDeps(
        val sdkInt: () -> Int = { Build.VERSION.SDK_INT },
        val isMainThread: () -> Boolean = {
            runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
        },
        val wallTimeMs: () -> Long = {
            runCatching { TrustedTimeProvider.wallTimeProvider() }
                .getOrElse {
                    Timber.tag(TAG).w(it, "TrustedTimeProvider failed; falling back to System.currentTimeMillis")
                    System.currentTimeMillis()
                }
        },
        val bootCount: (Context) -> Int = { ctx ->
            runCatching {
                Settings.Global.getInt(
                    (ctx.applicationContext ?: ctx).contentResolver,
                    Settings.Global.BOOT_COUNT,
                    -1
                )
            }.getOrElse {
                Timber.tag(TAG).w(it, "Failed reading Settings.Global.BOOT_COUNT; reboot detection degraded")
                -1
            }
        },
        val isTeardownInProgress: () -> Boolean = { ProtectionTransitionGuard.isTeardownInProgress },
        val isBlackoutActive: (Context) -> Boolean = { CurfewVpnStateCoordinator.isBlackoutActive(it) },
        val isDeviceOwner: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        val canWriteSecureSettings: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) },
        val evaluateRequiredMode: (Context) -> VpnMode = { CurfewVpnStateCoordinator.evaluateRequiredMode(it) },
        val resolveTargetAlwaysOnPackage: (Context, VpnMode) -> String? = { ctx, mode ->
            CurfewVpnDnsBridge.resolveTargetAlwaysOnPackage(ctx, mode)
        },
        val getAlwaysOnVpnPackage: (Context) -> String? = {
            SafeDpmGateway.getAlwaysOnVpnPackageBlocking(it, recordSuccess = false).getOrNull()
        },
        val isAlwaysOnLockdown: (Context) -> Boolean = {
            SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(it, recordSuccess = false).getOrNull() == true
        },
        val setAlwaysOnVpnPackage: (Context, String?, Boolean) -> Boolean = { ctx, pkg, lockdown ->
            SafeDpmGateway.setAlwaysOnVpnPackageBlocking(ctx, pkg, lockdown = lockdown).isSuccess
        },
        val isVpnConsentGranted: (Context) -> Boolean = { AlwaysOnVpnConsentHelper.isVpnConsentGranted(it) },
        val syncVpnPolicy: (Context) -> Unit = { CurfewBlackholeVpnService.syncPolicy(it) },
        val waitForVpnReady: (Context, VpnMode) -> Boolean = { ctx, mode ->
            AlwaysOnVpnConsentHelper.waitForAndVerifyVpnReady(ctx, mode)
        },
        val forceReleaseVpnAndAwait: (Context, Long) -> Boolean = { ctx, timeoutMs ->
            CurfewBlackholeVpnService.forceReleaseVpnAndAwait(ctx, timeoutMs)
        },
        val getEffectiveDnsHost: (Context) -> String = { DnsShield.getEffectiveDnsHost(it) },
        val setPrivateDnsOff: (Context) -> Boolean = { PrivateDnsSettingsBridge.setPrivateDnsOffForTelecomSession(it) },
        val applyStandaloneDot: (Context, String, Boolean) -> Pair<Int, Boolean> = { ctx, host, suppress ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                StandaloneDotEnforcer.applyStandaloneDot(ctx, host, suppressResilienceNotify = suppress)
            } else {
                CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR to false
            }
        },
        val preArmStandaloneDotFailClosed: (Context, String) -> Boolean = { ctx, host ->
            DnsFastHealEngine.preArmStandaloneDotFailClosed(ctx, host)
        },
        val readGlobalDnsMode: (Context) -> String? = {
            PrivateDnsSettingsBridge.readGlobalSetting(it, "private_dns_mode")
        },
        val ensureOpportunisticDnsForLocalVpn: (Context) -> Boolean = {
            AlwaysOnVpnPolicyBridge.ensureOpportunisticDnsForLocalVpn(it)
        }
    )

    @VisibleForTesting
    @Volatile
    internal var deps: PlatformDeps = PlatformDeps()

    @VisibleForTesting
    internal fun resetForTesting(context: Context? = null) {
        deps = PlatformDeps()
        activeInProcessOps.set(0)
        context?.let { clearSnapshot(it.applicationContext ?: it) }
    }

    private fun prefsOrNull(context: Context): SharedPreferences? {
        return try {
            val appContext = context.applicationContext ?: context
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "SharedPreferences unavailable (headless/test environment)")
            null
        }
    }

    private fun readSnapshot(context: Context): Snapshot = synchronized(prefsLock) {
        val sp = prefsOrNull(context) ?: return@synchronized Snapshot(
            state = SessionState.IDLE,
            targetPackage = "",
            originMode = OriginMode.STANDALONE_DOT,
            prevAlwaysOnPkg = null,
            prevAlwaysOnLockdown = false,
            prevDnsHost = "",
            expiresAtWallMs = 0L,
            bootCount = -1
        )
        val state = runCatching {
            SessionState.valueOf(sp.getString(KEY_SESSION_STATE, SessionState.IDLE.name) ?: SessionState.IDLE.name)
        }.getOrElse {
            Timber.tag(TAG).w(it, "Corrupted telecom SessionState in prefs; defaulting to IDLE")
            SessionState.IDLE
        }
        val originMode = runCatching {
            OriginMode.valueOf(sp.getString(KEY_ORIGIN_MODE, OriginMode.STANDALONE_DOT.name) ?: OriginMode.STANDALONE_DOT.name)
        }.getOrElse {
            Timber.tag(TAG).w(it, "Corrupted telecom OriginMode in prefs; defaulting to STANDALONE_DOT")
            OriginMode.STANDALONE_DOT
        }
        Snapshot(
            state = state,
            targetPackage = sp.getString(KEY_TARGET_PACKAGE, "") ?: "",
            originMode = originMode,
            prevAlwaysOnPkg = sp.getString(KEY_PREV_ALWAYS_ON_PKG, null),
            prevAlwaysOnLockdown = sp.getBoolean(KEY_PREV_ALWAYS_ON_LOCKDOWN, false),
            prevDnsHost = sp.getString(KEY_PREV_DNS_HOST, "") ?: "",
            expiresAtWallMs = sp.getLong(KEY_EXPIRES_AT_WALL_MS, 0L),
            bootCount = sp.getInt(KEY_BOOT_COUNT, -1)
        )
    }

    private fun writeSnapshotBlocking(context: Context, snapshot: Snapshot): Boolean = synchronized(prefsLock) {
        prefsOrNull(context)?.edit()
            ?.putString(KEY_SESSION_STATE, snapshot.state.name)
            ?.putString(KEY_TARGET_PACKAGE, snapshot.targetPackage)
            ?.putString(KEY_ORIGIN_MODE, snapshot.originMode.name)
            ?.apply {
                if (snapshot.prevAlwaysOnPkg != null) {
                    putString(KEY_PREV_ALWAYS_ON_PKG, snapshot.prevAlwaysOnPkg)
                } else {
                    remove(KEY_PREV_ALWAYS_ON_PKG)
                }
            }
            ?.putBoolean(KEY_PREV_ALWAYS_ON_LOCKDOWN, snapshot.prevAlwaysOnLockdown)
            ?.putString(KEY_PREV_DNS_HOST, snapshot.prevDnsHost)
            ?.putLong(KEY_EXPIRES_AT_WALL_MS, snapshot.expiresAtWallMs)
            ?.putInt(KEY_BOOT_COUNT, snapshot.bootCount)
            ?.commit() == true
    }

    private fun updateStateBlocking(context: Context, state: SessionState): Boolean = synchronized(prefsLock) {
        prefsOrNull(context)?.edit()
            ?.putString(KEY_SESSION_STATE, state.name)
            ?.commit() == true
    }

    private fun clearSnapshot(context: Context) {
        synchronized(prefsLock) {
            prefsOrNull(context)?.edit()
                ?.clear()
                ?.putString(KEY_SESSION_STATE, SessionState.IDLE.name)
                ?.commit()
        }
    }

    private fun isBootCountMismatched(context: Context, snapshot: Snapshot): Boolean {
        if (snapshot.bootCount < 0) return false
        val currentBootCount = deps.bootCount(context)
        return currentBootCount >= 0 && currentBootCount != snapshot.bootCount
    }

    /**
     * يُرجع true بناءً على الحالة المخزنة فقط (ACTIVATING أو ACTIVE أو RESTORING_DNS)
     * وليس بفحص الوقت، لضمان عدم إغلاق الـ VPN المؤقت أبداً قبل تنفيذ الاستعادة بالترتيب الآمن.
     * يتحقق أيضاً من تطابق عداد الإقلاع لمنع تمديد جلسة قديمة بعد إعادة تشغيل الجهاز.
     */
    fun isSessionActive(context: Context): Boolean {
        val snapshot = readSnapshot(context)
        if (isBootCountMismatched(context, snapshot)) return false
        return when (snapshot.state) {
            SessionState.ACTIVATING,
            SessionState.ACTIVE,
            SessionState.RESTORING_DNS -> true
            SessionState.IDLE,
            SessionState.RESTORING_VPN,
            SessionState.RESTORING -> false
        }
    }

    fun hasPendingOrActiveSession(context: Context): Boolean {
        return readSnapshot(context).state != SessionState.IDLE
    }

    fun isSessionExpired(context: Context): Boolean {
        val snapshot = readSnapshot(context)
        if (snapshot.state == SessionState.IDLE) return false
        if (snapshot.expiresAtWallMs <= 0L) return false
        return deps.wallTimeMs() >= snapshot.expiresAtWallMs
    }

    /**
     * يُرجع true إذا انتهت مهلة الجلسة أو تغير عداد الإقلاع أو توقفت العملية أثناء حالة انتقالية
     * (`ACTIVATING` / `RESTORING_DNS` / `RESTORING_VPN` / `RESTORING`) دون عملية نشطة في الذاكرة.
     */
    fun needsAuditRecovery(context: Context): Boolean {
        val snapshot = readSnapshot(context)
        if (snapshot.state == SessionState.IDLE) return false
        if (isBootCountMismatched(context, snapshot)) return true
        if (snapshot.expiresAtWallMs > 0L && deps.wallTimeMs() >= snapshot.expiresAtWallMs) return true
        val isTransient = snapshot.state == SessionState.ACTIVATING ||
            snapshot.state == SessionState.RESTORING_DNS ||
            snapshot.state == SessionState.RESTORING_VPN ||
            snapshot.state == SessionState.RESTORING
        return isTransient && activeInProcessOps.get() == 0
    }

    /**
     * يُرجع حزمة الاتصالات المستثناة فقط إذا كانت الجلسة في ACTIVATING أو ACTIVE أو RESTORING_DNS.
     */
    fun getActiveBypassedPackage(context: Context): String? {
        val snapshot = readSnapshot(context)
        if (isBootCountMismatched(context, snapshot)) return null
        val activeState = snapshot.state == SessionState.ACTIVATING ||
            snapshot.state == SessionState.ACTIVE ||
            snapshot.state == SessionState.RESTORING_DNS
        if (!activeState) return null
        return snapshot.targetPackage.takeIf { it.isNotBlank() }
    }

    enum class PreFlightDecision {
        ALLOW_ZERO_RATING,
        REJECT_TEARDOWN,
        REJECT_BLACKHOLE,
        FALLBACK_STANDARD_BANKING
    }

    /**
     * فحص مسبق سريع بدون حظر أو تعديل حالة لتحديد ما إذا كان يمكن بدء جلسة Zero-Rating
     * أم يجب الرفض (Curfew Blackhole) أو التراجع للمسار البنكي العادي (غياب الصلاحيات).
     */
    fun evaluatePreFlight(context: Context): PreFlightDecision {
        val appContext = context.applicationContext ?: context
        if (deps.isTeardownInProgress()) return PreFlightDecision.REJECT_TEARDOWN
        if (deps.isBlackoutActive(appContext)) return PreFlightDecision.REJECT_BLACKHOLE
        if (!deps.isDeviceOwner(appContext)) return PreFlightDecision.FALLBACK_STANDARD_BANKING
        if (deps.sdkInt() >= Build.VERSION_CODES.Q && !deps.canWriteSecureSettings(appContext)) {
            return PreFlightDecision.FALLBACK_STANDARD_BANKING
        }
        if (deps.evaluateRequiredMode(appContext) == VpnMode.CURFEW_BLACKHOLE) return PreFlightDecision.REJECT_BLACKHOLE
        return PreFlightDecision.ALLOW_ZERO_RATING
    }

    /**
     * فحص مسبق سريع بدون حظر أو تعديل حالة قبل إخفاء خدمة إمكانية الوصول أو إطلاق مهمة IO.
     */
    fun canStartSessionPreFlight(context: Context): Boolean {
        return evaluatePreFlight(context) == PreFlightDecision.ALLOW_ZERO_RATING
    }

    fun shouldPreserveTemporaryAlwaysOn(context: Context, targetAlwaysOnPkg: String?): Boolean {
        return targetAlwaysOnPkg == null && isSessionActive(context)
    }

    fun refreshExpiry(context: Context, timeoutMs: Long) {
        val appContext = context.applicationContext ?: context
        synchronized(prefsLock) {
            val sp = prefsOrNull(appContext) ?: return
            val state = runCatching {
                SessionState.valueOf(sp.getString(KEY_SESSION_STATE, SessionState.IDLE.name) ?: SessionState.IDLE.name)
            }.getOrElse {
                Timber.tag(TAG).w(it, "Corrupted telecom SessionState in refreshExpiry; defaulting to IDLE")
                SessionState.IDLE
            }
            if (state == SessionState.ACTIVE || state == SessionState.ACTIVATING) {
                val currentExpiry = sp.getLong(KEY_EXPIRES_AT_WALL_MS, 0L)
                val newExpiry = deps.wallTimeMs() + timeoutMs.coerceIn(1_000L, MAX_SESSION_TIMEOUT_MS)
                if (newExpiry - currentExpiry >= EXPIRY_REFRESH_THROTTLE_MS || currentExpiry <= 0L) {
                    sp.edit()
                        .putLong(KEY_EXPIRES_AT_WALL_MS, newExpiry)
                        .commit()
                }
            }
        }
    }

    fun clearForTeardown(context: Context) {
        val appContext = context.applicationContext ?: context
        sessionLock.withLock {
            clearSnapshot(appContext)
            Timber.tag(TAG).i("Cleared TelecomZeroRatingSessionManager snapshot for teardown")
        }
    }

    /**
     * يبدأ جلسة Zero-Rating مؤقتة لتطبيق شركة اتصالات على خيط IO.
     * يرفض التنفيذ أثناء Curfew Blackhole أو على Main Thread أو عند غياب صلاحيات Device Owner / WRITE_SECURE_SETTINGS.
     */
    fun beginSessionBlocking(
        context: Context,
        targetPackage: String,
        timeoutMs: Long = BankingCloakManager.CLOAK_TIMEOUT_MS
    ): Boolean {
        if (deps.isMainThread()) {
            Timber.tag(TAG).e("beginSessionBlocking must not be called on Main Thread")
            return false
        }
        val appContext = context.applicationContext ?: context

        activeInProcessOps.incrementAndGet()
        try {
            return sessionLock.withLock {
                ProtectionTransitionGuard.runInternalTransition {
                    if (deps.isTeardownInProgress()) {
                        Timber.tag(TAG).i("Aborting beginSessionBlocking because teardown is in progress")
                        return@runInternalTransition false
                    }
                    if (deps.isBlackoutActive(appContext)) {
                        Timber.tag(TAG).w("Rejecting telecom zero-rating session: CURFEW_BLACKHOLE is active")
                        return@runInternalTransition false
                    }
                    val canonicalPackage = BankingAppRegistry.resolveCanonicalTelecomPackage(targetPackage)
                    if (canonicalPackage == null) {
                        Timber.tag(TAG).w("Rejecting non-telecom package in beginSessionBlocking: $targetPackage")
                        return@runInternalTransition false
                    }

                    val currentSnapshot = readSnapshot(appContext)
                    if (currentSnapshot.state == SessionState.ACTIVE && !isBootCountMismatched(appContext, currentSnapshot)) {
                        if (!deps.isDeviceOwner(appContext) ||
                            (deps.sdkInt() >= Build.VERSION_CODES.Q && !deps.canWriteSecureSettings(appContext)) ||
                            deps.evaluateRequiredMode(appContext) == VpnMode.CURFEW_BLACKHOLE
                        ) {
                            Timber.tag(TAG).w("Active telecom session invariants failed on re-entry; restoring session")
                            restoreSessionUnlocked(appContext)
                            return@runInternalTransition false
                        }
                        // إعادة فتح تطبيق اتصالات ثانٍ أثناء جلسة نشطة: ننتقل مؤقتاً إلى ACTIVATING دون الكتابة فوق الـ Snapshot الأصلي
                        val newExpiry = deps.wallTimeMs() + timeoutMs.coerceIn(1_000L, MAX_SESSION_TIMEOUT_MS)
                        val updated = synchronized(prefsLock) {
                            prefsOrNull(appContext)?.edit()
                                ?.putString(KEY_SESSION_STATE, SessionState.ACTIVATING.name)
                                ?.putString(KEY_TARGET_PACKAGE, canonicalPackage)
                                ?.putLong(KEY_EXPIRES_AT_WALL_MS, newExpiry)
                                ?.commit() == true
                        }
                        if (!updated) {
                            Timber.tag(TAG).e("Failed persisting second telecom package=$canonicalPackage; restoring session")
                            restoreSessionUnlocked(appContext)
                            return@runInternalTransition false
                        }
                        deps.syncVpnPolicy(appContext)
                        val ready = deps.waitForVpnReady(appContext, VpnMode.DNS_FILTERING_ONLY)
                        if (!ready) {
                            Timber.tag(TAG).w("Failed rebuilding tunnel for second telecom app=$canonicalPackage; restoring session")
                            restoreSessionUnlocked(appContext)
                            return@runInternalTransition false
                        }
                        if (deps.sdkInt() >= Build.VERSION_CODES.Q &&
                            deps.readGlobalDnsMode(appContext) != "off" &&
                            !deps.setPrivateDnsOff(appContext)
                        ) {
                            Timber.tag(TAG).w("Failed ensuring Private DNS off for second telecom app=$canonicalPackage; restoring")
                            restoreSessionUnlocked(appContext)
                            return@runInternalTransition false
                        }
                        updateStateBlocking(appContext, SessionState.ACTIVE)
                        Timber.tag(TAG).i("Updated active telecom zero-rating session to package=$canonicalPackage")
                        return@runInternalTransition true
                    }

                    // تنظيف أي استعادة أو تنشيط غير مكتمل قبل بدء جلسة جديدة
                    if (currentSnapshot.state != SessionState.IDLE && !restoreSessionUnlocked(appContext)) {
                        Timber.tag(TAG).e(
                            "Failed cleaning up prior telecom session (state=${currentSnapshot.state}); aborting new session"
                        )
                        return@runInternalTransition false
                    }

                    if (!deps.isDeviceOwner(appContext)) {
                        Timber.tag(TAG).w("Rejecting telecom zero-rating session: Device Owner is not active")
                        return@runInternalTransition false
                    }
                    if (deps.sdkInt() >= Build.VERSION_CODES.Q && !deps.canWriteSecureSettings(appContext)) {
                        Timber.tag(TAG).w("Rejecting telecom zero-rating session: WRITE_SECURE_SETTINGS not granted")
                        return@runInternalTransition false
                    }

                    val requiredBefore = deps.evaluateRequiredMode(appContext)
                    if (requiredBefore == VpnMode.CURFEW_BLACKHOLE) {
                        Timber.tag(TAG).w("Rejecting telecom zero-rating session: required mode is CURFEW_BLACKHOLE")
                        return@runInternalTransition false
                    }
                    val originMode = if (requiredBefore == VpnMode.DNS_FILTERING_ONLY) {
                        OriginMode.LOCAL_VPN
                    } else {
                        OriginMode.STANDALONE_DOT
                    }

                    val prevAlwaysOnPkg = deps.getAlwaysOnVpnPackage(appContext)
                    val prevAlwaysOnLockdown = deps.isAlwaysOnLockdown(appContext)
                    val prevDnsHost = deps.getEffectiveDnsHost(appContext)
                    val expiresAtWallMs = deps.wallTimeMs() + timeoutMs.coerceIn(1_000L, MAX_SESSION_TIMEOUT_MS)
                    val bootCount = deps.bootCount(appContext)

                    val snapshot = Snapshot(
                        state = SessionState.ACTIVATING,
                        targetPackage = canonicalPackage,
                        originMode = originMode,
                        prevAlwaysOnPkg = prevAlwaysOnPkg,
                        prevAlwaysOnLockdown = prevAlwaysOnLockdown,
                        prevDnsHost = prevDnsHost,
                        expiresAtWallMs = expiresAtWallMs,
                        bootCount = bootCount
                    )
                    if (!writeSnapshotBlocking(appContext, snapshot)) {
                        Timber.tag(TAG).e("Failed persisting telecom session snapshot; aborting fail-closed")
                        return@runInternalTransition false
                    }

                    var grantedTemporaryConsent = false
                    if (!deps.isVpnConsentGranted(appContext)) {
                        val consentOk = deps.setAlwaysOnVpnPackage(appContext, appContext.packageName, false)
                        if (!consentOk) {
                            Timber.tag(TAG).e("Failed granting silent Always-On VPN consent for telecom session")
                            clearSnapshot(appContext)
                            return@runInternalTransition false
                        }
                        grantedTemporaryConsent = true
                    }

                    deps.syncVpnPolicy(appContext)
                    val vpnReady = deps.waitForVpnReady(appContext, VpnMode.DNS_FILTERING_ONLY)
                    if (!vpnReady) {
                        Timber.tag(TAG).e("DNS_FILTERING_ONLY tunnel failed to become ready; rolling back before touching Private DNS")
                        rollbackBeforeDnsChange(appContext, snapshot, grantedTemporaryConsent)
                        return@runInternalTransition false
                    }

                    if (deps.sdkInt() >= Build.VERSION_CODES.Q) {
                        val dnsOffOk = deps.setPrivateDnsOff(appContext)
                        if (!dnsOffOk) {
                            Timber.tag(TAG).e("Failed setting Private DNS to off; rolling back telecom session")
                            restoreSessionUnlocked(appContext)
                            return@runInternalTransition false
                        }
                    }

                    updateStateBlocking(appContext, SessionState.ACTIVE)
                    Timber.tag(TAG).i("Telecom zero-rating session ACTIVE (pkg=$canonicalPackage, origin=$originMode)")
                    true
                }
            }
        } finally {
            activeInProcessOps.decrementAndGet()
        }
    }

    private fun rollbackBeforeDnsChange(
        appContext: Context,
        snapshot: Snapshot,
        grantedTemporaryConsent: Boolean
    ) {
        if (snapshot.originMode == OriginMode.STANDALONE_DOT) {
            updateStateBlocking(appContext, SessionState.RESTORING_VPN)
            if (deps.isBlackoutActive(appContext) || deps.evaluateRequiredMode(appContext) != VpnMode.IDLE) {
                yieldToActiveVpnPolicyUnlocked(appContext)
                return
            }
            if (grantedTemporaryConsent && deps.isDeviceOwner(appContext)) {
                deps.setAlwaysOnVpnPackage(appContext, snapshot.prevAlwaysOnPkg, snapshot.prevAlwaysOnLockdown)
            }
            deps.forceReleaseVpnAndAwait(appContext, 2_000L)
            clearSnapshot(appContext)
        } else {
            updateStateBlocking(appContext, SessionState.RESTORING)
            if (grantedTemporaryConsent && deps.isDeviceOwner(appContext) &&
                deps.resolveTargetAlwaysOnPackage(appContext, VpnMode.DNS_FILTERING_ONLY) == null
            ) {
                deps.setAlwaysOnVpnPackage(appContext, snapshot.prevAlwaysOnPkg, snapshot.prevAlwaysOnLockdown)
            }
            clearSnapshot(appContext)
            deps.syncVpnPolicy(appContext)
        }
    }

    /**
     * يستعيد الحالة الأصلية بالترتيب الأمني الإلزامي (Idempotent) على خيط IO.
     */
    fun restoreSessionBlocking(context: Context): Boolean {
        if (deps.isMainThread()) {
            Timber.tag(TAG).e("restoreSessionBlocking must not be called on Main Thread")
            return false
        }
        val appContext = context.applicationContext ?: context
        activeInProcessOps.incrementAndGet()
        try {
            return sessionLock.withLock {
                restoreSessionUnlocked(appContext)
            }
        } finally {
            activeInProcessOps.decrementAndGet()
        }
    }

    private fun restoreSessionUnlocked(appContext: Context): Boolean {
        if (deps.isTeardownInProgress()) {
            clearSnapshot(appContext)
            return true
        }

        val snapshot = readSnapshot(appContext)
        if (snapshot.state == SessionState.IDLE) {
            return true
        }

        return ProtectionTransitionGuard.runInternalTransition {
            Timber.tag(TAG).i("Restoring telecom zero-rating session (state=${snapshot.state}, origin=${snapshot.originMode})")

            if (deps.isBlackoutActive(appContext)) {
                yieldToActiveVpnPolicyUnlocked(appContext)
                Timber.tag(TAG).i("Telecom zero-rating session yielded to active blackout; preserved lockdown VPN")
                return@runInternalTransition true
            }

            when (snapshot.originMode) {
                OriginMode.STANDALONE_DOT -> restoreStandaloneDotUnlocked(appContext, snapshot)
                OriginMode.LOCAL_VPN -> restoreLocalVpnUnlocked(appContext, snapshot)
            }
        }
    }

    private fun yieldToActiveVpnPolicyUnlocked(appContext: Context) {
        updateStateBlocking(appContext, SessionState.RESTORING)
        deps.syncVpnPolicy(appContext)
        deps.ensureOpportunisticDnsForLocalVpn(appContext)
        clearSnapshot(appContext)
    }

    private fun restoreStandaloneDotUnlocked(appContext: Context, snapshot: Snapshot): Boolean {
        if (snapshot.state != SessionState.RESTORING_VPN) {
            updateStateBlocking(appContext, SessionState.RESTORING_DNS)
            val targetHost = snapshot.prevDnsHost.ifBlank { deps.getEffectiveDnsHost(appContext) }
            val dnsSecured = if (deps.sdkInt() >= Build.VERSION_CODES.Q && targetHost.isNotBlank()) {
                val (dnsSetResult, _) = deps.applyStandaloneDot(appContext, targetHost, true)
                val modeAfterApply = deps.readGlobalDnsMode(appContext)
                if (dnsSetResult != CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR || modeAfterApply != "hostname") {
                    Timber.tag(TAG).w("applyStandaloneDot returned $dnsSetResult (mode=$modeAfterApply) during restore; pre-arming fail-closed DoT")
                    val preArmOk = deps.preArmStandaloneDotFailClosed(appContext, targetHost)
                    preArmOk || deps.readGlobalDnsMode(appContext) == "hostname"
                } else {
                    true
                }
            } else if (deps.sdkInt() >= Build.VERSION_CODES.Q) {
                Timber.tag(TAG).e("Blank Private DNS targetHost during restore; checking global DNS mode")
                deps.readGlobalDnsMode(appContext) != "off"
            } else {
                true
            }
            if (!dnsSecured && deps.isDeviceOwner(appContext)) {
                Timber.tag(TAG).e("Fail-closed abort: Private DNS not restored to hostname; keeping local VPN active")
                return false
            }
        }

        // الانتقال إلى RESTORING_VPN بحيث تصبح isSessionActive == false قبل فحص السياسة أو إيقاف الـ VPN المؤقت
        updateStateBlocking(appContext, SessionState.RESTORING_VPN)
        if (deps.isBlackoutActive(appContext) || deps.evaluateRequiredMode(appContext) != VpnMode.IDLE) {
            yieldToActiveVpnPolicyUnlocked(appContext)
            Timber.tag(TAG).i("Telecom zero-rating session transitioned to active VPN policy instead of stopping VPN")
            return true
        }

        val alwaysOnRestored = if (deps.isDeviceOwner(appContext)) {
            val targetAlwaysOn = snapshot.prevAlwaysOnPkg?.takeIf { it != appContext.packageName }
            val targetLockdown = if (targetAlwaysOn != null) snapshot.prevAlwaysOnLockdown else false
            deps.setAlwaysOnVpnPackage(appContext, targetAlwaysOn, targetLockdown)
        } else {
            true
        }
        val released = deps.forceReleaseVpnAndAwait(appContext, 2_000L)
        if (!released || !alwaysOnRestored) {
            Timber.tag(TAG).w("Incomplete VPN/Always-On cleanup during restoreStandaloneDot (released=$released, alwaysOnRestored=$alwaysOnRestored)")
            return false
        }

        clearSnapshot(appContext)
        Timber.tag(TAG).i("Telecom zero-rating session restored to STANDALONE_DOT (IDLE)")
        return true
    }

    private fun restoreLocalVpnUnlocked(appContext: Context, snapshot: Snapshot): Boolean {
        // الانتقال إلى RESTORING بحيث تصبح isSessionActive == false و getActiveBypassedPackage == null
        updateStateBlocking(appContext, SessionState.RESTORING)
        val requiredNow = deps.evaluateRequiredMode(appContext)
        if (requiredNow == VpnMode.IDLE) {
            return restoreStandaloneDotUnlocked(appContext, snapshot)
        }
        if (deps.isDeviceOwner(appContext) &&
            requiredNow == VpnMode.DNS_FILTERING_ONLY &&
            snapshot.prevAlwaysOnPkg != null &&
            snapshot.prevAlwaysOnPkg != appContext.packageName &&
            deps.resolveTargetAlwaysOnPackage(appContext, requiredNow) == null
        ) {
            deps.setAlwaysOnVpnPackage(appContext, snapshot.prevAlwaysOnPkg, snapshot.prevAlwaysOnLockdown)
        }
        deps.syncVpnPolicy(appContext)
        val dnsOk = deps.ensureOpportunisticDnsForLocalVpn(appContext)
        if (!dnsOk && deps.isDeviceOwner(appContext)) {
            Timber.tag(TAG).w("ensureOpportunisticDnsForLocalVpn failed during LOCAL_VPN telecom restore")
            return false
        }
        clearSnapshot(appContext)
        Timber.tag(TAG).i("Telecom zero-rating session restored to LOCAL_VPN (IDLE)")
        return true
    }
}
