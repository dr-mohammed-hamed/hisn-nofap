package com.drmohammed.antiporn.provisioning.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class AdbPackageFreezeManagerOrderingTest {

    @Test
    fun orderPackagesForSafeFreeze_ordersSecondaryAuthenticatorBeforeCanonicalWhatsapp() {
        val packages = listOf("com.whatsapp", "com.example.other", "com.universe.messenger")
        val packagesByType = mapOf(
            "com.whatsapp" to listOf("com.whatsapp", "com.universe.messenger"),
            "com.example.other" to listOf("com.example.other")
        )

        val ordered = AdbPackageFreezeManager.orderPackagesForSafeFreeze(packages, packagesByType)

        assertEquals(
            listOf("com.universe.messenger", "com.example.other", "com.whatsapp"),
            ordered
        )
    }

    @Test
    fun orderPackagesForSafeFreeze_preservesOrderWhenNoMultiAuthenticatorType() {
        val packages = listOf("com.whatsapp", "org.telegram.messenger", "com.example.app")
        val packagesByType = mapOf(
            "com.whatsapp" to listOf("com.whatsapp"),
            "org.telegram.messenger" to listOf("org.telegram.messenger")
        )

        val ordered = AdbPackageFreezeManager.orderPackagesForSafeFreeze(packages, packagesByType)

        assertEquals(packages, ordered)
    }

    @Test
    fun orderPackagesForSafeFreeze_handlesEmptyMapGracefully() {
        val packages = listOf("com.whatsapp", "com.universe.messenger")
        val ordered = AdbPackageFreezeManager.orderPackagesForSafeFreeze(packages)
        assertEquals(packages, ordered)
    }
}
