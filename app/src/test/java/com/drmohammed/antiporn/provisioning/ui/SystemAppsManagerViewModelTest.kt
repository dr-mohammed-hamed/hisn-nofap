package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.telemetry.DpmErrorType
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemAppsManagerViewModelTest {

    private class FakeApplication : Application() {
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
    }

    private fun fakeAppInfo(pkg: String, label: String, isSystem: Boolean): ApplicationInfo {
        return ApplicationInfo().apply {
            packageName = pkg
            nonLocalizedLabel = label
            enabled = true
            flags = (if (isSystem) ApplicationInfo.FLAG_SYSTEM else 0) or ApplicationInfo.FLAG_INSTALLED
        }
    }

    private fun createViewModel(
        installedApps: List<ApplicationInfo> = emptyList(),
        setAction: suspend (Context, String, Boolean) -> DpmExecutionResult<Boolean> =
            { _, _, _ -> DpmExecutionResult.Success(true, 1L, "setApplicationHidden") },
        isHiddenAction: suspend (Context, String) -> DpmExecutionResult<Boolean> =
            { _, _ -> DpmExecutionResult.Success(false, 1L, "isApplicationHidden") }
    ): SystemAppsManagerViewModel {
        val app = FakeApplication()
        return SystemAppsManagerViewModel(app).apply {
            ioDispatcher = Dispatchers.Unconfined
            isDeviceOwnerCheck = { false }
            queryInstalledAppsAction = { installedApps }
            loadAppLabelAction = { _, info, pkg -> info.nonLocalizedLabel?.toString() ?: pkg }
            setApplicationHiddenAction = setAction
            isApplicationHiddenAction = isHiddenAction
        }
    }

    @Test
    fun `loadInstalledApplicationsIfNeeded loads once and computes counts and filters`() {
        var queryCount = 0
        val apps = listOf(
            fakeAppInfo("com.example.user", "User App", isSystem = false),
            fakeAppInfo("com.android.sys", "System Tool", isSystem = true),
            fakeAppInfo("com.android.vending", "Play Store", isSystem = true)
        )
        val vm = SystemAppsManagerViewModel(FakeApplication()).apply {
            ioDispatcher = Dispatchers.Unconfined
            isDeviceOwnerCheck = { false }
            queryInstalledAppsAction = {
                queryCount++
                apps
            }
            loadAppLabelAction = { _, info, pkg -> info.nonLocalizedLabel?.toString() ?: pkg }
        }

        vm.loadInstalledApplicationsIfNeeded()
        vm.loadInstalledApplicationsIfNeeded()

        assertEquals(1, queryCount)
        assertFalse(vm.uiState.value.isLoading)
        // Non-frozen critical package (com.android.vending) is hidden by default and excluded from chip counts
        assertEquals(2, vm.uiState.value.totalCount)
        assertEquals(1, vm.uiState.value.systemCount)
        assertEquals(0, vm.uiState.value.frozenCount)

        vm.setFilterMode(SystemAppsFilterMode.SYSTEM)
        assertEquals(1, vm.uiState.value.filteredApps.size)

        vm.setShowCriticalPackages(true)
        assertEquals(3, vm.uiState.value.totalCount)
        assertEquals(2, vm.uiState.value.systemCount)
        assertEquals(2, vm.uiState.value.filteredApps.size)

        vm.setSearchQuery("  vending ")
        assertEquals(1, vm.uiState.value.filteredApps.size)
        assertEquals("com.android.vending", vm.uiState.value.filteredApps.first().packageName)

        vm.setFilterMode(SystemAppsFilterMode.FROZEN)
        assertTrue(vm.uiState.value.filteredApps.isEmpty())
    }

    @Test
    fun `executeFreezeChange unfreeze emits FreezeFailed when verification fails`() = runBlocking {
        val vm = createViewModel(
            setAction = { _, _, _ -> DpmExecutionResult.Success(true, 1L, "setApplicationHidden") },
            isHiddenAction = { _, _ ->
                DpmExecutionResult.Failure(
                    DpmErrorType.SECURITY_EXCEPTION,
                    "DPM error",
                    1L,
                    "isApplicationHidden"
                )
            }
        )
        val item = SystemAppItem(
            packageName = "com.example.frozen",
            label = "Frozen App",
            isSystem = false,
            isHidden = true,
            isSelfApp = false,
            isCritical = false
        )

        vm.executeFreezeChange(item, targetHidden = false)

        val event = vm.events.first()
        assertEquals(
            SystemAppsManagerEvent.FreezeFailed("com.example.frozen", R.string.toast_app_op_verify_read_error),
            event
        )
        assertFalse(vm.uiState.value.inFlightPackages.contains("com.example.frozen"))
    }

    @Test
    fun `executeFreezeChange emits FreezeFailed when verification returns opposite hidden state`() = runBlocking {
        val vm = createViewModel(
            setAction = { _, _, _ -> DpmExecutionResult.Success(true, 1L, "setApplicationHidden") },
            isHiddenAction = { _, _ -> DpmExecutionResult.Success(false, 1L, "isApplicationHidden") }
        )
        val item = SystemAppItem(
            packageName = "com.example.stubborn",
            label = "Stubborn",
            isSystem = true,
            isHidden = false,
            isSelfApp = false,
            isCritical = false
        )

        vm.executeFreezeChange(item, targetHidden = true)

        assertEquals(
            SystemAppsManagerEvent.FreezeFailed("com.example.stubborn", R.string.toast_freeze_protected_error),
            vm.events.first()
        )
        assertFalse(vm.uiState.value.inFlightPackages.contains("com.example.stubborn"))
    }

    @Test
    fun `executeFreezeChange unfreeze emits FreezeFailed when setApplicationHidden fails`() = runBlocking {
        val vm = createViewModel(
            setAction = { _, _, _ ->
                DpmExecutionResult.Failure(
                    DpmErrorType.NOT_DEVICE_OWNER,
                    "Not DO",
                    1L,
                    "setApplicationHidden"
                )
            },
            isHiddenAction = { _, _ -> DpmExecutionResult.Success(false, 1L, "isApplicationHidden") }
        )
        val item = SystemAppItem(
            packageName = "com.example.frozen",
            label = "Frozen App",
            isSystem = false,
            isHidden = true,
            isSelfApp = false,
            isCritical = false
        )

        vm.executeFreezeChange(item, targetHidden = false)

        val event = vm.events.first()
        assertEquals(
            SystemAppsManagerEvent.FreezeFailed("com.example.frozen", R.string.toast_app_op_not_device_owner),
            event
        )
        assertFalse(vm.uiState.value.inFlightPackages.contains("com.example.frozen"))
    }

    @Test
    fun `executeFreezeChange emits FreezeFailed and clears inFlight when action throws`() = runBlocking {
        val vm = createViewModel(
            setAction = { _, _, _ -> throw IllegalStateException("binder dead") }
        )
        val item = SystemAppItem(
            packageName = "com.example.crash",
            label = "Crash",
            isSystem = false,
            isHidden = false,
            isSelfApp = false,
            isCritical = false
        )

        vm.executeFreezeChange(item, targetHidden = true)

        assertEquals(
            SystemAppsManagerEvent.FreezeFailed("com.example.crash", R.string.toast_freeze_failed_error),
            vm.events.first()
        )
        assertTrue(vm.uiState.value.inFlightPackages.isEmpty())
    }

    @Test
    fun `executeFreezeChange distinguishes unfreeze error and package not found`() = runBlocking {
        val vm = createViewModel(
            setAction = { _, _, _ ->
                DpmExecutionResult.Failure(
                    DpmErrorType.EXECUTION_FAILED,
                    "android.content.pm.PackageManager\$NameNotFoundException: com.gone",
                    1L,
                    "setApplicationHidden"
                )
            },
            isHiddenAction = { _, _ -> DpmExecutionResult.Success(true, 1L, "isApplicationHidden") }
        )
        val item = SystemAppItem("com.gone", "Gone", isSystem = false, isHidden = true, isSelfApp = false, isCritical = false)

        vm.executeFreezeChange(item, targetHidden = false)
        assertEquals(
            SystemAppsManagerEvent.FreezeFailed("com.gone", R.string.toast_app_op_package_not_found),
            vm.events.first()
        )

        vm.setApplicationHiddenAction = { _, _, _ ->
            DpmExecutionResult.Failure(DpmErrorType.SECURITY_EXCEPTION, "denied", 1L, "setApplicationHidden")
        }
        vm.executeFreezeChange(item, targetHidden = false)
        assertEquals(
            SystemAppsManagerEvent.FreezeFailed("com.gone", R.string.toast_unfreeze_failed_error),
            vm.events.first()
        )
    }

    @Test
    fun `executeFreezeChange freeze succeeds, updates masterAppList and frozenCount, and ignores duplicate in-flight`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var setCalls = 0
        val vm = createViewModel(
            installedApps = listOf(fakeAppInfo("com.example.app", "Example", isSystem = false)),
            setAction = { _, _, _ ->
                setCalls++
                gate.await()
                DpmExecutionResult.Success(true, 1L, "setApplicationHidden")
            },
            isHiddenAction = { _, _ -> DpmExecutionResult.Success(true, 1L, "isApplicationHidden") }
        )
        vm.loadInstalledApplicationsIfNeeded()
        gate.complete(Unit)
        val item = vm.uiState.value.masterAppList.first()

        val freezeGate = CompletableDeferred<Unit>()
        vm.ioDispatcher = Dispatchers.IO
        vm.setApplicationHiddenAction = { _, _, _ ->
            setCalls++
            freezeGate.await()
            DpmExecutionResult.Success(true, 1L, "setApplicationHidden")
        }
        setCalls = 0

        vm.executeFreezeChange(item, targetHidden = true)
        assertTrue(vm.uiState.value.inFlightPackages.contains("com.example.app"))
        vm.executeFreezeChange(item, targetHidden = true)
        freezeGate.complete(Unit)

        // FreezeSuccess is emitted before the ViewModel's finally block clears the
        // in-flight package (both run on Dispatchers.IO). Wait for the settled UI
        // state instead of reading it right after the event to avoid a test-only race.
        val settledState = withTimeout(5_000L) {
            vm.uiState.first { state ->
                state.inFlightPackages.isEmpty() &&
                    state.masterAppList.firstOrNull()?.isHidden == true &&
                    state.frozenCount == 1
            }
        }
        val event = vm.events.first()
        assertEquals(SystemAppsManagerEvent.FreezeSuccess("Example", true), event)
        assertEquals(1, setCalls)
        assertTrue(settledState.inFlightPackages.isEmpty())
        assertTrue(settledState.masterAppList.first().isHidden)
        assertEquals(1, settledState.frozenCount)
    }

    @Test
    fun `executeFreezeChange unfreeze system app calls enableSystemAppAction before setApplicationHiddenAction`() = runBlocking {
        val callOrder = mutableListOf<String>()
        val vm = createViewModel(
            setAction = { _, _, hidden ->
                callOrder.add("setApplicationHidden:$hidden")
                DpmExecutionResult.Success(true, 1L, "setApplicationHidden")
            },
            isHiddenAction = { _, _ ->
                DpmExecutionResult.Success(false, 1L, "isApplicationHidden")
            }
        ).apply {
            enableSystemAppAction = { _, pkg ->
                callOrder.add("enableSystemApp:$pkg")
                DpmExecutionResult.Success(Unit, 1L, "enableSystemApp")
            }
        }
        val galaxyStoreItem = SystemAppItem(
            packageName = "com.sec.android.app.samsungapps",
            label = "Galaxy Store",
            isSystem = true,
            isHidden = true,
            isSelfApp = false,
            isCritical = false
        )

        vm.executeFreezeChange(galaxyStoreItem, targetHidden = false)

        val event = vm.events.first()
        assertEquals(SystemAppsManagerEvent.FreezeSuccess("Galaxy Store", false), event)
        assertEquals(
            listOf("enableSystemApp:com.sec.android.app.samsungapps", "setApplicationHidden:false"),
            callOrder
        )
    }

    @Test
    fun `loadInstalledApplications distinguishes DPM hidden from system disabled`() {
        val dpmHiddenApp = fakeAppInfo("com.example.hidden", "DPM Hidden", isSystem = false)
        val systemDisabledApp = fakeAppInfo("com.oem.disabled", "OEM Disabled", isSystem = true).apply {
            enabled = false
        }
        val activeApp = fakeAppInfo("com.example.active", "Active App", isSystem = false)

        val vm = SystemAppsManagerViewModel(FakeApplication()).apply {
            ioDispatcher = Dispatchers.Unconfined
            isDeviceOwnerCheck = { true }
            queryInstalledAppsAction = { listOf(dpmHiddenApp, systemDisabledApp, activeApp) }
            loadAppLabelAction = { _, info, pkg -> info.nonLocalizedLabel?.toString() ?: pkg }
            isApplicationHiddenAction = { _, pkg ->
                DpmExecutionResult.Success(pkg == "com.example.hidden", 1L, "isApplicationHidden")
            }
        }

        vm.loadInstalledApplicationsIfNeeded()

        val byPkg = vm.uiState.value.masterAppList.associateBy { it.packageName }
        assertEquals(SystemAppFreezeSource.DPM_HIDDEN, byPkg["com.example.hidden"]?.freezeSource)
        assertEquals(SystemAppFreezeSource.SYSTEM_DISABLED, byPkg["com.oem.disabled"]?.freezeSource)
        assertEquals(SystemAppFreezeSource.ACTIVE, byPkg["com.example.active"]?.freezeSource)
        assertEquals(2, vm.uiState.value.frozenCount)
    }

    @Test
    fun `loadInstalledApplications marks OEM launcher and screenshot as critical`() {
        val apps = listOf(
            fakeAppInfo("com.android.launcher", "Launcher", isSystem = true),
            fakeAppInfo("com.oplus.screenshot", "OPlus Screenshot", isSystem = true),
            fakeAppInfo("com.android.providers.media.module", "Media Provider", isSystem = true)
        )
        val vm = createViewModel(installedApps = apps)

        vm.loadInstalledApplicationsIfNeeded()

        val byPkg = vm.uiState.value.masterAppList.associateBy { it.packageName }
        assertTrue(byPkg["com.android.launcher"]?.isCritical == true)
        assertTrue(byPkg["com.oplus.screenshot"]?.isCritical == true)
        assertTrue(byPkg["com.android.providers.media.module"]?.isCritical == true)
    }

    @Test
    fun `executeFreezeChange unfreeze fails and preserves SYSTEM_DISABLED when enableSystemAppAction fails`() = runBlocking {
        val disabledSystemItem = SystemAppItem(
            packageName = "com.oem.disabled",
            label = "OEM Disabled",
            isSystem = true,
            isHidden = true,
            isSelfApp = false,
            isCritical = false,
            freezeSource = SystemAppFreezeSource.SYSTEM_DISABLED
        )
        val vm = createViewModel(
            installedApps = listOf(
                fakeAppInfo("com.oem.disabled", "OEM Disabled", isSystem = true).apply { enabled = false }
            ),
            setAction = { _, _, _ -> DpmExecutionResult.Success(true, 1L, "setApplicationHidden") },
            isHiddenAction = { _, _ -> DpmExecutionResult.Success(false, 1L, "isApplicationHidden") }
        ).apply {
            enableSystemAppAction = { _, _ ->
                DpmExecutionResult.Failure(
                    errorType = com.drmohammed.antiporn.telemetry.DpmErrorType.SECURITY_EXCEPTION,
                    message = "Cannot enable package",
                    executionTimeMs = 1L,
                    actionName = "enableSystemApp"
                )
            }
        }
        vm.loadInstalledApplicationsIfNeeded()

        vm.executeFreezeChange(disabledSystemItem, targetHidden = false)

        val event = vm.events.first()
        assertTrue(event is SystemAppsManagerEvent.FreezeFailed)
        val item = vm.uiState.value.masterAppList.first { it.packageName == "com.oem.disabled" }
        assertTrue(item.isHidden)
        assertEquals(SystemAppFreezeSource.SYSTEM_DISABLED, item.freezeSource)
    }

    @Test
    fun `defaultFilter_hidesCriticalNonFrozenPackages_keepsFrozenCriticalPackagesVisible`() {
        val apps = listOf(
            fakeAppInfo("com.example.user", "User App", isSystem = false),
            fakeAppInfo("com.android.systemui", "System UI", isSystem = true),
            fakeAppInfo("com.android.vending", "Play Store", isSystem = true)
        )
        val vm = SystemAppsManagerViewModel(FakeApplication()).apply {
            ioDispatcher = Dispatchers.Unconfined
            isDeviceOwnerCheck = { true }
            queryInstalledAppsAction = { apps }
            loadAppLabelAction = { _, info, pkg -> info.nonLocalizedLabel?.toString() ?: pkg }
            isApplicationHiddenAction = { _, pkg ->
                DpmExecutionResult.Success(pkg == "com.android.vending", 1L, "isApplicationHidden")
            }
        }

        vm.loadInstalledApplicationsIfNeeded()

        val defaultVisible = vm.uiState.value.filteredApps.map { it.packageName }.toSet()
        assertFalse(vm.uiState.value.showCriticalPackages)
        assertTrue("com.example.user" in defaultVisible)
        assertTrue("com.android.vending" in defaultVisible)
        assertFalse("com.android.systemui" in defaultVisible)

        vm.setShowCriticalPackages(true)
        val allVisible = vm.uiState.value.filteredApps.map { it.packageName }.toSet()
        assertTrue("com.android.systemui" in allVisible)
    }

    @Test
    fun `togglePackage_recordsDraftChangeWithoutImmediateExecution`() = runBlocking {
        var setCalls = 0
        val vm = createViewModel(
            installedApps = listOf(fakeAppInfo("com.example.app", "Example", isSystem = false)),
            setAction = { _, _, _ ->
                setCalls++
                DpmExecutionResult.Success(true, 1L, "setApplicationHidden")
            },
            isHiddenAction = { _, _ -> DpmExecutionResult.Success(true, 1L, "isApplicationHidden") }
        )
        vm.loadInstalledApplicationsIfNeeded()
        val item = vm.uiState.value.masterAppList.first()

        vm.togglePendingChange(item, targetHidden = true)
        assertEquals(0, setCalls)
        assertEquals(mapOf("com.example.app" to true), vm.uiState.value.pendingChanges)
        assertFalse(vm.uiState.value.masterAppList.first().isHidden)

        // Flipping back to original state removes it from pendingChanges
        vm.togglePendingChange(item, targetHidden = false)
        assertEquals(0, setCalls)
        assertTrue(vm.uiState.value.pendingChanges.isEmpty())
    }

    @Test
    fun `discardDraft_clearsPendingChanges`() {
        val vm = createViewModel(
            installedApps = listOf(
                fakeAppInfo("com.example.a", "App A", isSystem = false),
                fakeAppInfo("com.example.b", "App B", isSystem = false)
            )
        )
        vm.loadInstalledApplicationsIfNeeded()
        val (a, b) = vm.uiState.value.masterAppList

        vm.togglePendingChange(a, targetHidden = true)
        vm.togglePendingChange(b, targetHidden = true)
        assertEquals(2, vm.uiState.value.pendingChanges.size)

        vm.discardPendingChanges()
        assertTrue(vm.uiState.value.pendingChanges.isEmpty())
    }

    @Test
    fun `criticalNonFrozenPackageWithPendingChange_staysVisibleAndUpdatesChipCounts`() {
        val apps = listOf(
            fakeAppInfo("com.example.user", "User App", isSystem = false),
            fakeAppInfo("com.android.systemui", "System UI", isSystem = true)
        )
        val vm = createViewModel(installedApps = apps)
        vm.loadInstalledApplicationsIfNeeded()

        // Default scope hides non-frozen critical System UI
        assertFalse(vm.uiState.value.showCriticalPackages)
        assertEquals(1, vm.uiState.value.totalCount)
        assertEquals(0, vm.uiState.value.systemCount)
        assertEquals(listOf("com.example.user"), vm.uiState.value.filteredApps.map { it.packageName })

        // Recording a pending change on a critical package keeps it visible even with filter OFF
        val systemUi = vm.uiState.value.masterAppList.first { it.packageName == "com.android.systemui" }
        vm.togglePendingChange(systemUi, targetHidden = true)
        assertEquals(2, vm.uiState.value.totalCount)
        assertEquals(1, vm.uiState.value.systemCount)
        assertTrue(vm.uiState.value.filteredApps.any { it.packageName == "com.android.systemui" })

        // Discarding removes pending change and hides it again
        vm.discardPendingChanges()
        assertEquals(1, vm.uiState.value.totalCount)
        assertEquals(0, vm.uiState.value.systemCount)
        assertFalse(vm.uiState.value.filteredApps.any { it.packageName == "com.android.systemui" })
    }

    @Test
    fun `savePendingChanges_withFailure_doesNotEmitDraftSaveCompletedToOverwriteError`() = runBlocking {
        val vm = createViewModel(
            installedApps = listOf(fakeAppInfo("com.example.fail", "Fail App", isSystem = false)),
            setAction = { _, _, _ ->
                DpmExecutionResult.Failure(DpmErrorType.SECURITY_EXCEPTION, "denied", 1L, "setApplicationHidden")
            }
        )
        vm.loadInstalledApplicationsIfNeeded()
        val item = vm.uiState.value.masterAppList.first()
        vm.togglePendingChange(item, targetHidden = true)

        vm.savePendingChanges()

        val firstEvent = vm.events.first()
        assertTrue(firstEvent is SystemAppsManagerEvent.FreezeFailed)
        withTimeout(2_000L) {
            vm.uiState.first { !it.isSavingDraft && it.pendingChanges.isEmpty() }
        }
        val secondEvent = kotlinx.coroutines.withTimeoutOrNull(150L) {
            vm.events.first()
        }
        org.junit.Assert.assertNull(secondEvent)
    }

    @Test
    fun `savePendingChanges_partialSuccess_emitsFailureAndPartialSummary`() = runBlocking {
        var hiddenState = mutableMapOf("com.example.ok" to false, "com.example.fail" to false)
        val vm = createViewModel(
            installedApps = listOf(
                fakeAppInfo("com.example.ok", "Ok App", isSystem = false),
                fakeAppInfo("com.example.fail", "Fail App", isSystem = false)
            ),
            isHiddenAction = { _, pkg -> DpmExecutionResult.Success(hiddenState[pkg] ?: false, 1L, "isApplicationHidden") },
            setAction = { _, pkg, hidden ->
                if (pkg == "com.example.ok") {
                    hiddenState[pkg] = hidden
                    DpmExecutionResult.Success(true, 1L, "setApplicationHidden")
                } else {
                    DpmExecutionResult.Failure(DpmErrorType.SECURITY_EXCEPTION, "denied", 1L, "setApplicationHidden")
                }
            }
        )
        vm.loadInstalledApplicationsIfNeeded()
        val okItem = vm.uiState.value.masterAppList.first { it.packageName == "com.example.ok" }
        val failItem = vm.uiState.value.masterAppList.first { it.packageName == "com.example.fail" }
        vm.togglePendingChange(okItem, targetHidden = true)
        vm.togglePendingChange(failItem, targetHidden = true)

        vm.savePendingChanges()

        val events = mutableListOf<SystemAppsManagerEvent>()
        withTimeout(2_000L) {
            repeat(2) { events += vm.events.first() }
        }
        assertTrue(events.any { it is SystemAppsManagerEvent.FreezeFailed && it.packageName == "com.example.fail" })
        val summary = events.filterIsInstance<SystemAppsManagerEvent.DraftSaveCompleted>().single()
        assertEquals(1, summary.succeededCount)
        assertEquals(1, summary.failedCount)
    }
}
