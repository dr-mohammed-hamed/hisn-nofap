package com.drmohammed.antiporn.provisioning.ui

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.telemetry.DpmErrorType
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

enum class SystemAppFreezeSource {
    ACTIVE, DPM_HIDDEN, SYSTEM_DISABLED
}

data class SystemAppItem(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val isHidden: Boolean,
    val isSelfApp: Boolean,
    val isCritical: Boolean,
    val freezeSource: SystemAppFreezeSource = if (isHidden) SystemAppFreezeSource.DPM_HIDDEN else SystemAppFreezeSource.ACTIVE
)

enum class SystemAppsFilterMode {
    ALL, SYSTEM, FROZEN
}

data class SystemAppsManagerUiState(
    val masterAppList: List<SystemAppItem> = emptyList(),
    val filteredApps: List<SystemAppItem> = emptyList(),
    val currentFilterMode: SystemAppsFilterMode = SystemAppsFilterMode.ALL,
    val currentSearchQuery: String = "",
    val showCriticalPackages: Boolean = false,
    val pendingChanges: Map<String, Boolean> = emptyMap(),
    val isSavingDraft: Boolean = false,
    val inFlightPackages: Set<String> = emptySet(),
    val isLoading: Boolean = true,
    val totalCount: Int = 0,
    val systemCount: Int = 0,
    val frozenCount: Int = 0
)

sealed class SystemAppsManagerEvent {
    data class FreezeSuccess(val appLabel: String, val isFrozen: Boolean) : SystemAppsManagerEvent()
    data class FreezeFailed(val packageName: String, val errorResId: Int) : SystemAppsManagerEvent()
    data class DraftSaveCompleted(val succeededCount: Int, val failedCount: Int) : SystemAppsManagerEvent()
}

/**
 * ViewModel managing installed system/user app list, filter/search state,
 * and Device Owner hide/unhide operations across configuration changes.
 */
class SystemAppsManagerViewModel(
    application: Application
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var setApplicationHiddenAction: suspend (Context, String, Boolean) -> DpmExecutionResult<Boolean> =
        { ctx, pkg, hidden -> SafeDpmGateway.setApplicationHidden(ctx, pkg, hidden) }

    @VisibleForTesting
    internal var enableSystemAppAction: suspend (Context, String) -> DpmExecutionResult<Unit> =
        { ctx, pkg -> SafeDpmGateway.enableSystemApp(ctx, pkg) }

    @VisibleForTesting
    internal var isApplicationHiddenAction: suspend (Context, String) -> DpmExecutionResult<Boolean> =
        { ctx, pkg -> SafeDpmGateway.isApplicationHidden(ctx, pkg) }

    @VisibleForTesting
    internal var isDeviceOwnerCheck: (Context) -> Boolean = { ctx ->
        SafeDpmGateway.isDeviceOwner(ctx)
    }

    @VisibleForTesting
    internal var queryInstalledAppsAction: (Context) -> List<ApplicationInfo> = { ctx ->
        queryAllInstalledApplications(ctx.packageManager)
    }

    @VisibleForTesting
    internal var loadAppLabelAction: (Context, ApplicationInfo, String) -> String = { ctx, appInfo, pkgName ->
        try {
            appInfo.loadLabel(ctx.packageManager).toString()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed loading label for %s", pkgName)
            pkgName
        }
    }

    @VisibleForTesting
    internal var isSystemAppUninstalledOrDisabledAction: (Context, String) -> Boolean = { ctx, pkgName ->
        runCatching {
            val pm = ctx.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(
                    pkgName,
                    PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkgName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }
            !appInfo.enabled || (appInfo.flags and ApplicationInfo.FLAG_INSTALLED) == 0
        }.getOrDefault(false)
    }

    private val _uiState = MutableStateFlow(SystemAppsManagerUiState())
    val uiState: StateFlow<SystemAppsManagerUiState> = _uiState.asStateFlow()

    private val _events = Channel<SystemAppsManagerEvent>(Channel.BUFFERED)
    val events: Flow<SystemAppsManagerEvent> = _events.receiveAsFlow()

    private var isInitialized = false

    fun loadInstalledApplicationsIfNeeded() {
        if (isInitialized) return
        isInitialized = true
        loadInstalledApplications()
    }

    private fun resolveFreezeSource(
        isDpmHidden: Boolean,
        isSystemUninstalledOrDisabled: Boolean
    ): SystemAppFreezeSource = when {
        isDpmHidden -> SystemAppFreezeSource.DPM_HIDDEN
        isSystemUninstalledOrDisabled -> SystemAppFreezeSource.SYSTEM_DISABLED
        else -> SystemAppFreezeSource.ACTIVE
    }

    fun refreshHiddenStates() {
        if (!isInitialized || _uiState.value.isLoading || _uiState.value.isSavingDraft) return
        val context = getApplication<Application>()
        viewModelScope.launch(ioDispatcher) {
            try {
                val isDeviceOwner = isDeviceOwnerCheck(context)
                val currentList = _uiState.value.masterAppList
                val inFlight = _uiState.value.inFlightPackages
                val updated = currentList.map { item ->
                    if (inFlight.contains(item.packageName)) {
                        item
                    } else {
                        val isDpmHidden = if (isDeviceOwner) {
                            isApplicationHiddenAction(context, item.packageName).getOrNull() ?: false
                        } else {
                            false
                        }
                        val isSystemUninstalledOrDisabled = item.isSystem &&
                            isSystemAppUninstalledOrDisabledAction(context, item.packageName)
                        val hidden = isDpmHidden || isSystemUninstalledOrDisabled
                        val freezeSource = resolveFreezeSource(isDpmHidden, isSystemUninstalledOrDisabled)
                        if (hidden != item.isHidden || freezeSource != item.freezeSource) {
                            item.copy(isHidden = hidden, freezeSource = freezeSource)
                        } else {
                            item
                        }
                    }
                }
                if (updated != currentList) {
                    _uiState.update { current ->
                        if (current.isSavingDraft) {
                            current
                        } else {
                            buildUpdatedState(current = current, masterList = updated)
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed refreshing hidden states")
            }
        }
    }

    fun loadInstalledApplications() {
        _uiState.update { it.copy(isLoading = true) }
        val context = getApplication<Application>()
        val selfPackage = context.packageName

        viewModelScope.launch(ioDispatcher) {
            try {
                val isDeviceOwner = isDeviceOwnerCheck(context)

                val installedApps = queryInstalledAppsAction(context)
                val items = mutableListOf<SystemAppItem>()

                for (appInfo in installedApps) {
                    val pkgName = appInfo.packageName ?: continue
                    val label = loadAppLabelAction(context, appInfo, pkgName)
                    val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val isDpmHidden = if (isDeviceOwner) {
                        isApplicationHiddenAction(context, pkgName).getOrNull() ?: false
                    } else {
                        false
                    }
                    val isSystemUninstalledOrDisabled = isSystem &&
                        (!appInfo.enabled || (appInfo.flags and ApplicationInfo.FLAG_INSTALLED) == 0)
                    val isHidden = isDpmHidden || isSystemUninstalledOrDisabled
                    val freezeSource = resolveFreezeSource(isDpmHidden, isSystemUninstalledOrDisabled)
                    items.add(
                        SystemAppItem(
                            packageName = pkgName,
                            label = label,
                            isSystem = isSystem,
                            isHidden = isHidden,
                            isSelfApp = pkgName == selfPackage,
                            isCritical = CRITICAL_SYSTEM_PACKAGES.contains(pkgName),
                            freezeSource = freezeSource
                        )
                    )
                }

                items.sortWith(compareBy({ it.isSelfApp }, { !it.isSystem }, { it.label.lowercase(Locale.ROOT) }))

                _uiState.update { current ->
                    buildUpdatedState(
                        current = current.copy(isLoading = false),
                        masterList = items
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed loading installed applications")
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun setSearchQuery(query: String) {
        val trimmed = query.trim()
        _uiState.update { current ->
            if (current.currentSearchQuery == trimmed) {
                current
            } else {
                buildUpdatedState(
                    current = current.copy(currentSearchQuery = trimmed),
                    masterList = current.masterAppList
                )
            }
        }
    }

    fun setFilterMode(mode: SystemAppsFilterMode) {
        _uiState.update { current ->
            if (current.currentFilterMode == mode) {
                current
            } else {
                buildUpdatedState(
                    current = current.copy(currentFilterMode = mode),
                    masterList = current.masterAppList
                )
            }
        }
    }

    fun setShowCriticalPackages(show: Boolean) {
        _uiState.update { current ->
            if (current.showCriticalPackages == show) {
                current
            } else {
                buildUpdatedState(
                    current = current.copy(showCriticalPackages = show),
                    masterList = current.masterAppList
                )
            }
        }
    }

    fun togglePendingChange(item: SystemAppItem, targetHidden: Boolean) {
        if (item.isSelfApp || _uiState.value.isSavingDraft) return
        _uiState.update { current ->
            val latest = current.masterAppList.firstOrNull { it.packageName == item.packageName }
                ?: return@update current
            if (latest.isSelfApp) return@update current
            val updatedPending = current.pendingChanges.toMutableMap()
            if (targetHidden == latest.isHidden) {
                updatedPending.remove(item.packageName)
            } else {
                updatedPending[item.packageName] = targetHidden
            }
            buildUpdatedState(
                current = current.copy(pendingChanges = updatedPending),
                masterList = current.masterAppList
            )
        }
    }

    fun discardPendingChanges() {
        if (_uiState.value.isSavingDraft) return
        _uiState.update { current ->
            if (current.pendingChanges.isEmpty()) {
                current
            } else {
                buildUpdatedState(
                    current = current.copy(pendingChanges = emptyMap()),
                    masterList = current.masterAppList
                )
            }
        }
    }

    fun savePendingChanges() {
        val snapshot = _uiState.value.pendingChanges.entries.toList()
        if (snapshot.isEmpty() || _uiState.value.isSavingDraft) return
        val appContext = getApplication<Application>()

        _uiState.update { it.copy(isSavingDraft = true) }

        viewModelScope.launch(ioDispatcher) {
            var succeeded = 0
            var failed = 0
            try {
                for ((pkg, targetHidden) in snapshot) {
                    val item = _uiState.value.masterAppList.firstOrNull { it.packageName == pkg }
                    if (item == null || item.isSelfApp) {
                        _uiState.update { current ->
                            buildUpdatedState(
                                current = current.copy(pendingChanges = current.pendingChanges - pkg),
                                masterList = current.masterAppList
                            )
                        }
                        continue
                    }
                    if (item.isHidden == targetHidden) {
                        _uiState.update { current ->
                            buildUpdatedState(
                                current = current.copy(pendingChanges = current.pendingChanges - pkg),
                                masterList = current.masterAppList
                            )
                        }
                        continue
                    }
                    _uiState.update { it.copy(inFlightPackages = it.inFlightPackages + pkg) }
                    try {
                        val appliedErrorRes = applySingleFreezeChange(appContext, item, targetHidden)
                        if (appliedErrorRes == null) {
                            succeeded++
                            _uiState.update { current ->
                                val updatedMaster = current.masterAppList.map { existing ->
                                    if (existing.packageName == pkg) {
                                        existing.copy(
                                            isHidden = targetHidden,
                                            freezeSource = if (targetHidden) SystemAppFreezeSource.DPM_HIDDEN else SystemAppFreezeSource.ACTIVE
                                        )
                                    } else {
                                        existing
                                    }
                                }
                                buildUpdatedState(
                                    current = current.copy(pendingChanges = current.pendingChanges - pkg),
                                    masterList = updatedMaster
                                )
                            }
                        } else {
                            failed++
                            _uiState.update { current ->
                                buildUpdatedState(
                                    current = current.copy(pendingChanges = current.pendingChanges - pkg),
                                    masterList = current.masterAppList
                                )
                            }
                            _events.send(
                                SystemAppsManagerEvent.FreezeFailed(
                                    packageName = pkg,
                                    errorResId = appliedErrorRes
                                )
                            )
                        }
                    } finally {
                        _uiState.update { it.copy(inFlightPackages = it.inFlightPackages - pkg) }
                    }
                }
                if (succeeded > 0) {
                    _events.send(SystemAppsManagerEvent.DraftSaveCompleted(succeeded, failed))
                }
            } finally {
                _uiState.update { it.copy(isSavingDraft = false) }
            }
        }
    }

    private suspend fun applySingleFreezeChange(
        appContext: Context,
        item: SystemAppItem,
        targetHidden: Boolean
    ): Int? {
        return try {
            val (enableResult, setResult, verification) = withContext(NonCancellable) {
                val enable = if (!targetHidden && item.isSystem) {
                    enableSystemAppAction(appContext, item.packageName)
                } else {
                    null
                }
                val set = setApplicationHiddenAction(appContext, item.packageName, targetHidden)
                val verify = isApplicationHiddenAction(appContext, item.packageName)
                Triple(enable, set, verify)
            }
            val actuallyHidden = verification.getOrNull()
            val enableSucceeded = enableResult == null || enableResult.isSuccess
            if (enableSucceeded && setResult.isSuccess && verification.isSuccess && actuallyHidden == targetHidden) {
                if (!targetHidden) {
                    com.drmohammed.antiporn.core.freeze.FallbackHiddenPackageStore.remove(appContext, item.packageName)
                    val activePolicy = runCatching {
                        com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appContext).getCurrentPolicy()
                    }.getOrNull()
                    val isStillBlacklisted = activePolicy?.customBlacklistPackages
                        ?.any { it.equals(item.packageName, ignoreCase = true) } == true
                    val hasTempFreeze = runCatching {
                        com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard
                            .hasActiveTemporaryFreeze(appContext, item.packageName)
                    }.getOrDefault(false)
                    if (isStillBlacklisted || hasTempFreeze) {
                        Timber.tag(TAG).w(
                            "Manually unhid %s while still frozen by policy (blacklisted=%b, tempFreeze=%b); next enforcement may re-hide it",
                            item.packageName,
                            isStillBlacklisted,
                            hasTempFreeze
                        )
                    }
                }
                null
            } else {
                if (enableResult is DpmExecutionResult.Failure) {
                    mapDpmFailureToErrorRes(targetHidden, enableResult, isVerificationRead = false)
                } else {
                    resolveOperationErrorResId(targetHidden, setResult, verification)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed toggling freeze state for %s", item.packageName)
            if (targetHidden) R.string.toast_freeze_failed_error
            else R.string.toast_unfreeze_failed_error
        }
    }

    fun executeFreezeChange(item: SystemAppItem, targetHidden: Boolean) {
        if (_uiState.value.inFlightPackages.contains(item.packageName)) return
        val appContext = getApplication<Application>()

        _uiState.update { it.copy(inFlightPackages = it.inFlightPackages + item.packageName) }

        viewModelScope.launch(ioDispatcher) {
            try {
                val errorResId = applySingleFreezeChange(appContext, item, targetHidden)
                if (errorResId == null) {
                    _uiState.update { current ->
                        val updatedMaster = current.masterAppList.map { existing ->
                            if (existing.packageName == item.packageName) {
                                existing.copy(
                                    isHidden = targetHidden,
                                    freezeSource = if (targetHidden) SystemAppFreezeSource.DPM_HIDDEN else SystemAppFreezeSource.ACTIVE
                                )
                            } else {
                                existing
                            }
                        }
                        buildUpdatedState(current = current, masterList = updatedMaster)
                    }
                    _events.send(SystemAppsManagerEvent.FreezeSuccess(item.label, targetHidden))
                } else {
                    _events.send(
                        SystemAppsManagerEvent.FreezeFailed(
                            packageName = item.packageName,
                            errorResId = errorResId
                        )
                    )
                }
            } finally {
                _uiState.update { it.copy(inFlightPackages = it.inFlightPackages - item.packageName) }
            }
        }
    }

    @VisibleForTesting
    internal fun resolveOperationErrorResId(
        targetHidden: Boolean,
        setResult: DpmExecutionResult<Boolean>,
        verification: DpmExecutionResult<Boolean>
    ): Int {
        if (setResult is DpmExecutionResult.Failure) {
            return mapDpmFailureToErrorRes(targetHidden, setResult, isVerificationRead = false)
        }
        if (verification is DpmExecutionResult.Failure) {
            return mapDpmFailureToErrorRes(targetHidden, verification, isVerificationRead = true)
        }
        return if (targetHidden) R.string.toast_freeze_protected_error
        else R.string.toast_unfreeze_failed_error
    }

    private fun mapDpmFailureToErrorRes(
        targetHidden: Boolean,
        failure: DpmExecutionResult.Failure,
        isVerificationRead: Boolean
    ): Int {
        val msg = failure.message
        if (failure.errorType == DpmErrorType.NOT_DEVICE_OWNER) {
            return R.string.toast_app_op_not_device_owner
        }
        if (msg.contains("NameNotFoundException", ignoreCase = true) ||
            msg.contains("not found", ignoreCase = true) ||
            msg.contains("Unknown package", ignoreCase = true)
        ) {
            return R.string.toast_app_op_package_not_found
        }
        if (isVerificationRead) {
            return R.string.toast_app_op_verify_read_error
        }
        return when (failure.errorType) {
            DpmErrorType.SECURITY_EXCEPTION,
            DpmErrorType.INVALID_ARGUMENT ->
                if (targetHidden) R.string.toast_freeze_protected_error
                else R.string.toast_unfreeze_failed_error
            else ->
                if (targetHidden) R.string.toast_freeze_failed_error
                else R.string.toast_unfreeze_failed_error
        }
    }

    private fun buildUpdatedState(
        current: SystemAppsManagerUiState,
        masterList: List<SystemAppItem>
    ): SystemAppsManagerUiState {
        val query = current.currentSearchQuery.lowercase(Locale.ROOT)
        val visibleScope = masterList.filter { item ->
            current.showCriticalPackages ||
                !item.isCritical ||
                item.isHidden ||
                item.packageName in current.pendingChanges
        }
        val filtered = visibleScope.filter { item ->
            val matchesFilter = when (current.currentFilterMode) {
                SystemAppsFilterMode.ALL -> true
                SystemAppsFilterMode.SYSTEM -> item.isSystem
                SystemAppsFilterMode.FROZEN -> item.isHidden
            }
            val matchesSearch = if (query.isBlank()) {
                true
            } else {
                item.label.lowercase(Locale.ROOT).contains(query) ||
                    item.packageName.lowercase(Locale.ROOT).contains(query)
            }
            matchesFilter && matchesSearch
        }

        return current.copy(
            masterAppList = masterList,
            filteredApps = filtered,
            totalCount = visibleScope.size,
            systemCount = visibleScope.count { it.isSystem },
            frozenCount = visibleScope.count { it.isHidden }
        )
    }

    @SuppressLint("QueryPermissionsNeeded")
    private fun queryAllInstalledApplications(pm: PackageManager): List<ApplicationInfo> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(
                    PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to query installed applications")
            emptyList()
        }
    }

    companion object {
        private const val TAG = "AntiPorn_SystemAppsVM"

        /**
         * Standard AOSP core system packages that require explicit user warning before freezing
         * to prevent device bootloops or SystemUI black screens.
         */
        private val CRITICAL_SYSTEM_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.providers.settings",
            "com.google.android.packageinstaller",
            "com.google.android.gms",
            "com.android.vending",
            "com.android.phone",
            "com.google.android.dialer",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher3",
            "com.sec.android.app.launcher",
            "com.miui.home",
            "com.oppo.launcher",
            "com.android.launcher",
            "com.oplus.launcher",
            "com.realme.launcher",
            "net.oneplus.launcher",
            "com.oplus.screenshot",
            "com.coloros.screenshot",
            "com.android.providers.media.module",
            "com.google.android.providers.media.module"
        )
    }
}
