package com.drmohammed.antiporn.provisioning.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocalNetworkPermissionHelperTest {

    @Test
    fun requiredPermissionForSdk_returnsNullOnAndroid11Through16RegardlessOfTargetSdk() {
        for (sdk in 30..36) {
            assertNull("Expected null for sdk=$sdk, targetSdk=36", LocalNetworkPermissionHelper.requiredPermissionForSdk(sdk, 36))
            assertNull("Expected null for sdk=$sdk, targetSdk=37", LocalNetworkPermissionHelper.requiredPermissionForSdk(sdk, 37))
        }
    }

    @Test
    fun requiredPermissionForSdk_returnsNullOnApi37WhenTargetingApi36() {
        assertNull(LocalNetworkPermissionHelper.requiredPermissionForSdk(37, 36))
        assertNull(LocalNetworkPermissionHelper.requiredPermissionForSdk(38, 36))
    }

    @Test
    fun requiredPermissionForSdk_returnsAccessLocalNetworkOnlyOnApi37PlusWithTargetApi37Plus() {
        assertEquals(
            LocalNetworkPermissionHelper.PERMISSION_ACCESS_LOCAL_NETWORK,
            LocalNetworkPermissionHelper.requiredPermissionForSdk(37, 37)
        )
        assertEquals(
            LocalNetworkPermissionHelper.PERMISSION_ACCESS_LOCAL_NETWORK,
            LocalNetworkPermissionHelper.requiredPermissionForSdk(38, 37)
        )
    }

    @Test
    fun n01_manifestMatchesTargetSdkPolicy_noAccessLocalNetworkUnderTarget36() {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).firstOrNull { it.isFile }
        val gradle = listOf(
            File("build.gradle.kts"),
            File("app/build.gradle.kts")
        ).firstOrNull { it.isFile }
        assertTrue("Expected AndroidManifest.xml to be readable", manifest != null)
        assertTrue("Expected app/build.gradle.kts to be readable", gradle != null)

        val manifestText = manifest?.readText().orEmpty()
        val gradleText = gradle?.readText().orEmpty()
        val targetSdkMatch = Regex("""targetSdk\s*=\s*(\d+)""").find(gradleText)
        val targetSdk = targetSdkMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        assertTrue("Expected valid targetSdk in app/build.gradle.kts", targetSdk >= 30)

        if (targetSdk <= 36) {
            assertFalse(
                "targetSdk=$targetSdk must NOT declare ACCESS_LOCAL_NETWORK in AndroidManifest.xml",
                manifestText.contains(LocalNetworkPermissionHelper.PERMISSION_ACCESS_LOCAL_NETWORK)
            )
        } else {
            assertTrue(
                "targetSdk=$targetSdk MUST declare ACCESS_LOCAL_NETWORK in AndroidManifest.xml",
                manifestText.contains(LocalNetworkPermissionHelper.PERMISSION_ACCESS_LOCAL_NETWORK)
            )
        }
    }
}
