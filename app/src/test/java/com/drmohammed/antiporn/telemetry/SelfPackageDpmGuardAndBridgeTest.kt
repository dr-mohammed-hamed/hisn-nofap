package com.drmohammed.antiporn.telemetry

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseConstraintHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfPackageDpmGuardAndBridgeTest {

    private val selfPkg = "com.drmohammed.antiporn"

    private fun fakeContext(pkg: String = selfPkg): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = pkg
        override fun getSystemService(name: String): Any? = null
    }

    @After
    fun tearDown() {
        AppFreezeLeaseManager.dpmSuspendOverride = null
    }

    @Test
    fun suspendOverloads_blockSelfSuspendAndHide_andAllowUnsuspendAndUnhide() = runBlocking {
        val executed = mutableListOf<Pair<String, String?>>()
        val bridge = object : SafeDpmPackageBridge {
            override suspend fun <T> execute(
                context: Context,
                tag: String,
                actionName: String,
                metadata: String?,
                requireDeviceOwner: Boolean,
                recordSuccess: Boolean,
                action: (DevicePolicyManager, ComponentName) -> T
            ): DpmExecutionResult<T> = executeBlocking(
                context, tag, actionName, metadata, requireDeviceOwner, recordSuccess, action
            )

            @Suppress("UNCHECKED_CAST")
            override fun <T> executeBlocking(
                context: Context,
                tag: String,
                actionName: String,
                metadata: String?,
                requireDeviceOwner: Boolean,
                recordSuccess: Boolean,
                action: (DevicePolicyManager, ComponentName) -> T
            ): DpmExecutionResult<T> {
                executed.add(actionName to metadata)
                val value: Any = when (actionName) {
                    "setPackagesSuspended", "setPackagesSuspendedBlocking" -> emptyArray<String>()
                    else -> true
                }
                return DpmExecutionResult.Success(value as T, 1L, actionName)
            }
        }
        val ctx = fakeContext()

        assertFalse(bridge.setPackagesSuspended(ctx, arrayOf(selfPkg, selfPkg), true).isSuccess)
        assertFalse(bridge.setApplicationHidden(ctx, selfPkg, true).isSuccess)
        assertFalse(bridge.setPackageSuspendedWithMessage(ctx, selfPkg, "blocked").isSuccess)
        assertTrue(executed.isEmpty())

        val mixed = bridge.setPackagesSuspended(ctx, arrayOf("com.example.a", selfPkg), true)
        assertTrue(mixed.isSuccess)
        assertEquals(listOf(selfPkg), mixed.getOrNull()?.toList())

        val empty = bridge.setPackagesSuspended(ctx, emptyArray(), true)
        assertTrue(empty.isSuccess)
        assertEquals("setPackagesSuspended" to "suspended=true, count=0", executed.last())

        assertTrue(bridge.setPackagesSuspended(ctx, arrayOf(selfPkg), false).isSuccess)
        assertTrue(bridge.setApplicationHidden(ctx, selfPkg, false).isSuccess)
    }

    @Test
    fun mixedBatchFailure_propagatesFailureWithoutMergingSelf() {
        val bridge = object : SafeDpmPackageBridge {
            override suspend fun <T> execute(
                context: Context,
                tag: String,
                actionName: String,
                metadata: String?,
                requireDeviceOwner: Boolean,
                recordSuccess: Boolean,
                action: (DevicePolicyManager, ComponentName) -> T
            ): DpmExecutionResult<T> = executeBlocking(
                context, tag, actionName, metadata, requireDeviceOwner, recordSuccess, action
            )

            override fun <T> executeBlocking(
                context: Context,
                tag: String,
                actionName: String,
                metadata: String?,
                requireDeviceOwner: Boolean,
                recordSuccess: Boolean,
                action: (DevicePolicyManager, ComponentName) -> T
            ): DpmExecutionResult<T> = DpmExecutionResult.Failure(
                DpmErrorType.EXECUTION_FAILED,
                "OEM rejected",
                1L,
                actionName
            )
        }

        val res = bridge.setPackagesSuspendedBlocking(fakeContext(), arrayOf("com.example.a", selfPkg), true)
        assertFalse(res.isSuccess)
        assertEquals(DpmErrorType.EXECUTION_FAILED, (res as DpmExecutionResult.Failure).errorType)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun mergeBlockedSelfResult_handlesNullDataSafelyWithoutNpe() {
        fun <T> erasedNull(): T = null as T
        val nullSuccess = DpmExecutionResult.Success(erasedNull<Array<String>>(), 1L, "setPackagesSuspended")
        val merged = SelfPackageDpmGuard.mergeBlockedSelfResult(nullSuccess, selfPkg)
        assertTrue(merged is DpmExecutionResult.Success)
        assertEquals(listOf(selfPkg), merged.getOrNull()?.toList())
    }

    @Test
    fun brandingBridge_getShortSupportMessageAndSetterRecordSuccessDefaults() {
        val capturedRecordSuccess = mutableMapOf<String, Boolean>()
        val bridge = object : SafeDpmBrandingBridge {
            override suspend fun <T> execute(
                context: Context,
                tag: String,
                actionName: String,
                metadata: String?,
                requireDeviceOwner: Boolean,
                recordSuccess: Boolean,
                action: (DevicePolicyManager, ComponentName) -> T
            ): DpmExecutionResult<T> = executeBlocking(
                context, tag, actionName, metadata, requireDeviceOwner, recordSuccess, action
            )

            @Suppress("UNCHECKED_CAST")
            override fun <T> executeBlocking(
                context: Context,
                tag: String,
                actionName: String,
                metadata: String?,
                requireDeviceOwner: Boolean,
                recordSuccess: Boolean,
                action: (DevicePolicyManager, ComponentName) -> T
            ): DpmExecutionResult<T> {
                capturedRecordSuccess[actionName] = recordSuccess
                val value: Any? = if (actionName == "getShortSupportMessageBlocking") "Hisn Support" else Unit
                return DpmExecutionResult.Success(value as T, 1L, actionName)
            }
        }
        val ctx = fakeContext()

        val shortMsg = bridge.getShortSupportMessageBlocking(ctx)
        assertEquals("Hisn Support", shortMsg.getOrNull())
        bridge.setOrganizationNameBlocking(ctx, "Hisn")
        bridge.setDeviceOwnerLockScreenInfoBlocking(ctx, "Protected")
        bridge.setShortSupportMessageBlocking(ctx, "Support")
        bridge.setLongSupportMessageBlocking(ctx, "Long support")

        assertTrue(capturedRecordSuccess.values.all { !it })
        assertEquals(5, capturedRecordSuccess.size)
    }

    @Test
    fun freezeLeaseConstraintHelper_refusesSelfSuspendEvenWithOverride() {
        var overrideCalled = false
        AppFreezeLeaseManager.dpmSuspendOverride = { _, _, _ ->
            overrideCalled = true
            true
        }

        val blocked = FreezeLeaseConstraintHelper.suspendPackage(fakeContext(), selfPkg, true)
        assertFalse(blocked)
        assertFalse(overrideCalled)
    }
}
