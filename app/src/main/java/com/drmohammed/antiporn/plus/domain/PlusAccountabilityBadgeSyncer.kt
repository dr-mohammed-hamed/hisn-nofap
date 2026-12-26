package com.drmohammed.antiporn.plus.domain

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Synchronizes the caller's optional Hisn Plus accountability star flag to Firestore
 * ONLY when Cloud Sync is explicitly enabled (Zero-Cloud by Default).
 */
class PlusAccountabilityBadgeSyncer(
    private val context: Context,
    private val partnerDao: PartnerDao,
    private val entitlementManager: PlusEntitlementManager,
    private val appearanceStore: PlusAppearanceStore
) {
    private val appContext: Context = context.applicationContext ?: context
    private val syncMutex = Mutex()

    @VisibleForTesting
    internal var cloudSyncEnabledProvider: (Context) -> Boolean = {
        CloudSyncManager.isCloudSyncEnabled(it)
    }

    @VisibleForTesting
    internal var currentUidProvider: () -> String? = {
        runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()
    }

    @VisibleForTesting
    internal var isPlusActiveProvider: () -> Boolean = {
        entitlementManager.isPlusActiveNow()
    }

    @VisibleForTesting
    internal var showAccountabilityStarProvider: () -> Boolean = {
        appearanceStore.currentPrefs().showAccountabilityStar
    }

    @VisibleForTesting
    internal var firestoreFieldWriter: suspend (policyDocUid: String, fieldName: String, value: Boolean) -> Unit =
        { policyDocUid, fieldName, value ->
            FirebaseFirestore.getInstance()
                .collection(COLLECTION_POLICIES)
                .document(policyDocUid)
                .update(mapOf(fieldName to value))
                .await()
        }

    @VisibleForTesting
    internal var firestoreFieldReader: suspend (policyDocUid: String, fieldName: String) -> Boolean =
        { policyDocUid, fieldName ->
            val snapshot = FirebaseFirestore.getInstance()
                .collection(COLLECTION_POLICIES)
                .document(policyDocUid)
                .get()
                .await()
            snapshot.getBoolean(fieldName) == true
        }

    /**
     * Pushes `wardPlusBadgeVisible` (if supervising relationship exists as ward) and
     * `guardianPlusBadgeVisible` (for each active ward doc if acting as guardian).
     * Short-circuits immediately with zero Firebase calls when Cloud Sync is disabled.
     */
    suspend fun syncMyBadgeIfCloudEnabled() = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            if (!cloudSyncEnabledProvider(appContext)) return@withLock
            val myUid = currentUidProvider()?.takeIf { it.isNotBlank() } ?: return@withLock

            val effectiveVisible = computeEffectiveBadgeVisible(
                isPlusActive = isPlusActiveProvider(),
                showAccountabilityStar = showAccountabilityStarProvider()
            )

            val activePartners = try {
                partnerDao.getAllPartners().filter { it.status == PartnerEntity.STATUS_ACTIVE }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Failed reading active partners for Plus badge sync")
                return@withLock
            }

            if (activePartners.any { it.role == PartnerEntity.ROLE_GUARDIAN }) {
                writeBadgeSafely(myUid, FIELD_WARD_PLUS_BADGE_VISIBLE, effectiveVisible)
            }

            activePartners
                .filter { it.role == PartnerEntity.ROLE_WARD && it.id.isNotBlank() }
                .forEach { ward ->
                    writeBadgeSafely(ward.id, FIELD_GUARDIAN_PLUS_BADGE_VISIBLE, effectiveVisible)
                }
        }
    }

    /**
     * Reads a partner's Plus star visibility flag from `/policies/{policyDocUid}`.
     * Returns `false` immediately when Cloud Sync is disabled.
     */
    suspend fun fetchPartnerStarVisibility(policyDocUid: String, fieldName: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!cloudSyncEnabledProvider(appContext)) return@withContext false
            if (policyDocUid.isBlank() || fieldName.isBlank()) return@withContext false
            try {
                firestoreFieldReader(policyDocUid, fieldName)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Failed reading %s from policy doc", fieldName)
                false
            }
        }

    private suspend fun writeBadgeSafely(policyDocUid: String, fieldName: String, value: Boolean) {
        try {
            firestoreFieldWriter(policyDocUid, fieldName, value)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed writing %s=%s to policy doc", fieldName, value)
        }
    }

    companion object {
        private const val TAG = "PlusBadgeSyncer"
        const val COLLECTION_POLICIES = "policies"
        const val FIELD_WARD_PLUS_BADGE_VISIBLE = "wardPlusBadgeVisible"
        const val FIELD_GUARDIAN_PLUS_BADGE_VISIBLE = "guardianPlusBadgeVisible"

        fun computeEffectiveBadgeVisible(
            isPlusActive: Boolean,
            showAccountabilityStar: Boolean
        ): Boolean = isPlusActive && showAccountabilityStar
    }
}
