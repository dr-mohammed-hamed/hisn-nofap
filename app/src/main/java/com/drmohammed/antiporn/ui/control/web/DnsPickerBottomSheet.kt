package com.drmohammed.antiporn.ui.control.web

import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.os.bundleOf
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.DnsFilteringValidator
import com.drmohammed.antiporn.databinding.BottomSheetDnsPickerBinding
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.isCompactViewportForIme
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * BottomSheet for selecting a verified encrypted DNS preset or validating a custom DoT host.
 */
class DnsPickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetDnsPickerBinding? = null
    private val binding: BottomSheetDnsPickerBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private enum class DnsOption {
        CLOUDFLARE,
        ADGUARD,
        CONTROLD,
        CLEANBROWSING,
        CUSTOM
    }

    private val validationViewModel: DnsPickerValidationViewModel by viewModel()
    private var selectedOption: DnsOption = DnsOption.CLOUDFLARE
    private var customHostInput: String = ""
    private var initialOption: DnsOption = DnsOption.CLOUDFLARE
    private var initialCustomHost: String = ""
    private var isValidating: Boolean = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetDnsPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true) { imeVisible ->
            if (_binding == null) return@applyBottomSheetInsets
            binding.tvDnsPickerDesc.isVisible = !(isCompactViewportForIme() && imeVisible)
            if (imeVisible && selectedOption == DnsOption.CUSTOM) {
                scrollCustomDnsIntoView()
            }
        }

        val initialHost = arguments?.getString(ARG_CURRENT_DNS_HOST)?.trim().orEmpty()
        initialOption = resolveOptionForHost(initialHost)
        initialCustomHost = if (initialOption == DnsOption.CUSTOM) initialHost else ""

        if (savedInstanceState != null) {
            val savedOrdinal = savedInstanceState.getInt(STATE_SELECTED_OPTION, DnsOption.CLOUDFLARE.ordinal)
            selectedOption = DnsOption.entries.getOrElse(savedOrdinal) { DnsOption.CLOUDFLARE }
            customHostInput = savedInstanceState.getString(STATE_CUSTOM_HOST).orEmpty()
            binding.etCustomDnsHost.setText(customHostInput)
        } else {
            selectedOption = initialOption
            if (selectedOption == DnsOption.CUSTOM) {
                customHostInput = initialCustomHost
                binding.etCustomDnsHost.setText(initialCustomHost)
            }
        }

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = {
                selectedOption != initialOption ||
                    (selectedOption == DnsOption.CUSTOM && customHostInput.trim() != initialCustomHost.trim())
            },
            isBusy = { isValidating },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        setupListeners()
        observeValidationViewModel()
        setValidatingState(validationViewModel.isValidating.value)
        renderSelectionState()
        if (selectedOption == DnsOption.CUSTOM) {
            scrollCustomDnsIntoView()
        }
    }

    private fun observeValidationViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    validationViewModel.isValidating.collect { validating ->
                        if (_binding != null) {
                            setValidatingState(validating)
                        }
                    }
                }
                launch {
                    validationViewModel.events.collect { event ->
                        if (_binding == null || !isAdded) return@collect
                        when (event) {
                            is DnsValidationEvent.Completed -> handleValidationResult(event.host, event.result)
                            is DnsValidationEvent.ProbeException -> {
                                binding.tilCustomDnsHost.error = getString(R.string.dns_probe_error_unreachable)
                                binding.etCustomDnsHost.requestFocus()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleValidationResult(
        customHost: String,
        result: DnsFilteringValidator.ValidationResult
    ) {
        when (result) {
            is DnsFilteringValidator.ValidationResult.Valid -> {
                deliverResultAndDismiss(customHost)
            }
            is DnsFilteringValidator.ValidationResult.UnfilteredPorn -> {
                binding.tilCustomDnsHost.error = getString(
                    R.string.dns_probe_error_not_blocking_detail,
                    result.domain,
                    result.resolvedIp
                )
                binding.etCustomDnsHost.requestFocus()
            }
            is DnsFilteringValidator.ValidationResult.Unreachable -> {
                binding.tilCustomDnsHost.error = getString(
                    R.string.dns_probe_error_unreachable_detail,
                    result.reason
                )
                binding.etCustomDnsHost.requestFocus()
            }
            is DnsFilteringValidator.ValidationResult.ResolverBroken -> {
                binding.tilCustomDnsHost.error = getString(
                    R.string.dns_probe_error_broken_detail,
                    result.reason
                )
                binding.etCustomDnsHost.requestFocus()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SELECTED_OPTION, selectedOption.ordinal)
        val currentHost = if (_binding != null) {
            binding.etCustomDnsHost.text?.toString().orEmpty()
        } else {
            customHostInput
        }
        outState.putString(STATE_CUSTOM_HOST, currentHost)
    }

    private fun resolveOptionForHost(host: String): DnsOption {
        val clean = host.trim().lowercase()
        return when {
            clean.isEmpty() || clean == DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST.lowercase() -> DnsOption.CLOUDFLARE
            clean == DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST.lowercase() -> DnsOption.ADGUARD
            clean == DevicePolicyBundle.CONTROLD_NO_ADS_PORN_DNS_HOST.lowercase() ||
                clean == DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST.lowercase() -> DnsOption.CONTROLD
            clean == DevicePolicyBundle.CLEANBROWSING_FAMILY_DNS_HOST.lowercase() -> DnsOption.CLEANBROWSING
            else -> DnsOption.CUSTOM
        }
    }

    private fun setupListeners() {
        binding.cardDnsCloudflare.setOnClickListener { selectOption(DnsOption.CLOUDFLARE) }
        binding.cardDnsAdguard.setOnClickListener { selectOption(DnsOption.ADGUARD) }
        binding.cardDnsControlD.setOnClickListener { selectOption(DnsOption.CONTROLD) }
        binding.cardDnsCleanBrowsing.setOnClickListener { selectOption(DnsOption.CLEANBROWSING) }
        binding.cardDnsCustom.setOnClickListener { selectOption(DnsOption.CUSTOM) }

        binding.etCustomDnsHost.doAfterTextChanged { text ->
            customHostInput = text?.toString().orEmpty()
            binding.tilCustomDnsHost.error = null
            dismissGuard?.syncState()
        }

        binding.etCustomDnsHost.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                scrollCustomDnsIntoView()
            }
        }

        binding.etCustomDnsHost.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard(v)
                v.clearFocus()
                true
            } else {
                false
            }
        }

        binding.btnConfirmDns.setOnClickListener {
            onConfirmClicked()
        }
    }

    private fun selectOption(option: DnsOption) {
        if (isValidating || validationViewModel.isValidating.value) return
        selectedOption = option
        if (option != DnsOption.CUSTOM) {
            binding.tilCustomDnsHost.error = null
            binding.etCustomDnsHost.clearFocus()
            hideKeyboard(binding.etCustomDnsHost)
        }
        renderSelectionState()
        dismissGuard?.syncState()
        if (option == DnsOption.CUSTOM) {
            scrollCustomDnsIntoView()
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        view.windowToken?.let { token -> imm?.hideSoftInputFromWindow(token, 0) }
    }

    private fun scrollCustomDnsIntoView() {
        binding.scrollDnsOptions.doOnNextLayout {
            if (_binding != null && isAdded && selectedOption == DnsOption.CUSTOM) {
                binding.scrollDnsOptions.smoothScrollTo(0, binding.cardDnsCustom.bottom)
            }
        }
        binding.scrollDnsOptions.requestLayout()
    }

    private fun renderSelectionState() {
        binding.rbDnsCloudflare.isChecked = selectedOption == DnsOption.CLOUDFLARE
        binding.rbDnsAdguard.isChecked = selectedOption == DnsOption.ADGUARD
        binding.rbDnsControlD.isChecked = selectedOption == DnsOption.CONTROLD
        binding.rbDnsCleanBrowsing.isChecked = selectedOption == DnsOption.CLEANBROWSING
        binding.rbDnsCustom.isChecked = selectedOption == DnsOption.CUSTOM

        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val outlineColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val density = resources.displayMetrics.density
        val selectedStroke = (2 * density).toInt()
        val defaultStroke = (1 * density).toInt()

        val cards = listOf(
            binding.cardDnsCloudflare to (selectedOption == DnsOption.CLOUDFLARE),
            binding.cardDnsAdguard to (selectedOption == DnsOption.ADGUARD),
            binding.cardDnsControlD to (selectedOption == DnsOption.CONTROLD),
            binding.cardDnsCleanBrowsing to (selectedOption == DnsOption.CLEANBROWSING),
            binding.cardDnsCustom to (selectedOption == DnsOption.CUSTOM)
        )
        for ((card, isSelected) in cards) {
            card.strokeColor = if (isSelected) primaryColor else outlineColor
            card.strokeWidth = if (isSelected) selectedStroke else defaultStroke
        }

        binding.tilCustomDnsHost.visibility = if (selectedOption == DnsOption.CUSTOM) View.VISIBLE else View.GONE
    }

    private fun onConfirmClicked() {
        if (isValidating || validationViewModel.isValidating.value) return

        val presetHost = when (selectedOption) {
            DnsOption.CLOUDFLARE -> DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST
            DnsOption.ADGUARD -> DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST
            DnsOption.CONTROLD -> DevicePolicyBundle.CONTROLD_NO_ADS_PORN_DNS_HOST
            DnsOption.CLEANBROWSING -> DevicePolicyBundle.CLEANBROWSING_FAMILY_DNS_HOST
            DnsOption.CUSTOM -> null
        }

        if (presetHost != null) {
            deliverResultAndDismiss(presetHost)
            return
        }

        val customHost = binding.etCustomDnsHost.text?.toString()?.trim().orEmpty()
        if (!customHost.matches(WebFilterViewModel.DNS_HOST_REGEX)) {
            binding.tilCustomDnsHost.error = getString(R.string.error_invalid_dns_host)
            binding.etCustomDnsHost.requestFocus()
            return
        }

        if (DnsFilteringValidator.isKnownFamilyPreset(customHost)) {
            deliverResultAndDismiss(customHost)
            return
        }

        setValidatingState(true)
        validationViewModel.validateCustomHost(customHost)
    }

    private fun setValidatingState(validating: Boolean) {
        isValidating = validating
        binding.layoutValidationProgress.visibility = if (validating) View.VISIBLE else View.GONE
        binding.btnConfirmDns.isEnabled = !validating
        binding.etCustomDnsHost.isEnabled = !validating
        binding.cardDnsCloudflare.isEnabled = !validating
        binding.cardDnsAdguard.isEnabled = !validating
        binding.cardDnsControlD.isEnabled = !validating
        binding.cardDnsCleanBrowsing.isEnabled = !validating
        binding.cardDnsCustom.isEnabled = !validating
        dismissGuard?.syncState()
    }

    private fun deliverResultAndDismiss(host: String) {
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            bundleOf(
                RESULT_DNS_HOST to host,
                RESULT_VALIDATED to true
            )
        )
        dismissGuard?.markCompletedAndDismiss()
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "DnsPickerBottomSheet"
        const val REQUEST_KEY = "dns_picker_request"
        const val RESULT_DNS_HOST = "result_dns_host"
        const val RESULT_VALIDATED = "result_validated"

        private const val ARG_CURRENT_DNS_HOST = "arg_current_dns_host"
        private const val STATE_SELECTED_OPTION = "state_selected_option"
        private const val STATE_CUSTOM_HOST = "state_custom_host"

        fun newInstance(currentDnsHost: String): DnsPickerBottomSheet {
            return DnsPickerBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_CURRENT_DNS_HOST, currentDnsHost)
                }
            }
        }
    }
}
