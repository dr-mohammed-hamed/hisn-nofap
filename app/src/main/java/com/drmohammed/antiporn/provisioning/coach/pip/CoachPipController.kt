package com.drmohammed.antiporn.provisioning.coach.pip

import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.coach.capture.CoachCaptureConsentActivity
import com.drmohammed.antiporn.provisioning.coach.capture.CoachScreenCaptureService
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.ActivationCoachSessionState
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import timber.log.Timber

/**
 * Coordinates Native Picture-in-Picture (PiP) Activation Coach behavior for [ProvisioningWizardActivity].
 * Zero `SYSTEM_ALERT_WINDOW` permission required.
 */
class CoachPipController(
    private val activity: AppCompatActivity,
    private val stateStore: ActivationCoachStateStore,
    private val pipView: View?
) {

    private var isArmedForSettings: Boolean = false
    private var isReceiverRegistered: Boolean = false
    private var lastRenderedProjectionActive: Boolean? = null
    private var lastRenderedHasPairingPort: Boolean? = null
    private val actionReceiver = CoachPipActionReceiver()

    private val pipCard: MaterialCardView? = pipView as? MaterialCardView
    private val ivStatusIcon: ImageView? = pipView?.findViewById(R.id.ivPipStatusIcon)
    private val pbLoading: ProgressBar? = pipView?.findViewById(R.id.pbPipLoading)
    private val tvBadge: TextView? = pipView?.findViewById(R.id.tvPipBadge)
    private val tvInstruction: TextView? = pipView?.findViewById(R.id.tvPipInstruction)

    fun armForSettingsLaunch() {
        isArmedForSettings = true
    }

    fun disarm() {
        isArmedForSettings = false
    }

    fun isPipSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return activity.packageManager?.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) == true
    }

    fun tryEnterPipOnUserLeave(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val currentState = stateStore.state.value
        val inPip = activity.isInPictureInPictureMode
        val isSplit = CoachPipPolicy.isSplitScreenMode(
            isInMultiWindow = activity.isInMultiWindowMode,
            isInPip = inPip
        )
        val shouldEnter = CoachPipPolicy.shouldEnterPipOnLeave(
            isArmedForSettings = isArmedForSettings,
            isPipSupported = isPipSupported(),
            isPipEnabled = currentState.isPipGuideEnabled,
            isSplitScreen = isSplit,
            isAlreadyInPip = inPip,
            isDeviceOwner = isDeviceOwner()
        )
        if (!shouldEnter) return false

        isArmedForSettings = false
        return try {
            val entered = activity.enterPictureInPictureMode(buildPipParams())
            if (entered) {
                stateStore.setPipActive(true)
            }
            entered
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to enter PiP mode on user leave")
            false
        }
    }

    fun onPictureInPictureModeChanged(
        isInPip: Boolean,
        standardRoot: View?,
        splitRoot: View?
    ) {
        stateStore.setPipActive(isInPip)
        if (isInPip) {
            standardRoot?.visibility = View.GONE
            splitRoot?.visibility = View.GONE
            pipView?.visibility = View.VISIBLE
            render(stateStore.state.value)
            updatePipParams()
        } else {
            pipView?.visibility = View.GONE
            if (standardRoot != null && splitRoot != null) {
                val isSplit = CoachPipPolicy.isSplitScreenMode(
                    isInMultiWindow = activity.isInMultiWindowMode,
                    isInPip = false
                )
                standardRoot.visibility = if (isSplit) View.GONE else View.VISIBLE
                splitRoot.visibility = if (isSplit) View.VISIBLE else View.GONE
            } else {
                standardRoot?.visibility = View.VISIBLE
            }
        }
    }

    fun updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isPipSupported()) return
        runCatching {
            activity.setPictureInPictureParams(buildPipParams())
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed updating PiP params")
        }
    }

    fun render(state: ActivationCoachSessionState) {
        val root = pipView ?: return
        val badgeTitle = activity.getString(CoachPipPolicy.resolvePipTitleRes(state))
        tvBadge?.text = badgeTitle

        val messageText = when (val msg = CoachPipPolicy.resolvePipMessage(state)) {
            is PipMessage.Resource -> activity.getString(msg.resId)
            is PipMessage.DynamicText -> msg.text
        }
        tvInstruction?.text = messageText

        val isBusy = state.aiState is CoachAiState.Capturing || state.aiState is CoachAiState.Analyzing
        pbLoading?.visibility = if (isBusy) View.VISIBLE else View.GONE
        ivStatusIcon?.visibility = if (isBusy) View.GONE else View.VISIBLE

        if (state.hasPairingPort) {
            val green = ContextCompat.getColor(activity, R.color.status_green)
            val greenBg = ContextCompat.getColor(activity, R.color.status_green_bg)
            pipCard?.strokeColor = green
            ivStatusIcon?.imageTintList = ColorStateList.valueOf(green)
            tvBadge?.backgroundTintList = ColorStateList.valueOf(greenBg)
            tvBadge?.setTextColor(green)
        } else {
            val primary = MaterialColors.getColor(root, androidx.appcompat.R.attr.colorPrimary)
            val primaryContainer = MaterialColors.getColor(root, com.google.android.material.R.attr.colorPrimaryContainer)
            val onPrimaryContainer = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnPrimaryContainer)
            pipCard?.strokeColor = primary
            ivStatusIcon?.imageTintList = ColorStateList.valueOf(primary)
            tvBadge?.backgroundTintList = ColorStateList.valueOf(primaryContainer)
            tvBadge?.setTextColor(onPrimaryContainer)
        }

        if (lastRenderedProjectionActive != state.isMediaProjectionActive ||
            lastRenderedHasPairingPort != state.hasPairingPort
        ) {
            lastRenderedProjectionActive = state.isMediaProjectionActive
            lastRenderedHasPairingPort = state.hasPairingPort
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity.isInPictureInPictureMode) {
                updatePipParams()
            }
        }
    }

    fun registerReceivers() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(CoachPipActionReceiver.ACTION_PIP_ASK_AI)
            addAction(CoachPipActionReceiver.ACTION_PIP_REOPEN_NOTIF)
            addAction(CoachScreenCaptureService.ACTION_CAPTURE_READY)
        }
        runCatching {
            ContextCompat.registerReceiver(
                activity,
                actionReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isReceiverRegistered = true
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed registering CoachPipActionReceiver")
        }
    }

    fun unregisterReceivers() {
        if (!isReceiverRegistered) return
        isReceiverRegistered = false
        runCatching {
            activity.unregisterReceiver(actionReceiver)
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed unregistering CoachPipActionReceiver")
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(buildRemoteActions())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(false)
        }
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildRemoteActions(): List<RemoteAction> {
        val actions = mutableListOf<RemoteAction>()
        val state = stateStore.state.value
        val showAskAi = CoachPipPolicy.shouldShowAskAiAction(
            hasPairingPort = state.hasPairingPort,
            isMediaProjectionActive = CoachScreenCaptureService.isSessionActive() || state.isMediaProjectionActive
        )
        if (showAskAi) {
            val askLabel = activity.getString(R.string.coach_pip_action_ask_ai)
            val askIntent = buildAskAiPendingIntent()
            actions.add(
                RemoteAction(
                    Icon.createWithResource(activity, R.drawable.ic_pip_ai_help),
                    askLabel,
                    askLabel,
                    askIntent
                )
            )
        }

        val reopenLabel = activity.getString(R.string.coach_pip_action_reopen_notif)
        val reopenIntent = PendingIntent.getBroadcast(
            activity,
            REQUEST_CODE_REOPEN_NOTIF,
            Intent(CoachPipActionReceiver.ACTION_PIP_REOPEN_NOTIF).setPackage(activity.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        actions.add(
            RemoteAction(
                Icon.createWithResource(activity, R.drawable.ic_pip_reopen_notif),
                reopenLabel,
                reopenLabel,
                reopenIntent
            )
        )

        return actions
    }

    private fun buildAskAiPendingIntent(): PendingIntent {
        return if (CoachScreenCaptureService.isSessionActive()) {
            PendingIntent.getBroadcast(
                activity,
                REQUEST_CODE_ASK_AI,
                Intent(CoachPipActionReceiver.ACTION_PIP_ASK_AI).setPackage(activity.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            val consentIntent = Intent(activity, CoachCaptureConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            val optionsBundle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                    .toBundle()
            } else {
                null
            }
            PendingIntent.getActivity(
                activity,
                REQUEST_CODE_ASK_AI_CONSENT,
                consentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                optionsBundle
            )
        }
    }

    private fun isDeviceOwner(): Boolean = runCatching {
        val dpm = activity.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        dpm?.isDeviceOwnerApp(activity.packageName) == true
    }.getOrDefault(false)

    companion object {
        private const val TAG = "Hisn_CoachPipCtrl"
        private const val REQUEST_CODE_ASK_AI = 5201
        private const val REQUEST_CODE_ASK_AI_CONSENT = 5202
        private const val REQUEST_CODE_REOPEN_NOTIF = 5203
    }
}
