package com.drmohammed.antiporn.plus.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityHisnPlusBinding
import com.drmohammed.antiporn.plus.data.PlusEntitlementStore
import com.drmohammed.antiporn.plus.domain.PlusThemeApplier
import com.drmohammed.antiporn.plus.domain.PlusTransparencyMeterResolver
import com.drmohammed.antiporn.plus.model.PlusConfigSource
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import com.drmohammed.antiporn.plus.model.PlusPaymentChannel
import com.drmohammed.antiporn.plus.model.PlusPaymentChannelRegion
import com.drmohammed.antiporn.plus.model.PlusPaymentRegion
import com.drmohammed.antiporn.plus.model.PlusPlan
import com.drmohammed.antiporn.plus.util.PlusActionValidator
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.util.Locale

class HisnPlusActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHisnPlusBinding
    private val viewModel: HisnPlusViewModel by viewModel()
    private val plusThemeApplier: PlusThemeApplier by inject()
    private lateinit var channelsAdapter: PlusChannelsAdapter
    private lateinit var meterCardBinder: PlusMeterCardBinder
    private lateinit var contentBinder: PlusScreenContentBinder
    private lateinit var voiceNoteController: PlusVoiceNotePlayerController
    private lateinit var stealthPreviewBinder: PlusStealthPreviewBinder
    private lateinit var actionsHelper: PlusExternalActionsHelper
    private val paymentReturnDetector = PlusPaymentReturnDetector()

    private var lastSyncedBackdropActiveState: Boolean? = null
    private var lastChannelClickAtMs = 0L
    private var lastRefreshTriggerElapsedMs = 0L
    private var lastShownWelcomeKey: String? = null
    private var hasShownTrialEndedThisSession = false
    private var isUpdatingPartnerChips = false
    private var isUpdatingRegionToggle = false
    private var selectedPaymentRegion: PlusPaymentRegion = PlusPaymentRegion.EGYPT
    private var lastInteractedChannelId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityHisnPlusBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (savedInstanceState != null) {
            selectedPaymentRegion = PlusPaymentRegion.entries.firstOrNull { it.name == savedInstanceState.getString(KEY_SELECTED_PAYMENT_REGION) } ?: PlusPaymentRegion.EGYPT
            lastInteractedChannelId = savedInstanceState.getString(KEY_LAST_INTERACTED_CHANNEL_ID)
            hasShownTrialEndedThisSession = savedInstanceState.getBoolean(KEY_TRIAL_ENDED_SHOWN, false)
            savedInstanceState.getString(KEY_RETURN_CHANNEL_ID)?.let { ch ->
                paymentReturnDetector.restoreState(PlusPaymentReturnDetector.SavedState(ch, savedInstanceState.getLong(KEY_RETURN_STARTED_AT), savedInstanceState.getBoolean(KEY_RETURN_LEFT)))
            }
        }
        supportFragmentManager.setFragmentResultListener(PlusTrialEndedBottomSheet.RESULT_KEY_TRIAL_ENDED_ACTION, this) { _, bundle ->
            if (bundle.getBoolean(PlusTrialEndedBottomSheet.EXTRA_CONTINUE_SUBSCRIPTION, false)) {
                binding.scrollHisnPlus.post { binding.scrollHisnPlus.smoothScrollTo(0, binding.layoutStandardPlans.top) }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootHisnPlus) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        binding.toolbarHisnPlus.setNavigationOnClickListener { finish() }
        actionsHelper = PlusExternalActionsHelper(this) { binding.root }
        stealthPreviewBinder = PlusStealthPreviewBinder(binding.includeStealthPreview) {
            startActivity(PlusCustomizationActivity.createIntent(this, PlusCustomizationActivity.SECTION_THEMES))
        }.also { it.setup() }
        voiceNoteController = PlusVoiceNotePlayerController(this, binding.includeVoiceNote).also { it.setup() }
        meterCardBinder = PlusMeterCardBinder(binding).also {
            it.setupComparisonToggle(savedInstanceState?.getBoolean(KEY_COMPARISON_EXPANDED, false) ?: false)
        }

        setupRecyclerViews()
        contentBinder = PlusScreenContentBinder(
            binding = binding,
            channelsAdapter = channelsAdapter,
            onSelectPlan = { viewModel.selectPlan(it) },
            onRefreshClicked = {
                if (!isDebounced()) viewModel.refreshAll(forceConfig = true, forceEntitlement = true)
            },
            onCopyGiftCode = { code ->
                actionsHelper.copyText(getString(R.string.plus_title), code, R.string.plus_req_code_copied, isSensitive = true)
            },
            onShareGiftCode = { code -> actionsHelper.shareGiftCode(code) },
            onRetryRequest = { req -> openPaymentSheet(req.giftMode, fromReturn = false) },
            onWelcomeCandidate = { maybeShowWelcomeBottomSheet() },
            onRegionToggleSynced = { isUpdatingRegionToggle = it },
            onPartnerChipsUpdating = { isUpdatingPartnerChips = it }
        ).also {
            it.setupPartnerToggle(savedInstanceState?.getBoolean(KEY_PARTNER_EXPANDED, false) ?: false)
        }

        setupListeners()
        observeState()
        lastRefreshTriggerElapsedMs = SystemClock.elapsedRealtime()
        viewModel.refreshAll(forceConfig = true)
    }

    override fun onStop() {
        paymentReturnDetector.onActivityStopped()
        voiceNoteController.onStop()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefreshTriggerElapsedMs >= RESUME_REFRESH_THROTTLE_MS) {
            lastRefreshTriggerElapsedMs = now
            viewModel.refreshAll(forceConfig = false)
        }
        paymentReturnDetector.peekReturnChannelIfEligible()?.let { returnedChannelId ->
            val state = viewModel.uiState.value
            val isPending = state.account.latestRequest?.status.equals("PENDING", true)
            if (!state.account.isPaidPlusActive && !isPending && !isFinishing && !isDestroyed) {
                if (openPaymentSheet(PlusGiftMode.SELF, fromReturn = true, preferredChannelId = returnedChannelId)) {
                    paymentReturnDetector.clear()
                }
            } else {
                paymentReturnDetector.clear()
            }
        }
    }

    private fun setupRecyclerViews() {
        binding.rvComparison.layoutManager = LinearLayoutManager(this)
        binding.rvComparison.adapter = PlusComparisonAdapter(PlusComparisonAdapter.buildDefaultItems())
        binding.rvComparison.itemAnimator = null

        channelsAdapter = PlusChannelsAdapter(
            onCopyClick = { channel ->
                if (isDebounced()) return@PlusChannelsAdapter
                lastInteractedChannelId = channel.id
                paymentReturnDetector.markPaymentActionStarted(channel.id)
                val label = if (Locale.getDefault().language.startsWith("ar")) channel.titleAr else channel.titleEn
                actionsHelper.copyText(label, channel.displayValue)
            },
            onOpenClick = { channel ->
                if (isDebounced()) return@PlusChannelsAdapter
                lastInteractedChannelId = channel.id
                if (actionsHelper.openChannel(channel)) {
                    paymentReturnDetector.markPaymentActionStarted(channel.id)
                }
            }
        )
        binding.rvPaymentMethods.layoutManager = LinearLayoutManager(this)
        binding.rvPaymentMethods.adapter = channelsAdapter
        binding.rvPaymentMethods.itemAnimator = null
    }

    private fun setupListeners() {
        binding.swipeRefreshPlus.setColorSchemeColors(
            MaterialColors.getColor(binding.swipeRefreshPlus, R.attr.colorPlusGold)
        )
        binding.swipeRefreshPlus.setProgressBackgroundColorSchemeColor(
            MaterialColors.getColor(binding.swipeRefreshPlus, com.google.android.material.R.attr.colorSurfaceContainer)
        )
        binding.swipeRefreshPlus.setOnRefreshListener {
            lastRefreshTriggerElapsedMs = SystemClock.elapsedRealtime()
            viewModel.refreshAll(forceConfig = true, forceEntitlement = true, fromPullToRefresh = true)
        }
        binding.btnOpenCustomization.setOnClickListener { startActivity(PlusCustomizationActivity.createIntent(this)) }
        binding.btnStartFreeTrial48h.setOnClickListener { if (!isDebounced()) viewModel.startFreeTrial() }
        binding.btnClaimGiftVault.setOnClickListener { viewModel.claimGiftVault() }
        binding.btnConfirmTransfer.setOnClickListener { openPaymentSheet(PlusGiftMode.SELF, fromReturn = false) }
        binding.btnGiftPlus.setOnClickListener { openGiftPaymentSheet() }
        binding.btnRedeemGift.setOnClickListener { supportFragmentManager.showSafely(PlusRedeemGiftBottomSheet.TAG) { PlusRedeemGiftBottomSheet.newInstance() } }
        binding.btnRetryConfig.setOnClickListener { if (!isDebounced()) viewModel.refreshAll(forceConfig = true) }
        binding.btnShareApp.setOnClickListener { if (!isDebounced()) actionsHelper.shareApp() }
        binding.toggleGroupPaymentRegion.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingRegionToggle) return@addOnButtonCheckedListener
            val region = when (checkedId) {
                R.id.btnRegionEgypt -> PlusPaymentRegion.EGYPT
                R.id.btnRegionIntl -> PlusPaymentRegion.INTERNATIONAL
                else -> return@addOnButtonCheckedListener
            }
            if (selectedPaymentRegion != region) {
                selectedPaymentRegion = region
                val enabled = viewModel.uiState.value.configSnapshot.config.enabledChannels()
                channelsAdapter.submitList(PlusPaymentChannelRegion.channelsForRegion(enabled, region))
            }
        }
        setupPartnerListeners()
    }

    private fun setupPartnerListeners() {
        binding.chipGroupPartnerAmounts.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isUpdatingPartnerChips) return@setOnCheckedStateChangeListener
            when (checkedIds.firstOrNull()) {
                R.id.chipPartner500 -> { binding.tilPartnerCustomAmount.error = null; viewModel.selectPlan(PlusPlan.PARTNER_500_ID) }
                R.id.chipPartner1000 -> { binding.tilPartnerCustomAmount.error = null; viewModel.selectPlan(PlusPlan.PARTNER_1000_ID) }
                R.id.chipPartnerCustom -> viewModel.selectPlan(PlusPlan.PARTNER_CUSTOM_ID)
                null -> {
                    val state = viewModel.uiState.value
                    val defaultId = state.configSnapshot.config.defaultPlan()?.id
                    if (!state.account.isPaidPlusActive && defaultId != null) viewModel.selectPlan(defaultId)
                    else contentBinder.restorePartnerChip(state.selectedPlanId)
                }
            }
        }
        binding.etPartnerCustomAmount.doAfterTextChanged { editable ->
            val parsed = editable?.toString()?.trim()?.toIntOrNull()
            viewModel.setCustomPartnerAmount(parsed)
            if (parsed != null && parsed in PlusPlan.MIN_CUSTOM_AMOUNT_EGP..PlusPlan.MAX_CUSTOM_AMOUNT_EGP) binding.tilPartnerCustomAmount.error = null
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect { renderState(it) } }
                launch { viewModel.feedbackEvents.collect { actionsHelper.handleFeedback(it, supportFragmentManager) } }
            }
        }
    }

    private fun renderState(state: HisnPlusUiState) {
        val isArabic = Locale.getDefault().language.startsWith("ar")
        val isPlusActive = state.account.isPlusActive
        if (lastSyncedBackdropActiveState != isPlusActive) {
            val isFirst = lastSyncedBackdropActiveState == null
            lastSyncedBackdropActiveState = isPlusActive
            if (!isFirst) plusThemeApplier.syncActivityBackdrop(this)
        }

        binding.swipeRefreshPlus.isRefreshing = state.isPullRefreshing
        binding.pbLoadingPlus.isVisible =
            !state.isPullRefreshing && (state.configSnapshot.isRefreshing || state.account.isRefreshing)
        binding.cardOfflineRetry.isVisible =
            state.configSnapshot.source == PlusConfigSource.FALLBACK && !state.configSnapshot.isRefreshing

        binding.cardFreeTrial48h.isVisible = state.account.trialEligible && !isPlusActive
        binding.btnStartFreeTrial48h.isEnabled = !state.isSubmitting
        contentBinder.renderActiveStatus(state.account.state)
        contentBinder.renderRequestStatus(state.account.latestRequest)
        binding.cardGiftVault.isVisible = state.account.giftVaultAvailable && !isPlusActive
        binding.btnClaimGiftVault.isEnabled = !state.isSubmitting

        val meterState = PlusTransparencyMeterResolver.resolve(
            meter = state.configSnapshot.config.transparencyMeter,
            entitlement = state.account.state,
            latestRequest = state.account.latestRequest,
            baseline = state.meterBaseline,
            isArabic = isArabic
        )
        meterCardBinder.bind(meterState)
        contentBinder.renderPlans(state, isArabic)
        contentBinder.renderPaymentChannels(state.configSnapshot.config.enabledChannels(), selectedPaymentRegion)

        val hasPendingReq = state.account.latestRequest?.status.equals("PENDING", true)
        val showStickyCta = !hasPendingReq && (!state.account.isPaidPlusActive || state.selectedPlan?.isPartnerPlan == true)
        binding.cardStickyConfirmBar.isVisible = showStickyCta
        val isTrialActive = (state.account.state as? PlusEntitlementState.Active)?.isTrial == true
        binding.btnConfirmTransfer.setText(if (isTrialActive || state.account.isPaidPlusActive) R.string.plus_cta_confirm_transfer else R.string.plus_cta_confirm_transfer_instant)

        val supportUrl = state.configSnapshot.config.supportTelegramUrl?.trim().orEmpty()
        val hasSupport = supportUrl.isNotEmpty() && PlusActionValidator.isSafeHttpsUrl(supportUrl)
        binding.btnSupportTelegram.isVisible = hasSupport
        binding.btnSupportTelegram.setOnClickListener(
            if (hasSupport) View.OnClickListener {
                if (!isDebounced()) actionsHelper.openExternalHttpsUrl(supportUrl, R.string.plus_method_open_failed)
            } else null
        )

        if (state.account.trialJustExpired && !isPlusActive && !hasShownTrialEndedThisSession && !isFinishing && !isDestroyed && !supportFragmentManager.isStateSaved) {
            hasShownTrialEndedThisSession = supportFragmentManager.showSafely(PlusTrialEndedBottomSheet.TAG) { PlusTrialEndedBottomSheet.newInstance() }
        }
    }

    private fun openPaymentSheet(
        giftMode: PlusGiftMode,
        fromReturn: Boolean,
        preferredChannelId: String? = null
    ): Boolean {
        if (!validateSelectedCustomAmount()) return false
        val state = viewModel.uiState.value
        val plan = state.selectedPlan ?: return false
        val amount = state.effectiveSelectedAmountEgp ?: return false
        val channelId = preferredChannelId ?: resolvePreferredChannelId(state.configSnapshot.config.enabledChannels())
        return supportFragmentManager.showSafely(PlusPaymentConfirmBottomSheet.TAG) {
            PlusPaymentConfirmBottomSheet.newInstance(
                initialGiftMode = giftMode,
                planId = plan.id,
                amountEgp = amount,
                initialChannelId = channelId,
                fromPaymentReturn = fromReturn
            )
        }
    }

    private fun openGiftPaymentSheet() {
        val state = viewModel.uiState.value
        val enabled = state.configSnapshot.config.enabledPlans()
        val explicitPartner = enabled.any { it.id == state.selectedPlanId && it.isPartnerPlan }
        val plan = if (state.account.isPlusActive && !explicitPartner) {
            state.configSnapshot.config.defaultPlan() ?: enabled.firstOrNull { !it.isPartnerPlan } ?: state.selectedPlan
        } else {
            if (!validateSelectedCustomAmount()) return
            state.selectedPlan
        } ?: return
        val amount = if (plan.allowCustomAmount) state.customPartnerAmountEgp ?: return else plan.priceEgp
        val channelId = resolvePreferredChannelId(state.configSnapshot.config.enabledChannels())
        supportFragmentManager.showSafely(PlusPaymentConfirmBottomSheet.TAG) {
            PlusPaymentConfirmBottomSheet.newInstance(
                initialGiftMode = PlusGiftMode.DIRECT_CODE,
                planId = plan.id,
                amountEgp = amount,
                initialChannelId = channelId
            )
        }
    }

    private fun resolvePreferredChannelId(enabledChannels: List<PlusPaymentChannel>): String? {
        val activeRegion = PlusPaymentChannelRegion.resolveActiveRegion(enabledChannels, selectedPaymentRegion)
        val visible = PlusPaymentChannelRegion.channelsForRegion(enabledChannels, activeRegion)
        return lastInteractedChannelId?.takeIf { id -> visible.any { it.id == id } }
            ?: visible.firstOrNull()?.id
            ?: lastInteractedChannelId?.takeIf { id -> enabledChannels.any { it.id == id } }
            ?: enabledChannels.firstOrNull()?.id
    }

    private fun validateSelectedCustomAmount(): Boolean {
        val state = viewModel.uiState.value
        val selected = state.selectedPlan ?: return true
        if (!selected.allowCustomAmount) return true
        val amount = state.customPartnerAmountEgp
        if (amount == null || amount !in PlusPlan.MIN_CUSTOM_AMOUNT_EGP..PlusPlan.MAX_CUSTOM_AMOUNT_EGP) {
            binding.tilPartnerCustomAmount.error = getString(R.string.plus_partner_custom_amount_error)
            binding.etPartnerCustomAmount.requestFocus()
            return false
        }
        binding.tilPartnerCustomAmount.error = null
        return true
    }

    private fun maybeShowWelcomeBottomSheet() {
        if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return
        val unwelcomed = viewModel.getUnwelcomedActivation() ?: return
        val key = PlusEntitlementStore.activationWelcomeKey(unwelcomed.payload.licenseId, unwelcomed.payload.epoch)
        if (lastShownWelcomeKey == key) return
        if (supportFragmentManager.showSafely(PlusWelcomeBottomSheet.TAG) {
                PlusWelcomeBottomSheet.newInstance(unwelcomed.daysRemaining)
            }
        ) {
            lastShownWelcomeKey = key
            viewModel.markActivationWelcomed(unwelcomed.payload.licenseId, unwelcomed.payload.epoch) { ok ->
                if (!ok && lastShownWelcomeKey == key) lastShownWelcomeKey = null
            }
        }
    }

    private fun isDebounced(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastChannelClickAtMs < CHANNEL_CLICK_DEBOUNCE_MS) return true
        lastChannelClickAtMs = now
        return false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::meterCardBinder.isInitialized) outState.putBoolean(KEY_COMPARISON_EXPANDED, meterCardBinder.isComparisonExpanded())
        if (::contentBinder.isInitialized) outState.putBoolean(KEY_PARTNER_EXPANDED, contentBinder.isPartnerExpanded())
        outState.putString(KEY_SELECTED_PAYMENT_REGION, selectedPaymentRegion.name)
        lastInteractedChannelId?.let { outState.putString(KEY_LAST_INTERACTED_CHANNEL_ID, it) }
        outState.putBoolean(KEY_TRIAL_ENDED_SHOWN, hasShownTrialEndedThisSession)
        paymentReturnDetector.exportState()?.let {
            outState.putString(KEY_RETURN_CHANNEL_ID, it.channelId)
            outState.putLong(KEY_RETURN_STARTED_AT, it.startedAtMs)
            outState.putBoolean(KEY_RETURN_LEFT, it.leftActivity)
        }
    }

    override fun onDestroy() {
        if (::voiceNoteController.isInitialized) voiceNoteController.release()
        if (::meterCardBinder.isInitialized) meterCardBinder.release()
        if (::contentBinder.isInitialized) contentBinder.release()
        super.onDestroy()
    }

    companion object {
        private const val KEY_COMPARISON_EXPANDED = "comparison_expanded"
        private const val KEY_PARTNER_EXPANDED = "partner_expanded"
        private const val KEY_SELECTED_PAYMENT_REGION = "selected_payment_region"
        private const val KEY_LAST_INTERACTED_CHANNEL_ID = "last_interacted_channel_id"
        private const val KEY_TRIAL_ENDED_SHOWN = "trial_ended_shown"
        private const val KEY_RETURN_CHANNEL_ID = "return_channel_id"
        private const val KEY_RETURN_STARTED_AT = "return_started_at"
        private const val KEY_RETURN_LEFT = "return_left"
        private const val CHANNEL_CLICK_DEBOUNCE_MS = 600L
        private const val RESUME_REFRESH_THROTTLE_MS = 4_000L
    }
}
