package com.drmohammed.antiporn.ui.guide

import com.drmohammed.antiporn.R

/**
 * Central registry mapping each [FeatureGuideId] to its [FeatureGuideSpec].
 */
object FeatureGuideCatalog {

    private val specs: Map<FeatureGuideId, FeatureGuideSpec> = mapOf(
        FeatureGuideId.RECENTS_LOCK_GUARD to FeatureGuideSpec(
            id = FeatureGuideId.RECENTS_LOCK_GUARD,
            mediaSource = GuideMediaSource.RawRes(R.raw.guide_recents_lock_guard),
            titleRes = R.string.dialog_recents_lock_guard_title,
            messageRes = R.string.dialog_recents_lock_guard_msg,
            confirmButtonRes = R.string.btn_confirm_recents_lock_guard,
            previewCloseButtonRes = R.string.btn_feature_guide_got_it
        )
    )

    fun getSpec(id: FeatureGuideId): FeatureGuideSpec =
        specs[id] ?: error("Missing FeatureGuideSpec for $id")

    fun allSpecs(): List<FeatureGuideSpec> =
        FeatureGuideId.entries.map { getSpec(it) }
}
