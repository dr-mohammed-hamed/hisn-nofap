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
        ),
        FeatureGuideId.ANDROID13_RESTRICTED_SETTINGS to FeatureGuideSpec(
            id = FeatureGuideId.ANDROID13_RESTRICTED_SETTINGS,
            mediaSource = GuideMediaSource.RawRes(R.raw.guide_android13_restricted_settings),
            titleRes = R.string.guide_restricted_settings_title,
            messageRes = R.string.guide_restricted_settings_msg,
            confirmButtonRes = R.string.btn_feature_guide_got_it,
            previewCloseButtonRes = R.string.btn_feature_guide_got_it
        ),
        FeatureGuideId.SPLIT_SCREEN_PAIRING to FeatureGuideSpec(
            id = FeatureGuideId.SPLIT_SCREEN_PAIRING,
            mediaSource = GuideMediaSource.RawRes(R.raw.guide_split_screen_pairing),
            titleRes = R.string.provisioning_split_guide_title,
            messageRes = R.string.provisioning_split_guide_desc_generic,
            confirmButtonRes = R.string.provisioning_split_guide_btn_ok,
            previewCloseButtonRes = R.string.btn_feature_guide_got_it,
            secondaryButtonRes = R.string.provisioning_split_guide_btn_open_settings
        ),
        FeatureGuideId.BATTERY_UNRESTRICTED_AND_AUTOSTART to FeatureGuideSpec(
            id = FeatureGuideId.BATTERY_UNRESTRICTED_AND_AUTOSTART,
            mediaSource = GuideMediaSource.RawRes(R.raw.guide_battery_unrestricted),
            titleRes = R.string.battery_manual_guidance_title,
            messageRes = R.string.battery_manual_guidance_message_generic,
            confirmButtonRes = R.string.battery_manual_guidance_btn_ack,
            previewCloseButtonRes = R.string.btn_feature_guide_got_it
        ),
        FeatureGuideId.NETWORK_ACCESS_UNRESTRICTED to FeatureGuideSpec(
            id = FeatureGuideId.NETWORK_ACCESS_UNRESTRICTED,
            mediaSource = GuideMediaSource.RawRes(R.raw.guide_network_access_unrestricted),
            titleRes = R.string.network_manual_guidance_title,
            messageRes = R.string.network_manual_guidance_message_generic,
            confirmButtonRes = R.string.network_manual_guidance_btn_open_settings,
            previewCloseButtonRes = R.string.btn_feature_guide_got_it
        ),
        FeatureGuideId.WAQFA_HOW_IT_WORKS to FeatureGuideSpec(
            id = FeatureGuideId.WAQFA_HOW_IT_WORKS,
            mediaSource = GuideMediaSource.RawRes(R.raw.guide_waqfa_how_it_works),
            titleRes = R.string.guide_waqfa_how_it_works_title,
            messageRes = R.string.guide_waqfa_how_it_works_msg,
            confirmButtonRes = R.string.btn_feature_guide_got_it,
            previewCloseButtonRes = R.string.btn_feature_guide_got_it,
            previewAspect = FeatureGuidePreviewAspect.LANDSCAPE_3_2
        )
    )

    fun getSpec(id: FeatureGuideId): FeatureGuideSpec =
        specs[id] ?: error("Missing FeatureGuideSpec for $id")

    fun allSpecs(): List<FeatureGuideSpec> =
        FeatureGuideId.entries.map { getSpec(it) }
}
