package com.drmohammed.antiporn.data.repository

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.AdminReceiver
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.security.MessageDigest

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
    private val syncMutex = Mutex()
    @Volatile private var lastSyncElapsedRealtime: Long = 0L
    @Volatile private var lastSyncedUid: String? = null
    @Volatile private var lastSyncedContentHash: String? = null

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

        val fallbackHiddenPackages = try {
            com.drmohammed.antiporn.core.freeze.FallbackHiddenPackageStore.getAll(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not snapshot fallback-hidden packages for inventory")
            emptySet()
        }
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

        val hiddenStateCache = mutableMapOf<String, Boolean>()
        val fallbackHiddenLower = fallbackHiddenPackages.map { it.lowercase(java.util.Locale.ROOT) }.toSet()
        val customBlacklistLower = customBlacklist.map { it.lowercase(java.util.Locale.ROOT) }.toSet()
        val activeLeaseKeysLower = activeLeasesByPkg.keys.map { it.lowercase(java.util.Locale.ROOT) }.toSet()

        val installedApplications = try {
            val baseApps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            val basePackagesLower = baseApps.map { it.packageName.lowercase(java.util.Locale.ROOT) }.toSet()
            val managedHiddenCandidates = (fallbackHiddenPackages + customBlacklist + activeLeasesByPkg.keys)
                .filter { pkg -> pkg.isNotBlank() && pkg.lowercase(java.util.Locale.ROOT) !in basePackagesLower }
                .distinctBy { it.lowercase(java.util.Locale.ROOT) }
            if (managedHiddenCandidates.isEmpty()) {
                baseApps
            } else {
                val extraHiddenApps = managedHiddenCandidates.mapNotNull { pkg ->
                    try {
                        val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.getApplicationInfo(
                                pkg,
                                PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                        }
                        val pkgLower = pkg.lowercase(java.util.Locale.ROOT)
                        val isHiddenNow = isDeviceOwner &&
                            com.drmohammed.antiporn.telemetry.SafeDpmGateway
                                .isApplicationHiddenBlocking(context, pkg).getOrNull() == true
                        hiddenStateCache[pkgLower] = isHiddenNow
                        val isInstalled = (ai.flags and ApplicationInfo.FLAG_INSTALLED) != 0
                        if (isInstalled || (isHiddenNow && (pkgLower in fallbackHiddenLower || pkgLower in customBlacklistLower || pkgLower in activeLeaseKeysLower))) {
                            ai
                        } else {
                            null
                        }
                    } catch (_: PackageManager.NameNotFoundException) {
                        null
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed inspecting hidden candidate %s", pkg)
                        null
                    }
                }
                baseApps + extraHiddenApps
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
                val pkgLower = pkg.lowercase(java.util.Locale.ROOT)
                val isHiddenFallback = isDeviceOwner &&
                    pkgLower in fallbackHiddenLower &&
                    (hiddenStateCache[pkgLower] ?: (
                        com.drmohammed.antiporn.telemetry.SafeDpmGateway
                            .isApplicationHiddenBlocking(context, pkg).getOrNull() == true
                        ).also { hiddenStateCache[pkgLower] = it })

                val isSuspended = isDpmSuspended || isHiddenFallback || customBlacklist.contains(pkg)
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
                    isBrowser = installedBrowsers.contains(pkg),
                    isHiddenFallback = isHiddenFallback
                )
            }
    }

    /**
     * Uploads the full installed applications inventory to Firestore under `/inventories/{wardUid}`.
     * Enforces a 15-minute throttle and SHA-256 content-hash deduplication unless [force] is true.
     * When [force] is true, both the throttle and content hash are bypassed so explicit guardian
     * refresh requests always push a fresh snapshot to Firestore.
     */
    suspend fun syncInventoryToCloud(force: Boolean = false) = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            try {
                if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext) ||
                    !AccountabilityRepository.getInstance(appContext).isSupervised()) {
                    lastSyncedUid = null
                    lastSyncedContentHash = null
                    lastSyncElapsedRealtime = 0L
                    Timber.tag(TAG).d("Skipping inventory sync: device is not an active supervised ward or cloud sync is disabled")
                    return@withLock
                }

                val now = System.currentTimeMillis()
                val elapsedNow = SystemClock.elapsedRealtime()
                if (!force && lastSyncElapsedRealtime > 0L && elapsedNow >= lastSyncElapsedRealtime &&
                    (elapsedNow - lastSyncElapsedRealtime < MIN_SYNC_INTERVAL_MS)) {
                    Timber.tag(TAG).d("Skipping inventory sync: throttled (last sync ${(elapsedNow - lastSyncElapsedRealtime) / 1000}s ago)")
                    return@withLock
                }

                val uid = AccountabilityRepository.getInstance(appContext).getCachedUid()
                if (uid.isBlank()) {
                    Timber.tag(TAG).w("Cannot sync inventory: Cached ward UID is blank")
                    return@withLock
                }

                val apps = getInstalledApps(appContext)
                val contentHash = computeInventoryContentHash(uid, apps)
                if (shouldSkipInventoryUpload(
                        uid = uid,
                        contentHash = contentHash,
                        lastUid = lastSyncedUid,
                        lastHash = lastSyncedContentHash,
                        force = force
                    )
                ) {
                    Timber.tag(TAG).d("Skipping inventory sync: content unchanged (${apps.size} apps)")
                    return@withLock
                }

                val data = mapOf(
                    "wardUid" to uid,
                    "updatedAt" to now,
                    "apps" to apps.map { it.toMap() }
                )

                val firestore = FirebaseFirestore.getInstance()
                firestore.collection("inventories").document(uid).set(data).await()
                lastSyncElapsedRealtime = elapsedNow
                lastSyncedUid = uid
                lastSyncedContentHash = contentHash
                Timber.tag(TAG).i("Successfully synced ${apps.size} installed apps to cloud inventory for ward $uid")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error syncing app inventory to Firestore")
            }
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

        @VisibleForTesting
        internal fun shouldSkipInventoryUpload(
            uid: String,
            contentHash: String,
            lastUid: String?,
            lastHash: String?,
            force: Boolean
        ): Boolean {
            if (force) return false
            if (lastUid == null || lastHash == null) return false
            return lastUid == uid && lastHash == contentHash
        }

        @VisibleForTesting
        internal fun computeInventoryContentHash(uid: String, apps: List<InstalledAppDto>): String {
            val sb = StringBuilder(apps.size * 96 + 32)
            sb.append(uid).append('|')
            apps.sortedBy { it.packageName }.forEach { app ->
                sb.append(app.packageName).append('|')
                    .append(app.appName).append('|')
                    .append(app.isSystem).append('|')
                    .append(app.isSuspended).append('|')
                    .append(app.isCurfewWhitelisted).append('|')
                    .append(app.isCurfewVpnBypassed).append('|')
                    .append(app.isProtected).append('|')
                    .append(app.isAiScanTarget).append('|')
                    .append(app.activeFreezeOwners.sorted().joinToString(",")).append('|')
                    .append(app.freezeUntilEpochMs ?: 0L).append('|')
                    .append(app.dailyUsedSecondsToday).append('|')
                    .append(app.dailyUsageDayKey ?: "").append('|')
                    .append(app.isBrowser).append('\n')
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sb.toString().toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
