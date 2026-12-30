package com.drmohammed.antiporn

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.StrictMode
import android.util.Log
import java.io.File
import androidx.work.Configuration
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.core.AccessibilityCoreBootstrap
import com.drmohammed.antiporn.apptimer.engine.AppTimerSystemActions
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.core.util.MainStartupTasks
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.di.appModule
import com.drmohammed.antiporn.telemetry.CrashLoopGuard
import com.drmohammed.antiporn.telemetry.GlobalCrashHandler
import com.drmohammed.antiporn.telemetry.PerformanceBlackBoxMonitor
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.factory.KoinWorkerFactory
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import timber.log.Timber
import java.util.concurrent.Executors

/**
 * Custom Application class for AntiPorn.
 * Configures Koin, WorkManager on-demand initialization via [Configuration.Provider],
 * and delegates heavy disk/IPC/WorkManager startup tasks to [MainStartupTasks].
 */
class AntiPornApplication : Application(), Configuration.Provider {

    /**
     * Process-lifetime scope for OS entry points (receivers/services) that cannot inject
     * a shorter-lived lifecycle owner. All launched work must still finish deterministically.
     */
    internal val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var performanceMonitor: PerformanceBlackBoxMonitor? = null

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(KoinWorkerFactory())
            .build()

    override fun onCreate() {
        super.onCreate()
        if (isIsolatedStartupProcess()) {
            if (BuildConfig.DEBUG) {
                Timber.plant(Timber.DebugTree())
            }
            return
        }

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
            installDebugStrictMode()
        }

        val oldThreadPolicy = if (BuildConfig.DEBUG) StrictMode.allowThreadDiskWrites() else null
        try {
            GlobalCrashHandler.install(this)

            val loopCheck = CrashLoopGuard.recordStartupAttempt(filesDir)
            if (loopCheck.isCrashLoopDetected) {
                launchCrashRecoveryScreen(reason = "startup_crash_loop", attemptCount = loopCheck.consecutiveFailedStarts)
                Process.killProcess(Process.myPid())
                return
            }

            com.drmohammed.antiporn.core.theme.AppThemeManager.applySavedTheme(this)
            if (GlobalContext.getOrNull() == null) {
                startKoin {
                    androidLogger(Level.ERROR)
                    androidContext(this@AntiPornApplication)
                    workManagerFactory()
                    modules(appModule)
                }
            }

            GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.plus.domain.PlusThemeApplier>()
                ?.let { themeApplier ->
                    registerActivityLifecycleCallbacks(themeApplier.createLifecycleCallbacks())
                }

            GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.plus.domain.PlusAppLockCoordinator>()
                ?.let { appLockCoordinator ->
                    registerActivityLifecycleCallbacks(appLockCoordinator.createLifecycleCallbacks())
                    appLockCoordinator.registerScreenOffReceiver()
                }

            val plusEntitlementManager = GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.plus.domain.PlusEntitlementManager>()
            val plusIconSwitcher = GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.plus.domain.PlusIconSwitcher>()
            val plusBadgeSyncer = GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer>()
            val plusAppearanceStore = GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.plus.data.PlusAppearanceStore>()
            plusEntitlementManager?.registerExpiryDowngradeListener {
                reconcilePlusDowngradeAsync(
                    plusIconSwitcher = plusIconSwitcher,
                    plusBadgeSyncer = plusBadgeSyncer,
                    plusAppearanceStore = plusAppearanceStore,
                    onlyIfIconNonDefault = false
                )
            }
            plusEntitlementManager?.registerEntitlementChangedListener {
                applicationScope.launch(Dispatchers.IO) {
                    runCatching {
                        plusBadgeSyncer?.syncMyBadgeIfCloudEnabled()
                    }.onFailure { Timber.tag(TAG).w(it, "Failed syncing Plus badge on entitlement change") }
                    com.drmohammed.antiporn.plus.widget.PlusWidgetRefresher.refreshAll(applicationContext)
                }
            }

            GlobalContext.getOrNull()
                ?.getOrNull<PerformanceBlackBoxMonitor>()
                ?.let { perfMonitor ->
                    performanceMonitor = perfMonitor
                    registerActivityLifecycleCallbacks(perfMonitor)
                }

            // Initialize tamper-proof time anchor synchronously so cold-start 0-arg callers never bypass anti-rollback
            TrustedTimeProvider.initialize(this)
            MainStartupTasks.configureTrustedTimeDriftHandler(this)

            if (plusEntitlementManager != null) {
                applicationScope.launch(Dispatchers.IO) {
                    if (!plusEntitlementManager.isPlusActiveNow()) {
                        reconcilePlusDowngradeAsync(
                            plusIconSwitcher = plusIconSwitcher,
                            plusBadgeSyncer = plusBadgeSyncer,
                            plusAppearanceStore = plusAppearanceStore,
                            onlyIfIconNonDefault = true
                        )
                    }
                }
            }

            AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = { ctx, recordTamper ->
                AccountabilityRepository.getInstance(ctx).syncWardCapabilitiesAsync(recordTamper)
            }

            // Load fast policy cache & DNS resilience state synchronously before any Activity/Service/VPN race
            PolicyRepository.getInstance(this)
            DnsResilienceManager.ensureHydrated(this)

            AccessibilityCoreBootstrap.ensureInitialized(this)
            ForegroundAppEventBus.getInstance(this)
                .registerListener(AppTimerSystemActions.foregroundListener)

            GlobalContext.getOrNull()?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()?.let { lockStore ->
                SelfControlAccessGateRegistry.setActiveGate(
                    com.drmohammed.antiporn.ui.control.gate.engine.CompositeSelfControlAccessGate(lockStore)
                )
                registerActivityLifecycleCallbacks(
                    com.drmohammed.antiporn.ui.control.gate.engine.SelfControlSessionTracker(lockStore)
                )
                applicationScope.launch {
                    runCatching { lockStore.warmUpCache() }
                        .onFailure { Timber.tag("Hisn_App").w(it, "Failed to warm up lock store cache") }
                }
            }
        } finally {
            if (oldThreadPolicy != null) {
                StrictMode.setThreadPolicy(oldThreadPolicy)
            }
        }

        MainStartupTasks.runDeferredStartup(this, applicationScope)
        sweepStaleQrExportsAsync()
    }

    private fun reconcilePlusDowngradeAsync(
        plusIconSwitcher: com.drmohammed.antiporn.plus.domain.PlusIconSwitcher?,
        plusBadgeSyncer: com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer?,
        plusAppearanceStore: com.drmohammed.antiporn.plus.data.PlusAppearanceStore?,
        onlyIfIconNonDefault: Boolean
    ) {
        applicationScope.launch(Dispatchers.IO) {
            val savedPrefs = plusAppearanceStore?.currentPrefs()
            val hasCustomDoBranding = savedPrefs != null && (
                !savedPrefs.customDoOrgName.isNullOrBlank() ||
                    !savedPrefs.customDoLockScreenInfo.isNullOrBlank() ||
                    savedPrefs.hideDoLockScreenInfo
                )
            if (!onlyIfIconNonDefault || hasCustomDoBranding) {
                runCatching {
                    com.drmohammed.antiporn.core.engine.DeviceOwnerBrandingManager.applyBrandingBlocking(applicationContext)
                }.onFailure { Timber.tag(TAG).w(it, "Failed resetting DO branding on Plus expiry") }
            }
            runCatching {
                val switcher = plusIconSwitcher ?: return@runCatching
                val activeIcon = switcher.currentActiveIcon()
                if (!onlyIfIconNonDefault || activeIcon != com.drmohammed.antiporn.plus.model.PlusIconId.DEFAULT) {
                    val resetOk = switcher.reconcileIconForEntitlement(
                        isPlusActive = false,
                        savedIcon = com.drmohammed.antiporn.plus.model.PlusIconId.DEFAULT
                    )
                    if (resetOk && savedPrefs?.iconId != com.drmohammed.antiporn.plus.model.PlusIconId.DEFAULT) {
                        plusAppearanceStore?.update {
                            it.copy(iconId = com.drmohammed.antiporn.plus.model.PlusIconId.DEFAULT)
                        }
                    }
                }
            }.onFailure { Timber.tag(TAG).w(it, "Failed resetting launcher icon on Plus expiry") }
            runCatching {
                plusBadgeSyncer?.syncMyBadgeIfCloudEnabled()
            }.onFailure { Timber.tag(TAG).w(it, "Failed syncing Plus badge on expiry") }
            com.drmohammed.antiporn.plus.widget.PlusWidgetRefresher.refreshAll(applicationContext)
        }
    }

    private fun sweepStaleQrExportsAsync() {
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                val qrDir = File(cacheDir, QR_EXPORTS_DIR_NAME)
                if (!qrDir.exists() || !qrDir.isDirectory) return@runCatching
                val cutoffMs = System.currentTimeMillis() - QR_EXPORT_MAX_AGE_MS
                qrDir.listFiles()?.forEach { file ->
                    if (file.isFile && file.lastModified() <= cutoffMs) {
                        file.delete()
                    }
                }
            }.onFailure { Timber.tag(TAG).w(it, "Failed sweeping stale QR export cache") }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        performanceMonitor?.onTrimMemory(level)
        com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.onTrimMemory(level)
    }

    private fun launchCrashRecoveryScreen(reason: String, attemptCount: Int) {
        runCatching {
            val intent = Intent().apply {
                setClassName(packageName, "com.drmohammed.antiporn.ui.crash.CrashRecoveryActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                putExtra("extra_crash_reason", reason)
                putExtra("extra_crash_attempts", attemptCount)
            }
            startActivity(intent)
        }.onFailure { t ->
            safeLogProcessWarn("Failed launching CrashRecoveryActivity from Safe Mode", t)
        }
    }

    /**
     * Returns true when running inside an isolated lightweight process (`:ai_probe`,
     * `:boot_recovery`, or `:crash_reporter`) so heavy app-wide singletons (Koin, Room,
     * WorkManager, CrashHandler, StrictMode) and credential-encrypted storage reads are skipped cleanly.
     */
    internal fun isIsolatedStartupProcess(): Boolean =
        isIsolatedStartupProcessName(resolveCurrentProcessName())

    /**
     * Returns true when running inside the isolated `:ai_probe` process.
     */
    internal fun isIsolatedAiProbeProcess(): Boolean =
        isIsolatedAiProbeProcessName(resolveCurrentProcessName())

    private fun resolveCurrentProcessName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val api28Name = getProcessName()
                if (!api28Name.isNullOrBlank()) return api28Name
            } catch (t: Throwable) {
                safeLogProcessWarn("getProcessName() failed", t)
            }
        }
        try {
            val cmdline = File("/proc/self/cmdline").readText(Charsets.UTF_8)
                .substringBefore('\u0000')
                .trim()
            if (cmdline.isNotEmpty()) return cmdline
        } catch (t: Throwable) {
            safeLogProcessWarn("Reading /proc/self/cmdline failed", t)
        }
        return try {
            val pid = Process.myPid()
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses?.filterNotNull()?.firstOrNull { it.pid == pid }?.processName
        } catch (t: Throwable) {
            safeLogProcessWarn("ActivityManager.runningAppProcesses lookup failed", t)
            null
        }
    }

    private fun safeLogProcessWarn(msg: String, tr: Throwable) {
        try {
            Log.w(TAG, msg, tr)
        } catch (_: RuntimeException) {
        } catch (_: LinkageError) {
        }
    }

    private fun installDebugStrictMode() {
        val strictModeExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AntiPorn-StrictMode").apply {
                isDaemon = true
            }
        }

        val threadPolicyBuilder = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            threadPolicyBuilder.penaltyListener(strictModeExecutor) { violation ->
                if (!isFrameworkOnlyViolation(violation)) {
                    Timber.tag("StrictMode").w(violation, "ThreadPolicy violation")
                }
            }
        } else {
            threadPolicyBuilder.penaltyLog()
        }
        StrictMode.setThreadPolicy(threadPolicyBuilder.build())

        val vmPolicyBuilder = StrictMode.VmPolicy.Builder()
            .detectLeakedClosableObjects()
            .detectActivityLeaks()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            vmPolicyBuilder.penaltyListener(strictModeExecutor) { violation ->
                Timber.tag("StrictMode").w(violation, "VmPolicy violation")
            }
        } else {
            vmPolicyBuilder.penaltyLog()
        }
        StrictMode.setVmPolicy(vmPolicyBuilder.build())
    }

    private fun isFrameworkOnlyViolation(violation: Throwable): Boolean {
        var current: Throwable? = violation
        var hasAnyFrame = false
        while (current != null) {
            val frames = current.stackTrace.orEmpty()
            for (frame in frames) {
                hasAnyFrame = true
                val className = frame?.className ?: continue
                if (className.startsWith("com.drmohammed.antiporn")) {
                    return false
                }
            }
            current = current.cause
        }
        return hasAnyFrame
    }

    internal companion object {
        private const val TAG = "AntiPornApplication"
        private const val AI_PROBE_PROCESS_SUFFIX = ":ai_probe"
        private const val BOOT_RECOVERY_PROCESS_SUFFIX = ":boot_recovery"
        private const val CRASH_REPORTER_PROCESS_SUFFIX = ":crash_reporter"
        private const val QR_EXPORTS_DIR_NAME = "qr_exports"
        private const val QR_EXPORT_MAX_AGE_MS = 10L * 60_000L

        internal fun isIsolatedAiProbeProcessName(processName: String?): Boolean {
            if (processName.isNullOrBlank()) return false
            return processName.endsWith(AI_PROBE_PROCESS_SUFFIX)
        }

        internal fun isIsolatedBootRecoveryProcessName(processName: String?): Boolean {
            if (processName.isNullOrBlank()) return false
            return processName.endsWith(BOOT_RECOVERY_PROCESS_SUFFIX)
        }

        internal fun isIsolatedCrashReporterProcessName(processName: String?): Boolean {
            if (processName.isNullOrBlank()) return false
            return processName.endsWith(CRASH_REPORTER_PROCESS_SUFFIX)
        }

        internal fun isIsolatedStartupProcessName(processName: String?): Boolean =
            isIsolatedAiProbeProcessName(processName) ||
                isIsolatedBootRecoveryProcessName(processName) ||
                isIsolatedCrashReporterProcessName(processName)
    }
}
