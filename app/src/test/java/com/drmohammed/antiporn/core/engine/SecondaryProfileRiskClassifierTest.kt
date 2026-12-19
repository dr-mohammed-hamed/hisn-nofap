package com.drmohammed.antiporn.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryProfileRiskClassifierTest {

    private fun app(
        pkg: String,
        status: SecondaryProfileRiskClassifier.ClonedAppInspectionStatus,
        label: String = pkg
    ) = SecondaryProfileRiskClassifier.ClonedAppSnapshot(pkg, label, status)

    private fun profile(
        userId: Int,
        type: SecondaryProfileDetector.ProfileType,
        apps: List<SecondaryProfileRiskClassifier.ClonedAppSnapshot>
    ) = SecondaryProfileRiskClassifier.SecondaryProfileSnapshot(userId, type, apps)

    @Test
    fun classifySnapshots_noneWhenReliableZeroAndEmpty() {
        assertEquals(
            SecondaryProfileRiskResult.None,
            SecondaryProfileRiskClassifier.classifySnapshots(true, 0, emptyList())
        )
    }

    @Test
    fun classifySnapshots_unreliableCountFailsClosed() {
        val result = SecondaryProfileRiskClassifier.classifySnapshots(false, 0, emptyList())
        assertEquals(SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNRELIABLE_PROFILE_COUNT), result)
    }

    @Test
    fun classifySnapshots_uninspectableEmptyProfilesAndEmptyCloneFailClosed() {
        val missingProfiles = SecondaryProfileRiskClassifier.classifySnapshots(true, 1, emptyList())
        assertEquals(SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNINSPECTABLE_EMPTY_CLONE), missingProfiles)

        val emptyClone = SecondaryProfileRiskClassifier.classifySnapshots(
            countReliable = true,
            totalSecondaryCount = 1,
            profiles = listOf(profile(999, SecondaryProfileDetector.ProfileType.CLONE_APP, emptyList()))
        )
        assertEquals(
            SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNINSPECTABLE_EMPTY_CLONE, affectedUserIds = listOf(999)),
            emptyClone
        )

        val partialMissingProfile = SecondaryProfileRiskClassifier.classifySnapshots(
            countReliable = true,
            totalSecondaryCount = 2,
            profiles = listOf(
                profile(
                    999,
                    SecondaryProfileDetector.ProfileType.CLONE_APP,
                    listOf(app("com.whatsapp.w4b", SecondaryProfileRiskClassifier.ClonedAppInspectionStatus.BENIGN, "WhatsApp Business"))
                )
            )
        )
        assertEquals(
            SecondaryProfileRiskResult.HighRisk(HighRiskReason.UNINSPECTABLE_EMPTY_CLONE, affectedUserIds = listOf(999)),
            partialMissingProfile
        )
    }

    @Test
    fun classifySnapshots_nonCloneProfilesAreHighRisk() {
        for (type in listOf(
            SecondaryProfileDetector.ProfileType.WORK_PROFILE,
            SecondaryProfileDetector.ProfileType.PRIVATE_SPACE,
            SecondaryProfileDetector.ProfileType.SECONDARY_USER
        )) {
            val result = SecondaryProfileRiskClassifier.classifySnapshots(
                countReliable = true,
                totalSecondaryCount = 1,
                profiles = listOf(
                    profile(10, type, listOf(app("com.whatsapp", SecondaryProfileRiskClassifier.ClonedAppInspectionStatus.BENIGN, "WhatsApp")))
                )
            )
            assertEquals(
                SecondaryProfileRiskResult.HighRisk(HighRiskReason.NON_CLONE_PROFILE_PRESENT, affectedUserIds = listOf(10)),
                result
            )
        }
    }

    @Test
    fun classifySnapshots_riskyAndUnverifiableAndBenignClones() {
        val risky = SecondaryProfileRiskClassifier.classifySnapshots(
            countReliable = true,
            totalSecondaryCount = 1,
            profiles = listOf(
                profile(
                    95,
                    SecondaryProfileDetector.ProfileType.CLONE_APP,
                    listOf(
                        app("com.whatsapp", SecondaryProfileRiskClassifier.ClonedAppInspectionStatus.BENIGN, "WhatsApp"),
                        app("org.mozilla.firefox", SecondaryProfileRiskClassifier.ClonedAppInspectionStatus.RISKY, "Firefox")
                    )
                )
            )
        )
        assertEquals(
            SecondaryProfileRiskResult.HighRisk(
                reason = HighRiskReason.RISKY_CLONED_APPS,
                riskyAppNames = listOf("Firefox"),
                affectedUserIds = listOf(95)
            ),
            risky
        )

        val unknown = SecondaryProfileRiskClassifier.classifySnapshots(
            countReliable = true,
            totalSecondaryCount = 1,
            profiles = listOf(
                profile(
                    999,
                    SecondaryProfileDetector.ProfileType.CLONE_APP,
                    listOf(
                        app("com.unknown.app", SecondaryProfileRiskClassifier.ClonedAppInspectionStatus.UNKNOWN_UNVERIFIABLE, "Unknown")
                    )
                )
            )
        )
        assertEquals(
            SecondaryProfileRiskResult.HighRisk(
                reason = HighRiskReason.UNKNOWN_UNVERIFIABLE_CLONED_APPS,
                riskyAppNames = listOf("Unknown"),
                affectedUserIds = listOf(999)
            ),
            unknown
        )

        val benign = SecondaryProfileRiskClassifier.classifySnapshots(
            countReliable = true,
            totalSecondaryCount = 1,
            profiles = listOf(
                profile(
                    999,
                    SecondaryProfileDetector.ProfileType.CLONE_APP,
                    listOf(
                        app("com.whatsapp", SecondaryProfileRiskClassifier.ClonedAppInspectionStatus.BENIGN, "WhatsApp"),
                        app("com.facebook.orca", SecondaryProfileRiskClassifier.ClonedAppInspectionStatus.BENIGN, "Messenger")
                    )
                )
            )
        )
        assertEquals(SecondaryProfileRiskResult.BenignClonesOnly(listOf("WhatsApp", "Messenger")), benign)
    }

    @Test
    fun isRiskyPackageHeuristic_flagsBrowsersAndVpnsAndAllowsMessagingApps() {
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.duckduckgo.mobile.android"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("org.mozilla.firefox"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.wireguard.android"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.example.supervpn"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("mark.via.gp"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.psiphon3.subscription"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.opera.browser"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("org.getlantern.lantern"))
        assertTrue(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.kiwibrowser.browser"))

        assertFalse(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.whatsapp"))
        assertFalse(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.whatsapp.w4b"))
        assertFalse(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.facebook.orca"))
    }

    @Test
    fun isRiskyPackageHeuristic_avoidsFalsePositivesForNonBrowserUtilityApps() {
        assertFalse(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.example.filebrowser"))
        assertFalse(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.met.opera.tickets"))
        assertFalse(SecondaryProfileRiskClassifier.isRiskyPackageHeuristic("com.bright.lantern.flashlight"))
    }
}
