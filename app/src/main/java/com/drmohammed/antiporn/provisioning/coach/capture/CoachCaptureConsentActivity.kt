package com.drmohammed.antiporn.provisioning.coach.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Translucent one-shot Activity that requests MediaProjection consent for Method A2.
 * On Android 14+ (API 34+), forces [MediaProjectionConfig.createConfigForDefaultDisplay]
 * so the system defaults to Entire Screen rather than the single-app capture trap.
 */
class CoachCaptureConsentActivity : AppCompatActivity() {

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            CoachScreenCaptureService.start(
                context = this,
                resultCode = result.resultCode,
                data = data,
                captureImmediately = true
            )
        } else {
            // Cancelled by user: return calmly to Idle without showing a scary error.
            GlobalContext.getOrNull()?.getOrNull<ActivationCoachStateStore>()
                ?.setAiState(CoachAiState.Idle)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (projectionManager == null) {
            finishWithIdle()
            return
        }

        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            projectionManager.createScreenCaptureIntent()
        }

        try {
            consentLauncher.launch(captureIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to launch MediaProjection consent intent")
            finishWithIdle()
        }
    }

    private fun finishWithIdle() {
        GlobalContext.getOrNull()?.getOrNull<ActivationCoachStateStore>()
            ?.setAiState(CoachAiState.Idle)
        finish()
    }

    companion object {
        private const val TAG = "Hisn_CoachConsentAct"

        fun launch(context: Context) {
            val intent = Intent(context.applicationContext, CoachCaptureConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            context.applicationContext.startActivity(intent)
        }
    }
}
