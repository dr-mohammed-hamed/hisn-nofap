package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusCustomizationBinding
import com.drmohammed.antiporn.plus.domain.PlusAppLockCoordinator
import com.drmohammed.antiporn.plus.domain.PlusThemeApplier
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import com.drmohammed.antiporn.ui.common.HisnFeedback
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Unified Hisn Plus Customization Studio featuring the interactive 5-card vertical Theme Closet
 * carousel and offline Arabic font preview for both Free and Plus users.
 */
class PlusCustomizationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlusCustomizationBinding
    private lateinit var appLockBinder: PlusAppLockSectionBinder
    private lateinit var iconsAndBrandingBinder: PlusIconsAndBrandingSectionBinder
    private lateinit var homeAndWaqfaBinder: PlusHomeAndWaqfaSectionBinder
    private lateinit var fontOptionsBinder: PlusFontOptionsBinder
    private lateinit var themeClosetAdapter: PlusThemeClosetAdapter
    private lateinit var themeClosetLayoutManager: LinearLayoutManager
    private val themeClosetSnapHelper = PagerSnapHelper()
    private val viewModel: PlusCustomizationViewModel by viewModel()
    private val appLockCoordinator: PlusAppLockCoordinator by inject()
    private val plusThemeApplier: PlusThemeApplier by inject()
    private var lastSyncedHostBackdropKey: Triple<Boolean, PlusThemeId, PlusBackdropStyleId>? = null
    private var suppressSwitchCallbacks = false
    private var suppressBackdropChipCallback = false
    private var hasScrolledClosetToInitial = false
    private lateinit var tabRouter: PlusStudioTabRouter
    private var lastRenderedState: PlusCustomizationUiState? = null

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

        setupThemeClosetCarousel()
        appLockBinder = PlusAppLockSectionBinder(
            this, binding, appLockCoordinator,
            onOpenPaywall = { handleEvent(PlusCustomizationEvent.OpenPaywall) },
            onToggleConfirmed = { viewModel.onToggleAppBiometricLock(it) },
            onTimeoutSelected = { viewModel.onAppLockTimeoutSelected(it) }
        ).also { it.restoreAndInitPrompt(savedInstanceState) }
        fontOptionsBinder = PlusFontOptionsBinder(this, binding) { viewModel.onFontSelected(it) }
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
            onHeroPledgeChanged = { viewModel.onHeroPledgePreviewChanged(it) },
            isRestoredInstance = isRestoredInstance
        )
        tabRouter = PlusStudioTabRouter(binding).also {
            it.setup(
                savedTabIndex = savedInstanceState?.getInt(KEY_SELECTED_TAB, -1) ?: -1,
                initialSection = intent?.getStringExtra(EXTRA_INITIAL_SECTION)
            )
        }
        setupListeners()
        observeState()
        showPendingFeedbackIfPresent()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val state = viewModel.uiState.value
        if (::tabRouter.isInitialized) outState.putInt(KEY_SELECTED_TAB, tabRouter.selectedTabIndex)
        if (::appLockBinder.isInitialized) appLockBinder.saveState(outState)
        outState.putString(KEY_PREVIEW_THEME, state.previewThemeId.name)
        outState.putString(KEY_PREVIEW_FONT, state.previewFontId.name)
        outState.putString(KEY_PREVIEW_BACKDROP_STYLE, state.previewBackdropStyleId.name)
        outState.putString(KEY_SELECTED_ICON, state.selectedIconId.name)
        outState.putString(KEY_SELECTED_HERO, state.selectedHeroStyleId.name)
        outState.putString(KEY_SELECTED_WAQFA, state.selectedWaqfaStyleId.name)
    }

    override fun onStop() {
        super.onStop()
        for (i in 0 until binding.rvThemeCloset.childCount) {
            val child = binding.rvThemeCloset.getChildAt(i) ?: continue
            (binding.rvThemeCloset.getChildViewHolder(child) as? PlusThemeClosetAdapter.ClosetViewHolder)
                ?.releaseBackdrop()
        }
    }

    override fun onDestroy() {
        binding.rvThemeCloset.adapter = null
        themeClosetAdapter.clearCaches()
        super.onDestroy()
    }

    private fun setupThemeClosetCarousel() {
        themeClosetLayoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        themeClosetAdapter = PlusThemeClosetAdapter { themeId ->
            snapClosetToPosition(themeId.ordinal, smooth = true)
            viewModel.onThemePreviewed(themeId)
        }
        binding.rvThemeCloset.apply {
            layoutManager = themeClosetLayoutManager
            adapter = themeClosetAdapter
            itemAnimator = null
            themeClosetSnapHelper.attachToRecyclerView(this)
            doOnLayout { rv ->
                val cardOuterWidthPx = (CLOSET_CARD_OUTER_WIDTH_DP * resources.displayMetrics.density).toInt()
                val sidePadding = ((rv.width - cardOuterWidthPx) / 2).coerceAtLeast(0)
                if (rv.paddingStart != sidePadding || rv.paddingEnd != sidePadding) {
                    rv.setPaddingRelative(sidePadding, rv.paddingTop, sidePadding, rv.paddingBottom)
                }
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) return
                    val snapView = themeClosetSnapHelper.findSnapView(themeClosetLayoutManager) ?: return
                    val position = themeClosetLayoutManager.getPosition(snapView)
                    val snappedTheme = PlusThemeId.entries.getOrNull(position) ?: return
                    if (snappedTheme != lastRenderedState?.previewThemeId) {
                        viewModel.onThemePreviewed(snappedTheme)
                    }
                }
            })
        }
    }

    private fun snapClosetToPosition(position: Int, smooth: Boolean) {
        binding.rvThemeCloset.post {
            val view = themeClosetLayoutManager.findViewByPosition(position)
            if (view != null) {
                val dist = themeClosetSnapHelper.calculateDistanceToFinalSnap(themeClosetLayoutManager, view)
                if (dist != null && (dist[0] != 0 || dist[1] != 0)) {
                    if (smooth) binding.rvThemeCloset.smoothScrollBy(dist[0], dist[1])
                    else binding.rvThemeCloset.scrollBy(dist[0], dist[1])
                }
                return@post
            }
            themeClosetLayoutManager.scrollToPositionWithOffset(position, 0)
            binding.rvThemeCloset.post {
                val laidOut = themeClosetLayoutManager.findViewByPosition(position) ?: return@post
                val dist = themeClosetSnapHelper.calculateDistanceToFinalSnap(themeClosetLayoutManager, laidOut)
                if (dist != null && (dist[0] != 0 || dist[1] != 0)) {
                    binding.rvThemeCloset.scrollBy(dist[0], dist[1])
                }
            }
        }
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
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            if (lastRenderedState?.isPlusActive != true) {
                syncSavedSwitches(viewModel.uiState.value)
            }
            viewModel.onToggleHomeRibbon(isChecked)
        }
        binding.switchShowAccountabilityStar.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            if (lastRenderedState?.isPlusActive != true) {
                syncSavedSwitches(viewModel.uiState.value)
            }
            viewModel.onToggleAccountabilityStar(isChecked)
        }
        appLockBinder.bindListeners()
        iconsAndBrandingBinder.bindListeners()
        homeAndWaqfaBinder.bindListeners()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect { state -> renderState(state) } }
                launch { viewModel.events.collect { event -> handleEvent(event) } }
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
            if (state.isPlusActive) R.string.plus_studio_preview_banner_active
            else R.string.plus_studio_preview_banner_free
        )
        binding.cardStickyApplyBar.isVisible = !state.isPlusActive || state.hasPendingPreviewChanges
        binding.btnStickyApply.setText(
            when {
                state.isPlusActive -> R.string.plus_studio_apply_cta
                state.trialEligible -> R.string.plus_studio_trial_to_apply
                else -> R.string.plus_studio_upgrade_to_apply
            }
        )
        syncSavedSwitches(state)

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

        themeClosetAdapter.updateParams(
            ClosetPreviewParams(
                selectedThemeId = state.previewThemeId,
                savedThemeId = state.savedPrefs.themeId,
                fontId = state.previewFontId,
                backdropStyleId = state.previewBackdropStyleId,
                heroStyleId = state.selectedHeroStyleId,
                heroCustomPledge = state.previewHeroCustomPledge,
                selectedIconId = state.selectedIconId
            )
        )
        if (!hasScrolledClosetToInitial) {
            hasScrolledClosetToInitial = true
            snapClosetToPosition(state.previewThemeId.ordinal, smooth = false)
        }

        fontOptionsBinder.renderIfChanged(state.previewFontId, state.savedPrefs.fontId)
        appLockBinder.render(state)
        iconsAndBrandingBinder.render(state)
        homeAndWaqfaBinder.render(state)
    }

    private fun syncSavedSwitches(state: PlusCustomizationUiState) {
        suppressSwitchCallbacks = true
        binding.switchShowHomeRibbon.isChecked = state.isPlusActive && state.savedPrefs.showHomeRibbon
        binding.switchShowAccountabilityStar.isChecked = state.isPlusActive && state.savedPrefs.showAccountabilityStar
        suppressSwitchCallbacks = false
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
            PlusCustomizationEvent.ResetTogglesFromSaved -> {
                val current = viewModel.uiState.value
                syncSavedSwitches(current)
                if (::appLockBinder.isInitialized) appLockBinder.resetFromSaved(current)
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

    companion object {
        const val EXTRA_INITIAL_SECTION = "extra_plus_initial_section"
        const val SECTION_THEMES = "themes"
        const val SECTION_FONTS = "fonts"
        const val SECTION_ICONS = "icons"
        const val SECTION_APP_LOCK = "app_lock"
        const val SECTION_HERO_DO = "hero_do"
        const val SECTION_HOME_HERO = "home_hero"
        const val SECTION_WAQFA = "waqfa"
        private const val KEY_SELECTED_TAB = "key_plus_selected_tab"
        private const val CLOSET_CARD_OUTER_WIDTH_DP = 256f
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
