package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import androidx.annotation.FontRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusCustomizationBinding
import com.drmohammed.antiporn.databinding.ItemPlusChoiceCardBinding
import com.drmohammed.antiporn.plus.domain.PlusThemeApplier
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Unified Hisn Plus Customization Studio featuring live theme & offline Arabic font preview
 * for both Free and Plus users, plus badge visibility toggles and WP 2.2/2.3/2.5 slots.
 */
class PlusCustomizationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlusCustomizationBinding
    private lateinit var iconsAndBrandingBinder: PlusIconsAndBrandingSectionBinder
    private lateinit var homeAndWaqfaBinder: PlusHomeAndWaqfaSectionBinder
    private val viewModel: PlusCustomizationViewModel by viewModel()
    private val plusThemeApplier: PlusThemeApplier by inject()
    private var lastSyncedHostBackdropKey: Triple<Boolean, PlusThemeId, PlusBackdropStyleId>? = null
    private var suppressSwitchCallbacks = false
    private var suppressBackdropChipCallback = false
    private var lastRenderedState: PlusCustomizationUiState? = null
    private var lastRenderedThemeId: PlusThemeId? = null
    private var lastRenderedSavedThemeId: PlusThemeId? = null
    private var lastRenderedFontId: PlusFontId? = null
    private var lastRenderedSavedFontId: PlusFontId? = null
    private var lastRenderedPreviewThemeId: PlusThemeId? = null
    private var lastRenderedPreviewFontId: PlusFontId? = null
    private var lastRenderedPreviewBackdropStyleId: PlusBackdropStyleId? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityPlusCustomizationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootPlusStudio) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        binding.toolbarPlusStudio.setNavigationOnClickListener { finish() }
        val isRestoredInstance = savedInstanceState != null
        if (savedInstanceState != null) {
            val restoredTheme = PlusThemeId.entries.firstOrNull { it.name == savedInstanceState.getString(KEY_PREVIEW_THEME) }
                ?: viewModel.uiState.value.previewThemeId
            val restoredFont = PlusFontId.entries.firstOrNull { it.name == savedInstanceState.getString(KEY_PREVIEW_FONT) }
                ?: viewModel.uiState.value.previewFontId
            val restoredBackdrop = PlusBackdropStyleId.entries.firstOrNull {
                it.name == savedInstanceState.getString(KEY_PREVIEW_BACKDROP_STYLE)
            } ?: viewModel.uiState.value.previewBackdropStyleId
            val restoredIcon = PlusIconId.entries.firstOrNull { it.name == savedInstanceState.getString(KEY_SELECTED_ICON) }
                ?: viewModel.uiState.value.selectedIconId
            val restoredHero = PlusHeroStyleId.entries.firstOrNull { it.name == savedInstanceState.getString(KEY_SELECTED_HERO) }
                ?: viewModel.uiState.value.selectedHeroStyleId
            val restoredWaqfa = PlusWaqfaStyleId.entries.firstOrNull { it.name == savedInstanceState.getString(KEY_SELECTED_WAQFA) }
                ?: viewModel.uiState.value.selectedWaqfaStyleId
            viewModel.restoreFromBundleIfNeeded(
                themeId = restoredTheme,
                fontId = restoredFont,
                backdropStyleId = restoredBackdrop,
                iconId = restoredIcon,
                heroStyleId = restoredHero,
                waqfaStyleId = restoredWaqfa
            )
        } else {
            viewModel.markInitialLaunchWithoutBundle()
        }
        iconsAndBrandingBinder = PlusIconsAndBrandingSectionBinder(
            this, binding,
            onIconSelected = { viewModel.onIconSelected(it) },
            onApplyIconClicked = { viewModel.onApplyIconClicked() },
            onSaveDoBranding = { org, lock, hide -> viewModel.onSaveDoBranding(org, lock, hide) },
            onResetDoBranding = { viewModel.onResetDoBranding() },
            isRestoredInstance = isRestoredInstance
        )
        homeAndWaqfaBinder = PlusHomeAndWaqfaSectionBinder(
            this, binding,
            onHeroStyleSelected = { viewModel.onHeroStyleSelected(it) },
            onSaveHomeHero = { style, pledge -> viewModel.onSaveHomeHero(style, pledge) },
            onResetHomeHero = { viewModel.onResetHomeHero() },
            onWaqfaStyleSelected = { viewModel.onWaqfaStyleSelected(it) },
            onSaveWaqfaStyle = { viewModel.onSaveWaqfaStyle(it) },
            isRestoredInstance = isRestoredInstance
        )
        setupListeners()
        observeState()
        scrollToInitialSectionIfNeeded()
        showPendingFeedbackIfPresent()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val state = lastRenderedState ?: viewModel.uiState.value
        outState.putString(KEY_PREVIEW_THEME, state.previewThemeId.name)
        outState.putString(KEY_PREVIEW_FONT, state.previewFontId.name)
        outState.putString(KEY_PREVIEW_BACKDROP_STYLE, state.previewBackdropStyleId.name)
        outState.putString(KEY_SELECTED_ICON, state.selectedIconId.name)
        outState.putString(KEY_SELECTED_HERO, state.selectedHeroStyleId.name)
        outState.putString(KEY_SELECTED_WAQFA, state.selectedWaqfaStyleId.name)
    }

    private fun setupListeners() {
        binding.btnStickyApply.setOnClickListener { viewModel.onApplyPreviewClicked() }

        binding.chipGroupBackdropStyle.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressBackdropChipCallback) return@setOnCheckedStateChangeListener
            val styleId = when (checkedIds.firstOrNull()) {
                R.id.chipBackdropSoftBlur -> PlusBackdropStyleId.SOFT_BLUR
                R.id.chipBackdropSharp -> PlusBackdropStyleId.SHARP
                R.id.chipBackdropOff -> PlusBackdropStyleId.OFF
                else -> return@setOnCheckedStateChangeListener
            }
            viewModel.onBackdropStyleSelected(styleId)
        }

        binding.switchShowHomeRibbon.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                val state = lastRenderedState
                if (state?.isPlusActive != true) {
                    suppressSwitchCallbacks = true
                    binding.switchShowHomeRibbon.isChecked = false
                    suppressSwitchCallbacks = false
                }
                viewModel.onToggleHomeRibbon(isChecked)
            }
        }
        binding.switchShowAccountabilityStar.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                val state = lastRenderedState
                if (state?.isPlusActive != true) {
                    suppressSwitchCallbacks = true
                    binding.switchShowAccountabilityStar.isChecked = false
                    suppressSwitchCallbacks = false
                }
                viewModel.onToggleAccountabilityStar(isChecked)
            }
        }
        iconsAndBrandingBinder.bindListeners()
        homeAndWaqfaBinder.bindListeners()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> renderState(state) }
                }
                launch {
                    viewModel.events.collect { event -> handleEvent(event) }
                }
            }
        }
    }

    private fun renderState(state: PlusCustomizationUiState) {
        lastRenderedState = state

        val hostBackdropKey = Triple(
            state.isPlusActive,
            state.savedPrefs.themeId,
            state.savedPrefs.backdropStyleId
        )
        if (lastSyncedHostBackdropKey != hostBackdropKey) {
            val isFirstRender = lastSyncedHostBackdropKey == null
            lastSyncedHostBackdropKey = hostBackdropKey
            if (!isFirstRender) {
                plusThemeApplier.syncActivityBackdrop(this)
            }
        }

        binding.tvPreviewBanner.setText(
            if (state.isPlusActive) {
                R.string.plus_studio_preview_banner_active
            } else {
                R.string.plus_studio_preview_banner_free
            }
        )

        binding.cardStickyApplyBar.isVisible = !state.isPlusActive || state.hasPendingPreviewChanges
        binding.btnStickyApply.setText(
            if (state.isPlusActive) R.string.plus_studio_apply_cta else R.string.plus_studio_upgrade_to_apply
        )

        suppressSwitchCallbacks = true
        binding.switchShowHomeRibbon.isChecked = state.isPlusActive && state.savedPrefs.showHomeRibbon
        binding.switchShowAccountabilityStar.isChecked = state.isPlusActive && state.savedPrefs.showAccountabilityStar
        suppressSwitchCallbacks = false

        val targetChipId = when (state.previewBackdropStyleId) {
            PlusBackdropStyleId.SOFT_BLUR -> R.id.chipBackdropSoftBlur
            PlusBackdropStyleId.SHARP -> R.id.chipBackdropSharp
            PlusBackdropStyleId.OFF -> R.id.chipBackdropOff
        }
        if (binding.chipGroupBackdropStyle.checkedChipId != targetChipId) {
            suppressBackdropChipCallback = true
            binding.chipGroupBackdropStyle.check(targetChipId)
            suppressBackdropChipCallback = false
        }

        if (lastRenderedPreviewThemeId != state.previewThemeId ||
            lastRenderedPreviewFontId != state.previewFontId ||
            lastRenderedPreviewBackdropStyleId != state.previewBackdropStyleId
        ) {
            lastRenderedPreviewThemeId = state.previewThemeId
            lastRenderedPreviewFontId = state.previewFontId
            lastRenderedPreviewBackdropStyleId = state.previewBackdropStyleId
            renderLivePreviewCard(state.previewThemeId, state.previewFontId, state.previewBackdropStyleId)
        }
        if (lastRenderedThemeId != state.previewThemeId ||
            lastRenderedSavedThemeId != state.savedPrefs.themeId
        ) {
            lastRenderedThemeId = state.previewThemeId
            lastRenderedSavedThemeId = state.savedPrefs.themeId
            renderThemeOptions(state.previewThemeId, state.savedPrefs.themeId)
        }
        if (lastRenderedFontId != state.previewFontId ||
            lastRenderedSavedFontId != state.savedPrefs.fontId
        ) {
            lastRenderedFontId = state.previewFontId
            lastRenderedSavedFontId = state.savedPrefs.fontId
            renderFontOptions(state.previewFontId, state.savedPrefs.fontId)
        }
        iconsAndBrandingBinder.render(state)
        homeAndWaqfaBinder.render(state)
    }

    private fun renderLivePreviewCard(
        themeId: PlusThemeId,
        fontId: PlusFontId,
        backdropStyleId: PlusBackdropStyleId
    ) {
        val themedContext = wrappedThemeContext(themeId)
        binding.viewLivePreviewBackdrop.configure(
            themeId = themeId,
            styleId = backdropStyleId,
            isWaqfaMode = false,
            contextForTokens = themedContext
        )
        val canvasColor = resolveThemeColor(themedContext, com.google.android.material.R.attr.colorSurface)
        val surfaceColor = resolveThemeColor(themedContext, com.google.android.material.R.attr.colorSurfaceContainer)
        val onSurface = resolveThemeColor(themedContext, com.google.android.material.R.attr.colorOnSurface)
        val onSurfaceVariant = resolveThemeColor(themedContext, com.google.android.material.R.attr.colorOnSurfaceVariant)
        val primary = resolveThemeColor(themedContext, androidx.appcompat.R.attr.colorPrimary)
        val onPrimary = resolveThemeColor(themedContext, com.google.android.material.R.attr.colorOnPrimary)
        val outline = resolveThemeColor(themedContext, com.google.android.material.R.attr.colorOutlineVariant)

        binding.cardLivePreview.setCardBackgroundColor(canvasColor)
        binding.cardLivePreview.strokeColor = outline
        binding.cardLivePreviewInner.setCardBackgroundColor(surfaceColor)
        binding.cardLivePreviewInner.strokeColor = outline
        binding.tvPreviewBadge.setTextColor(
            resolveThemeColor(themedContext, R.attr.colorOnPlusGoldContainer)
        )
        binding.tvPreviewTitle.setTextColor(onSurface)
        binding.tvPreviewBody.setTextColor(onSurfaceVariant)
        binding.btnPreviewSampleAction.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnPreviewSampleAction.setTextColor(onPrimary)

        val previewTypeface = ResourcesCompat.getFont(this, fontFamilyRes(fontId))
        if (previewTypeface != null) {
            binding.tvPreviewBadge.typeface = previewTypeface
            binding.tvPreviewTitle.typeface = previewTypeface
            binding.tvPreviewBody.typeface = previewTypeface
            binding.btnPreviewSampleAction.typeface = previewTypeface
        }
    }

    private fun renderThemeOptions(selectedTheme: PlusThemeId, savedTheme: PlusThemeId) {
        val container = binding.containerThemeSwatches.apply { removeAllViews() }
        val dp = resources.displayMetrics.density
        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val defaultStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)

        PlusThemeId.entries.forEachIndexed { index, themeId ->
            val cardBinding = ItemPlusChoiceCardBinding.inflate(layoutInflater, container, false)
            val isSelected = themeId == selectedTheme
            val isActive = themeId == savedTheme
            val themed = wrappedThemeContext(themeId)
            val swatchPrimary = resolveThemeColor(themed, androidx.appcompat.R.attr.colorPrimary)
            val swatchSurface = resolveThemeColor(themed, com.google.android.material.R.attr.colorSurface)

            cardBinding.cardChoiceRoot.strokeColor = if (isSelected) goldStroke else defaultStroke
            cardBinding.cardChoiceRoot.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            cardBinding.cardChoiceRoot.setOnClickListener { viewModel.onThemeSelected(themeId) }
            cardBinding.viewChoiceSwatch.isVisible = true
            cardBinding.viewChoiceSwatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(swatchSurface)
                setStroke((2.5f * dp).toInt(), swatchPrimary)
            }
            cardBinding.tvChoiceTitle.setText(themeTitleRes(themeId))
            cardBinding.tvChoiceSubtitle.isVisible = false
            cardBinding.tvChoiceBadge.isVisible = isActive
            if (isActive) {
                cardBinding.tvChoiceBadge.setText(R.string.plus_icon_active_badge)
                cardBinding.tvChoiceBadge.setTextColor(primaryColor)
            }

            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) topMargin = (8 * dp).toInt()
            }
            container.addView(cardBinding.root, params)
        }
    }

    private fun renderFontOptions(selectedFont: PlusFontId, savedFont: PlusFontId) {
        val container = binding.containerFontOptions.apply { removeAllViews() }
        val dp = resources.displayMetrics.density
        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val defaultStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)

        PlusFontId.entries.forEachIndexed { index, fontId ->
            val cardBinding = ItemPlusChoiceCardBinding.inflate(layoutInflater, container, false)
            val isSelected = fontId == selectedFont
            val isActive = fontId == savedFont
            val typeface = ResourcesCompat.getFont(this, fontFamilyRes(fontId))

            cardBinding.cardChoiceRoot.strokeColor = if (isSelected) goldStroke else defaultStroke
            cardBinding.cardChoiceRoot.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            cardBinding.cardChoiceRoot.setOnClickListener { viewModel.onFontSelected(fontId) }
            cardBinding.viewChoiceSwatch.isVisible = false
            cardBinding.tvChoiceTitle.setText(fontTitleRes(fontId))
            cardBinding.tvChoiceSubtitle.isVisible = true
            cardBinding.tvChoiceSubtitle.setText(R.string.plus_font_sample)
            if (typeface != null) {
                cardBinding.tvChoiceTitle.typeface = typeface
                cardBinding.tvChoiceSubtitle.typeface = typeface
            }
            cardBinding.tvChoiceBadge.isVisible = isActive
            if (isActive) {
                cardBinding.tvChoiceBadge.setText(R.string.plus_icon_active_badge)
                cardBinding.tvChoiceBadge.setTextColor(primaryColor)
            }

            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) topMargin = (8 * dp).toInt()
            }
            container.addView(cardBinding.root, params)
        }
    }

    private fun handleEvent(event: PlusCustomizationEvent) {
        when (event) {
            is PlusCustomizationEvent.RecreateForAppearance -> {
                event.pendingFeedbackRes?.let { resId ->
                    intent?.putExtra(EXTRA_PENDING_FEEDBACK_RES, resId)
                }
                recreate()
            }
            PlusCustomizationEvent.OpenPaywall -> {
                startActivity(Intent(this, HisnPlusActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
            }
            is PlusCustomizationEvent.ShowFeedback -> {
                HisnFeedback.show(
                    binding.root,
                    event.messageRes,
                    if (event.isError) HisnFeedback.Severity.ERROR else HisnFeedback.Severity.SUCCESS
                )
            }
        }
    }

    private fun showPendingFeedbackIfPresent() {
        val messageRes = intent?.getIntExtra(EXTRA_PENDING_FEEDBACK_RES, 0) ?: 0
        if (messageRes != 0) {
            intent?.removeExtra(EXTRA_PENDING_FEEDBACK_RES)
            binding.root.post {
                if (!isFinishing && !isDestroyed) {
                    HisnFeedback.show(binding.root, messageRes, HisnFeedback.Severity.SUCCESS)
                }
            }
        }
    }

    private fun scrollToInitialSectionIfNeeded() {
        val target = intent?.getStringExtra(EXTRA_INITIAL_SECTION) ?: return
        val targetView: View = when (target) {
            SECTION_THEMES -> binding.sectionThemes
            SECTION_FONTS -> binding.sectionFonts
            SECTION_ICONS -> binding.sectionIcons
            SECTION_HERO_DO -> binding.sectionHeroDo
            SECTION_HOME_HERO -> binding.sectionHomeHero
            SECTION_WAQFA -> binding.sectionWaqfa
            else -> return
        }
        binding.scrollPlusStudio.post {
            binding.scrollPlusStudio.smoothScrollTo(0, targetView.top)
        }
    }

    private fun wrappedThemeContext(themeId: PlusThemeId): Context {
        val baseContext = createConfigurationContext(resources.configuration)
        return ContextThemeWrapper(baseContext, R.style.Theme_Antiporn).apply {
            PlusThemeApplier.themeOverlayRes(themeId)?.let { overlayRes ->
                theme.applyStyle(overlayRes, true)
            }
        }
    }

    private fun resolveThemeColor(context: Context, attr: Int): Int =
        MaterialColors.getColor(context, attr, 0)

    @StringRes
    private fun themeTitleRes(themeId: PlusThemeId): Int = when (themeId) {
        PlusThemeId.DEFAULT_EMERALD -> R.string.plus_theme_emerald
        PlusThemeId.MIDNIGHT_AMOLED -> R.string.plus_theme_amoled
        PlusThemeId.DEEP_SAPPHIRE -> R.string.plus_theme_sapphire
        PlusThemeId.WARM_PARCHMENT -> R.string.plus_theme_parchment
        PlusThemeId.MINIMAL_SLATE -> R.string.plus_theme_slate
    }

    @StringRes
    private fun fontTitleRes(fontId: PlusFontId): Int = when (fontId) {
        PlusFontId.TAJAWAL -> R.string.plus_font_tajawal
        PlusFontId.CAIRO -> R.string.plus_font_cairo
        PlusFontId.IBM_PLEX_ARABIC -> R.string.plus_font_ibm_plex
        PlusFontId.AMIRI -> R.string.plus_font_amiri
    }

    @FontRes
    private fun fontFamilyRes(fontId: PlusFontId): Int = when (fontId) {
        PlusFontId.TAJAWAL -> R.font.hisn_font_primary
        PlusFontId.CAIRO -> R.font.hisn_font_cairo
        PlusFontId.IBM_PLEX_ARABIC -> R.font.hisn_font_ibm_plex
        PlusFontId.AMIRI -> R.font.hisn_font_amiri
    }

    companion object {
        const val EXTRA_INITIAL_SECTION = "extra_plus_initial_section"
        const val SECTION_THEMES = "themes"
        const val SECTION_FONTS = "fonts"
        const val SECTION_ICONS = "icons"
        const val SECTION_HERO_DO = "hero_do"
        const val SECTION_HOME_HERO = "home_hero"
        const val SECTION_WAQFA = "waqfa"
        private const val KEY_PREVIEW_THEME = "key_plus_preview_theme"
        private const val KEY_PREVIEW_FONT = "key_plus_preview_font"
        private const val KEY_PREVIEW_BACKDROP_STYLE = "key_plus_preview_backdrop_style"
        private const val KEY_SELECTED_ICON = "key_plus_selected_icon"
        private const val KEY_SELECTED_HERO = "key_plus_selected_hero"
        private const val KEY_SELECTED_WAQFA = "key_plus_selected_waqfa"
        private const val EXTRA_PENDING_FEEDBACK_RES = "extra_plus_pending_feedback_res"

        fun createIntent(context: Context, initialSection: String? = null): Intent =
            Intent(context, PlusCustomizationActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (!initialSection.isNullOrBlank()) {
                    putExtra(EXTRA_INITIAL_SECTION, initialSection)
                }
            }
    }
}
