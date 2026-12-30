package com.drmohammed.antiporn.plus.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetPlusPaymentConfirmBinding
import com.drmohammed.antiporn.plus.model.PlusChannelType
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import com.drmohammed.antiporn.plus.model.PlusPaymentChannel
import com.drmohammed.antiporn.plus.model.PlusPaymentChannelRegion
import com.drmohammed.antiporn.plus.model.PlusPlan
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import java.util.Locale

class PlusPaymentConfirmBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetPlusPaymentConfirmBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    private val viewModel: HisnPlusViewModel by activityViewModel()

    private var selectedChannelId: String? = null
    private var encodedReceipt: EncodedReceiptImage? = null
    private var renderedChannelSignature: List<Triple<String, String, PlusChannelType>> = emptyList()
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null || !isAdded) return@registerForActivityResult
        view ?: return@registerForActivityResult
        val ctx = context ?: return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            val encoded = PlusReceiptImageHelper.loadAndCompress(ctx, uri)
            if (_binding == null || view == null) {
                encoded?.previewBitmap?.takeIf { !it.isRecycled }?.recycle()
                return@launch
            }
            if (encoded == null) {
                HisnFeedback.show(binding.root, R.string.plus_sheet_receipt_error, HisnFeedback.Severity.WARNING)
                return@launch
            }
            clearReceipt(updateUi = false)
            encodedReceipt = encoded
            binding.ivReceiptThumb.setImageBitmap(encoded.previewBitmap)
            binding.layoutReceiptPreview.isVisible = true
            binding.tvReceiptPrivacyHint.isVisible = false
            binding.btnAttachReceipt.setText(R.string.plus_sheet_receipt_change)
            dismissGuard?.syncState()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetPlusPaymentConfirmBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { hasPaymentDraft() },
            isBusy = { viewModel.uiState.value.isSubmitting },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        if (savedInstanceState != null) {
            selectedChannelId = savedInstanceState.getString(KEY_SELECTED_CHANNEL_ID)
        } else {
            selectedChannelId = arguments?.getString(ARG_INITIAL_CHANNEL_ID)
        }

        val fromReturn = arguments?.getBoolean(ARG_FROM_PAYMENT_RETURN, false) == true
        binding.cardReturnWelcomeBanner.isVisible = fromReturn

        val initialGiftMode = PlusGiftMode.fromWire(arguments?.getString(ARG_GIFT_MODE))
        when (initialGiftMode) {
            PlusGiftMode.DIRECT_CODE -> binding.chipGiftDirect.isChecked = true
            PlusGiftMode.VAULT -> binding.chipGiftVault.isChecked = true
            PlusGiftMode.SELF -> binding.chipGiftSelf.isChecked = true
        }
        updateSubmitButtonLabel(initialGiftMode)

        renderConfigDrivenUi(viewModel.uiState.value)
        setupListeners()
        observeViewModel()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        selectedChannelId?.let { outState.putString(KEY_SELECTED_CHANNEL_ID, it) }
    }

    private fun renderConfigDrivenUi(state: HisnPlusUiState) {
        val isArabic = Locale.getDefault().language.startsWith("ar")
        val plan = resolveSnapshottedPlan(state)
        if (plan != null) {
            val title = if (isArabic) plan.titleAr else plan.titleEn
            val amount = resolveSnapshottedAmount(state, plan)
            if (amount != null) {
                binding.tvConfirmSummary.text = getString(R.string.plus_sheet_confirm_summary, title, amount)
            }
        }

        val channels = state.configSnapshot.config.enabledChannels()
        val signature = channels.map { Triple(it.id, if (isArabic) it.titleAr else it.titleEn, it.type) }
        if (signature != renderedChannelSignature) {
            renderedChannelSignature = signature
            populateMethodChips(channels, isArabic)
        }
    }

    private fun resolveSnapshottedPlan(state: HisnPlusUiState): PlusPlan? {
        val lockedPlanId = arguments?.getString(ARG_PLAN_ID)
        if (!lockedPlanId.isNullOrBlank()) {
            state.configSnapshot.config.enabledPlans().firstOrNull { it.id == lockedPlanId }?.let { return it }
        }
        return state.selectedPlan
    }

    private fun resolveSnapshottedAmount(state: HisnPlusUiState, plan: PlusPlan): Int? {
        val args = arguments
        if (args != null && args.containsKey(ARG_AMOUNT_EGP)) {
            return args.getInt(ARG_AMOUNT_EGP)
        }
        return state.effectiveSelectedAmountEgp ?: if (plan.allowCustomAmount) null else plan.priceEgp
    }

    private fun populateMethodChips(channels: List<PlusPaymentChannel>, isArabic: Boolean) {
        val preferredChannelId = selectedChannelId?.takeIf { id -> channels.any { it.id == id } }
            ?: channels.firstOrNull()?.id
        selectedChannelId = preferredChannelId

        binding.chipGroupMethods.setOnCheckedStateChangeListener(null)
        binding.chipGroupMethods.removeAllViews()
        val ctx = requireContext()
        channels.forEach { channel ->
            val chip = Chip(ctx).apply {
                id = View.generateViewId()
                val drawable = ChipDrawable.createFromAttributes(
                    ctx,
                    null,
                    0,
                    R.style.Widget_Hisn_Chip_Filter
                )
                setChipDrawable(drawable)
                TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_LabelMedium)
                ContextCompat.getColorStateList(ctx, R.color.hisn_chip_filter_text)?.let { setTextColor(it) }
                isCheckable = true
                setEnsureMinTouchTargetSize(true)
                text = if (isArabic) channel.titleAr else channel.titleEn
                tag = channel.id
                isChecked = channel.id == preferredChannelId
            }
            binding.chipGroupMethods.addView(chip)
        }
        binding.chipGroupMethods.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val chip = group.findViewById<Chip>(checkedId)
            val newId = chip?.tag as? String
            selectedChannelId = newId
            val matched = channels.firstOrNull { it.id == newId }
            updateSenderFieldCopy(matched, clearError = true)
        }
        updateSenderFieldCopy(channels.firstOrNull { it.id == preferredChannelId }, clearError = false)
    }

    private fun updateSenderFieldCopy(channel: PlusPaymentChannel?, clearError: Boolean) {
        when {
            channel != null && PlusPaymentChannelRegion.isInternational(channel) -> {
                binding.tilSenderRef.hint = getString(R.string.plus_sheet_sender_intl_label)
                binding.tilSenderRef.helperText = getString(R.string.plus_sheet_sender_intl_hint)
            }
            channel?.type == PlusChannelType.MOBILE_WALLET -> {
                binding.tilSenderRef.hint = getString(R.string.plus_sheet_sender_wallet_label)
                binding.tilSenderRef.helperText = getString(R.string.plus_sheet_sender_wallet_hint)
            }
            else -> {
                binding.tilSenderRef.hint = getString(R.string.plus_sheet_sender_label)
                binding.tilSenderRef.helperText = getString(R.string.plus_sheet_sender_hint)
            }
        }
        if (clearError) {
            binding.tilSenderRef.error = null
        }
    }

    private fun resolveSenderErrorRes(channel: PlusPaymentChannel?): Int = when {
        channel != null && PlusPaymentChannelRegion.isInternational(channel) -> R.string.plus_sheet_sender_intl_error
        channel?.type == PlusChannelType.MOBILE_WALLET -> R.string.plus_sheet_sender_wallet_error
        else -> R.string.plus_sheet_sender_error
    }

    private fun updateSubmitButtonLabel(giftMode: PlusGiftMode) {
        val labelRes = if (giftMode == PlusGiftMode.SELF) {
            R.string.plus_sheet_submit_btn_instant
        } else {
            R.string.plus_sheet_submit_btn
        }
        binding.btnSubmitConfirm.setText(labelRes)
    }

    private fun setupListeners() {
        binding.etSenderRef.doAfterTextChanged { dismissGuard?.syncState() }
        binding.etNote.doAfterTextChanged { dismissGuard?.syncState() }
        binding.chipGroupGiftMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chipGiftDirect -> PlusGiftMode.DIRECT_CODE
                R.id.chipGiftVault -> PlusGiftMode.VAULT
                else -> PlusGiftMode.SELF
            }
            updateSubmitButtonLabel(mode)
        }

        binding.btnAttachReceipt.setOnClickListener {
            pickMediaLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnRemoveReceipt.setOnClickListener {
            clearReceipt(updateUi = true)
        }

        binding.btnSubmitConfirm.setOnClickListener {
            val currentState = viewModel.uiState.value
            val enabledChannels = currentState.configSnapshot.config.enabledChannels()
            val channelId = selectedChannelId?.takeIf { id -> enabledChannels.any { it.id == id } }
                ?: enabledChannels.firstOrNull()?.id
                ?: "instapay_eg"
            val activeChannel = enabledChannels.firstOrNull { it.id == channelId }
            val senderRef = binding.etSenderRef.text?.toString()?.trim().orEmpty()
            if (senderRef.length < 3) {
                binding.tilSenderRef.error = getString(resolveSenderErrorRes(activeChannel))
                return@setOnClickListener
            }
            binding.tilSenderRef.error = null

            val plan = resolveSnapshottedPlan(currentState) ?: return@setOnClickListener
            val amountEgp = resolveSnapshottedAmount(currentState, plan)
            if (amountEgp == null || (plan.allowCustomAmount && amountEgp !in PlusPlan.MIN_CUSTOM_AMOUNT_EGP..PlusPlan.MAX_CUSTOM_AMOUNT_EGP)) {
                HisnFeedback.show(binding.root, R.string.plus_partner_custom_amount_error, HisnFeedback.Severity.ERROR)
                return@setOnClickListener
            }
            val giftMode = when (binding.chipGroupGiftMode.checkedChipId) {
                R.id.chipGiftDirect -> PlusGiftMode.DIRECT_CODE
                R.id.chipGiftVault -> PlusGiftMode.VAULT
                else -> PlusGiftMode.SELF
            }
            val note = binding.etNote.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }

            viewModel.submitPaymentRequest(
                planId = plan.id,
                channelId = channelId,
                amountEgp = amountEgp,
                senderRef = senderRef,
                note = note,
                giftMode = giftMode,
                receiptBytes = encodedReceipt?.bytes,
                receiptMimeType = encodedReceipt?.mimeType
            )
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        if (_binding == null) return@collect
                        renderConfigDrivenUi(state)
                        val interactive = !state.isSubmitting
                        binding.btnSubmitConfirm.isEnabled = interactive
                        binding.btnAttachReceipt.isEnabled = interactive
                        binding.btnRemoveReceipt.isEnabled = interactive
                        dismissGuard?.syncState()
                    }
                }
            }
        }
    }

    private fun hasPaymentDraft(): Boolean {
        val b = _binding ?: return false
        return b.etSenderRef.text?.isNotBlank() == true ||
            b.etNote.text?.isNotBlank() == true ||
            encodedReceipt != null
    }

    internal fun dismissAfterSuccess() {
        dismissGuard?.markCompletedAndDismiss() ?: dismissAllowingStateLoss()
    }

    private fun clearReceipt(updateUi: Boolean) {
        val old = encodedReceipt
        encodedReceipt = null
        _binding?.let { b ->
            b.ivReceiptThumb.setImageDrawable(null)
            if (updateUi) {
                b.layoutReceiptPreview.isVisible = false
                b.tvReceiptPrivacyHint.isVisible = true
                b.btnAttachReceipt.setText(R.string.plus_sheet_receipt_attach)
            }
        }
        old?.previewBitmap?.takeIf { !it.isRecycled }?.recycle()
        if (updateUi) {
            dismissGuard?.syncState()
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        clearReceipt(updateUi = false)
        renderedChannelSignature = emptyList()
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "PlusPaymentConfirmBottomSheet"
        private const val ARG_GIFT_MODE = "arg_gift_mode"
        private const val ARG_PLAN_ID = "arg_plan_id"
        private const val ARG_AMOUNT_EGP = "arg_amount_egp"
        private const val ARG_INITIAL_CHANNEL_ID = "arg_initial_channel_id"
        private const val ARG_FROM_PAYMENT_RETURN = "arg_from_payment_return"
        private const val KEY_SELECTED_CHANNEL_ID = "key_selected_channel_id"

        fun newInstance(
            initialGiftMode: PlusGiftMode = PlusGiftMode.SELF,
            planId: String? = null,
            amountEgp: Int? = null,
            initialChannelId: String? = null,
            fromPaymentReturn: Boolean = false
        ): PlusPaymentConfirmBottomSheet {
            return PlusPaymentConfirmBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_GIFT_MODE, initialGiftMode.wireName)
                    if (!planId.isNullOrBlank()) putString(ARG_PLAN_ID, planId)
                    if (amountEgp != null) putInt(ARG_AMOUNT_EGP, amountEgp)
                    if (!initialChannelId.isNullOrBlank()) putString(ARG_INITIAL_CHANNEL_ID, initialChannelId)
                    putBoolean(ARG_FROM_PAYMENT_RETURN, fromPaymentReturn)
                }
            }
        }
    }
}
