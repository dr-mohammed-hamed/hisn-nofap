package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.AnyRes
import androidx.annotation.FontRes
import androidx.annotation.StringRes
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemPlusThemeClosetCardBinding
import com.drmohammed.antiporn.plus.domain.PlusThemeApplier
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.google.android.material.color.MaterialColors
import timber.log.Timber

data class ClosetPreviewParams(
    val selectedThemeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD,
    val savedThemeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD,
    val fontId: PlusFontId = PlusFontId.TAJAWAL,
    val backdropStyleId: PlusBackdropStyleId = PlusBackdropStyleId.SOFT_BLUR,
    val heroStyleId: PlusHeroStyleId = PlusHeroStyleId.CLASSIC,
    val heroCustomPledge: String? = null,
    val selectedIconId: PlusIconId = PlusIconId.DEFAULT
)

/**
 * Horizontal 5-card vertical "Theme Closet" preview adapter rendering a live mini Home Screen
 * for each [PlusThemeId] with Islamic geometric backdrop, Arabic font, Hero Shield style,
 * custom pledge, and selected app icon preview (without auto-switching launcher icon).
 */
class PlusThemeClosetAdapter(
    private val onThemeClicked: (PlusThemeId) -> Unit
) : RecyclerView.Adapter<PlusThemeClosetAdapter.ClosetViewHolder>() {

    private val themes: List<PlusThemeId> = PlusThemeId.entries
    private var params: ClosetPreviewParams = ClosetPreviewParams()
    private val themedContexts = mutableMapOf<PlusThemeId, Context>()
    private val cachedTypefaces = mutableMapOf<PlusFontId, Typeface?>()

    fun updateParams(newParams: ClosetPreviewParams) {
        if (newParams == params) return
        val prev = params
        params = newParams
        val onlySelectionChanged = prev.selectedThemeId != newParams.selectedThemeId &&
            prev.savedThemeId == newParams.savedThemeId &&
            prev.fontId == newParams.fontId &&
            prev.backdropStyleId == newParams.backdropStyleId &&
            prev.heroStyleId == newParams.heroStyleId &&
            prev.heroCustomPledge == newParams.heroCustomPledge &&
            prev.selectedIconId == newParams.selectedIconId
        if (onlySelectionChanged) {
            notifyItemChanged(prev.selectedThemeId.ordinal, PAYLOAD_SELECTION_ONLY)
            notifyItemChanged(newParams.selectedThemeId.ordinal, PAYLOAD_SELECTION_ONLY)
        } else {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STYLE_UPDATE)
        }
    }

    fun clearCaches() {
        themedContexts.clear()
        cachedTypefaces.clear()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ClosetViewHolder {
        val binding = ItemPlusThemeClosetCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ClosetViewHolder(binding, ::getThemedContext, ::getTypeface)
    }

    override fun onBindViewHolder(holder: ClosetViewHolder, position: Int) {
        holder.bind(themes[position], params, onThemeClicked)
    }

    override fun onBindViewHolder(
        holder: ClosetViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION_ONLY }) {
            holder.bindSelectionOnly(themes[position], params)
            return
        }
        holder.bind(themes[position], params, onThemeClicked)
    }

    override fun onViewRecycled(holder: ClosetViewHolder) {
        holder.releaseBackdrop()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = themes.size

    private fun getThemedContext(base: Context, themeId: PlusThemeId): Context =
        themedContexts.getOrPut(themeId) {
            val configCtx = base.createConfigurationContext(base.resources.configuration)
            ContextThemeWrapper(configCtx, R.style.Theme_Antiporn).apply {
                PlusThemeApplier.themeOverlayRes(themeId)?.let { overlayRes ->
                    theme.applyStyle(overlayRes, true)
                }
            }
        }

    private fun getTypeface(context: Context, fontId: PlusFontId): Typeface? =
        cachedTypefaces.getOrPut(fontId) {
            ResourcesCompat.getFont(context, fontFamilyRes(fontId))
        }

    class ClosetViewHolder(
        private val binding: ItemPlusThemeClosetCardBinding,
        private val themedContextProvider: (Context, PlusThemeId) -> Context,
        private val typefaceProvider: (Context, PlusFontId) -> Typeface?
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bindSelectionOnly(themeId: PlusThemeId, params: ClosetPreviewParams) {
            val context = binding.root.context
            val dp = context.resources.displayMetrics.density
            val themedContext = themedContextProvider(context, themeId)
            val outline = resolveColor(themedContext, com.google.android.material.R.attr.colorOutlineVariant)
            val gold = resolveColor(themedContext, R.attr.colorPlusGold)
            val isSelected = themeId == params.selectedThemeId
            val isSavedActive = themeId == params.savedThemeId

            binding.cardClosetRoot.strokeColor = if (isSelected) gold else outline
            binding.cardClosetRoot.strokeWidth = ((if (isSelected) 2.5f else 1f) * dp).toInt()
            val targetScale = if (isSelected) 1.0f else 0.94f
            binding.cardClosetRoot.scaleX = targetScale
            binding.cardClosetRoot.scaleY = targetScale
            updateAccessibility(context, themeId, isSelected, isSavedActive)
        }

        fun bind(
            themeId: PlusThemeId,
            params: ClosetPreviewParams,
            onThemeClicked: (PlusThemeId) -> Unit
        ) {
            val context = binding.root.context
            val dp = context.resources.displayMetrics.density
            val themedContext = themedContextProvider(context, themeId)

            binding.viewClosetBackdrop.configure(
                themeId = themeId,
                styleId = params.backdropStyleId,
                isWaqfaMode = false,
                contextForTokens = themedContext
            )

            val surfaceColor = resolveColor(themedContext, com.google.android.material.R.attr.colorSurface)
            val surfaceContainer = resolveColor(themedContext, com.google.android.material.R.attr.colorSurfaceContainer)
            val onSurface = resolveColor(themedContext, com.google.android.material.R.attr.colorOnSurface)
            val onSurfaceVariant = resolveColor(themedContext, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val primary = resolveColor(themedContext, androidx.appcompat.R.attr.colorPrimary)
            val onPrimary = resolveColor(themedContext, com.google.android.material.R.attr.colorOnPrimary)
            val outline = resolveColor(themedContext, com.google.android.material.R.attr.colorOutlineVariant)
            val gold = resolveColor(themedContext, R.attr.colorPlusGold)
            val onGoldContainer = resolveColor(themedContext, R.attr.colorOnPlusGoldContainer)

            val isSelected = themeId == params.selectedThemeId
            val isSavedActive = themeId == params.savedThemeId

            binding.cardClosetRoot.setCardBackgroundColor(surfaceColor)
            binding.cardClosetRoot.strokeColor = if (isSelected) gold else outline
            binding.cardClosetRoot.strokeWidth = ((if (isSelected) 2.5f else 1f) * dp).toInt()
            val targetScale = if (isSelected) 1.0f else 0.94f
            binding.cardClosetRoot.scaleX = targetScale
            binding.cardClosetRoot.scaleY = targetScale
            binding.cardClosetRoot.setOnClickListener { onThemeClicked(themeId) }
            updateAccessibility(context, themeId, isSelected, isSavedActive)

            val iconTitleRes = themeTitleRes(themeId)
            binding.ivClosetAppIcon.setImageResource(iconDrawableRes(params.selectedIconId))
            binding.tvClosetThemeName.setText(iconTitleRes)
            binding.tvClosetThemeName.setTextColor(onSurface)
            binding.tvClosetActiveBadge.isVisible = isSavedActive
            binding.tvClosetActiveBadge.setTextColor(onGoldContainer)

            when (params.heroStyleId) {
                PlusHeroStyleId.CLASSIC -> {
                    binding.cardClosetHero.setCardBackgroundColor(surfaceContainer)
                    binding.cardClosetHero.strokeColor = outline
                    binding.cardClosetHero.strokeWidth = dp.toInt()
                    binding.ivClosetHeroGeoOverlay.isVisible = false
                }
                PlusHeroStyleId.GEOMETRIC -> {
                    binding.cardClosetHero.setCardBackgroundColor(surfaceContainer)
                    binding.cardClosetHero.strokeColor = gold
                    binding.cardClosetHero.strokeWidth = (1.5f * dp).toInt()
                    binding.ivClosetHeroGeoOverlay.isVisible = true
                }
                PlusHeroStyleId.MINIMAL -> {
                    binding.cardClosetHero.setCardBackgroundColor(Color.TRANSPARENT)
                    binding.cardClosetHero.strokeWidth = 0
                    binding.ivClosetHeroGeoOverlay.isVisible = false
                }
            }

            val primaryTint = ColorStateList.valueOf(primary)
            ImageViewCompat.setImageTintList(binding.ivClosetHeroShield, primaryTint)
            binding.tvClosetHeroTitle.setTextColor(onSurface)
            val pledgeText = params.heroCustomPledge?.trim().takeUnless { it.isNullOrEmpty() }
            if (pledgeText != null) {
                binding.tvClosetHeroPledge.text = pledgeText
            } else {
                binding.tvClosetHeroPledge.setText(R.string.plus_hero_preset_ayah)
            }
            binding.tvClosetHeroPledge.setTextColor(onSurfaceVariant)

            binding.cardClosetWaqfa.setCardBackgroundColor(surfaceContainer)
            binding.cardClosetWaqfa.strokeColor = outline
            ImageViewCompat.setImageTintList(binding.ivClosetWaqfaIcon, primaryTint)
            binding.tvClosetWaqfaLabel.setTextColor(onSurface)

            binding.cardClosetShields.setCardBackgroundColor(surfaceContainer)
            binding.cardClosetShields.strokeColor = outline
            ImageViewCompat.setImageTintList(binding.ivClosetShieldsIcon, primaryTint)
            binding.tvClosetShieldsLabel.setTextColor(onSurface)

            binding.btnClosetSampleCta.backgroundTintList = primaryTint
            binding.btnClosetSampleCta.setTextColor(onPrimary)

            val typeface = typefaceProvider(context, params.fontId) ?: Typeface.DEFAULT
            binding.tvClosetThemeName.typeface = typeface
            binding.tvClosetActiveBadge.typeface = typeface
            binding.tvClosetHeroTitle.typeface = typeface
            binding.tvClosetHeroPledge.typeface = typeface
            binding.tvClosetWaqfaLabel.typeface = typeface
            binding.tvClosetShieldsLabel.typeface = typeface
            binding.btnClosetSampleCta.typeface = typeface
        }

        fun releaseBackdrop() {
            binding.viewClosetBackdrop.releaseTransientResources()
        }

        private fun updateAccessibility(
            context: Context,
            themeId: PlusThemeId,
            isSelected: Boolean,
            isSavedActive: Boolean
        ) {
            val title = context.getString(themeTitleRes(themeId))
            binding.cardClosetRoot.contentDescription = if (isSavedActive) {
                "$title — ${context.getString(R.string.plus_icon_active_badge)}"
            } else {
                title
            }
            binding.cardClosetRoot.isSelected = isSelected
            ViewCompat.setStateDescription(
                binding.cardClosetRoot,
                if (isSelected) context.getString(R.string.plus_studio_preview_card_badge_cd) else null
            )
        }

        private fun resolveColor(context: Context, attr: Int): Int {
            val typedValue = TypedValue()
            if (!context.theme.resolveAttribute(attr, typedValue, true)) {
                Timber.w("Missing theme attribute %d in PlusThemeClosetAdapter", attr)
                return Color.TRANSPARENT
            }
            return MaterialColors.getColor(context, attr, Color.TRANSPARENT)
        }
    }

    companion object {
        private const val PAYLOAD_STYLE_UPDATE = "payload_style_update"
        private const val PAYLOAD_SELECTION_ONLY = "payload_selection_only"

        @StringRes
        fun themeTitleRes(themeId: PlusThemeId): Int = when (themeId) {
            PlusThemeId.DEFAULT_EMERALD -> R.string.plus_theme_emerald
            PlusThemeId.MIDNIGHT_AMOLED -> R.string.plus_theme_amoled
            PlusThemeId.DEEP_SAPPHIRE -> R.string.plus_theme_sapphire
            PlusThemeId.WARM_PARCHMENT -> R.string.plus_theme_parchment
            PlusThemeId.MINIMAL_SLATE -> R.string.plus_theme_slate
        }

        @FontRes
        fun fontFamilyRes(fontId: PlusFontId): Int = when (fontId) {
            PlusFontId.TAJAWAL -> R.font.hisn_font_primary
            PlusFontId.CAIRO -> R.font.hisn_font_cairo
            PlusFontId.IBM_PLEX_ARABIC -> R.font.hisn_font_ibm_plex
            PlusFontId.AMIRI -> R.font.hisn_font_amiri
        }

        @AnyRes
        fun iconDrawableRes(iconId: PlusIconId): Int = when (iconId) {
            PlusIconId.DEFAULT -> R.mipmap.ic_launcher
            PlusIconId.PLUS_GOLD -> R.drawable.ic_plus_app_gold
            PlusIconId.PLUS_MIDNIGHT -> R.drawable.ic_plus_app_midnight
            PlusIconId.PLUS_EMERALD -> R.drawable.ic_plus_app_emerald
            PlusIconId.STEALTH_NOTES -> R.drawable.ic_plus_app_stealth_notes
            PlusIconId.STEALTH_CALCULATOR -> R.drawable.ic_plus_app_stealth_calc
            PlusIconId.STEALTH_UTILITY -> R.drawable.ic_plus_app_stealth_utility
            PlusIconId.STEALTH_WEATHER -> R.drawable.ic_plus_app_stealth_weather
        }
    }
}
