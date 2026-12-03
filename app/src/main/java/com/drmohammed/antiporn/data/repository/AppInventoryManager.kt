package com.drmohammed.antiporn.data.repository

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.drmohammed.antiporn.AdminReceiver
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Singleton repository responsible for scanning installed applications,
 * tracking their policy states (suspended, protected, curfew whitelist),
 * and synchronizing the app inventory with Firestore for guardian oversight.
 */
class AppInventoryManager internal constructor(
    context: Context,
    private val scope: CoroutineScope
) {

    private val appContext = context.applicationContext
    @Volatile private var lastSyncElapsedRealtime: Long = 0L

    /**
     * Scans installed applications on the device, filtering out core system applications,
     * and compiles their current policy enforcement states.
     */
    fun getInstalledApps(context: Context = appContext): List<InstalledAppDto> {
        val pm = context.packageManager
        val isDeviceOwner = com.drmohammed.antiporn.telemetry.SafeDpmGateway.isDeviceOwner(context)

        val policy = try {
            PolicyRepository.getInstance(context).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not obtain current policy bundle, using defaults")
            null
        }

        val customCurfewWhitelist = policy?.customCurfewWhitelistPackages ?: emptySet()
        val curfewVpnBypass = policy?.curfewVpnBypassPackages ?: emptySet()
        val customBlacklist = policy?.customBlacklistPackages ?: emptySet()
        val protectedPackages = policy?.protectedAppPackages ?: emptySet()
        val customAiScan = policy?.customAiScanPackages ?: emptySet()
        val appTimerLimits = policy?.appTimerConfig?.dailyLimitsMinutes ?: emptyMap()

        val activeLeasesByPkg = try {
            com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.getActiveLeasesSnapshot(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not snapshot active freeze leases for inventory")
            emptyMap()
        }
        val nowEpochMs = com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper.currentEpochMs(context)
        val todayKey = com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper.currentDateKey(context, nowEpochMs)
        val todayUsageByPkg = try {
            com.drmohammed.antiporn.apptimer.data.AppTimerRepository.getInstance(context)
                .getUsageForDateBlocking(todayKey)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not load today's app timer usage for inventory")
            emptyMap()
        }
        val sessionStore = com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore(context)
        val liveSession = try {
            sessionStore.getActiveSession()
        } catch (_: Exception) {
            null
        }
        val liveElapsedNow = SystemClock.elapsedRealtime()

        val installedApplications = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed retrieving installed applications")
            emptyList<ApplicationInfo>()
        }

        val launchablePackages = try {
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, 0)
            }.map { it.activityInfo.packageName }.toSet()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving launchable packages for inventory")
            emptySet()
        }

        val systemCritical = AppPolicyRegistry.getSystemCriticalPackages()
        val installedBrowsers = try {
            InstalledBrowsersCache.getInstalledBrowsers(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving installed browsers for inventory")
            emptySet()
        }

        return installedApplications
            .filter { appInfo ->
                val pkg = appInfo.packageName
                if (pkg == context.packageName || systemCritical.contains(pkg)) {
                    return@filter false
                }
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                // Include user-installed apps, updated system apps, launchable apps (e.g. Chrome, YouTube), or currently managed apps
                !isSystem || isUpdatedSystem || launchablePackages.contains(pkg) ||
                        customBlacklist.contains(pkg) || customCurfewWhitelist.contains(pkg) || protectedPackages.contains(pkg) ||
                        customAiScan.contains(pkg) || appTimerLimits.containsKey(pkg)
            }
            .map { appInfo ->
                val pkg = appInfo.packageName
                val appName = try {
                    pm.getApplicationLabel(appInfo).toString()
                } catch (e: Exception) {
                    pkg
                }

                val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                val isSystem = isSystemApp && !isUpdatedSystem

                val isDpmSuspended = if (isDeviceOwner) {
                    com.drmohammed.antiporn.telemetry.SafeDpmGateway.isPackageSuspendedBlocking(context, pkg).getOrNull() == true
                } else {
                    false
                }

                val isSuspended = isDpmSuspended || customBlacklist.contains(pkg)
                val isCurfewWhitelisted = customCurfewWhitelist.contains(pkg)
                val isCurfewVpnBypassed = curfewVpnBypass.contains(pkg)
                val isProtected = protectedPackages.contains(pkg)
                val isAiScanTarget = customAiScan.contains(pkg)
                val pkgLeases = activeLeasesByPkg[pkg].orEmpty()
                val freezeOwners = pkgLeases.map { it.ownerShieldId }.distinct()
                val freezeUntil = pkgLeases.maxOfOrNull { it.freezeEndEpochMs }
                val committedMs = todayUsageByPkg[pkg]?.usedMillis ?: 0L
                val liveDeltaMs = sessionStore.computeLiveDeltaMs(liveSession, pkg, todayKey, liveElapsedNow)
                val usedSecondsToday = ((committedMs + liveDeltaMs) / 1_000L).toInt().coerceAtLeast(0)

                InstalledAppDto(
                    packageName = pkg,
                    appName = appName,
                    isSystem = isSystem,
                    isSuspended = isSuspended,
                    isCurfewWhitelisted = isCurfewWhitelisted,
                    isCurfewVpnBypassed = isCurfewVpnBypassed,
                    isProtected = isProtected,
                    isAiScanTarget = isAiScanTarget,
                    updatedAt = System.currentTimeMillis(),
                    activeFreezeOwners = freezeOwners,
                    freezeUntilEpochMs = freezeUntil,
                    dailyUsedSecondsToday = usedSecondsToday,
                    dailyUsageDayKey = if (usedSecondsToday > 0 || appTimerLimits.containsKey(pkg)) todayKey else null,
                    isBrowser = installedBrowsers.contains(pkg)
                )
            }
    }

    /**
     * Uploads the full installed applications inventory to Firestore under `/inventories/{wardUid}`.
     * Enforces a 15-minute throttle between calls unless [force] is true.
     */
    suspend fun syncInventoryToCloud(force: Boolean = false) = withContext(Dispatchers.IO) {
        try {
            if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext) ||
                !AccountabilityRepository.getInstance(appContext).isSupervised()) {
                Timber.tag(TAG).d("Skipping inventory sync: device is not an active supervised ward or cloud sync is disabled")
                return@withContext
            }

            val now = System.currentTimeMillis()
            val elapsedNow = SystemClock.elapsedRealtime()
            if (!force && (elapsedNow - lastSyncElapsedRealtime < MIN_SYNC_INTERVAL_MS)) {
                Timber.tag(TAG).d("Skipping inventory sync: throttled (last sync ${(elapsedNow - lastSyncElapsedRealtime) / 1000}s ago)")
                return@withContext
            }

            val uid = AccountabilityRepository.getInstance(appContext).getCachedUid()
            if (uid.isBlank()) {
                Timber.tag(TAG).w("Cannot sync inventory: Cached ward UID is blank")
                return@withContext
            }

            val apps = getInstalledApps(appContext)
            val data = mapOf(
                "wardUid" to uid,
                "updatedAt" to now,
                "apps" to apps.map { it.toMap() }
            )

            val firestore = FirebaseFirestore.getInstance()
            firestore.collection("inventories").document(uid).set(data).await()
            lastSyncElapsedRealtime = elapsedNow
            Timber.tag(TAG).i("Successfully synced ${apps.size} installed apps to cloud inventory for ward $uid")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error syncing app inventory to Firestore")
        }
    }

    /**
     * Triggers asynchronous cloud synchronization of the device application inventory.
     */
    fun syncInventoryToCloudAsync(force: Boolean = false) {
        scope.launch {
            try {
                syncInventoryToCloud(force)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Background sync inventory execution failed")
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_AppInventory"
        private const val MIN_SYNC_INTERVAL_MS = 15 * 60 * 1000L // 15 minutes throttle

        @Volatile
        private var instance: AppInventoryManager? = null

        fun getInstance(context: Context): AppInventoryManager {
            return instance ?: synchronized(this) {
                instance ?: try {
                    org.koin.core.context.GlobalContext.getOrNull()?.get<AppInventoryManager>()
                } catch (t: Throwable) {
                    null
                } ?: create(context.applicationContext, resolveApplicationScope(context))
            }
        }

        fun create(context: Context, scope: CoroutineScope): AppInventoryManager {
            return AppInventoryManager(context.applicationContext, scope).also {
                instance = it
            }
        }

        fun create(context: Context): AppInventoryManager =
            create(context, resolveApplicationScope(context))

        private fun resolveApplicationScope(context: Context): CoroutineScope =
            (context.applicationContext as? AntiPornApplication)?.applicationScope
                ?: CoroutineScope(Dispatchers.IO + SupervisorJob())

        @androidx.annotation.VisibleForTesting
        fun setInstance(manager: AppInventoryManager?) {
            instance = manager
        }
    }
}
