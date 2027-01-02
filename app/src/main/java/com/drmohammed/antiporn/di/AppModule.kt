package com.drmohammed.antiporn.di

import androidx.work.WorkerParameters
import com.drmohammed.antiporn.cloud.auth.GoogleAuthManager
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.DiagnosticEventDao
import com.drmohammed.antiporn.data.local.db.dao.InAppNotificationDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.dao.PendingApprovalDao
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ota.repository.OtaRepository
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.preferences.NotificationPreferencesStore
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import com.drmohammed.antiporn.waqfa.data.WaqfaDao
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.ui.gate.WaqfaGateViewModel
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsViewModel
import com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerViewModel
import com.drmohammed.antiporn.ui.accountability.AccountabilityViewModel
import com.drmohammed.antiporn.ui.accountability.GuardianApprovalsHubViewModel
import com.drmohammed.antiporn.ui.accountability.GuardianControlViewModel
import com.drmohammed.antiporn.ui.accountability.GuardianSelfControlSettingsViewModel
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerViewModel
import com.drmohammed.antiporn.ui.control.SelfControlViewModel
import com.drmohammed.antiporn.ui.control.web.DnsPickerValidationViewModel
import com.drmohammed.antiporn.ui.control.web.WebFilterViewModel
import com.drmohammed.antiporn.ui.home.HomeViewModel
import com.drmohammed.antiporn.ui.main.MainViewModel
import com.drmohammed.antiporn.ui.notification.NotificationCenterViewModel
import com.drmohammed.antiporn.ui.settings.NotificationSettingsViewModel
import com.drmohammed.antiporn.ui.settings.SettingsViewModel
import com.drmohammed.antiporn.work.BetaTelemetryUploadWorker
import com.drmohammed.antiporn.work.CloudSyncWorker
import com.drmohammed.antiporn.work.OtaUpdateWorker
import com.drmohammed.antiporn.work.PlusEntitlementSyncWorker
import com.drmohammed.antiporn.work.WatchdogHealthWorker
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidApplication
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.androidx.workmanager.dsl.worker
import org.koin.dsl.module

/**
 * Main Koin Dependency Injection module for the AntiPorn application.
 * Defines singletons for Room database, DAOs, repositories, enterprise managers,
 * lifecycle-aware ViewModel bindings, and WorkManager background workers.
 */
val appModule = module {
    // Room Database and DAOs Singletons
    single { HisnRoomDatabase.build(androidContext()) }
    single { get<HisnRoomDatabase>().devicePolicyDao() }
    single { get<HisnRoomDatabase>().partnerDao() }
    single { get<HisnRoomDatabase>().pendingApprovalDao() }
    single { get<HisnRoomDatabase>().diagnosticEventDao() }
    single { get<HisnRoomDatabase>().inAppNotificationDao() }
    single { get<HisnRoomDatabase>().waqfaDao() }
    single { get<HisnRoomDatabase>().appDailyUsageDao() }
    single { get<HisnRoomDatabase>().assistantDao() }
    single { get<HisnRoomDatabase>().deviceDailyMetricsDao() }

    // Repositories and Enterprise Managers
    single { com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore(androidContext()) }
    single {
        com.drmohammed.antiporn.apptimer.data.AppTimerRepository(androidContext(), get(), get()).also {
            com.drmohammed.antiporn.apptimer.data.AppTimerRepository.setInstance(it)
        }
    }
    single<com.drmohammed.antiporn.apptimer.model.AppTimerRemainingProvider> {
        get<com.drmohammed.antiporn.apptimer.data.AppTimerRepository>()
    }
    single {
        com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator(androidContext(), get(), get()).also {
            com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator.setInstance(it)
        }
    }
    single { com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator(androidContext()) }
    single { com.drmohammed.antiporn.telemetry.PerformanceBlackBoxMonitor(androidContext()) }
    single { WaqfaRepository(get(), androidContext()) }
    single {
        WaqfaSessionManager(androidContext(), get()).also {
            WaqfaSessionManager.setInstance(it)
        }
    }
    single {
        PolicyRepository(androidContext(), get(), get()).also {
            PolicyRepository.setInstance(it)
        }
    }
    single {
        AccountabilityRepository(androidContext(), get(), get()).also {
            AccountabilityRepository.setInstance(it)
        }
    }
    single {
        ApprovalRepository(androidContext(), get()).also {
            ApprovalRepository.setInstance(it)
        }
    }
    single { AppInventoryManager.create(androidContext()) }
    single { GoogleAuthManager.getInstance(androidContext()) }
    single { OtaRepository.getInstance(androidContext()) }
    single { NotificationPreferencesStore(androidContext()) }
    single { NotificationRepository(get()) }
    single {
        AppNotificationManager(androidContext(), get(), preferencesStore = get()).also {
            AppNotificationManager.setInstance(it)
        }
    }
    single {
        com.drmohammed.antiporn.accountability.coordinator.GuardianUnlockRequestObserver(
            androidContext(),
            get(),
            get()
        )
    }
    single {
        com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator(
            androidContext(),
            get(),
            get(),
            get(),
            get()
        ).also {
            com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator.setInstance(it)
        }
    }
    single { com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus.getInstance(androidContext()) }
    single { com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter.getInstance(androidContext()) }
    single { com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule.getInstance() }
    single { com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule.getInstance() }
    single { com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator() }
    single { com.drmohammed.antiporn.ui.accountability.RemoteAppManagerDataLoader(get(), get(), get(), get()) }
    single { com.drmohammed.antiporn.ui.accountability.RemoteAppManagerSaveUseCase(get(), get(), get()) }
    single { com.drmohammed.antiporn.assistant.data.local.AssistantPreferencesStore(androidContext()) }
    single {
        com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient(
            context = androidContext(),
            plusEntitlementManager = get()
        )
    }
    single { com.drmohammed.antiporn.assistant.domain.AssistantImageProcessor(androidContext()) }
    single {
        com.drmohammed.antiporn.assistant.domain.AssistantRepository(
            context = androidContext(),
            dao = get(),
            apiClient = get(),
            selfControlLockStore = get(),
            plusEntitlementManager = get(),
            plusAppearanceStore = get()
        )
    }
    single { com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore(androidContext()) }
    single { com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator.defaultInstance() }
    single { com.drmohammed.antiporn.ui.onboarding.PostDoOnboardingStore(androidContext()) }
    single {
        com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository(
            context = androidContext(),
            apiClient = get(),
            imageProcessor = get(),
            stateStore = get(),
            selfControlLockStore = get(),
            plusEntitlementManager = get(),
            plusAppearanceStore = get()
        )
    }
    single { com.drmohammed.antiporn.waqfa.data.WaqfaRetreatStatsStore(androidContext()) }
    single { com.drmohammed.antiporn.waqfa.data.WaqfaDailyOpenStatsStore(androidContext()) }
    single { com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStatsStore(androidContext()) }
    single { com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs(androidContext()) }
    single { com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore(androidContext()) }
    single { com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator() }
    single {
        com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore(androidContext(), get()).also {
            it.guardianApprovalGrantStore = get()
        }
    }
    single<com.drmohammed.antiporn.ui.control.gate.engine.ChargerStatusProvider> {
        com.drmohammed.antiporn.ui.control.gate.engine.AndroidChargerStatusProvider(androidContext())
    }
    single {
        com.drmohammed.antiporn.ui.control.gate.engine.CompositeLockEvaluator(androidContext(), get(), get()).also {
            it.attachGuardianApprovalGrantStore(get())
        }
    }
    single {
        com.drmohammed.antiporn.data.repository.UnlockRequestRepository(
            androidContext(),
            get(),
            get(),
            get(),
            get()
        )
    }
    single {
        com.drmohammed.antiporn.data.repository.UnlockRequestSyncBridge(
            androidContext(),
            get(),
            get(),
            get(),
            get(),
            get()
        )
    }
    single {
        com.drmohammed.antiporn.ui.control.gate.locks.MotivationalParagraphRepository(androidContext())
    }
    single {
        com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard(get(), get())
    }
    single {
        com.drmohammed.antiporn.analytics.engine.DeviceUnlockTracker(
            context = androidContext(),
            deviceDailyMetricsDao = get(),
            applicationScope = (androidContext() as? com.drmohammed.antiporn.AntiPornApplication)?.applicationScope
                ?: kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        )
    }
    single { com.drmohammed.antiporn.analytics.data.UsageAnalyticsRepository(androidContext(), get(), get(), get()) }
    single { com.drmohammed.antiporn.plus.data.PlusInstallIdProvider(androidContext()) }
    single { com.drmohammed.antiporn.plus.data.PlusApiClient(get()) }
    single { com.drmohammed.antiporn.plus.data.PlusEntitlementStore(androidContext(), get()) }
    single { com.drmohammed.antiporn.plus.data.PlusAppearanceStore(androidContext()) }
    single { com.drmohammed.antiporn.plus.data.PlusConfigRepository(androidContext(), get()) }
    single { com.drmohammed.antiporn.plus.domain.PlusHomePromptScheduler(androidContext(), get()) }
    single {
        val ctx = androidContext()
        val configRepo = get<com.drmohammed.antiporn.plus.data.PlusConfigRepository>()
        val scope = (ctx as? com.drmohammed.antiporn.AntiPornApplication)?.applicationScope
        val nowMsProvider: () -> Long = {
            com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis(ctx)
        }
        com.drmohammed.antiporn.plus.domain.PlusEntitlementManager(
            entitlementStore = get(),
            apiClient = get(),
            installIdProvider = get(),
            onPendingStateChanged = { isPending, submittedAtMs ->
                val isExpired = PlusEntitlementSyncWorker.isPendingPollExpired(submittedAtMs, nowMsProvider())
                if (isPending && !isExpired) {
                    PlusEntitlementSyncWorker.schedulePendingFastPoll(ctx)
                } else {
                    PlusEntitlementSyncWorker.cancelPendingFastPoll(ctx)
                }
            },
            onBecameActive = {
                scope?.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val ok = configRepo.refresh(force = true)
                        if (!ok) {
                            timber.log.Timber.tag("Hisn_PlusDI").w("Config refresh returned false on activation")
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (t: Exception) {
                        timber.log.Timber.tag("Hisn_PlusDI").w(t, "Failed refreshing Plus config on activation")
                    }
                }
            },
            nowMsProvider = nowMsProvider
        )
    }
    single { com.drmohammed.antiporn.plus.domain.PlusIconSwitcher(androidContext()) }
    single { com.drmohammed.antiporn.plus.domain.PlusThemeApplier(get(), get()) }
    single { com.drmohammed.antiporn.plus.domain.PlusAppLockCoordinator(androidContext(), get(), get()) }
    single { com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer(androidContext(), get(), get(), get()) }

    // ViewModels
    viewModel { MainViewModel() }
    viewModel { HomeViewModel(androidApplication(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel { SelfControlViewModel(androidApplication(), get(), get(), get(), get()) }
    viewModel { com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsViewModel(get(), get()) }
    single { com.drmohammed.antiporn.ui.control.web.WebsiteGroupMetadataStore(androidContext()) }
    viewModel { WebFilterViewModel(androidApplication(), get(), get()) }
    viewModel { DnsPickerValidationViewModel() }
    viewModel { AccountabilityViewModel(androidApplication(), get(), get(), get(), get(), get(), get()) }
    viewModel { RemoteAppManagerViewModel(androidApplication(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel { GuardianControlViewModel(androidApplication(), get(), get(), get()) }
    viewModel { GuardianSelfControlSettingsViewModel(androidApplication(), get()) }
    viewModel {
        GuardianApprovalsHubViewModel(
            application = androidApplication(),
            accountabilityRepository = get(),
            approvalRepository = get(),
            partnerDao = get(),
            appNotificationManager = get(),
            unlockRequestRepository = get()
        )
    }
    viewModel { SystemAppsManagerViewModel(androidApplication()) }
    viewModel { com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardViewModel(androidApplication(), get()) }
    viewModel { com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeViewModel(androidApplication(), get()) }
    viewModel { SettingsViewModel(androidApplication(), get(), get(), get(), get()) }
    viewModel { com.drmohammed.antiporn.plus.ui.HisnPlusViewModel(get(), get()) }
    viewModel { com.drmohammed.antiporn.plus.ui.PlusCustomizationViewModel(androidApplication(), get(), get(), get(), get()) }
    viewModel { NotificationSettingsViewModel(androidApplication(), get(), get()) }
    viewModel { NotificationCenterViewModel(get()) }
    viewModel { WaqfaGateViewModel(androidApplication(), get(), get(), get(), get(), get(), get()) }
    viewModel { WaqfaSettingsViewModel(androidApplication(), get(), get(), get(), get()) }
    viewModel { com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsViewModel(androidApplication(), get()) }
    viewModel { com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsViewModel(androidApplication(), get()) }
    viewModel { com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserShieldSettingsViewModel(androidApplication(), get(), get()) }
    viewModel { com.drmohammed.antiporn.assistant.ui.AssistantViewModel(androidApplication(), get(), get(), get()) }
    viewModel { com.drmohammed.antiporn.analytics.ui.AppGroupsViewModel(androidApplication(), get(), get()) }
    viewModel { com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsViewModel(androidApplication(), get()) }

    // Background Workers
    worker { (workerParams: WorkerParameters) ->
        OtaUpdateWorker(androidContext(), workerParams, get())
    }
    worker { (workerParams: WorkerParameters) ->
        CloudSyncWorker(androidContext(), workerParams, get(), get())
    }
    worker { (workerParams: WorkerParameters) ->
        WatchdogHealthWorker(androidContext(), workerParams)
    }
    worker { (workerParams: WorkerParameters) ->
        BetaTelemetryUploadWorker(androidContext(), workerParams)
    }
    worker { (workerParams: WorkerParameters) ->
        com.drmohammed.antiporn.cloud.fcm.FcmTopicSyncWorker(androidContext(), workerParams)
    }
    worker { (workerParams: WorkerParameters) ->
        PlusEntitlementSyncWorker(androidContext(), workerParams, get(), get())
    }
    worker { (workerParams: WorkerParameters) ->
        com.drmohammed.antiporn.work.PageShieldRulesSyncWorker(androidContext(), workerParams)
    }
    worker { (workerParams: WorkerParameters) ->
        com.drmohammed.antiporn.work.FreezeCatalogSyncWorker(androidContext(), workerParams)
    }
    worker { (workerParams: WorkerParameters) ->
        com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockReadyWorker(
            androidContext(),
            workerParams,
            get(),
            get()
        )
    }
    worker { (workerParams: WorkerParameters) ->
        com.drmohammed.antiporn.ui.control.gate.engine.EmergencyRecoveryReadyWorker(
            androidContext(),
            workerParams,
            get(),
            get()
        )
    }
}
