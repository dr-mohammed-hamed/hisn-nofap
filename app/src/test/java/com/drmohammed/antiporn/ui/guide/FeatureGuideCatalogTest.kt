package com.drmohammed.antiporn.ui.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureGuideCatalogTest {

    @Test
    fun allFeatureGuideIds_areRegisteredWithValidResources() {
        val specs = FeatureGuideCatalog.allSpecs()
        assertEquals(FeatureGuideId.entries.size, specs.size)

        for (id in FeatureGuideId.entries) {
            val spec = FeatureGuideCatalog.getSpec(id)
            assertEquals(id, spec.id)
            assertTrue(spec.titleRes != 0)
            assertTrue(spec.messageRes != 0)
            assertTrue(spec.confirmButtonRes != 0)
            assertTrue(spec.previewCloseButtonRes != 0)
            when (val source = spec.mediaSource) {
                is GuideMediaSource.RawRes -> assertTrue(source.resId != 0)
            }
        }
    }

    @Test
    fun recentsLockGuardSpec_keepsSheetCleanWithoutSecondaryButton() {
        val spec = FeatureGuideCatalog.getSpec(FeatureGuideId.RECENTS_LOCK_GUARD)
        assertEquals(null, spec.secondaryButtonRes)
    }

    @Test
    fun guideSpecs_haveExpectedSecondaryButtonsAndDistinctMediaSources() {
        val specs = FeatureGuideCatalog.allSpecs()
        assertEquals(FeatureGuideId.entries.size, specs.map { it.mediaSource }.distinct().size)

        val splitSpec = FeatureGuideCatalog.getSpec(FeatureGuideId.SPLIT_SCREEN_PAIRING)
        assertTrue(splitSpec.secondaryButtonRes != null && splitSpec.secondaryButtonRes != 0)

        assertEquals(null, FeatureGuideCatalog.getSpec(FeatureGuideId.ANDROID13_RESTRICTED_SETTINGS).secondaryButtonRes)
        assertEquals(null, FeatureGuideCatalog.getSpec(FeatureGuideId.BATTERY_UNRESTRICTED_AND_AUTOSTART).secondaryButtonRes)
        assertEquals(null, FeatureGuideCatalog.getSpec(FeatureGuideId.NETWORK_ACCESS_UNRESTRICTED).secondaryButtonRes)

        val waqfaSpec = FeatureGuideCatalog.getSpec(FeatureGuideId.WAQFA_HOW_IT_WORKS)
        assertEquals(null, waqfaSpec.secondaryButtonRes)
        assertEquals(FeatureGuidePreviewAspect.LANDSCAPE_3_2, waqfaSpec.previewAspect)
        assertEquals(
            FeatureGuidePreviewAspect.PORTRAIT_9_16,
            FeatureGuideCatalog.getSpec(FeatureGuideId.RECENTS_LOCK_GUARD).previewAspect
        )
    }

    @Test
    fun bottomSheetResultConstants_areDistinctAndNonBlank() {
        val actions = listOf(
            FeatureGuideBottomSheet.ACTION_CONFIRM,
            FeatureGuideBottomSheet.ACTION_SECONDARY,
            FeatureGuideBottomSheet.ACTION_CANCEL
        )
        assertEquals(3, actions.distinct().size)
        assertTrue(FeatureGuideBottomSheet.RESULT_ACTION.isNotBlank())
        assertTrue(FeatureGuideBottomSheet.RESULT_PAYLOAD.isNotBlank())
        assertTrue(FeatureGuideBottomSheet.RESULT_ACTION != FeatureGuideBottomSheet.RESULT_PAYLOAD)
    }
}
