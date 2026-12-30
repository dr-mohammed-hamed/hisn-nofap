package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Encapsulates cached parallel ward policy fetching, Hisn Plus badge syncing/loading,
 * and fallback Firestore approval counting for [AccountabilityViewModel].
 */
internal class AccountabilityWardSyncDelegate(
    private val appProvider: () -> Application,
    private val scope: CoroutineScope,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
    private val mainDispatcherProvider: () -> CoroutineDispatcher,
    private val accountabilityRepo: AccountabilityRepository,
    private val plusAccountabilityBadgeSyncer: PlusAccountabilityBadgeSyncer?,
    private val uiState: MutableStateFlow<AccountabilityUiState>,
    private val logWarn: (String, Throwable?) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private val jobsLock = Any()
    @Volatile
    private var loadWardPoliciesJob: Job? = null
    @Volatile
    private var loadPlusBadgesJob: Job? = null
    @Volatile
    private var loadPendingApprovalsJob: Job? = null
    @Volatile
    private var loadCanonicalUidsJob: Job? = null

    fun invalidateWardPolicy(wardId: String) {
        val trimmedId = wardId.trim()
        if (trimmedId.isEmpty()) return
        uiState.update { current ->
            if (trimmedId !in current.wardPolicySummaries) current
            else current.copy(wardPolicySummaries = current.wardPolicySummaries - trimmedId)
        }
    }

    fun refreshCanonicalUids(wards: List<PartnerEntity>) {
        val activeWards = wards.filter { it.status == PartnerEntity.STATUS_ACTIVE && it.id.isNotBlank() }
        synchronized(jobsLock) {
            loadCanonicalUidsJob?.cancel()
            if (activeWards.isEmpty() || !CloudSyncManager.isCloudSyncEnabled(appProvider())) {
                loadCanonicalUidsJob = null
                uiState.update { current ->
                    if (current.wardCanonicalUidById.isEmpty()) current
                    else current.copy(wardCanonicalUidById = emptyMap())
                }
                return
            }
            loadCanonicalUidsJob = scope.launch(ioDispatcherProvider()) {
                val resolved = coroutineScope {
                    activeWards.map { ward ->
                        async {
                            val uid = try {
                                resolveSafeUid(ward)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logWarn(
                                    "Failed resolving canonical UID for ward ${AiTelemetryReporter.maskIdentifier(ward.id)}",
                                    e
                                )
                                null
                            }
                            uid?.let { ward.id to it }
                        }
                    }.awaitAll().filterNotNull().toMap()
                }
                withContext(mainDispatcherProvider()) {
                    uiState.update { current ->
                        if (current.wardCanonicalUidById == resolved) current
                        else current.copy(wardCanonicalUidById = resolved)
                    }
                }
            }
        }
    }

    fun refreshWardPolicies(wards: List<PartnerEntity>, force: Boolean = false) {
        val activeWards = wards.filter { it.status == PartnerEntity.STATUS_ACTIVE && it.id.isNotBlank() }
        if (activeWards.isEmpty() || !CloudSyncManager.isCloudSyncEnabled(appProvider())) {
            synchronized(jobsLock) {
                loadWardPoliciesJob?.cancel()
                loadWardPoliciesJob = null
            }
            uiState.update {
                it.copy(
                    wardPolicySummaries = if (activeWards.isEmpty()) emptyMap()
                    else it.wardPolicySummaries.filterKeys { id -> activeWards.any { w -> w.id == id } }
                )
            }
            return
        }
        val nowMs = TrustedTimeProvider.currentTimeMillis(appProvider())
        val wardsToFetch = mutableListOf<PartnerEntity>()
        uiState.update { current ->
            wardsToFetch.clear()
            val existing = current.wardPolicySummaries
            val toFetch = if (force) activeWards else activeWards.filter { ward ->
                val summary = existing[ward.id]
                summary == null ||
                    summary.status == WardConnectionStatus.LOADING ||
                    summary.status == WardConnectionStatus.UNAVAILABLE ||
                    (nowMs - summary.fetchedAtMs) >= POLICY_CACHE_TTL_MS
            }
            wardsToFetch.addAll(toFetch)
            val activeIds = activeWards.map { it.id }.toSet()
            val pruned = existing.filterKeys { it in activeIds }.toMutableMap()
            for (ward in toFetch) {
                if (ward.id !in pruned) {
                    pruned[ward.id] = WardPolicySummary(status = WardConnectionStatus.LOADING)
                }
            }
            current.copy(wardPolicySummaries = pruned)
        }
        if (wardsToFetch.isEmpty()) {
            synchronized(jobsLock) {
                loadWardPoliciesJob?.cancel()
                loadWardPoliciesJob = null
            }
            return
        }

        val fetchSnapshot = wardsToFetch.toList()
        synchronized(jobsLock) {
            loadWardPoliciesJob?.cancel()
            loadWardPoliciesJob = scope.launch(ioDispatcherProvider()) {
                val fetchNowMs = TrustedTimeProvider.currentTimeMillis(appProvider())
                val fetched = coroutineScope {
                    fetchSnapshot.map { ward ->
                        async {
                            val trimmedId = ward.id.trim()
                            val policy = try {
                                if (!GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(trimmedId)) null
                                else accountabilityRepo.fetchWardPolicy(trimmedId)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logWarn("Failed fetching ward policy summary", e)
                                null
                            }
                            ward.id to WardPolicySummary.fromPolicy(policy, fetchNowMs)
                        }
                    }.awaitAll().toMap()
                }
                withContext(mainDispatcherProvider()) {
                    uiState.update { current ->
                        val merged = current.wardPolicySummaries.toMutableMap()
                        for ((id, summary) in fetched) {
                            if (id in merged) merged[id] = summary
                        }
                        current.copy(wardPolicySummaries = merged)
                    }
                }
            }
        }
    }

    suspend fun awaitWardPolicies() {
        while (true) {
            val job = loadWardPoliciesJob
            if (job == null || job.isCompleted) break
            job.join()
            if (loadWardPoliciesJob === job) break
        }
    }

    fun syncOwnPlusBadge() {
        val syncer = plusAccountabilityBadgeSyncer ?: return
        scope.launch(ioDispatcherProvider()) {
            try {
                syncer.syncMyBadgeIfCloudEnabled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logWarn("Failed syncing own Plus accountability badge", e)
            }
        }
    }

    fun refreshPartnerPlusBadges(wards: List<PartnerEntity>, guardians: List<PartnerEntity>) {
        val syncer = plusAccountabilityBadgeSyncer ?: return
        if (!CloudSyncManager.isCloudSyncEnabled(appProvider())) {
            synchronized(jobsLock) {
                loadPlusBadgesJob?.cancel()
                loadPlusBadgesJob = null
            }
            uiState.update {
                it.copy(isGuardianPlusBadgeVisible = false, wardPlusBadgeVisibility = emptyMap())
            }
            return
        }
        synchronized(jobsLock) {
            loadPlusBadgesJob?.cancel()
            loadPlusBadgesJob = scope.launch(ioDispatcherProvider()) {
                try {
                    val activeWards = wards.filter { it.status == PartnerEntity.STATUS_ACTIVE && it.id.isNotBlank() }
                    val activeGuardians = guardians.filter { it.status == PartnerEntity.STATUS_ACTIVE }
                    val myUid = accountabilityRepo.getCachedUid()
                        .ifBlank { FirebaseAuth.getInstance().currentUser?.uid.orEmpty() }
                        .trim()
                    val guardianBadge = if (activeGuardians.isNotEmpty() &&
                        GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(myUid)
                    ) {
                        try {
                            syncer.fetchPartnerStarVisibility(
                                myUid,
                                PlusAccountabilityBadgeSyncer.FIELD_GUARDIAN_PLUS_BADGE_VISIBLE
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logWarn("Failed loading guardian Plus badge flag", e)
                            false
                        }
                    } else {
                        false
                    }
                    val wardBadges = coroutineScope {
                        activeWards.map { ward ->
                            async {
                                val trimmedId = ward.id.trim()
                                val visible = if (GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(trimmedId)) {
                                    try {
                                        syncer.fetchPartnerStarVisibility(
                                            trimmedId,
                                            PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        logWarn(
                                            "Failed loading Plus badge flag for ward ${AiTelemetryReporter.maskIdentifier(trimmedId)}",
                                            e
                                        )
                                        false
                                    }
                                } else {
                                    false
                                }
                                ward.id to visible
                            }
                        }.awaitAll().toMap()
                    }
                    if (!CloudSyncManager.isCloudSyncEnabled(appProvider())) return@launch
                    withContext(mainDispatcherProvider()) {
                        uiState.update {
                            it.copy(isGuardianPlusBadgeVisible = guardianBadge, wardPlusBadgeVisibility = wardBadges)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logWarn("Failed loading partner Plus badge flags", e)
                }
            }
        }
    }

    fun loadPendingApprovalsFromFirestore() {
        synchronized(jobsLock) {
            loadPendingApprovalsJob?.cancel()
            if (!CloudSyncManager.isCloudSyncEnabled(appProvider())) {
                loadPendingApprovalsJob = null
                uiState.update { it.copy(pendingApprovalsCount = 0, pendingCountsByWard = emptyMap()) }
                return
            }
            loadPendingApprovalsJob = scope.launch(ioDispatcherProvider()) {
                try {
                    val activeWards = accountabilityRepo.getWards().filter { it.status == PartnerEntity.STATUS_ACTIVE }
                    val resolvedPairs = activeWards.mapNotNull { ward ->
                        try {
                            resolveSafeUid(ward)?.let { uid -> ward.id to uid }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logWarn(
                                "Failed resolving UID for ward ${AiTelemetryReporter.maskIdentifier(ward.id)}",
                                e
                            )
                            null
                        }
                    }
                    if (resolvedPairs.isEmpty()) {
                        withContext(mainDispatcherProvider()) {
                            uiState.update { it.copy(pendingApprovalsCount = 0, pendingCountsByWard = emptyMap()) }
                        }
                        return@launch
                    }
                    val canonicalMap = resolvedPairs.toMap()
                    val firestore = FirebaseFirestore.getInstance()
                    val countsByWard = coroutineScope {
                        resolvedPairs.map { (wardId, resolvedUid) ->
                            async {
                                val count = try {
                                    firestore.collection("policies").document(resolvedUid).collection("approvals")
                                        .whereEqualTo("status", "PENDING").limit(PENDING_QUERY_LIMIT).get().await().size()
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    logWarn(
                                        "Failed loading pending approvals count for ward ${AiTelemetryReporter.maskIdentifier(resolvedUid)}",
                                        e
                                    )
                                    0
                                }
                                wardId to count
                            }
                        }.awaitAll().toMap()
                    }
                    withContext(mainDispatcherProvider()) {
                        uiState.update {
                            it.copy(
                                wardCanonicalUidById = it.wardCanonicalUidById + canonicalMap,
                                pendingApprovalsCount = countsByWard.values.sum(),
                                pendingCountsByWard = countsByWard
                            )
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logError("Failed loading approvals", e)
                    withContext(mainDispatcherProvider()) {
                        uiState.update { it.copy(pendingApprovalsCount = 0, pendingCountsByWard = emptyMap()) }
                    }
                }
            }
        }
    }

    private suspend fun resolveSafeUid(ward: PartnerEntity): String? =
        accountabilityRepo.resolveActivePartnerUid(ward.id.trim(), ward.pairingCode)
            .trim()
            .takeIf { GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(it) }

    fun clear() {
        synchronized(jobsLock) {
            loadWardPoliciesJob?.cancel()
            loadWardPoliciesJob = null
            loadPlusBadgesJob?.cancel()
            loadPlusBadgesJob = null
            loadPendingApprovalsJob?.cancel()
            loadPendingApprovalsJob = null
            loadCanonicalUidsJob?.cancel()
            loadCanonicalUidsJob = null
        }
    }

    companion object {
        private const val POLICY_CACHE_TTL_MS = 60_000L
        private const val PENDING_QUERY_LIMIT = 100L
    }
}
