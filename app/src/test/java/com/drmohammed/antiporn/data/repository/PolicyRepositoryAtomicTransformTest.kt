package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PolicyRepositoryAtomicTransformTest {

    private class FakePolicyDao(initial: DevicePolicyEntity? = null) : DevicePolicyDao {
        private val flow = MutableStateFlow(initial)
        override fun getDevicePolicyFlow(): Flow<DevicePolicyEntity?> = flow
        override suspend fun getDevicePolicy(): DevicePolicyEntity? = flow.value
        override fun getDevicePolicyBlocking(): DevicePolicyEntity? = flow.value
        override suspend fun saveDevicePolicy(entity: DevicePolicyEntity) { flow.value = entity }
        override fun saveDevicePolicyBlocking(entity: DevicePolicyEntity) { flow.value = entity }
    }

    private class FakePartnerDao : PartnerDao {
        private val flow = MutableStateFlow<List<PartnerEntity>>(emptyList())
        override fun getAllPartnersFlow(): Flow<List<PartnerEntity>> = flow
        override suspend fun getAllPartners(): List<PartnerEntity> = emptyList()
        override fun getAllPartnersBlocking(): List<PartnerEntity> = emptyList()
        override fun getPartnersByRoleFlow(role: String): Flow<List<PartnerEntity>> = flow
        override suspend fun getPartnersByRole(role: String): List<PartnerEntity> = emptyList()
        override fun getPartnersByRoleBlocking(role: String): List<PartnerEntity> = emptyList()
        override suspend fun getPartnersById(id: String): List<PartnerEntity> = emptyList()
        override fun getPartnersByIdBlocking(id: String): List<PartnerEntity> = emptyList()
        override suspend fun getPartnerByIdAndRole(id: String, role: String): PartnerEntity? = null
        override fun getPartnerByIdAndRoleBlocking(id: String, role: String): PartnerEntity? = null
        override suspend fun savePartner(partner: PartnerEntity) = Unit
        override fun savePartnerBlocking(partner: PartnerEntity) = Unit
        override fun savePartnersBlocking(partners: List<PartnerEntity>) = Unit
        override suspend fun deletePartnerByIdAndRole(id: String, role: String): Int = 0
        override fun deletePartnerByIdAndRoleBlocking(id: String, role: String): Int = 0
        override suspend fun updatePartnerDisplayNameByRole(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
        override fun updatePartnerDisplayNameByRoleBlocking(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
    }

    private fun createDummyContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
    }

    @Test
    fun updateLocalPolicyWithoutEnforcing_transformPreservesConcurrentFieldsAndSyncsGateRegistry() = runBlocking {
        val seed = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            isCurfewEnabled = false,
            isSelfControlAllowed = true,
            version = 5L,
            updatedAt = 5_000L
        )
        val repo = PolicyRepository(
            context = createDummyContext(),
            policyDao = FakePolicyDao(DevicePolicyEntity.fromBundle(seed)),
            partnerDao = FakePartnerDao()
        )
        repo.awaitInitialPolicy()

        val result = repo.updateLocalPolicyWithoutEnforcing { latest ->
            latest.copy(
                breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
                breakoutUnlockAt = 99_000L,
                isSelfControlAllowed = false,
                updatedAt = 6_000L
            )
        }

        assertTrue(result.isSupervised)
        assertEquals("guardian-1", result.guardianUid)
        assertEquals(5L, result.version)
        assertEquals(DevicePolicyBundle.BREAKOUT_STATUS_PENDING, result.breakoutStatus)
        assertEquals(99_000L, result.breakoutUnlockAt)
        assertFalse(SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised)
        assertEquals(result, repo.getCurrentPolicy())
    }

    @Test
    fun updateLocalPolicyWithoutEnforcing_transformIsAtomicUnderContention() = runBlocking {
        val seed = DevicePolicyBundle.defaultPolicy().copy(version = 0L, updatedAt = 1L)
        val repo = PolicyRepository(
            context = createDummyContext(),
            policyDao = FakePolicyDao(DevicePolicyEntity.fromBundle(seed)),
            partnerDao = FakePartnerDao()
        )
        repo.awaitInitialPolicy()

        val threads = 8
        val iterationsPerThread = 50
        val executor = Executors.newFixedThreadPool(threads)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        try {
            repeat(threads) {
                executor.execute {
                    try {
                        startLatch.await()
                        repeat(iterationsPerThread) {
                            repo.updateLocalPolicyWithoutEnforcing { latest ->
                                latest.copy(
                                    version = latest.version + 1L,
                                    updatedAt = latest.updatedAt + 1L
                                )
                            }
                        }
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            assertEquals((threads * iterationsPerThread).toLong(), repo.getCurrentPolicy().version)
            assertEquals((threads * iterationsPerThread).toLong() + 1L, repo.getCurrentPolicy().updatedAt)
        } finally {
            executor.shutdownNow()
        }
    }
}
