package com.drmohammed.antiporn

import android.app.Application
import android.os.StrictMode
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

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
            installDebugStrictMode()
        }

        val oldThreadPolicy = if (BuildConfig.DEBUG) StrictMode.allowThreadDiskReads() else null
        try {
            if (GlobalContext.getOrNull() == null) {
                startKoin {
                    androidLogger(Level.ERROR)
                    androidContext(this@AntiPornApplication)
                    workManagerFactory()
                    modules(appModule)
                }
            }

            GlobalCrashHandler.install(this)

            GlobalContext.getOrNull()
                ?.getOrNull<PerformanceBlackBoxMonitor>()
                ?.let { perfMonitor ->
                    performanceMonitor = perfMonitor
                    registerActivityLifecycleCallbacks(perfMonitor)
                }

            // Initialize tamper-proof time anchor synchronously so cold-start 0-arg callers never bypass anti-rollback
            TrustedTimeProvider.initialize(this)
            MainStartupTasks.configureTrustedTimeDriftHandler(this)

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
                    lockStore.migrateFromLegacyIfNeeded()
                }
            }
        } finally {
            if (oldThreadPolicy != null) {
                StrictMode.setThreadPolicy(oldThreadPolicy)
            }
        }

        MainStartupTasks.runDeferredStartup(this, applicationScope)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        performanceMonitor?.onTrimMemory(level)
    }

    private fun installDebugStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build()
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .penaltyLog()
                .build()
        )
    }
}
