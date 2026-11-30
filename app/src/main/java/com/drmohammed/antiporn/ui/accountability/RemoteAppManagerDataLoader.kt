package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import timber.log.Timber

/**
 * Snapshot loaded for local or remote mode before UI state aggregation.
 */
data class LoadedAppManagerSnapshot(
    val policy: DevicePolicyBundle,
    val apps: List<InstalledAppDto>,
    val activeLeasesByPkg: Map<String, List<FreezeLeaseStore.FreezeLease>> = emptyMap(),
    val todayUsageMillisByPkg: Map<String, Long> = emptyMap(),
    val todayDateKey: String? = null,
    val pendingApprovalPkgs: Set<String> = emptySet(),
    val rejectedApprovalPkgs: Set<String> = emptySet(),
    val isCurfewActiveNow: Boolean = false,
    val curfewTargetPkgs: Set<String> = emptySet()
)

sealed interface RemoteSnapshotResult {
    data class Success(val snapshot: LoadedAppManagerSnapshot) : RemoteSnapshotResult
    data class PolicyLoadFailed(val message: String?) : RemoteSnapshotResult
}

/**
 * Coordinates data fetching (local inventory/DB/leases or remote Firestore policy/inventory)
 * for [RemoteAppManagerViewModel].
 */
class RemoteAppManagerDataLoader(
    private val policyRepository: PolicyRepository,
    private val appInventoryManager: AppInventoryManager,
    private val approvalRepository: ApprovalRepository,
    private val appTimerRepository: AppTimerRepository
) {

    suspend fun loadLocalSnapshot(context: Context): LoadedAppManagerSnapshot {
        val policy = policyRepository.awaitInitialPolicy()
        val sortedApps = appInventoryManager.getInstalledApps()
            .sortedWith(compareBy({ it.appName.lowercase() }, { it.packageName }))
        val leases = runCatching { AppFreezeLeaseManager.getActiveLeasesSnapshot(context) }
            .getOrElse { emptyMap() }
        val todayKey = AppTimerDateBoundaryHelper.currentDateKey(context)
        val usageMap = buildLocalUsageMillisMap(context, todayKey)
        val approvals = runCatching { approvalRepository.getLocalPendingApprovals() }
            .getOrElse { emptyList() }
        val pending = approvals.filter { !it.isApproved && !it.isRejected }.map { it.packageName }.toSet()
        val rejected = approvals.filter { it.isRejected }.map { it.packageName }.toSet()
        val isCurfewActive = runCatching { CurfewEnforcer.isEffectiveBlockActive(context) }.getOrDefault(false)
        val curfewTargets = if (isCurfewActive) {
            runCatching { CurfewAppResolver.getCurfewTargetPackages(context) }.getOrElse { emptySet() }
        } else {
            emptySet()
        }

        return LoadedAppManagerSnapshot(
            policy = policy,
            apps = sortedApps,
            activeLeasesByPkg = leases,
            todayUsageMillisByPkg = usageMap,
            todayDateKey = todayKey,
            pendingApprovalPkgs = pending,
            rejectedApprovalPkgs = rejected,
            isCurfewActiveNow = isCurfewActive,
            curfewTargetPkgs = curfewTargets
        )
    }

    fun buildLocalUsageMillisMap(context: Context, todayKey: String): Map<String, Long> {
        val committed = runCatching {
            appTimerRepository.getUsageForDateBlocking(todayKey).mapValues { it.value.usedMillis }
        }.getOrElse { emptyMap() }.toMutableMap()

        val activeStore = AppTimerActiveSessionStore(context)
        val active = activeStore.getActiveSession()
        if (active != null && active.dayKey == todayKey) {
            val currentBoot = activeStore.resolveCurrentBootCount()
            val bootValid = active.bootCount == -1 || currentBoot == -1 || active.bootCount == currentBoot
            val elapsedNow = SystemClock.elapsedRealtime()
            if (bootValid && elapsedNow >= active.startElapsedMs) {
                val liveDelta = elapsedNow - active.startElapsedMs
                committed[active.packageName] = (committed[active.packageName] ?: 0L) + liveDelta
            }
        }
        return committed
    }

    suspend fun loadRemoteSnapshot(context: Context, wardId: String): RemoteSnapshotResult {
        val firestore = FirebaseFirestore.getInstance()
        val policySnapshot = fetchDocWithCacheFallback(firestore, "policies", wardId)
        val policyData = policySnapshot?.data
        if (policySnapshot == null || !policySnapshot.exists() || policyData == null) {
            Timber.tag(TAG).e(
                "Failed loading remote policy for ward %s (snapshot=%s, exists=%s)",
                wardId,
                policySnapshot != null,
                policySnapshot?.exists()
            )
            return RemoteSnapshotResult.PolicyLoadFailed(message = null)
        }

        val policy = DevicePolicyBundle.fromMap(policyData)
        val inventoryDoc = fetchDocWithCacheFallback(firestore, "inventories", wardId)
        val sortedApps = parseAndSortInventory(inventoryDoc, policy)
        val todayKey = AppTimerDateBoundaryHelper.currentDateKey(context)
        val curfewTargets = if (policy.wardIsCurfewActiveNow) {
            resolveRemoteCurfewTargetPackages(sortedApps, policy)
        } else {
            emptySet()
        }

        return RemoteSnapshotResult.Success(
            LoadedAppManagerSnapshot(
                policy = policy,
                apps = sortedApps,
                todayDateKey = todayKey,
                isCurfewActiveNow = policy.wardIsCurfewActiveNow,
                curfewTargetPkgs = curfewTargets
            )
        )
    }

    fun attachRemoteInventoryListener(
        wardId: String,
        onSnapshotReceived: (DocumentSnapshot) -> Unit
    ): ListenerRegistration {
        return FirebaseFirestore.getInstance()
            .collection("inventories")
            .document(wardId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Timber.tag(TAG).w(error, "Real-time inventory listener error")
                    return@addSnapshotListener
                }
                if (snapshot != null && snapshot.exists() && snapshot.data != null) {
                    onSnapshotReceived(snapshot)
                }
            }
    }

    fun parseAndSortInventory(
        inventoryDoc: DocumentSnapshot?,
        policy: DevicePolicyBundle
    ): List<InstalledAppDto> {
        val rawApps = (inventoryDoc?.get("apps") as? List<*>) ?: emptyList<Any?>()
        val parsedApps = rawApps.mapNotNull { raw ->
            @Suppress("UNCHECKED_CAST")
            (raw as? Map<String, Any?>)?.let { InstalledAppDto.fromMap(it) }
        }.filter { it.packageName.isNotBlank() }.toMutableList()

        val existingPackages = parsedApps.map { it.packageName }.toSet()
        val extraPackages = (policy.customBlacklistPackages +
            policy.customCurfewWhitelistPackages +
            policy.curfewVpnBypassPackages +
            policy.protectedAppPackages +
            policy.customAiScanPackages +
            policy.appTimerConfig.dailyLimitsMinutes.keys)
            .filter { !existingPackages.contains(it) }

        for (orphan in extraPackages) {
            parsedApps.add(
                InstalledAppDto(
                    packageName = orphan,
                    appName = orphan,
                    isSuspended = policy.customBlacklistPackages.contains(orphan),
                    isCurfewWhitelisted = policy.customCurfewWhitelistPackages.contains(orphan),
                    isCurfewVpnBypassed = policy.curfewVpnBypassPackages.contains(orphan),
                    isProtected = policy.protectedAppPackages.contains(orphan),
                    isAiScanTarget = policy.customAiScanPackages.contains(orphan) || AiExemptionRegistry.isTarget(orphan)
                )
            )
        }

        return parsedApps.sortedWith(compareBy({ it.appName.lowercase() }, { it.packageName }))
    }

    fun repairStuckApps(context: Context): Int = CurfewEnforcer.repairStuckSuspendedApps(context)

    private suspend fun fetchDocWithCacheFallback(
        firestore: FirebaseFirestore,
        collection: String,
        docId: String
    ): DocumentSnapshot? {
        return try {
            firestore.collection(collection).document(docId).get().await()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Network fetch failed for %s/%s, trying cache", collection, docId)
            try {
                firestore.collection(collection).document(docId).get(Source.CACHE).await()
            } catch (cacheEx: Exception) {
                if (cacheEx is CancellationException) throw cacheEx
                Timber.tag(TAG).w(cacheEx, "Cache fetch failed for %s/%s", collection, docId)
                null
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_AppMgrLoader"

        internal fun resolveRemoteCurfewTargetPackages(
            apps: List<InstalledAppDto>,
            policy: DevicePolicyBundle
        ): Set<String> {
            val immune = AppPolicyRegistry.getImmunePackages() + AppPolicyRegistry.getSystemCriticalPackages()
            return when (policy.curfewAppMode) {
                FortressAppMode.ALLOW_LIST -> {
                    val allowed = policy.customCurfewWhitelistPackages
                    apps.asSequence()
                        .map { it.packageName }
                        .filter { pkg -> pkg !in immune && pkg !in allowed }
                        .toSet()
                }
                FortressAppMode.BLOCK_LIST -> {
                    apps.asSequence()
                        .map { it.packageName }
                        .filter { pkg ->
                            pkg !in immune && (
                                pkg in policy.customCurfewBlacklistPackages ||
                                    pkg in policy.customBlacklistPackages ||
                                    AppPolicyRegistry.isRestrictedBrowser(pkg)
                                )
                        }
                        .toSet()
                }
            }
        }
    }
}
