package com.drmohammed.antiporn.pageshield.registry

import com.drmohammed.antiporn.pageshield.rules.PageShieldRuleStore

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
 */
object PageShieldRegistry {

    const val PACKAGE_YOUTUBE = "com.google.android.youtube"
    const val PAGE_YOUTUBE_SHORTS = "youtube_shorts"

    const val PACKAGE_FACEBOOK = "com.facebook.katana"
    const val PAGE_FACEBOOK_REELS = "facebook_reels"
    const val PAGE_FACEBOOK_WATCH = "facebook_watch"
    const val PAGE_FACEBOOK_MARKETPLACE = "facebook_marketplace"

    const val PACKAGE_INSTAGRAM = "com.instagram.android"
    const val PAGE_INSTAGRAM_REELS = "instagram_reels"
    const val PAGE_INSTAGRAM_EXPLORE = "instagram_explore"
    const val PAGE_INSTAGRAM_STORIES = "instagram_stories"

    const val PACKAGE_TIKTOK = "com.zhiliaoapp.musically"
    const val PACKAGE_TIKTOK_TRILL = "com.ss.android.ugc.trill"
    const val PAGE_TIKTOK_FOR_YOU = "tiktok_for_you"
    const val PAGE_TIKTOK_LIVE = "tiktok_live"

    const val PACKAGE_SNAPCHAT = "com.snapchat.android"
    const val PAGE_SNAPCHAT_SPOTLIGHT = "snapchat_spotlight"
    const val PAGE_SNAPCHAT_DISCOVER = "snapchat_discover"
    const val PAGE_SNAPCHAT_STORIES = "snapchat_stories"

    const val PACKAGE_WHATSAPP = "com.whatsapp"
    const val PACKAGE_WHATSAPP_BUSINESS = "com.whatsapp.w4b"
    const val PAGE_WHATSAPP_CHANNELS = "whatsapp_channels"
    const val PAGE_WHATSAPP_STATUS = "whatsapp_status"

    private val tiktokTrillDefinition: ProtectedAppDefinition by lazy {
        PageShieldDefaultCatalog.createTikTokDefinition(PACKAGE_TIKTOK_TRILL)
    }

    private val whatsappBusinessDefinition: ProtectedAppDefinition by lazy {
        PageShieldDefaultCatalog.createWhatsAppDefinition(PACKAGE_WHATSAPP_BUSINESS)
    }

    /**
     * قائمة التطبيقات المعرفة برمجياً في السجل.
     */
    val registeredApps: List<ProtectedAppDefinition> by lazy {
        listOf(
            PageShieldDefaultCatalog.createYouTubeDefinition(),
            PageShieldDefaultCatalog.createFacebookDefinition(),
            PageShieldDefaultCatalog.createInstagramDefinition(),
            PageShieldDefaultCatalog.createTikTokDefinition(PACKAGE_TIKTOK),
            PageShieldDefaultCatalog.createSnapchatDefinition(),
            PageShieldDefaultCatalog.createWhatsAppDefinition(PACKAGE_WHATSAPP)
        )
    }

    fun canonicalPackageName(packageName: String): String = when {
        packageName.equals(PACKAGE_TIKTOK_TRILL, ignoreCase = true) -> PACKAGE_TIKTOK
        packageName.equals(PACKAGE_WHATSAPP_BUSINESS, ignoreCase = true) -> PACKAGE_WHATSAPP
        else -> packageName
    }

    fun packageAliases(canonicalPackage: String): List<String> = when {
        canonicalPackage.equals(PACKAGE_TIKTOK, ignoreCase = true) -> listOf(PACKAGE_TIKTOK, PACKAGE_TIKTOK_TRILL)
        canonicalPackage.equals(PACKAGE_WHATSAPP, ignoreCase = true) -> listOf(PACKAGE_WHATSAPP, PACKAGE_WHATSAPP_BUSINESS)
        else -> listOf(canonicalPackage)
    }

    fun findApp(packageName: String): ProtectedAppDefinition? = when {
        packageName.equals(PACKAGE_TIKTOK_TRILL, ignoreCase = true) -> tiktokTrillDefinition
        packageName.equals(PACKAGE_WHATSAPP_BUSINESS, ignoreCase = true) -> whatsappBusinessDefinition
        else -> registeredApps.firstOrNull { it.packageName.equals(packageName, ignoreCase = true) }
    }

    fun findPage(packageName: String, pageId: String): ProtectedPageDefinition? {
        return findApp(packageName)?.pages?.firstOrNull { it.pageId == pageId }
    }

    /**
     * Evaluates a page rule with the non-overridable auth/settings exclusion guard
     * and dynamic 3-tier rule resolution (remote signed cache -> bundled JSON -> Kotlin fallback).
     */
    fun isPageDetected(page: ProtectedPageDefinition, context: PageEvaluationContext): Boolean {
        if (context.isAuthExcluded()) return false
        val activeStrategy = PageShieldRuleStore.resolveStrategy(page.pageId, page.detectorStrategy)
        return activeStrategy.isPageDetected(context)
    }
}
