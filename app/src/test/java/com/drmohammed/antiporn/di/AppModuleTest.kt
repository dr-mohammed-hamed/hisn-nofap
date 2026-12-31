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
import com.drmohammed.antiporn.ui.settings.SettingsViewModel
import com.drmohammed.antiporn.work.CloudSyncWorker
import com.drmohammed.antiporn.work.OtaUpdateWorker
import com.drmohammed.antiporn.work.WatchdogHealthWorker
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import com.drmohammed.antiporn.ui.notification.NotificationCenterViewModel
import com.drmohammed.antiporn.waqfa.data.WaqfaDao
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.ui.gate.WaqfaGateViewModel
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.context.stopKoin
import org.koin.dsl.koinApplication
import org.koin.test.KoinTest
import org.koin.test.verify.verify

/**
 * Unit tests verifying Koin Dependency Injection module declarations,
 * definition mappings, and ViewModel resolution.
 */
class AppModuleTest : KoinTest {

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun testAppModuleGraphVerification() {
        appModule.verify(
            extraTypes = listOf(
                android.content.Context::class,
                android.app.Application::class,
                WorkerParameters::class,
                kotlinx.coroutines.CoroutineScope::class,
                kotlin.Function0::class,
                kotlin.Function2::class
            )
        )
    }

    @OptIn(KoinInternalApi::class)
    @Test
    fun testAllRequiredDefinitionsArePresentInAppModule() {
        val registeredTypes = appModule.mappings.values.map { it.beanDefinition.primaryType }.toSet()

        val expectedTypes = listOf(
            HisnRoomDatabase::class,
            DevicePolicyDao::class,
            PartnerDao::class,
            PendingApprovalDao::class,
            DiagnosticEventDao::class,
            InAppNotificationDao::class,
            WaqfaDao::class,
            com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao::class,
            com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore::class,
            com.drmohammed.antiporn.apptimer.data.AppTimerRepository::class,
            com.drmohammed.antiporn.apptimer.model.AppTimerRemainingProvider::class,
            com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator::class,
            WaqfaRepository::class,
            WaqfaSessionManager::class,
            PolicyRepository::class,
            AccountabilityRepository::class,
            ApprovalRepository::class,
            AppInventoryManager::class,
            GoogleAuthManager::class,
            OtaRepository::class,
            MainViewModel::class,
            HomeViewModel::class,
            SelfControlViewModel::class,
            WebFilterViewModel::class,
            DnsPickerValidationViewModel::class,
            AccountabilityViewModel::class,
            RemoteAppManagerViewModel::class,
            GuardianControlViewModel::class,
            GuardianSelfControlSettingsViewModel::class,
            GuardianApprovalsHubViewModel::class,
            SystemAppsManagerViewModel::class,
            com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardViewModel::class,
            SettingsViewModel::class,
            NotificationRepository::class,
            AppNotificationManager::class,
            NotificationCenterViewModel::class,
            WaqfaGateViewModel::class,
            com.drmohammed.antiporn.waqfa.data.WaqfaRetreatStatsStore::class,
            com.drmohammed.antiporn.waqfa.data.WaqfaDailyOpenStatsStore::class,
            com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStatsStore::class,
            WaqfaSettingsViewModel::class,
            com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsViewModel::class,
            com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsViewModel::class,
            com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserShieldSettingsViewModel::class,
            com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule::class,
            com.drmohammed.antiporn.assistant.data.local.AssistantDao::class,
            com.drmohammed.antiporn.assistant.data.local.AssistantPreferencesStore::class,
            com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient::class,
            com.drmohammed.antiporn.assistant.domain.AssistantRepository::class,
            com.drmohammed.antiporn.assistant.ui.AssistantViewModel::class,
            com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus::class,
            com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter::class,
            com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator::class,
            com.drmohammed.antiporn.ui.accountability.RemoteAppManagerDataLoader::class,
            com.drmohammed.antiporn.ui.accountability.RemoteAppManagerSaveUseCase::class,
            com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator::class,
            com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator::class,
            com.drmohammed.antiporn.telemetry.PerformanceBlackBoxMonitor::class,
            com.drmohammed.antiporn.analytics.data.DeviceDailyMetricsDao::class,
            com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs::class,
            com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore::class,
            com.drmohammed.antiporn.ui.control.gate.engine.ChargerStatusProvider::class,
            com.drmohammed.antiporn.ui.control.gate.engine.CompositeLockEvaluator::class,
            com.drmohammed.antiporn.ui.control.gate.locks.MotivationalParagraphRepository::class,
            com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard::class,
            com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsViewModel::class,
            com.drmohammed.antiporn.analytics.engine.DeviceUnlockTracker::class,
            com.drmohammed.antiporn.analytics.data.UsageAnalyticsRepository::class,
            com.drmohammed.antiporn.analytics.ui.AppGroupsViewModel::class,
            com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsViewModel::class,
            OtaUpdateWorker::class,
            CloudSyncWorker::class,
            WatchdogHealthWorker::class,
            com.drmohammed.antiporn.work.BetaTelemetryUploadWorker::class,
            com.drmohammed.antiporn.cloud.fcm.FcmTopicSyncWorker::class,
            com.drmohammed.antiporn.notification.preferences.NotificationPreferencesStore::class,
            com.drmohammed.antiporn.ui.settings.NotificationSettingsViewModel::class,
            com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeViewModel::class,
            com.drmohammed.antiporn.ui.control.web.WebsiteGroupMetadataStore::class,
            com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule::class,
            com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore::class,
            com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator::class,
            com.drmohammed.antiporn.data.repository.UnlockRequestRepository::class,
            com.drmohammed.antiporn.data.repository.UnlockRequestSyncBridge::class,
            com.drmohammed.antiporn.accountability.coordinator.GuardianUnlockRequestObserver::class,
            com.drmohammed.antiporn.assistant.domain.AssistantImageProcessor::class,
            com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore::class,
            com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator::class,
            com.drmohammed.antiporn.ui.onboarding.PostDoOnboardingStore::class,
            com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository::class,
            com.drmohammed.antiporn.plus.data.PlusInstallIdProvider::class,
            com.drmohammed.antiporn.plus.data.PlusApiClient::class,
            com.drmohammed.antiporn.plus.data.PlusEntitlementStore::class,
            com.drmohammed.antiporn.plus.data.PlusAppearanceStore::class,
            com.drmohammed.antiporn.plus.data.PlusConfigRepository::class,
            com.drmohammed.antiporn.plus.domain.PlusEntitlementManager::class,
            com.drmohammed.antiporn.plus.domain.PlusHomePromptScheduler::class,
            com.drmohammed.antiporn.plus.domain.PlusIconSwitcher::class,
            com.drmohammed.antiporn.plus.domain.PlusThemeApplier::class,
            com.drmohammed.antiporn.plus.domain.PlusAppLockCoordinator::class,
            com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer::class,
            com.drmohammed.antiporn.plus.ui.HisnPlusViewModel::class,
            com.drmohammed.antiporn.plus.ui.PlusCustomizationViewModel::class,
            com.drmohammed.antiporn.work.PlusEntitlementSyncWorker::class,
            com.drmohammed.antiporn.work.PageShieldRulesSyncWorker::class,
            com.drmohammed.antiporn.work.FreezeCatalogSyncWorker::class,
            com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockReadyWorker::class,
            com.drmohammed.antiporn.ui.control.gate.engine.EmergencyRecoveryReadyWorker::class
        )

        for (expected in expectedTypes) {
            assertTrue(
                "Missing Koin definition for type ${expected.qualifiedName} in appModule",
                registeredTypes.contains(expected)
            )
        }
        assertEquals(108, registeredTypes.size)
    }

    @Test
    fun testMainViewModelResolutionFromKoin() {
        val koinApp = koinApplication {
            modules(appModule)
        }
        val mainViewModel = koinApp.koin.get<MainViewModel>()
        assertNotNull(mainViewModel)
        assertEquals(0, mainViewModel.selectedTabPosition.value)
    }

    @Test
    fun testSingletonSetInstanceAndGetInstanceAntiRecursion() {
        // Verify setInstance directly bypasses Koin and prevents any recursion
        val dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
        }

        // Verify AppInventoryManager
        val manager = AppInventoryManager.create(dummyContext, CoroutineScope(Dispatchers.IO))
        AppInventoryManager.setInstance(manager)
        assertEquals(manager, AppInventoryManager.getInstance(dummyContext))
        AppInventoryManager.setInstance(null)

        // Verify that setting instance on companion is reflected cleanly
        HisnRoomDatabase.setInstance(null)
    }
}
