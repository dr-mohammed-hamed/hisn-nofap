package com.drmohammed.antiporn.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityNotificationSettingsBinding
import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.notification.NotificationCenterActivity
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Granular Notification Control Center allowing users to mute/unmute
 * controllable notification groups while keeping mandatory security alerts active.
 */
class NotificationSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNotificationSettingsBinding
    private val viewModel: NotificationSettingsViewModel by viewModel()
    private var isSyncingState = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityNotificationSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutNotificationSettingsRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.toolbarNotificationSettings.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        bindPreferenceRows()
        bindSystemActions()
        observeUiState()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }

    private fun bindPreferenceRows() {
        bindGroupToggle(binding.rowNotifCurfew, binding.switchNotifCurfew, NotificationPreferenceGroup.CURFEW)
        bindGroupToggle(binding.rowNotifAppTimers, binding.switchNotifAppTimers, NotificationPreferenceGroup.APP_TIMERS)
        bindGroupToggle(binding.rowNotifWaqfa, binding.switchNotifWaqfa, NotificationPreferenceGroup.WAQFA)
        bindGroupToggle(binding.rowNotifQuietShields, binding.switchNotifQuietShields, NotificationPreferenceGroup.QUIET_SHIELDS)
        bindGroupToggle(binding.rowNotifWardSelfControl, binding.switchNotifWardSelfControl, NotificationPreferenceGroup.WARD_SELF_CONTROL)
        bindGroupToggle(binding.rowNotifOta, binding.switchNotifOta, NotificationPreferenceGroup.OTA)
        bindGroupToggle(binding.rowNotifAnnouncements, binding.switchNotifAnnouncements, NotificationPreferenceGroup.ANNOUNCEMENTS)
    }

    private fun bindGroupToggle(
        row: View,
        toggleSwitch: MaterialSwitch,
        group: NotificationPreferenceGroup
    ) {
        row.setOnClickListener { toggleSwitch.toggle() }
        toggleSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingState) {
                viewModel.setGroupEnabled(group, isChecked)
            }
        }
    }

    private fun bindSystemActions() {
        binding.btnEnableOsNotifications.setOnClickListener { openSystemNotificationSettings() }
        binding.rowOsNotificationChannels.setOnClickListener { openSystemNotificationSettings() }
        binding.rowNotificationHistory.setOnClickListener {
            startActivity(Intent(this, NotificationCenterActivity::class.java))
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    isSyncingState = true
                    try {
                        binding.cardNotifPermissionBanner.isVisible = !state.areSystemNotificationsEnabled
                        val cardsAlpha = if (state.areSystemNotificationsEnabled) 1.0f else 0.5f
                        binding.cardProtectionNotifications.alpha = cardsAlpha
                        binding.cardUpdateNotifications.alpha = cardsAlpha

                        binding.switchNotifCurfew.isChecked = state.isEnabled(NotificationPreferenceGroup.CURFEW)
                        binding.switchNotifAppTimers.isChecked = state.isEnabled(NotificationPreferenceGroup.APP_TIMERS)
                        binding.switchNotifWaqfa.isChecked = state.isEnabled(NotificationPreferenceGroup.WAQFA)
                        binding.switchNotifQuietShields.isChecked = state.isEnabled(NotificationPreferenceGroup.QUIET_SHIELDS)
                        binding.rowNotifWardSelfControl.isVisible = state.hasWards
                        binding.switchNotifWardSelfControl.isChecked = state.isEnabled(NotificationPreferenceGroup.WARD_SELF_CONTROL)
                        binding.switchNotifOta.isChecked = state.isEnabled(NotificationPreferenceGroup.OTA)
                        binding.switchNotifAnnouncements.isChecked = state.isEnabled(NotificationPreferenceGroup.ANNOUNCEMENTS)
                    } finally {
                        isSyncingState = false
                    }
                }
            }
        }
    }

    private fun openSystemNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        runCatching { startActivity(intent) }.onFailure {
            val fallback = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
            runCatching { startActivity(fallback) }.onFailure { e ->
                Timber.tag(TAG).w(e, "Unable to open OS notification settings")
                HisnFeedback.show(binding.root, R.string.toast_open_settings_failed, HisnFeedback.Severity.ERROR)
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_NotifSettings"
    }
}
