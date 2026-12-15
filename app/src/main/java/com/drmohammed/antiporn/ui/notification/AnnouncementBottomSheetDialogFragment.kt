package com.drmohammed.antiporn.ui.notification

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetAnnouncementBinding
import com.drmohammed.antiporn.notification.broadcast.BroadcastAnnouncementPayload
import com.drmohammed.antiporn.notification.broadcast.BroadcastUrlValidator
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.router.NotificationActionRouter
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import timber.log.Timber

/**
 * Material 3 BottomSheet presenting a developer broadcast announcement with optional
 * validated action CTA (e.g., Waqf support or external HTTPS link) and copy-link support.
 */
class AnnouncementBottomSheetDialogFragment : BottomSheetDialogFragment() {

    private var _binding: BottomSheetAnnouncementBinding? = null
    private val binding: BottomSheetAnnouncementBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private var lastCopyClickTime = 0L

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAnnouncementBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        val payload = BroadcastAnnouncementPayload.fromJson(arguments?.getString(ARG_PAYLOAD_JSON))
        if (payload == null) {
            dismissAllowingStateLoss()
            return
        }

        bindPayload(payload)
    }

    private fun bindPayload(payload: BroadcastAnnouncementPayload) {
        binding.tvAnnouncementTitle.text = payload.title.ifBlank {
            getString(R.string.announcements_channel_name)
        }
        binding.tvAnnouncementMessage.isVisible = payload.message.isNotBlank()
        binding.tvAnnouncementMessage.text = payload.message

        val safeUrl = BroadcastUrlValidator.sanitizeHttpsUrl(payload.url)
        if (safeUrl != null) {
            binding.tvAnnouncementUrl.text = safeUrl
            binding.tvAnnouncementUrl.isVisible = true
        } else {
            binding.tvAnnouncementUrl.isVisible = false
        }

        when {
            payload.actionType == NotificationActionType.OPEN_WAQF_SUPPORT -> {
                binding.btnAnnouncementPrimaryAction.isVisible = true
                binding.btnAnnouncementPrimaryAction.text = payload.ctaLabel
                    ?: getString(R.string.announcement_action_support_app)
                binding.btnAnnouncementPrimaryAction.setOnClickListener { button ->
                    val ctx = context ?: return@setOnClickListener
                    if (!isAdded || isRemoving) return@setOnClickListener
                    button.isEnabled = false
                    binding.btnAnnouncementCopyLink.isEnabled = false
                    binding.btnAnnouncementClose.isEnabled = false
                    runCatching {
                        NotificationActionRouter.route(
                            ctx,
                            NotificationActionType.OPEN_WAQF_SUPPORT,
                            null
                        )
                    }.onSuccess {
                        dismissAllowingStateLoss()
                    }.onFailure {
                        Timber.tag(TAG).w(it, "Failed routing Waqf support action from announcement")
                        if (_binding != null) {
                            button.isEnabled = true
                            binding.btnAnnouncementCopyLink.isEnabled = true
                            binding.btnAnnouncementClose.isEnabled = true
                        }
                    }
                }
                binding.btnAnnouncementCopyLink.isVisible = false
            }

            payload.actionType == NotificationActionType.OPEN_URL && safeUrl != null -> {
                binding.btnAnnouncementPrimaryAction.isVisible = true
                binding.btnAnnouncementPrimaryAction.text = payload.ctaLabel
                    ?: getString(R.string.announcement_action_open_link)
                binding.btnAnnouncementPrimaryAction.setOnClickListener { button ->
                    val ctx = context ?: return@setOnClickListener
                    if (!isAdded || isRemoving) return@setOnClickListener
                    button.isEnabled = false
                    binding.btnAnnouncementCopyLink.isEnabled = false
                    binding.btnAnnouncementClose.isEnabled = false
                    runCatching {
                        NotificationActionRouter.route(
                            ctx,
                            NotificationActionType.OPEN_URL,
                            safeUrl
                        )
                    }.onSuccess {
                        dismissAllowingStateLoss()
                    }.onFailure {
                        Timber.tag(TAG).w(it, "Failed routing URL action from announcement")
                        if (_binding != null) {
                            button.isEnabled = true
                            binding.btnAnnouncementCopyLink.isEnabled = true
                            binding.btnAnnouncementClose.isEnabled = true
                        }
                    }
                }
                binding.btnAnnouncementCopyLink.isVisible = true
                binding.btnAnnouncementCopyLink.setOnClickListener {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastCopyClickTime < 800L) return@setOnClickListener
                    lastCopyClickTime = now
                    copyUrlToClipboard(safeUrl)
                }
            }

            else -> {
                binding.btnAnnouncementPrimaryAction.isVisible = false
                binding.btnAnnouncementCopyLink.isVisible = false
            }
        }

        binding.btnAnnouncementClose.isVisible = true
        binding.btnAnnouncementClose.setOnClickListener {
            dismissAllowingStateLoss()
        }
    }

    private fun copyUrlToClipboard(url: String) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext ?: ctx
        val clipboard = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(appCtx.getString(R.string.announcement_action_copy_link), url)
        )
        Toast.makeText(appCtx, R.string.announcement_link_copied, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "AnnouncementBottomSheet"
        private const val ARG_PAYLOAD_JSON = "arg_payload_json"

        /**
         * Safely displays [AnnouncementBottomSheetDialogFragment] for [payloadJson] if valid
         * and not already shown or state-saved.
         */
        fun show(fragmentManager: FragmentManager, payloadJson: String?) {
            BroadcastAnnouncementPayload.fromJson(payloadJson) ?: return
            if (fragmentManager.isDestroyed || fragmentManager.isStateSaved) return
            runCatching { fragmentManager.executePendingTransactions() }
                .onFailure { Timber.tag(TAG).w(it, "Failed executing pending transactions before showing announcement") }
            (fragmentManager.findFragmentByTag(TAG) as? androidx.fragment.app.DialogFragment)
                ?.dismissAllowingStateLoss()

            AnnouncementBottomSheetDialogFragment().apply {
                arguments = bundleOf(ARG_PAYLOAD_JSON to payloadJson)
            }.show(fragmentManager, TAG)
        }
    }
}
