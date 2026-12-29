package com.drmohammed.antiporn.pageshield.registry

import com.drmohammed.antiporn.R

/**
 * تعريف صفحة محمية داخل تطبيق معين.
 */
data class ProtectedPageDefinition(
    val pageId: String,
    val titleResId: Int,
    val descriptionResId: Int,
    val detectorStrategy: PageDetectorStrategy
)

/**
 * تعريف تطبيق محمي في سجل درع الصفحات.
 */
data class ProtectedAppDefinition(
    val packageName: String,
    val appNameResId: Int,
    val appIconResId: Int,
    val pages: List<ProtectedPageDefinition>
)

/**
 * سجل التطبيقات والصفحات المدعومة في «درع الصفحات» (Open/Closed Registry).
 * إضافة أي تطبيق أو صفحة جديدة مستقبلاً يتم بمجرد إضافة كائن تعريفي هنا دون المساس بالمحرك.
 */
object PageShieldRegistry {

    const val PACKAGE_YOUTUBE = "com.google.android.youtube"
    const val PAGE_YOUTUBE_SHORTS = "youtube_shorts"

    const val PACKAGE_FACEBOOK = "com.facebook.katana"
    const val PAGE_FACEBOOK_REELS = "facebook_reels"

    const val PACKAGE_INSTAGRAM = "com.instagram.android"
    const val PAGE_INSTAGRAM_REELS = "instagram_reels"
    const val PAGE_INSTAGRAM_EXPLORE = "instagram_explore"

    const val PACKAGE_TIKTOK = "com.zhiliaoapp.musically"
    const val PACKAGE_TIKTOK_TRILL = "com.ss.android.ugc.trill"
    const val PAGE_TIKTOK_FOR_YOU = "tiktok_for_you"
    const val PAGE_TIKTOK_LIVE = "tiktok_live"

    private val tiktokTrillDefinition: ProtectedAppDefinition by lazy {
        createTikTokDefinition(PACKAGE_TIKTOK_TRILL)
    }

    /**
     * قائمة التطبيقات المعرفة برمجياً في السجل.
     */
    val registeredApps: List<ProtectedAppDefinition> by lazy {
        listOf(
            createYouTubeDefinition(),
            createFacebookDefinition(),
            createInstagramDefinition(),
            createTikTokDefinition(PACKAGE_TIKTOK)
        )
    }

    fun canonicalPackageName(packageName: String): String {
        return if (packageName.equals(PACKAGE_TIKTOK_TRILL, ignoreCase = true)) {
            PACKAGE_TIKTOK
        } else {
            packageName
        }
    }

    fun findApp(packageName: String): ProtectedAppDefinition? {
        if (packageName.equals(PACKAGE_TIKTOK_TRILL, ignoreCase = true)) {
            return tiktokTrillDefinition
        }
        return registeredApps.firstOrNull { it.packageName.equals(packageName, ignoreCase = true) }
    }

    fun findPage(packageName: String, pageId: String): ProtectedPageDefinition? {
        return findApp(packageName)?.pages?.firstOrNull { it.pageId == pageId }
    }

    private fun createYouTubeDefinition(): ProtectedAppDefinition {
        // 1. Primary Strategy: Match specific full-screen Reel/Shorts containers
        val primaryStrategy = ViewIdResourceStrategy(
            viewIdResourceNames = listOf(
                "com.google.android.youtube:id/reel_watch_fragment_root",
                "com.google.android.youtube:id/reel_player_page_container",
                "com.google.android.youtube:id/shorts_player_container",
                "com.google.android.youtube:id/reel_recycler",
                "com.google.android.youtube:id/reel_progress_bar"
            ),
            minHeightRatio = 0.60f,
            minWidthRatio = 0.80f,
            requireVisibleToUser = true
        )

        // 2. Secondary/Fallback Strategy: Selected Shorts tab or Reel action semantics with exclusions
        val secondaryStrategy = SemanticsAndTreeStrategy(
            targetContentDescriptions = setOf("Shorts", "شورتس"),
            excludedKeywords = setOf("بحث", "Search", "نتائج", "Results"),
            requireSelected = true,
            maxDepth = 8
        )

        // 3. Composite Strategy (ANY): Guarantees resilience against YouTube resource ID obfuscations
        val compositeStrategy = CompositePageStrategy(
            primary = primaryStrategy,
            secondary = secondaryStrategy,
            operator = StrategyOperator.ANY
        )

        val shortsPage = ProtectedPageDefinition(
            pageId = PAGE_YOUTUBE_SHORTS,
            titleResId = R.string.page_shield_yt_shorts_title,
            descriptionResId = R.string.page_shield_yt_shorts_desc,
            detectorStrategy = compositeStrategy
        )

        return ProtectedAppDefinition(
            packageName = PACKAGE_YOUTUBE,
            appNameResId = R.string.page_shield_app_youtube,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(shortsPage)
        )
    }

    private fun createFacebookDefinition(): ProtectedAppDefinition {
        // 1. Activity Class Strategy: Matches dedicated full-screen Reels viewer Activities
        val activityStrategy = ActivityClassStrategy(
            targetClassNames = setOf(
                "FbShortsViewerActivity",
                "FbShortsUnifiedViewerActivity",
                "FbShortsModalActivity",
                "ReelsViewerActivity"
            )
        )

        // 2. ViewId Strategy: Matches full-screen Reel containers with height and width constraints
        val viewIdStrategy = ViewIdResourceStrategy(
            viewIdResourceNames = listOf(
                "com.facebook.katana:id/fb_shorts_viewer_container",
                "com.facebook.katana:id/fb_shorts_container",
                "com.facebook.katana:id/reel_viewer",
                "com.facebook.katana:id/fb_shorts_video_view",
                "com.facebook.katana:id/reels_viewer_root"
            ),
            minHeightRatio = 0.60f,
            minWidthRatio = 0.80f,
            requireVisibleToUser = true
        )

        // 3. Semantics Strategy: Matches selected Reels tab in navigation bar with keyword exclusion
        val semanticsStrategy = SemanticsAndTreeStrategy(
            targetKeywords = setOf("Reels", "ريلز"),
            targetContentDescriptions = setOf("Reels", "ريلز", "Facebook Reels", "مقاطع ريلز"),
            excludedKeywords = setOf("بحث", "Search", "مشاركة", "Share", "تعليق", "Comment", "منشور", "Post"),
            requireSelected = true,
            maxDepth = 8
        )

        // Combine: Activity || ViewId
        val activityOrViewId = CompositePageStrategy(
            primary = activityStrategy,
            secondary = viewIdStrategy,
            operator = StrategyOperator.ANY
        )

        // Combine: (Activity || ViewId) || Semantics
        val fullCompositeStrategy = CompositePageStrategy(
            primary = activityOrViewId,
            secondary = semanticsStrategy,
            operator = StrategyOperator.ANY
        )

        val reelsPage = ProtectedPageDefinition(
            pageId = PAGE_FACEBOOK_REELS,
            titleResId = R.string.page_shield_fb_reels_title,
            descriptionResId = R.string.page_shield_fb_reels_desc,
            detectorStrategy = fullCompositeStrategy
        )

        return ProtectedAppDefinition(
            packageName = PACKAGE_FACEBOOK,
            appNameResId = R.string.page_shield_app_facebook,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(reelsPage)
        )
    }

    private fun createInstagramDefinition(): ProtectedAppDefinition {
        val reelsViewId = ViewIdResourceStrategy(
            viewIdResourceNames = listOf(
                "com.instagram.android:id/clips_viewer_view_pager",
                "com.instagram.android:id/clips_video_container",
                "com.instagram.android:id/reels_viewer_container"
            ),
            minHeightRatio = 0.60f,
            minWidthRatio = 0.80f,
            requireVisibleToUser = true
        )
        val reelsSemantics = SemanticsAndTreeStrategy(
            targetKeywords = setOf("Reels", "ريلز"),
            targetContentDescriptions = setOf("Reels", "ريلز", "Clips"),
            excludedKeywords = setOf("Message", "رسالة", "Direct"),
            requireSelected = true,
            maxDepth = 8
        )
        val reelsPage = ProtectedPageDefinition(
            pageId = PAGE_INSTAGRAM_REELS,
            titleResId = R.string.page_shield_ig_reels_title,
            descriptionResId = R.string.page_shield_ig_reels_desc,
            detectorStrategy = CompositePageStrategy(reelsViewId, reelsSemantics, StrategyOperator.ANY)
        )

        val exploreViewId = ViewIdResourceStrategy(
            viewIdResourceNames = listOf(
                "com.instagram.android:id/explore_grid_view",
                "com.instagram.android:id/discovery_grid_recycler_view"
            ),
            minHeightRatio = 0.50f,
            minWidthRatio = 0.80f,
            requireVisibleToUser = true
        )
        val exploreSemantics = SemanticsAndTreeStrategy(
            targetContentDescriptions = setOf("Search and explore", "Explore", "استكشاف", "البحث والاستكشاف"),
            excludedKeywords = setOf("Direct", "الرسائل"),
            requireSelected = true,
            maxDepth = 8
        )
        val explorePage = ProtectedPageDefinition(
            pageId = PAGE_INSTAGRAM_EXPLORE,
            titleResId = R.string.page_shield_ig_explore_title,
            descriptionResId = R.string.page_shield_ig_explore_desc,
            detectorStrategy = CompositePageStrategy(exploreViewId, exploreSemantics, StrategyOperator.ALL)
        )

        return ProtectedAppDefinition(
            packageName = PACKAGE_INSTAGRAM,
            appNameResId = R.string.page_shield_app_instagram,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(reelsPage, explorePage)
        )
    }

    private fun createTikTokDefinition(packageName: String): ProtectedAppDefinition {
        val fypViewId = ViewIdResourceStrategy(
            viewIdResourceNames = listOf(
                "$packageName:id/viewpager",
                "$packageName:id/feed_viewpager"
            ),
            minHeightRatio = 0.65f,
            minWidthRatio = 0.85f,
            requireVisibleToUser = true
        )
        val fypSemantics = SemanticsAndTreeStrategy(
            targetKeywords = setOf("For You"),
            targetContentDescriptions = setOf("For You"),
            excludedKeywords = emptySet(),
            requireSelected = true,
            maxDepth = 8,
            exactMatchKeywords = setOf("لك")
        )
        val fypPage = ProtectedPageDefinition(
            pageId = PAGE_TIKTOK_FOR_YOU,
            titleResId = R.string.page_shield_tiktok_fyp_title,
            descriptionResId = R.string.page_shield_tiktok_fyp_desc,
            detectorStrategy = CompositePageStrategy(fypViewId, fypSemantics, StrategyOperator.ALL)
        )

        val liveActivity = ActivityClassStrategy(
            targetClassNames = setOf("LivePlayActivity", "LivePlayEnigmaActivity")
        )
        val liveSemantics = SemanticsAndTreeStrategy(
            targetKeywords = setOf("LIVE", "بث مباشر"),
            targetContentDescriptions = setOf("LIVE", "بث مباشر"),
            excludedKeywords = setOf("Search", "بحث"),
            requireSelected = true,
            maxDepth = 8
        )
        val livePage = ProtectedPageDefinition(
            pageId = PAGE_TIKTOK_LIVE,
            titleResId = R.string.page_shield_tiktok_live_title,
            descriptionResId = R.string.page_shield_tiktok_live_desc,
            detectorStrategy = CompositePageStrategy(liveActivity, liveSemantics, StrategyOperator.ANY)
        )

        return ProtectedAppDefinition(
            packageName = packageName,
            appNameResId = R.string.page_shield_app_tiktok,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(fypPage, livePage)
        )
    }
}
