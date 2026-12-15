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
    fun bottomSheetResultConstants_areDistinctAndNonBlank() {
        val actions = listOf(
            FeatureGuideBottomSheet.ACTION_CONFIRM,
            FeatureGuideBottomSheet.ACTION_SECONDARY,
            FeatureGuideBottomSheet.ACTION_CANCEL
        )
        assertEquals(3, actions.distinct().size)
        assertTrue(FeatureGuideBottomSheet.RESULT_ACTION.isNotBlank())
    }
}
