package com.drmohammed.antiporn.ui.control.other

import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.shields.GalaxyStoreLaunchOutcome
import com.drmohammed.antiporn.shields.GalaxyStoreLauncher
import com.drmohammed.antiporn.shields.GalaxyStorePinOutcome
import com.drmohammed.antiporn.shields.GalaxyStoreShortcutHelper
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Encapsulates Samsung Galaxy Store card visibility, launch, and shortcut pinning
 * for [OtherSettingsActivity] so the main Activity stays concise and well within constitution limits.
 */
internal object OtherSettingsGalaxyStoreHelper {

    private const val TAG = "OtherSettingsGalaxy"

    fun bindCard(
        activity: AppCompatActivity,
        isRemote: Boolean,
        cardShowGalaxyStore: View,
        btnOpenGalaxyStore: MaterialButton,
        btnPinGalaxyStoreShortcut: MaterialButton
    ) {
        cardShowGalaxyStore.visibility = View.GONE
        if (!isRemote) {
            val app = activity.applicationContext
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val showCard = try {
                    GalaxyStoreLauncher.shouldShowGalaxyStoreCard(app)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed checking Galaxy Store card visibility")
                    false
                }
                withContext(Dispatchers.Main) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        cardShowGalaxyStore.visibility = if (showCard) View.VISIBLE else View.GONE
                    }
                }
            }
        }

        btnOpenGalaxyStore.setOnClickListener {
            btnOpenGalaxyStore.isEnabled = false
            val app = activity.applicationContext
            activity.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val result = GalaxyStoreLauncher.launchNow(app)
                    withContext(Dispatchers.Main) {
                        if (activity.isFinishing || activity.isDestroyed) return@withContext
                        when (result.outcome) {
                            GalaxyStoreLaunchOutcome.LAUNCHED -> Unit
                            GalaxyStoreLaunchOutcome.BLOCKED_BY_CURFEW ->
                                Toast.makeText(app, R.string.toast_galaxy_store_blocked_by_curfew, Toast.LENGTH_SHORT).show()
                            GalaxyStoreLaunchOutcome.NOT_INSTALLED ->
                                Toast.makeText(app, R.string.toast_galaxy_store_not_installed, Toast.LENGTH_SHORT).show()
                            GalaxyStoreLaunchOutcome.FAILED ->
                                Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Error launching Galaxy Store")
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            btnOpenGalaxyStore.isEnabled = true
                        }
                    }
                }
            }
        }

        btnPinGalaxyStoreShortcut.setOnClickListener {
            btnPinGalaxyStoreShortcut.isEnabled = false
            val app = activity.applicationContext
            activity.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val outcome = GalaxyStoreShortcutHelper.pinShortcut(app)
                    withContext(Dispatchers.Main) {
                        if (activity.isFinishing || activity.isDestroyed) return@withContext
                        val msgRes = when (outcome) {
                            GalaxyStorePinOutcome.REQUESTED -> R.string.shortcut_pin_success
                            GalaxyStorePinOutcome.NOT_INSTALLED -> R.string.toast_galaxy_store_not_installed
                            GalaxyStorePinOutcome.NOT_SUPPORTED -> R.string.shortcut_not_supported
                            GalaxyStorePinOutcome.FAILED -> R.string.toast_galaxy_store_launch_failed
                        }
                        Toast.makeText(app, msgRes, Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Error pinning Galaxy Store shortcut")
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            btnPinGalaxyStoreShortcut.isEnabled = true
                        }
                    }
                }
            }
        }
    }
}
