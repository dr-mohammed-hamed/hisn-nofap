package com.drmohammed.antiporn.ui.guide

import androidx.annotation.RawRes
import androidx.annotation.StringRes
import com.drmohammed.antiporn.R

/**
 * Unique identifiers for every registered visual feature guide.
 * Adding a new guide only requires adding an entry here and registering its spec in [FeatureGuideCatalog].
 */
enum class FeatureGuideId {
    RECENTS_LOCK_GUARD,
    ANDROID13_RESTRICTED_SETTINGS,
    SPLIT_SCREEN_PAIRING,
    BATTERY_UNRESTRICTED_AND_AUTOSTART,
    NETWORK_ACCESS_UNRESTRICTED,
    WAQFA_HOW_IT_WORKS
}

/**
 * Display mode for [FeatureGuideBottomSheet].
 */
enum class FeatureGuideMode {
    /** Confirmation prompt when enabling a sensitive or nuanced feature. */
    CONFIRM,
    /** Informational preview triggered from a "How it works" button. */
    PREVIEW
}

/**
 * Aspect ratio hint for [FeatureGuideBottomSheet] preview container sizing.
 */
enum class FeatureGuidePreviewAspect {
    /** Vertical 9:16 phone-screen walkthrough recordings (default). */
    PORTRAIT_9_16,
    /** Horizontal 3:2 cinematic illustration guides (e.g., Waqfa). */
    LANDSCAPE_3_2
}

/**
 * Extensible media source abstraction for visual guides (local raw GIF/WebP now; remote/Lottie later).
 */
sealed interface GuideMediaSource {
    data class RawRes(@param:androidx.annotation.RawRes val resId: Int) : GuideMediaSource
}

/**
 * Declarative specification for a visual feature guide.
 */
data class FeatureGuideSpec(
    val id: FeatureGuideId,
    val mediaSource: GuideMediaSource,
    @StringRes val titleRes: Int,
    @StringRes val messageRes: Int,
    @StringRes val confirmButtonRes: Int,
    @StringRes val previewCloseButtonRes: Int = R.string.btn_feature_guide_got_it,
    @StringRes val secondaryButtonRes: Int? = null,
    val previewAspect: FeatureGuidePreviewAspect = FeatureGuidePreviewAspect.PORTRAIT_9_16
)
