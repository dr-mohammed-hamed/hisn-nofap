package com.drmohammed.antiporn.plus.widget

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Window
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.FortressActivationCoordinator
import com.drmohammed.antiporn.fortress.engine.FortressActivationResult
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.ui.HisnPlusActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Lightweight 1-step confirmation dialog launched from the Emergency Fortress widget
 * to prevent accidental pocket lockdowns.
 */
class EmergencyFortressWidgetConfirmActivity : AppCompatActivity() {

    private var activeDialog: AlertDialog? = null
    private var isActivating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        isActivating = savedInstanceState?.getBoolean(KEY_ACTIVATING, false) ?: false
        if (isActivating) {
            finish()
            return
        }

        val entitlementManager = GlobalContext.getOrNull()?.getOrNull<PlusEntitlementManager>()
        val isPlusActive = entitlementManager?.isPlusActiveNow() ?: false
        if (!isPlusActive) {
            openPaywallAndFinish()
            return
        }

        lifecycleScope.launch {
            val durationMinutes = withContext(Dispatchers.IO) {
                resolveEmergencyDurationMinutes()
            }
            if (!isFinishing && !isDestroyed) {
                showConfirmDialog(durationMinutes)
            }
        }
    }

    private fun openPaywallAndFinish() {
        PlusWidgetRefresher.refreshEmergencyWidgets(applicationContext)
        startActivity(
            Intent(this, HisnPlusActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        )
        if (!isFinishing && !isDestroyed) {
            finish()
        }
    }

    private fun resolveEmergencyDurationMinutes(): Int {
        return runCatching {
            PolicyRepository.getInstance(applicationContext)
                .getCurrentPolicy()
                .fortressesConfig
                .findById(FortressProfile.EMERGENCY_FORTRESS_ID)
                ?.durationMinutes
        }.getOrNull() ?: FortressProfile.DEFAULT_EMERGENCY_DURATION_MINUTES
    }

    private fun showConfirmDialog(durationMinutes: Int) {
        if (isFinishing || isDestroyed) return
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.widget_emergency_confirm_title)
            .setMessage(getString(R.string.widget_emergency_confirm_message, durationMinutes))
            .setPositiveButton(R.string.widget_emergency_confirm_positive) { _, _ ->
                activateEmergencyFortress()
            }
            .setNegativeButton(R.string.widget_emergency_confirm_negative) { _, _ ->
                finish()
            }
            .setOnCancelListener {
                finish()
            }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_ACTIVATING, isActivating)
    }

    private fun activateEmergencyFortress() {
        if (isActivating) return
        val entitlementManager = GlobalContext.getOrNull()?.getOrNull<PlusEntitlementManager>()
        if (entitlementManager?.isPlusActiveNow() != true) {
            openPaywallAndFinish()
            return
        }
        isActivating = true
        if (!isFinishing && !isDestroyed) {
            activeDialog?.dismiss()
            activeDialog = MaterialAlertDialogBuilder(this)
                .setMessage(R.string.widget_emergency_activating)
                .setCancelable(false)
                .show()
        }
        val appContext = applicationContext
        lifecycleScope.launch {
            try {
                val activationTask = PlusWidgetRefresher.resolveScope(appContext).async(Dispatchers.IO) {
                    val policy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
                    val activation = FortressActivationCoordinator.activateOrEscalateFortress(
                        context = appContext,
                        targetFortressId = FortressProfile.EMERGENCY_FORTRESS_ID,
                        policy = policy
                    )
                    PlusWidgetRefresher.refreshEmergencyWidgets(appContext)
                    activation
                }
                val result = activationTask.await()
                when (result) {
                    FortressActivationResult.DeviceOwnerRequired -> {
                        Toast.makeText(
                            appContext,
                            R.string.widget_emergency_confirm_do_required,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    FortressActivationResult.TargetNotFound,
                    FortressActivationResult.Failed -> {
                        Toast.makeText(
                            appContext,
                            R.string.widget_emergency_confirm_failed,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    else -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Failed activating Emergency Fortress from widget")
                Toast.makeText(
                    appContext,
                    R.string.widget_emergency_confirm_failed,
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                isActivating = false
                activeDialog?.dismiss()
                activeDialog = null
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Hisn_EmergencyConfirm"
        private const val KEY_ACTIVATING = "key_activating"
    }
}
