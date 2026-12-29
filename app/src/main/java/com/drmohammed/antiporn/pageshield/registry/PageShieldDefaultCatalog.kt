package com.drmohammed.antiporn.pageshield.registry

import com.drmohammed.antiporn.R

/**
 * Compiled Kotlin fallback definitions for all Page Shield apps and pages (Tier 3).
 * Used only if both the verified remote cache and the bundled `page_shield_rules.json` asset fail.
 */
internal object PageShieldDefaultCatalog {

    private fun anyOf(first: PageDetectorStrategy, second: PageDetectorStrategy): PageDetectorStrategy =
        CompositePageStrategy(first, second, StrategyOperator.ANY)

    private fun allOf(first: PageDetectorStrategy, second: PageDetectorStrategy): PageDetectorStrategy =
        CompositePageStrategy(first, second, StrategyOperator.ALL)

    private fun viewIds(ids: List<String>, minH: Float, minW: Float = 0.80f): PageDetectorStrategy =
        ViewIdResourceStrategy(ids, minHeightRatio = minH, minWidthRatio = minW, requireVisibleToUser = true)

    private fun suffixes(names: Set<String>, minH: Float, minW: Float = 0.80f): PageDetectorStrategy =
        ViewIdSuffixStrategy(names, minHeightRatio = minH, minWidthRatio = minW, requireVisibleToUser = true, maxDepth = 10)

    private fun semantics(
        keywords: Set<String> = emptySet(),
        descs: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
        requireSelected: Boolean = true,
        exact: Set<String> = emptySet()
    ): PageDetectorStrategy = SemanticsAndTreeStrategy(
        targetKeywords = keywords,
        targetContentDescriptions = descs,
        excludedKeywords = excluded,
        requireSelected = requireSelected,
        maxDepth = 8,
        exactMatchKeywords = exact
    )

    fun createYouTubeDefinition(): ProtectedAppDefinition = ProtectedAppDefinition(
        packageName = PageShieldRegistry.PACKAGE_YOUTUBE,
        appNameResId = R.string.page_shield_app_youtube,
        appIconResId = R.drawable.ic_shield_page,
        pages = listOf(
            ProtectedPageDefinition(
                pageId = PageShieldRegistry.PAGE_YOUTUBE_SHORTS,
                titleResId = R.string.page_shield_yt_shorts_title,
                descriptionResId = R.string.page_shield_yt_shorts_desc,
                detectorStrategy = anyOf(
                    viewIds(
                        listOf(
                            "com.google.android.youtube:id/reel_watch_fragment_root",
                            "com.google.android.youtube:id/reel_player_page_container",
                            "com.google.android.youtube:id/shorts_player_container",
                            "com.google.android.youtube:id/reel_recycler",
                            "com.google.android.youtube:id/reel_progress_bar"
                        ),
                        minH = 0.60f
                    ),
                    semantics(descs = setOf("Shorts", "شورتس"), excluded = setOf("بحث", "Search", "نتائج", "Results"))
                )
            )
        )
    )

    fun createFacebookDefinition(): ProtectedAppDefinition {
        val reelsStrategy = anyOf(
            anyOf(
                ActivityClassStrategy(setOf("FbShortsViewerActivity", "FbShortsUnifiedViewerActivity", "FbShortsModalActivity", "ReelsViewerActivity")),
                viewIds(
                    listOf(
                        "com.facebook.katana:id/fb_shorts_viewer_container",
                        "com.facebook.katana:id/fb_shorts_container",
                        "com.facebook.katana:id/reel_viewer",
                        "com.facebook.katana:id/fb_shorts_video_view",
                        "com.facebook.katana:id/reels_viewer_root"
                    ),
                    minH = 0.60f
                )
            ),
            semantics(
                keywords = setOf("Reels", "ريلز"),
                descs = setOf("Reels", "ريلز", "Facebook Reels", "مقاطع ريلز"),
                excluded = setOf("بحث", "Search", "مشاركة", "Share", "تعليق", "Comment", "منشور", "Post")
            )
        )
        val watchStrategy = anyOf(
            viewIds(listOf("com.facebook.katana:id/watch_feed_root", "com.facebook.katana:id/video_home_root"), minH = 0.55f),
            semantics(keywords = setOf("Watch", "فيديو", "مقاطع الفيديو"), descs = setOf("Watch", "Video", "فيديو"), excluded = setOf("Search", "بحث"))
        )
        val marketplaceStrategy = anyOf(
            viewIds(listOf("com.facebook.katana:id/marketplace_tab_root", "com.facebook.katana:id/marketplace_home_container"), minH = 0.55f),
            semantics(keywords = setOf("Marketplace", "المتجر"), descs = setOf("Marketplace", "المتجر"), excluded = setOf("Search", "بحث"))
        )
        return ProtectedAppDefinition(
            packageName = PageShieldRegistry.PACKAGE_FACEBOOK,
            appNameResId = R.string.page_shield_app_facebook,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(
                ProtectedPageDefinition(PageShieldRegistry.PAGE_FACEBOOK_REELS, R.string.page_shield_fb_reels_title, R.string.page_shield_fb_reels_desc, reelsStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_FACEBOOK_WATCH, R.string.page_shield_facebook_watch_title, R.string.page_shield_facebook_watch_desc, watchStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_FACEBOOK_MARKETPLACE, R.string.page_shield_facebook_marketplace_title, R.string.page_shield_facebook_marketplace_desc, marketplaceStrategy)
            )
        )
    }

    fun createInstagramDefinition(): ProtectedAppDefinition {
        val reelsStrategy = anyOf(
            viewIds(
                listOf(
                    "com.instagram.android:id/clips_viewer_view_pager",
                    "com.instagram.android:id/clips_video_container",
                    "com.instagram.android:id/reels_viewer_container"
                ),
                minH = 0.60f
            ),
            semantics(keywords = setOf("Reels", "ريلز"), descs = setOf("Reels", "ريلز", "Clips"), excluded = setOf("Message", "رسالة", "Direct"))
        )
        val exploreStrategy = allOf(
            viewIds(listOf("com.instagram.android:id/explore_grid_view", "com.instagram.android:id/discovery_grid_recycler_view"), minH = 0.50f),
            semantics(descs = setOf("Search and explore", "Explore", "استكشاف", "البحث والاستكشاف"), excluded = setOf("Direct", "الرسائل"))
        )
        val storiesStrategy = anyOf(
            viewIds(
                listOf(
                    "com.instagram.android:id/reel_viewer_root",
                    "com.instagram.android:id/reel_viewer_media_layout",
                    "com.instagram.android:id/reel_viewer_image_view",
                    "com.instagram.android:id/reel_viewer_texture_view"
                ),
                minH = 0.70f,
                minW = 0.85f
            ),
            ActivityClassStrategy(setOf("ReelViewerActivity"))
        )
        return ProtectedAppDefinition(
            packageName = PageShieldRegistry.PACKAGE_INSTAGRAM,
            appNameResId = R.string.page_shield_app_instagram,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(
                ProtectedPageDefinition(PageShieldRegistry.PAGE_INSTAGRAM_REELS, R.string.page_shield_ig_reels_title, R.string.page_shield_ig_reels_desc, reelsStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_INSTAGRAM_EXPLORE, R.string.page_shield_ig_explore_title, R.string.page_shield_ig_explore_desc, exploreStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_INSTAGRAM_STORIES, R.string.page_shield_instagram_stories_title, R.string.page_shield_instagram_stories_desc, storiesStrategy)
            )
        )
    }

    fun createTikTokDefinition(packageName: String): ProtectedAppDefinition {
        val fypStrategy = allOf(
            suffixes(setOf("viewpager", "feed_viewpager"), minH = 0.65f, minW = 0.85f),
            semantics(keywords = setOf("For You"), descs = setOf("For You"), exact = setOf("لك"))
        )
        val liveStrategy = anyOf(
            ActivityClassStrategy(setOf("LivePlayActivity", "LivePlayEnigmaActivity")),
            semantics(keywords = setOf("LIVE", "بث مباشر"), descs = setOf("LIVE", "بث مباشر"), excluded = setOf("Search", "بحث"))
        )
        return ProtectedAppDefinition(
            packageName = packageName,
            appNameResId = R.string.page_shield_app_tiktok,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(
                ProtectedPageDefinition(PageShieldRegistry.PAGE_TIKTOK_FOR_YOU, R.string.page_shield_tiktok_fyp_title, R.string.page_shield_tiktok_fyp_desc, fypStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_TIKTOK_LIVE, R.string.page_shield_tiktok_live_title, R.string.page_shield_tiktok_live_desc, liveStrategy)
            )
        )
    }

    fun createSnapchatDefinition(): ProtectedAppDefinition {
        val spotlightStrategy = anyOf(
            viewIds(
                listOf(
                    "com.snapchat.android:id/spotlight_feed_container",
                    "com.snapchat.android:id/opera_page_view",
                    "com.snapchat.android:id/spotlight_player_container"
                ),
                minH = 0.70f,
                minW = 0.85f
            ),
            semantics(
                keywords = setOf("Spotlight", "منصّة الأضواء", "منصة الأضواء"),
                descs = setOf("Spotlight", "منصّة الأضواء", "منصة الأضواء"),
                excluded = setOf("Chat", "الدردشة")
            )
        )
        val discoverStrategy = anyOf(
            viewIds(listOf("com.snapchat.android:id/discover_feed_container", "com.snapchat.android:id/df_recycler_view"), minH = 0.60f),
            semantics(keywords = setOf("Discover", "اكتشف"), descs = setOf("Discover", "اكتشف"), excluded = setOf("Chat", "الدردشة"))
        )
        val storiesStrategy = anyOf(
            viewIds(listOf("com.snapchat.android:id/stories_feed_container", "com.snapchat.android:id/stories_section_container"), minH = 0.60f),
            semantics(keywords = setOf("Stories", "القصص"), descs = setOf("Stories", "القصص"), excluded = setOf("Chat", "الدردشة"))
        )
        return ProtectedAppDefinition(
            packageName = PageShieldRegistry.PACKAGE_SNAPCHAT,
            appNameResId = R.string.page_shield_app_snapchat,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(
                ProtectedPageDefinition(PageShieldRegistry.PAGE_SNAPCHAT_SPOTLIGHT, R.string.page_shield_snapchat_spotlight_title, R.string.page_shield_snapchat_spotlight_desc, spotlightStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_SNAPCHAT_DISCOVER, R.string.page_shield_snapchat_discover_title, R.string.page_shield_snapchat_discover_desc, discoverStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_SNAPCHAT_STORIES, R.string.page_shield_snapchat_stories_title, R.string.page_shield_snapchat_stories_desc, storiesStrategy)
            )
        )
    }

    fun createWhatsAppDefinition(packageName: String): ProtectedAppDefinition {
        val channelsStrategy = anyOf(
            suffixes(setOf("newsletter_directory_list", "newsletter_list", "channels_container", "newsletter_messages_list"), minH = 0.50f),
            semantics(
                keywords = setOf("Channels", "القنوات", "Find channels", "البحث عن قنوات"),
                descs = setOf("Channels", "القنوات"),
                excluded = setOf("Chats", "الدردشات", "Calls", "المكالمات"),
                requireSelected = false
            )
        )
        val statusStrategy = anyOf(
            suffixes(setOf("status_playback_root", "statuses_list", "updates_tab_container", "status_fragment_container"), minH = 0.55f),
            semantics(
                keywords = setOf("Updates", "المستجدات", "Status", "الحالة"),
                descs = setOf("Updates", "المستجدات", "Status", "الحالة"),
                excluded = setOf("Chats", "الدردشات", "Calls", "المكالمات")
            )
        )
        return ProtectedAppDefinition(
            packageName = packageName,
            appNameResId = R.string.page_shield_app_whatsapp,
            appIconResId = R.drawable.ic_shield_page,
            pages = listOf(
                ProtectedPageDefinition(PageShieldRegistry.PAGE_WHATSAPP_CHANNELS, R.string.page_shield_whatsapp_channels_title, R.string.page_shield_whatsapp_channels_desc, channelsStrategy),
                ProtectedPageDefinition(PageShieldRegistry.PAGE_WHATSAPP_STATUS, R.string.page_shield_whatsapp_status_title, R.string.page_shield_whatsapp_status_desc, statusStrategy)
            )
        )
    }
}
