package com.drmohammed.antiporn.plus.domain

import android.content.ContextWrapper
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.plus.data.PlusApiClient
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.data.PlusEntitlementStore
import com.drmohammed.antiporn.plus.data.PlusInstallIdProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusAccountabilityBadgeSyncerTest {

    @Test
    fun computeEffectiveBadgeVisible_truthTable() {
        assertTrue(PlusAccountabilityBadgeSyncer.computeEffectiveBadgeVisible(isPlusActive = true, showAccountabilityStar = true))
        assertFalse(PlusAccountabilityBadgeSyncer.computeEffectiveBadgeVisible(isPlusActive = true, showAccountabilityStar = false))
        assertFalse(PlusAccountabilityBadgeSyncer.computeEffectiveBadgeVisible(isPlusActive = false, showAccountabilityStar = true))
        assertFalse(PlusAccountabilityBadgeSyncer.computeEffectiveBadgeVisible(isPlusActive = false, showAccountabilityStar = false))
    }

    @Test
    fun syncMyBadge_zeroCloudShortCircuit_performsZeroWritesAndZeroReads() = runBlocking {
        var writes = 0
        var uidChecks = 0
        val syncer = createSyncer(
            partners = listOf(
                partner("guardian_1", PartnerEntity.ROLE_GUARDIAN),
                partner("ward_1", PartnerEntity.ROLE_WARD)
            )
        ).apply {
            cloudSyncEnabledProvider = { false }
            currentUidProvider = {
                uidChecks++
                "me_uid"
            }
            isPlusActiveProvider = { true }
            showAccountabilityStarProvider = { true }
            firestoreFieldWriter = { _, _, _ -> writes++ }
        }

        syncer.syncMyBadgeIfCloudEnabled()
        val fetched = syncer.fetchPartnerStarVisibility("ward_1", PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE)

        assertEquals(0, uidChecks)
        assertEquals(0, writes)
        assertFalse(fetched)
    }

    @Test
    fun syncMyBadge_wardOnly_writesWardFieldToOwnPolicyDoc() = runBlocking {
        val writes = mutableListOf<Triple<String, String, Boolean>>()
        val syncer = createSyncer(
            partners = listOf(partner("guardian_1", PartnerEntity.ROLE_GUARDIAN))
        ).apply {
            cloudSyncEnabledProvider = { true }
            currentUidProvider = { "my_ward_uid" }
            isPlusActiveProvider = { true }
            showAccountabilityStarProvider = { true }
            firestoreFieldWriter = { docUid, field, value -> writes.add(Triple(docUid, field, value)) }
        }

        syncer.syncMyBadgeIfCloudEnabled()

        assertEquals(
            listOf(Triple("my_ward_uid", PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE, true)),
            writes
        )
    }

    @Test
    fun syncMyBadge_guardianWithMultipleWards_writesGuardianFieldToEachActiveWard() = runBlocking {
        val writes = mutableListOf<Triple<String, String, Boolean>>()
        val syncer = createSyncer(
            partners = listOf(
                partner("ward_1", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE),
                partner("ward_2", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_ACTIVE),
                partner("ward_revoked", PartnerEntity.ROLE_WARD, PartnerEntity.STATUS_REVOKED)
            )
        ).apply {
            cloudSyncEnabledProvider = { true }
            currentUidProvider = { "guardian_uid" }
            isPlusActiveProvider = { true }
            showAccountabilityStarProvider = { true }
            firestoreFieldWriter = { docUid, field, value -> writes.add(Triple(docUid, field, value)) }
        }

        syncer.syncMyBadgeIfCloudEnabled()

        assertEquals(
            listOf(
                Triple("ward_1", PlusAccountabilityBadgeSyncer.FIELD_GUARDIAN_PLUS_BADGE_VISIBLE, true),
                Triple("ward_2", PlusAccountabilityBadgeSyncer.FIELD_GUARDIAN_PLUS_BADGE_VISIBLE, true)
            ),
            writes
        )
    }

    @Test
    fun syncMyBadge_toggleOffAndExpiry_syncsFalse() = runBlocking {
        val writes = mutableListOf<Triple<String, String, Boolean>>()
        var plusActive = true
        var toggleOn = false
        val syncer = createSyncer(
            partners = listOf(
                partner("guardian_1", PartnerEntity.ROLE_GUARDIAN),
                partner("ward_1", PartnerEntity.ROLE_WARD)
            )
        ).apply {
            cloudSyncEnabledProvider = { true }
            currentUidProvider = { "dual_uid" }
            isPlusActiveProvider = { plusActive }
            showAccountabilityStarProvider = { toggleOn }
            firestoreFieldWriter = { docUid, field, value -> writes.add(Triple(docUid, field, value)) }
        }

        syncer.syncMyBadgeIfCloudEnabled()

        plusActive = false
        toggleOn = true
        syncer.syncMyBadgeIfCloudEnabled()

        assertEquals(
            listOf(
                Triple("dual_uid", PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE, false),
                Triple("ward_1", PlusAccountabilityBadgeSyncer.FIELD_GUARDIAN_PLUS_BADGE_VISIBLE, false),
                Triple("dual_uid", PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE, false),
                Triple("ward_1", PlusAccountabilityBadgeSyncer.FIELD_GUARDIAN_PLUS_BADGE_VISIBLE, false)
            ),
            writes
        )
    }

    private fun partner(
        id: String,
        role: String,
        status: String = PartnerEntity.STATUS_ACTIVE
    ) = PartnerEntity(
        id = id,
        pairingCode = "ABC123",
        displayName = id,
        role = role,
        status = status
    )

    private fun createSyncer(partners: List<PartnerEntity>): PlusAccountabilityBadgeSyncer {
        val emptyPrefs = object : android.content.SharedPreferences {
            private val emptyEditor = object : android.content.SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = this
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = this
                override fun putLong(key: String?, value: Long) = this
                override fun putFloat(key: String?, value: Float) = this
                override fun putBoolean(key: String?, value: Boolean) = this
                override fun remove(key: String?) = this
                override fun clear() = this
                override fun commit(): Boolean = true
                override fun apply() {}
            }
            override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any?>()
            override fun getString(key: String?, defValue: String?): String? = defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = defValue
            override fun getLong(key: String?, defValue: Long): Long = defValue
            override fun getFloat(key: String?, defValue: Float): Float = defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
            override fun contains(key: String?): Boolean = false
            override fun edit(): android.content.SharedPreferences.Editor = emptyEditor
            override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        val dummyContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = emptyPrefs
        }
        val fakePartnerDao = object : PartnerDao {
            override fun getAllPartnersFlow(): Flow<List<PartnerEntity>> = emptyFlow()
            override suspend fun getAllPartners(): List<PartnerEntity> = partners
            override fun getAllPartnersBlocking(): List<PartnerEntity> = partners
            override fun getPartnersByRoleFlow(role: String): Flow<List<PartnerEntity>> = emptyFlow()
            override suspend fun getPartnersByRole(role: String): List<PartnerEntity> = partners.filter { it.role == role }
            override fun getPartnersByRoleBlocking(role: String): List<PartnerEntity> = partners.filter { it.role == role }
            override suspend fun getPartnersById(id: String): List<PartnerEntity> = partners.filter { it.id == id }
            override fun getPartnersByIdBlocking(id: String): List<PartnerEntity> = partners.filter { it.id == id }
            override suspend fun getPartnerByIdAndRole(id: String, role: String): PartnerEntity? =
                partners.firstOrNull { it.id == id && it.role == role }
            override fun getPartnerByIdAndRoleBlocking(id: String, role: String): PartnerEntity? =
                partners.firstOrNull { it.id == id && it.role == role }
            override suspend fun savePartner(partner: PartnerEntity) {}
            override fun savePartnerBlocking(partner: PartnerEntity) {}
            override fun savePartnersBlocking(partners: List<PartnerEntity>) {}
            override suspend fun deletePartnerByIdAndRole(id: String, role: String): Int = 0
            override fun deletePartnerByIdAndRoleBlocking(id: String, role: String): Int = 0
            override suspend fun updatePartnerDisplayNameByRole(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
            override fun updatePartnerDisplayNameByRoleBlocking(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
        }
        val installIdProvider = PlusInstallIdProvider(dummyContext)
        val entitlementStore = PlusEntitlementStore(dummyContext, installIdProvider)
        val entitlementManager = PlusEntitlementManager(
            entitlementStore = entitlementStore,
            apiClient = PlusApiClient(installIdProvider),
            installIdProvider = installIdProvider
        )
        val appearanceStore = PlusAppearanceStore(dummyContext)
        return PlusAccountabilityBadgeSyncer(
            context = dummyContext,
            partnerDao = fakePartnerDao,
            entitlementManager = entitlementManager,
            appearanceStore = appearanceStore
        )
    }
}
