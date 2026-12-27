package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.SystemClock
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.ViewHisnLockStatusBannerBinding
import com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Binds an in-screen [ViewHisnLockStatusBannerBinding] to a single [targetId],
 * keeping the user informed about active Delayed Unlock / Ready / Time-Lock states
 * and letting them cancel a Pending or Ready Delayed Unlock request directly.
 */
class LockStatusBannerBinder(
    private val context: Context,
    private val binding: ViewHisnLockStatusBannerBinding,
    private val lockStore: SelfControlLockStore,
    private val lifecycleOwner: LifecycleOwner,
    private val timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator()
) {
    private var boundTargetId: String? = null
    private var observeJob: Job? = null
    private var tickJob: Job? = null
    private var isCancelling = false

    fun bind(targetId: String) {
        boundTargetId = targetId
        render(targetId)
        binding.btnLockBannerAction.setOnClickListener {
            if (isCancelling) return@setOnClickListener
            val activeId = boundTargetId ?: return@setOnClickListener
            isCancelling = true
            binding.btnLockBannerAction.isEnabled = false
            lifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO + NonCancellable) {
                        lockStore.cancelDelayedUnlock(activeId)
                    }
                } finally {
                    isCancelling = false
                    binding.btnLockBannerAction.isEnabled = true
                }
            }
        }
        observeJob?.cancel()
        observeJob = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                lockStore.stateVersion.drop(1).collect {
                    boundTargetId?.let(::render)
                }
            }
        }
        tickJob?.cancel()
        tickJob = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    delay(REFRESH_TICK_MS)
                    val activeId = boundTargetId ?: continue
                    if (binding.cardLockStatusBanner.isVisible) {
                        render(activeId)
                    }
                }
            }
        }
    }

    fun render(targetId: String) {
        val rule = lockStore.getRuleFor(targetId)
        if (!rule.isLocked) {
            binding.cardLockStatusBanner.isVisible = false
            return
        }

        // Priority 1: Active Time-Lock Vault
        if (SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks) {
            val cfg = rule.timeLockConfig
            if (cfg != null && cfg.isConfigured) {
                val appContext = context.applicationContext ?: context
                val nowTrusted = TrustedTimeProvider.currentTimeMillis(appContext)
                val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
                val status = timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, SystemClock.elapsedRealtime())
                if (status.isLocked) {
                    applyCautionStyle()
                    binding.ivLockBannerIcon.setImageResource(R.drawable.ic_lock_hourglass)
                    binding.tvLockBannerMessage.text = context.getString(
                        R.string.lock_banner_timelock_active,
                        LockTargetLabelResolver.formatUnlockEta(context, status.remainingMs),
                        LockTargetLabelResolver.formatReadableDuration(context, status.remainingMs)
                    )
                    binding.btnLockBannerAction.isVisible = false
                    binding.cardLockStatusBanner.isVisible = true
                    return
                }
            }
        }

        // Priority 2: Delayed Unlock Pending or Ready
        if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks) {
            when (val status = lockStore.getDelayedUnlockStatus(targetId)) {
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                    applyCautionStyle()
                    binding.ivLockBannerIcon.setImageResource(R.drawable.ic_lock_delay)
                    binding.tvLockBannerMessage.text = context.getString(
                        R.string.lock_banner_delay_pending,
                        LockTargetLabelResolver.formatUnlockEta(context, status.remainingMs),
                        LockTargetLabelResolver.formatReadableDuration(context, status.remainingMs)
                    )
                    binding.btnLockBannerAction.setText(R.string.gate_delayed_unlock_cancel_action)
                    binding.btnLockBannerAction.isVisible = true
                    binding.cardLockStatusBanner.isVisible = true
                    return
                }
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                    applySuccessStyle()
                    binding.ivLockBannerIcon.setImageResource(R.drawable.ic_lock_open_rounded)
                    binding.tvLockBannerMessage.setText(R.string.lock_banner_delay_ready)
                    binding.btnLockBannerAction.setText(R.string.gate_delayed_unlock_cancel_action)
                    binding.btnLockBannerAction.isVisible = true
                    binding.cardLockStatusBanner.isVisible = true
                    return
                }
                else -> Unit
            }
        }

        binding.cardLockStatusBanner.isVisible = false
    }

    private fun applyCautionStyle() {
        val bg = MaterialColors.getColor(binding.cardLockStatusBanner, R.attr.colorCautionContainer)
        val stroke = MaterialColors.getColor(binding.cardLockStatusBanner, R.attr.colorCaution)
        val fg = MaterialColors.getColor(binding.cardLockStatusBanner, R.attr.colorOnCautionContainer)
        binding.cardLockStatusBanner.setCardBackgroundColor(bg)
        binding.cardLockStatusBanner.strokeColor = stroke
        binding.tvLockBannerMessage.setTextColor(fg)
        ImageViewCompat.setImageTintList(binding.ivLockBannerIcon, ColorStateList.valueOf(stroke))
    }

    private fun applySuccessStyle() {
        val bg = MaterialColors.getColor(binding.cardLockStatusBanner, R.attr.colorSuccessContainer)
        val stroke = MaterialColors.getColor(binding.cardLockStatusBanner, R.attr.colorSuccess)
        val fg = MaterialColors.getColor(binding.cardLockStatusBanner, R.attr.colorOnSuccessContainer)
        binding.cardLockStatusBanner.setCardBackgroundColor(bg)
        binding.cardLockStatusBanner.strokeColor = stroke
        binding.tvLockBannerMessage.setTextColor(fg)
        ImageViewCompat.setImageTintList(binding.ivLockBannerIcon, ColorStateList.valueOf(stroke))
    }

    companion object {
        private const val REFRESH_TICK_MS = 60_000L
    }
}
