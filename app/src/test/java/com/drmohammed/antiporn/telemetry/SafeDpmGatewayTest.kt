package com.drmohammed.antiporn.telemetry

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure JVM hardening tests verifying [SafeDpmGateway] strictly enforces Device Owner only
 * (never Profile Owner) and fails closed on missing services or exceptions.
 */
class SafeDpmGatewayTest {

    @Test
    fun isDeviceOwner_failsClosedWhenServiceMissing() {
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? = null
        }

        assertFalse(SafeDpmGateway.isDeviceOwner(ctx))
        assertFalse(SafeDpmGateway.isAdminActive(ctx))
    }

    @Test
    fun isDeviceOwner_failsClosedWhenGetSystemServiceThrows() {
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? {
                throw SecurityException("DPM binder denied")
            }
        }

        assertFalse(SafeDpmGateway.isDeviceOwner(ctx))
        assertFalse(SafeDpmGateway.isAdminActive(ctx))
    }

    @Test
    fun executeBlocking_failsClosedWhenDpmServiceUnavailable() {
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? = null
        }

        val result = SafeDpmGateway.executeBlocking(
            context = ctx,
            tag = BlackBoxRecorder.TAG_DPM,
            actionName = "testDoOnlyAction",
            metadata = null,
            requireDeviceOwner = true,
            recordSuccess = false
        ) { _, _ -> true }

        assertTrue(result is DpmExecutionResult.Failure)
        assertEquals(DpmErrorType.DPM_SERVICE_UNAVAILABLE, (result as DpmExecutionResult.Failure).errorType)
    }

    @Test
    fun d01Contract_noProfileOwnerFallbackRemainsInGatewayTeardownOrBranding() {
        val repoRoot = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
            .firstOrNull { File(it, "app/src/main/java").isDirectory }
            ?: error("Could not locate repository root")

        val files = listOf(
            "app/src/main/java/com/drmohammed/antiporn/telemetry/SafeDpmGateway.kt",
            "app/src/main/java/com/drmohammed/antiporn/core/engine/DeviceOwnerTeardownManager.kt",
            "app/src/main/java/com/drmohammed/antiporn/core/engine/DeviceOwnerBrandingManager.kt"
        )
        for (relPath in files) {
            val content = File(repoRoot, relPath).readText()
            assertFalse("$relPath must not call isProfileOwnerApp", content.contains("isProfileOwnerApp"))
            assertFalse("$relPath must not call clearProfileOwner", content.contains("clearProfileOwner"))
        }

        val adminReceiver = File(
            repoRoot,
            "app/src/main/java/com/drmohammed/antiporn/AdminReceiver.kt"
        ).readText()
        assertTrue(
            "AdminReceiver.onProfileProvisioningComplete must verify isDeviceOwnerApp",
            adminReceiver.contains("dpm?.isDeviceOwnerApp(appContext.packageName) == true")
        )
    }
}
