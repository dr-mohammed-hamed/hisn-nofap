package com.drmohammed.antiporn.provisioning.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockingSecondaryUserIpcTest {

    @Test
    fun toIpcSummaryJson_capsAppNamesPreservesTotalCountAndOmitsPackages() {
        val user = BlockingSecondaryUser(
            userId = 10,
            rawName = "Work Profile",
            flagsHex = "0x30",
            category = BlockingUserCategory.WORK_PROFILE,
            installedAppNames = (1..12).map { "App $it" },
            installedPackageNames = (1..12).map { "com.example.app$it" },
            isAppsInspectionBlocked = false
        )

        val ipcJson = BlockingSecondaryUser.listToIpcSummaryJson(listOf(user))
        assertFalse("Raw package names must be omitted from IPC summary JSON", ipcJson.contains("com.example.app1"))
        assertFalse("Apps beyond cap must be omitted", ipcJson.contains("App 7"))

        val roundTripped = BlockingSecondaryUser.listFromJson(ipcJson).single()
        assertEquals(BlockingSecondaryUser.MAX_IPC_APP_NAMES, roundTripped.installedAppNames.size)
        assertEquals(12, roundTripped.totalInstalledAppsCount)
        assertTrue(roundTripped.installedPackageNames.isEmpty())
    }

    @Test
    fun literalNullRawName_roundTripsFaithfullyForNamelessProfiles() {
        val user = BlockingSecondaryUser(
            userId = 999,
            rawName = "null",
            flagsHex = "20001030",
            category = BlockingUserCategory.DUAL_APP_CLONE,
            installedAppNames = emptyList(),
            installedPackageNames = emptyList(),
            isAppsInspectionBlocked = false,
            serialNo = "12"
        )

        val roundTrippedUser = BlockingSecondaryUser.listFromJson(BlockingSecondaryUser.listToIpcSummaryJson(listOf(user))).single()
        assertEquals("null", roundTrippedUser.rawName)

        val snap = UserRemovalTargetSnapshot(userId = 999, rawName = "null", flagsHex = "20001030", serialNo = "12")
        val roundTrippedSnap = UserRemovalTargetSnapshot.mapFromJson(UserRemovalTargetSnapshot.mapToJson(listOf(snap)))[999]
        assertEquals("null", roundTrippedSnap?.rawName)
        assertEquals("20001030", roundTrippedSnap?.flagsHex)
        assertEquals("12", roundTrippedSnap?.serialNo)
    }
}
