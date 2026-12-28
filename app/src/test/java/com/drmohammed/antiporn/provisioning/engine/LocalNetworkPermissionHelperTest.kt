package com.drmohammed.antiporn.provisioning.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
}
