package com.drmohammed.antiporn.plus.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.BankingCloakManager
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
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import com.drmohammed.antiporn.plus.model.PlusPlan
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.plus.util.PlusActionValidator
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber
import java.util.Locale

class HisnPlusActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHisnPlusBinding
    private val viewModel: HisnPlusViewModel by viewModel()
    private val plusThemeApplier: PlusThemeApplier by inject()
    private var lastSyncedBackdropActiveState: Boolean? = null
    private lateinit var channelsAdapter: PlusChannelsAdapter
    private lateinit var meterCardBinder: PlusMeterCardBinder
    private var lastChannelClickAtMs = 0L
    private var lastRefreshTriggerElapsedMs = 0L
    private var lastShownWelcomeKey: String? = null
    private var isUpdatingPartnerChips = false
    private var selectedPaymentRegion: PlusPaymentRegion = PlusPaymentRegion.EGYPT
    private var lastInteractedChannelId: String? = null
    private var isUpdatingRegionToggle = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityHisnPlusBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (savedInstanceState != null) {
            val savedRegionName = savedInstanceState.getString(KEY_SELECTED_PAYMENT_REGION)
            selectedPaymentRegion = PlusPaymentRegion.entries.firstOrNull { it.name == savedRegionName }
                ?: PlusPaymentRegion.EGYPT
            lastInteractedChannelId = savedInstanceState.getString(KEY_LAST_INTERACTED_CHANNEL_ID)
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootHisnPlus) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        setupToolbar()
        meterCardBinder = PlusMeterCardBinder(binding).also {
            it.setupComparisonToggle(savedInstanceState?.getBoolean(KEY_COMPARISON_EXPANDED, false) ?: false)
        }
        setupRecyclerViews()
        setupListeners()
        observeState()
        lastRefreshTriggerElapsedMs = SystemClock.elapsedRealtime()
        viewModel.refreshAll(forceConfig = true)
    }

    override fun onResume() {
        super.onResume()
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefreshTriggerElapsedMs >= RESUME_REFRESH_THROTTLE_MS) {
            lastRefreshTriggerElapsedMs = now
            viewModel.refreshAll(forceConfig = false)
        }
    }

    private fun setupToolbar() {
        binding.toolbarHisnPlus.setNavigationOnClickListener { finish() }
    }

    private fun setupRecyclerViews() {
        binding.rvComparison.layoutManager = LinearLayoutManager(this)
        binding.rvComparison.adapter = PlusComparisonAdapter(PlusComparisonAdapter.buildDefaultItems())
        binding.rvComparison.itemAnimator = null

        channelsAdapter = PlusChannelsAdapter(
            onCopyClick = { channel ->
                if (isChannelClickDebounced()) return@PlusChannelsAdapter
                lastInteractedChannelId = channel.id
                val label = if (Locale.getDefault().language.startsWith("ar")) {
                    channel.titleAr
                } else {
                    channel.titleEn
                }
                copyText(label, channel.displayValue)
            },
            onOpenClick = { channel ->
                if (isChannelClickDebounced()) return@PlusChannelsAdapter
                lastInteractedChannelId = channel.id
                openChannel(channel)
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
            MaterialColors.getColor(
                binding.swipeRefreshPlus,
                com.google.android.material.R.attr.colorSurfaceContainer
            )
        )
        binding.swipeRefreshPlus.setOnRefreshListener {
            lastRefreshTriggerElapsedMs = SystemClock.elapsedRealtime()
            viewModel.refreshAll(
                forceConfig = true,
                forceEntitlement = true,
                fromPullToRefresh = true
            )
        }

        binding.btnOpenCustomization.setOnClickListener {
            startActivity(PlusCustomizationActivity.createIntent(this))
        }

        binding.btnTryStudioFree.setOnClickListener {
            startActivity(PlusCustomizationActivity.createIntent(this))
        }

        binding.btnClaimGiftVault.setOnClickListener {
            viewModel.claimGiftVault()
        }

        binding.btnConfirmTransfer.setOnClickListener {
            if (!validateSelectedCustomAmount()) return@setOnClickListener
            val currentState = viewModel.uiState.value
            val plan = currentState.selectedPlan ?: return@setOnClickListener
            val amountEgp = currentState.effectiveSelectedAmountEgp ?: return@setOnClickListener
            val initialChannelId = resolvePreferredChannelId(currentState.configSnapshot.config.enabledChannels())
            supportFragmentManager.showSafely(PlusPaymentConfirmBottomSheet.TAG) {
                PlusPaymentConfirmBottomSheet.newInstance(
                    initialGiftMode = PlusGiftMode.SELF,
                    planId = plan.id,
                    amountEgp = amountEgp,
                    initialChannelId = initialChannelId
                )
            }
        }

        binding.toggleGroupPaymentRegion.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingRegionToggle) return@addOnButtonCheckedListener
            val newRegion = when (checkedId) {
                R.id.btnRegionEgypt -> PlusPaymentRegion.EGYPT
                R.id.btnRegionIntl -> PlusPaymentRegion.INTERNATIONAL
                else -> return@addOnButtonCheckedListener
            }
            if (selectedPaymentRegion != newRegion) {
                selectedPaymentRegion = newRegion
                val enabledChannels = viewModel.uiState.value.configSnapshot.config.enabledChannels()
                val visibleChannels = PlusPaymentChannelRegion.channelsForRegion(enabledChannels, newRegion)
                channelsAdapter.submitList(visibleChannels)
            }
        }

        binding.chipGroupPartnerAmounts.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isUpdatingPartnerChips) return@setOnCheckedStateChangeListener
            when (checkedIds.firstOrNull()) {
                R.id.chipPartner500 -> {
                    binding.tilPartnerCustomAmount.error = null
                    viewModel.selectPlan(PlusPlan.PARTNER_500_ID)
                }
                R.id.chipPartner1000 -> {
                    binding.tilPartnerCustomAmount.error = null
                    viewModel.selectPlan(PlusPlan.PARTNER_1000_ID)
                }
                R.id.chipPartnerCustom -> {
                    viewModel.selectPlan(PlusPlan.PARTNER_CUSTOM_ID)
                }
                null -> {
                    val currentState = viewModel.uiState.value
                    val defaultStandardId = currentState.configSnapshot.config.defaultPlan()?.id
                    if (!currentState.account.isPlusActive && defaultStandardId != null) {
                        viewModel.selectPlan(defaultStandardId)
                    } else {
                        val restoreId = when (currentState.selectedPlan?.id) {
                            PlusPlan.PARTNER_500_ID -> R.id.chipPartner500
                            PlusPlan.PARTNER_1000_ID -> R.id.chipPartner1000
                            PlusPlan.PARTNER_CUSTOM_ID -> R.id.chipPartnerCustom
                            else -> View.NO_ID
                        }
                        if (restoreId != View.NO_ID) {
                            isUpdatingPartnerChips = true
                            try {
                                binding.chipGroupPartnerAmounts.check(restoreId)
                            } finally {
                                isUpdatingPartnerChips = false
                            }
                        }
                    }
                }
            }
        }

        binding.etPartnerCustomAmount.doAfterTextChanged { editable ->
            val parsed = editable?.toString()?.trim()?.toIntOrNull()
            viewModel.setCustomPartnerAmount(parsed)
            if (parsed != null && parsed in PlusPlan.MIN_CUSTOM_AMOUNT_EGP..PlusPlan.MAX_CUSTOM_AMOUNT_EGP) {
                binding.tilPartnerCustomAmount.error = null
            }
        }

        binding.btnGiftPlus.setOnClickListener {
            val currentState = viewModel.uiState.value
            val enabled = currentState.configSnapshot.config.enabledPlans()
            val explicitPartnerSelected = enabled.any { it.id == currentState.selectedPlanId && it.isPartnerPlan }
            val useStandardForActiveGift = currentState.account.isPlusActive && !explicitPartnerSelected
            val plan = if (useStandardForActiveGift) {
                currentState.configSnapshot.config.defaultPlan()
                    ?: enabled.firstOrNull { !it.isPartnerPlan }
                    ?: currentState.selectedPlan
            } else {
                if (!validateSelectedCustomAmount()) return@setOnClickListener
                currentState.selectedPlan
            } ?: return@setOnClickListener
            val amountEgp = if (plan.allowCustomAmount) {
                currentState.customPartnerAmountEgp ?: return@setOnClickListener
            } else {
                plan.priceEgp
            }
            val initialChannelId = resolvePreferredChannelId(currentState.configSnapshot.config.enabledChannels())
            supportFragmentManager.showSafely(PlusPaymentConfirmBottomSheet.TAG) {
                PlusPaymentConfirmBottomSheet.newInstance(
                    initialGiftMode = PlusGiftMode.DIRECT_CODE,
                    planId = plan.id,
                    amountEgp = amountEgp,
                    initialChannelId = initialChannelId
                )
            }
        }

        binding.btnRedeemGift.setOnClickListener {
            supportFragmentManager.showSafely(PlusRedeemGiftBottomSheet.TAG) {
                PlusRedeemGiftBottomSheet.newInstance()
            }
        }

        binding.btnRetryConfig.setOnClickListener {
            if (isChannelClickDebounced()) return@setOnClickListener
            viewModel.refreshAll(forceConfig = true)
        }

        binding.btnShareApp.setOnClickListener {
            if (isChannelClickDebounced()) return@setOnClickListener
            shareApp()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> renderState(state) }
                }
                launch {
                    viewModel.feedbackEvents.collect { event -> handleFeedback(event) }
                }
            }
        }
    }

    private fun renderState(state: HisnPlusUiState) {
        val isArabic = Locale.getDefault().language.startsWith("ar")

        val isPlusActive = state.account.isPlusActive
        if (lastSyncedBackdropActiveState != isPlusActive) {
            val isFirstRender = lastSyncedBackdropActiveState == null
            lastSyncedBackdropActiveState = isPlusActive
            if (!isFirstRender) {
                plusThemeApplier.syncActivityBackdrop(this)
            }
        }

        // 0. Subtle loading bar, pull-to-refresh & offline retry banner
        binding.swipeRefreshPlus.isRefreshing = state.isPullRefreshing
        binding.pbLoadingPlus.isVisible =
            !state.isPullRefreshing && (state.configSnapshot.isRefreshing || state.account.isRefreshing)
        binding.cardOfflineRetry.isVisible =
            state.configSnapshot.source == PlusConfigSource.FALLBACK && !state.configSnapshot.isRefreshing

        // 1. Active Plus Status (hide redundant free-trial CTA when already subscribed)
        val entitlement = state.account.state
        binding.btnTryStudioFree.isVisible = !isPlusActive
        binding.cardPlusActiveStatus.isVisible = entitlement is PlusEntitlementState.Active
        if (entitlement is PlusEntitlementState.Active) {
            val isPartner = entitlement.payload.planId.startsWith(PlusPlan.PARTNER_PLAN_PREFIX)
            binding.tvActivePartnerBadge.isVisible = isPartner && !entitlement.inGracePeriod
            if (entitlement.inGracePeriod) {
                binding.tvActiveStatusTitle.setText(R.string.plus_status_grace_title)
                binding.tvActiveStatusDesc.setText(R.string.plus_status_grace_desc)
            } else {
                binding.tvActiveStatusTitle.setText(R.string.plus_status_active_title)
                binding.tvActiveStatusDesc.text = getString(R.string.plus_status_active_days, entitlement.daysRemaining)
                maybeShowWelcomeBottomSheet()
            }
        }

        // 2. Request Status Card (Pending / Approved Gift Code / Rejected)
        renderRequestStatus(state.account.latestRequest)

        // 3. Gift Vault Card
        binding.cardGiftVault.isVisible = state.account.giftVaultAvailable && !state.account.isPlusActive
        binding.btnClaimGiftVault.isEnabled = !state.isSubmitting

        // 4. Interactive Transparency Meter
        val meterState = PlusTransparencyMeterResolver.resolve(
            meter = state.configSnapshot.config.transparencyMeter,
            entitlement = state.account.state,
            latestRequest = state.account.latestRequest,
            baseline = state.meterBaseline,
            isArabic = isArabic
        )
        meterCardBinder.bind(meterState)

        // 5. Plan Selector (Primary 3-Month + Calm Secondary 1-Month)
        renderPlans(state, isArabic)

        // 6. Channels partitioned into Egypt / International tabs
        val channels = state.configSnapshot.config.enabledChannels()
        renderPaymentChannels(channels)

        // 7. Support Telegram link
        val supportUrl = state.configSnapshot.config.supportTelegramUrl?.trim().orEmpty()
        val hasValidSupportUrl = supportUrl.isNotEmpty() && PlusActionValidator.isSafeHttpsUrl(supportUrl)
        binding.btnSupportTelegram.isVisible = hasValidSupportUrl
        if (hasValidSupportUrl) {
            binding.btnSupportTelegram.setOnClickListener {
                if (isChannelClickDebounced()) return@setOnClickListener
                openExternalHttpsUrl(supportUrl, R.string.plus_method_open_failed)
            }
        } else {
            binding.btnSupportTelegram.setOnClickListener(null)
        }
    }

    private fun renderRequestStatus(request: PlusPendingRequestSummary?) {
        if (request == null) {
            binding.cardRequestStatus.isVisible = false
            return
        }

        when (request.status.uppercase()) {
            "PENDING" -> {
                binding.cardRequestStatus.isVisible = true
                applyRequestCardTone(
                    bgAttr = R.attr.colorCautionContainer,
                    strokeAttr = R.attr.colorCaution,
                    titleAttr = R.attr.colorOnCautionContainer
                )
                binding.tvRequestStatusTitle.setText(R.string.plus_req_pending_title)
                binding.tvRequestStatusDesc.setText(R.string.plus_req_pending_desc)
                binding.tvRequestGiftCode.isVisible = false
                binding.layoutRequestGiftActions.isVisible = false
                binding.btnRequestAction.isVisible = true
                binding.btnRequestAction.setText(R.string.plus_req_refresh)
                binding.btnRequestAction.setOnClickListener {
                    if (isChannelClickDebounced()) return@setOnClickListener
                    viewModel.refreshAll(forceConfig = true, forceEntitlement = true)
                }
            }
            "APPROVED" -> {
                val code = request.giftCode?.takeIf { it.isNotBlank() }
                if (code == null) {
                    binding.cardRequestStatus.isVisible = false
                    return
                }
                binding.cardRequestStatus.isVisible = true
                applyRequestCardTone(
                    bgAttr = R.attr.colorSuccessContainer,
                    strokeAttr = R.attr.colorSuccess,
                    titleAttr = R.attr.colorOnSuccessContainer
                )
                binding.tvRequestStatusTitle.setText(R.string.plus_req_approved_gift_title)
                binding.tvRequestStatusDesc.setText(R.string.plus_req_approved_gift_desc)
                binding.tvRequestGiftCode.isVisible = true
                binding.tvRequestGiftCode.text = code
                binding.layoutRequestGiftActions.isVisible = true
                binding.btnRequestAction.isVisible = false
                binding.btnCopyGiftCode.setOnClickListener {
                    copyText(getString(R.string.plus_title), code, R.string.plus_req_code_copied)
                }
                binding.btnShareGiftCode.setOnClickListener { shareGiftCode(code) }
            }
            "REJECTED" -> {
                binding.cardRequestStatus.isVisible = true
                applyRequestCardTone(
                    bgAttr = R.attr.colorDangerContainer,
                    strokeAttr = R.attr.colorDanger,
                    titleAttr = R.attr.colorOnDangerContainer
                )
                binding.tvRequestStatusTitle.setText(R.string.plus_req_rejected_title)
                binding.tvRequestStatusDesc.text = request.rejectionReason?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.plus_req_rejected_default)
                binding.tvRequestGiftCode.isVisible = false
                binding.layoutRequestGiftActions.isVisible = false
                binding.btnRequestAction.isVisible = true
                binding.btnRequestAction.setText(R.string.plus_req_try_again)
                binding.btnRequestAction.setOnClickListener {
                    if (!validateSelectedCustomAmount()) return@setOnClickListener
                    val currentState = viewModel.uiState.value
                    val plan = currentState.selectedPlan ?: return@setOnClickListener
                    val amountEgp = currentState.effectiveSelectedAmountEgp ?: return@setOnClickListener
                    val initialChannelId = resolvePreferredChannelId(currentState.configSnapshot.config.enabledChannels())
                    supportFragmentManager.showSafely(PlusPaymentConfirmBottomSheet.TAG) {
                        PlusPaymentConfirmBottomSheet.newInstance(
                            initialGiftMode = request.giftMode,
                            planId = plan.id,
                            amountEgp = amountEgp,
                            initialChannelId = initialChannelId
                        )
                    }
                }
            }
            else -> binding.cardRequestStatus.isVisible = false
        }
    }

    private fun applyRequestCardTone(bgAttr: Int, strokeAttr: Int, titleAttr: Int) {
        binding.cardRequestStatus.setCardBackgroundColor(MaterialColors.getColor(binding.root, bgAttr))
        binding.cardRequestStatus.strokeColor = MaterialColors.getColor(binding.root, strokeAttr)
        binding.tvRequestStatusTitle.setTextColor(MaterialColors.getColor(binding.root, titleAttr))
    }

    private fun renderPaymentChannels(channels: List<PlusPaymentChannel>) {
        binding.tvMethodsTitle.isVisible = channels.isNotEmpty()
        if (channels.isEmpty()) {
            binding.toggleGroupPaymentRegion.isVisible = false
            channelsAdapter.submitList(emptyList())
            return
        }

        val (egyptChannels, intlChannels) = PlusPaymentChannelRegion.partitionByRegion(channels)
        val hasBothRegions = egyptChannels.isNotEmpty() && intlChannels.isNotEmpty()
        binding.toggleGroupPaymentRegion.isVisible = hasBothRegions

        val activeRegion = PlusPaymentChannelRegion.resolveActiveRegion(channels, selectedPaymentRegion)

        if (hasBothRegions) {
            val targetBtnId = if (activeRegion == PlusPaymentRegion.INTERNATIONAL) {
                R.id.btnRegionIntl
            } else {
                R.id.btnRegionEgypt
            }
            isUpdatingRegionToggle = true
            try {
                if (binding.toggleGroupPaymentRegion.checkedButtonId != targetBtnId) {
                    binding.toggleGroupPaymentRegion.check(targetBtnId)
                }
            } finally {
                isUpdatingRegionToggle = false
            }
        }

        val visibleChannels = if (hasBothRegions) {
            if (activeRegion == PlusPaymentRegion.INTERNATIONAL) intlChannels else egyptChannels
        } else {
            channels
        }
        channelsAdapter.submitList(visibleChannels)
    }

    private fun resolvePreferredChannelId(enabledChannels: List<PlusPaymentChannel>): String? {
        val activeRegion = PlusPaymentChannelRegion.resolveActiveRegion(enabledChannels, selectedPaymentRegion)
        val visible = PlusPaymentChannelRegion.channelsForRegion(enabledChannels, activeRegion)
        return lastInteractedChannelId?.takeIf { id -> visible.any { it.id == id } }
            ?: visible.firstOrNull()?.id
            ?: lastInteractedChannelId?.takeIf { id -> enabledChannels.any { it.id == id } }
            ?: enabledChannels.firstOrNull()?.id
    }

    private fun renderPlans(state: HisnPlusUiState, isArabic: Boolean) {
        val enabled = state.configSnapshot.config.enabledPlans()
        val standardPlans = enabled.filterNot { it.isPartnerPlan }
        val primaryPlan = standardPlans.firstOrNull { it.isDefault } ?: standardPlans.firstOrNull()
        val secondaryPlan = standardPlans.firstOrNull { it.id != primaryPlan?.id }

        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val goldBg = MaterialColors.getColor(binding.root, R.attr.colorPlusGoldContainer)
        val outlineStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val surfaceBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainer)
        val dp = resources.displayMetrics.density

        // Hide standard plans for active subscribers — keep Partner card & payment channels visible
        binding.layoutStandardPlans.isVisible = !state.account.isPlusActive && standardPlans.isNotEmpty()

        val selected = state.selectedPlan
        if (!state.account.isPlusActive && primaryPlan != null) {
            val isSelected = selected?.id == primaryPlan.id
            binding.cardPrimaryPlan.isVisible = true
            binding.tvPrimaryPlanTitle.text = if (isArabic) primaryPlan.titleAr else primaryPlan.titleEn
            binding.tvPrimaryPlanPrice.text = getString(R.string.plus_plan_price_egp, primaryPlan.priceEgp)
            binding.tvPrimaryPlanSubtitle.text = if (isArabic) primaryPlan.subtitleAr else primaryPlan.subtitleEn
            val badgeText = if (isArabic) primaryPlan.badgeAr else primaryPlan.badgeEn
            binding.tvPrimaryPlanBadge.isVisible = !badgeText.isNullOrBlank()
            if (!badgeText.isNullOrBlank()) {
                binding.tvPrimaryPlanBadge.text = badgeText
            }
            binding.cardPrimaryPlan.setCardBackgroundColor(if (isSelected) goldBg else surfaceBg)
            binding.cardPrimaryPlan.strokeColor = if (isSelected) goldStroke else outlineStroke
            binding.cardPrimaryPlan.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            binding.cardPrimaryPlan.setOnClickListener { viewModel.selectPlan(primaryPlan.id) }
        } else {
            binding.cardPrimaryPlan.isVisible = false
        }

        if (!state.account.isPlusActive && secondaryPlan != null) {
            val isSelected = selected?.id == secondaryPlan.id
            binding.cardSecondaryPlan.isVisible = true
            binding.tvSecondaryPlanLabel.text = getString(R.string.plus_plan_secondary_prompt, secondaryPlan.priceEgp)
            binding.tvSecondaryPlanPrice.text = getString(R.string.plus_plan_price_egp, secondaryPlan.priceEgp)
            binding.cardSecondaryPlan.setCardBackgroundColor(if (isSelected) goldBg else surfaceBg)
            binding.cardSecondaryPlan.strokeColor = if (isSelected) goldStroke else outlineStroke
            binding.cardSecondaryPlan.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            binding.cardSecondaryPlan.setOnClickListener { viewModel.selectPlan(secondaryPlan.id) }
        } else {
            binding.cardSecondaryPlan.isVisible = false
        }

        // Hisn Partner Appreciation Card (500 / 1000 / Custom EGP)
        val hasPartner500 = enabled.any { it.id == PlusPlan.PARTNER_500_ID }
        val hasPartner1000 = enabled.any { it.id == PlusPlan.PARTNER_1000_ID }
        val hasPartnerCustom = enabled.any { it.id == PlusPlan.PARTNER_CUSTOM_ID }
        val hasAnyPartner = hasPartner500 || hasPartner1000 || hasPartnerCustom
        binding.cardPartnerPlan.isVisible = hasAnyPartner
        if (hasAnyPartner) {
            binding.chipPartner500.isVisible = hasPartner500
            binding.chipPartner1000.isVisible = hasPartner1000
            binding.chipPartnerCustom.isVisible = hasPartnerCustom

            val isPartnerSelected = selected?.isPartnerPlan == true
            binding.cardPartnerPlan.setCardBackgroundColor(if (isPartnerSelected) goldBg else surfaceBg)
            binding.cardPartnerPlan.strokeColor = if (isPartnerSelected) goldStroke else outlineStroke
            binding.cardPartnerPlan.strokeWidth = ((if (isPartnerSelected) 2 else 1) * dp).toInt()

            val targetChipId = when (selected?.id) {
                PlusPlan.PARTNER_500_ID -> R.id.chipPartner500
                PlusPlan.PARTNER_1000_ID -> R.id.chipPartner1000
                PlusPlan.PARTNER_CUSTOM_ID -> R.id.chipPartnerCustom
                else -> View.NO_ID
            }
            isUpdatingPartnerChips = true
            try {
                if (targetChipId == View.NO_ID) {
                    binding.chipGroupPartnerAmounts.clearCheck()
                } else if (binding.chipGroupPartnerAmounts.checkedChipId != targetChipId) {
                    binding.chipGroupPartnerAmounts.check(targetChipId)
                }
            } finally {
                isUpdatingPartnerChips = false
            }
            val showCustomInput = selected?.id == PlusPlan.PARTNER_CUSTOM_ID
            binding.tilPartnerCustomAmount.isVisible = showCustomInput
            if (!showCustomInput) binding.tilPartnerCustomAmount.error = null
        }
    }

    private fun validateSelectedCustomAmount(): Boolean {
        val currentState = viewModel.uiState.value
        val selected = currentState.selectedPlan ?: return true
        if (!selected.allowCustomAmount) return true
        val amount = currentState.customPartnerAmountEgp
        if (amount == null || amount !in PlusPlan.MIN_CUSTOM_AMOUNT_EGP..PlusPlan.MAX_CUSTOM_AMOUNT_EGP) {
            binding.tilPartnerCustomAmount.error = getString(R.string.plus_partner_custom_amount_error)
            binding.etPartnerCustomAmount.requestFocus()
            return false
        }
        binding.tilPartnerCustomAmount.error = null
        return true
    }

    private fun handleFeedback(event: HisnPlusFeedbackEvent) {
        val paymentSheet = supportFragmentManager.findFragmentByTag(PlusPaymentConfirmBottomSheet.TAG)
            as? PlusPaymentConfirmBottomSheet
        val redeemSheet = supportFragmentManager.findFragmentByTag(PlusRedeemGiftBottomSheet.TAG)
            as? PlusRedeemGiftBottomSheet

        when (event) {
            HisnPlusFeedbackEvent.RequestSubmitted -> {
                paymentSheet?.dismissAllowingStateLoss()
                HisnFeedback.show(binding.root, R.string.plus_sheet_submit_ok, HisnFeedback.Severity.SUCCESS)
            }
            HisnPlusFeedbackEvent.GiftRedeemed -> {
                redeemSheet?.dismissAllowingStateLoss()
                HisnFeedback.show(binding.root, R.string.plus_redeem_ok, HisnFeedback.Severity.SUCCESS)
            }
            HisnPlusFeedbackEvent.VaultClaimed -> {
                HisnFeedback.show(binding.root, R.string.plus_vault_claimed_ok, HisnFeedback.Severity.SUCCESS)
            }
            is HisnPlusFeedbackEvent.ShowMessage -> {
                val anchor = paymentSheet?.view ?: redeemSheet?.view ?: binding.root
                val text = event.messageText?.takeIf { it.isNotBlank() } ?: getString(event.messageRes)
                HisnFeedback.show(
                    anchor,
                    text,
                    if (event.isError) HisnFeedback.Severity.ERROR else HisnFeedback.Severity.INFO
                )
            }
        }
    }

    private fun isChannelClickDebounced(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastChannelClickAtMs < CHANNEL_CLICK_DEBOUNCE_MS) return true
        lastChannelClickAtMs = now
        return false
    }

    private fun openChannel(channel: PlusPaymentChannel) {
        val rawUrl = channel.actionUrl?.trim().orEmpty()
        if (rawUrl.isEmpty()) return

        if (PlusActionValidator.isValidUssd(rawUrl)) {
            val dialUri = Uri.fromParts("tel", rawUrl, null)
            try {
                startActivity(Intent(Intent.ACTION_DIAL, dialUri))
            } catch (e: ActivityNotFoundException) {
                Timber.tag(TAG).w(e, "No activity to handle Plus USSD dialer")
                HisnFeedback.show(binding.root, R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed opening Plus USSD dialer")
                HisnFeedback.show(binding.root, R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
            }
            return
        }

        if (!PlusActionValidator.isSafeHttpsUrl(rawUrl)) {
            Timber.tag(TAG).w("Blocked unsafe Plus channel URL")
            HisnFeedback.show(binding.root, R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
            return
        }

        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return

        if (channel.requiresBankingCloak) {
            val targetPkg = channel.targetPackage?.takeIf { it.isNotBlank() }
                ?: BankingCloakManager.INSTAPAY_PACKAGE
            val ok = try {
                BankingCloakManager.launchUriWithCloakIfNeeded(this, uri, targetPkg)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed launching cloaked Plus channel URL")
                false
            }
            if (!ok) {
                HisnFeedback.show(binding.root, R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
            }
            return
        }

        openExternalHttpsUrl(rawUrl, R.string.plus_method_open_failed)
    }

    private fun openExternalHttpsUrl(rawUrl: String, errorRes: Int) {
        if (!PlusActionValidator.isSafeHttpsUrl(rawUrl)) {
            Timber.tag(TAG).w("Blocked unsafe external URL")
            HisnFeedback.show(binding.root, errorRes, HisnFeedback.Severity.WARNING)
            return
        }
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            Timber.tag(TAG).w(e, "No activity to handle external HTTPS URL")
            HisnFeedback.show(binding.root, errorRes, HisnFeedback.Severity.WARNING)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed launching external HTTPS URL")
            HisnFeedback.show(binding.root, errorRes, HisnFeedback.Severity.WARNING)
        }
    }

    private fun shareApp() {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, getString(R.string.plus_share_message))
            }
            startActivity(Intent.createChooser(send, getString(R.string.plus_share_chooser_title)))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed sharing app")
            HisnFeedback.show(binding.root, R.string.plus_share_failed, HisnFeedback.Severity.WARNING)
        }
    }

    private fun copyText(label: String, value: String, successRes: Int? = null) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        val msg = if (successRes != null) {
            getString(successRes)
        } else {
            getString(R.string.plus_method_copied, value)
        }
        HisnFeedback.show(binding.root, msg, HisnFeedback.Severity.SUCCESS)
    }

    private fun maybeShowWelcomeBottomSheet() {
        if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return
        val unwelcomed = viewModel.getUnwelcomedActivation() ?: return
        val welcomeKey = PlusEntitlementStore.activationWelcomeKey(
            unwelcomed.payload.licenseId,
            unwelcomed.payload.epoch
        )
        if (lastShownWelcomeKey == welcomeKey) return
        val shown = supportFragmentManager.showSafely(PlusWelcomeBottomSheet.TAG) {
            PlusWelcomeBottomSheet.newInstance(unwelcomed.daysRemaining)
        }
        if (shown) {
            lastShownWelcomeKey = welcomeKey
            viewModel.markActivationWelcomed(
                unwelcomed.payload.licenseId,
                unwelcomed.payload.epoch
            ) { persisted ->
                if (!persisted && lastShownWelcomeKey == welcomeKey) {
                    lastShownWelcomeKey = null
                }
            }
        }
    }

    private fun shareGiftCode(code: String) {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, getString(R.string.plus_req_share_message, code))
            }
            startActivity(Intent.createChooser(send, getString(R.string.plus_req_share_code)))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed sharing gift code")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::meterCardBinder.isInitialized) {
            outState.putBoolean(KEY_COMPARISON_EXPANDED, meterCardBinder.isComparisonExpanded())
        }
        outState.putString(KEY_SELECTED_PAYMENT_REGION, selectedPaymentRegion.name)
        lastInteractedChannelId?.let { outState.putString(KEY_LAST_INTERACTED_CHANNEL_ID, it) }
    }

    override fun onDestroy() {
        if (::meterCardBinder.isInitialized) {
            meterCardBinder.release()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Hisn_PlusActivity"
        private const val KEY_COMPARISON_EXPANDED = "comparison_expanded"
        private const val KEY_SELECTED_PAYMENT_REGION = "selected_payment_region"
        private const val KEY_LAST_INTERACTED_CHANNEL_ID = "last_interacted_channel_id"
        private const val CHANNEL_CLICK_DEBOUNCE_MS = 600L
        private const val RESUME_REFRESH_THROTTLE_MS = 4_000L
    }
}
