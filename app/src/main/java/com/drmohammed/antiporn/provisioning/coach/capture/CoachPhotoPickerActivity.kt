package com.drmohammed.antiporn.provisioning.coach.capture

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.remote.ImageProcessingResult
import com.drmohammed.antiporn.assistant.domain.AssistantImageProcessor
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Method B (zero-permission) screenshot picker using [ActivityResultContracts.PickVisualMedia].
 * Processes the temporary [Uri] into an in-memory JPEG attachment before calling [finish]
 * so the URI read grant never expires mid-flight, then dispatches the network call on
 * [AntiPornApplication.applicationScope].
 */
class CoachPhotoPickerActivity : AppCompatActivity() {

    private val pickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        handlePickedUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return

        try {
            pickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to launch system photo picker")
            stateStore()?.setAiState(
                CoachAiState.Error(
                    messageRes = R.string.coach_error_capture_failed,
                    canRetry = true,
                    fallbackToPicker = true
                )
            )
            finish()
        }
    }

    private fun handlePickedUri(uri: Uri?) {
        val store = stateStore()
        if (uri == null) {
            store?.setAiState(CoachAiState.Idle)
            finish()
            return
        }

        val processor = GlobalContext.getOrNull()?.getOrNull<AssistantImageProcessor>()
        val repository = GlobalContext.getOrNull()?.getOrNull<ActivationCoachRepository>()
        if (processor == null || repository == null) {
            store?.setAiState(
                CoachAiState.Error(
                    messageRes = R.string.coach_error_not_configured,
                    canRetry = false,
                    fallbackToPicker = false
                )
            )
            finish()
            return
        }

        store?.setAiState(CoachAiState.Analyzing)
        lifecycleScope.launch {
            try {
                when (val processed = processor.processUri(uri)) {
                    is ImageProcessingResult.Success -> {
                        val scope = (applicationContext as? AntiPornApplication)?.applicationScope
                        if (scope != null) {
                            scope.launch {
                                repository.askWithAttachment(processed.attachment)
                            }
                        } else {
                            Timber.tag(TAG).e("AntiPornApplication scope unavailable; cannot dispatch picked screenshot")
                            store?.setAiState(
                                CoachAiState.Error(
                                    messageRes = R.string.coach_error_not_configured,
                                    canRetry = false,
                                    fallbackToPicker = false
                                )
                            )
                        }
                    }
                    is ImageProcessingResult.TooLarge,
                    is ImageProcessingResult.UnsupportedOrInvalid -> {
                        store?.setAiState(
                            CoachAiState.Error(
                                messageRes = R.string.coach_error_capture_failed,
                                canRetry = true,
                                fallbackToPicker = true
                            )
                        )
                    }
                }
            } catch (ce: CancellationException) {
                if (store?.state?.value?.aiState is CoachAiState.Analyzing) {
                    store.setAiState(CoachAiState.Idle)
                }
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed processing picked screenshot URI")
                store?.setAiState(
                    CoachAiState.Error(
                        messageRes = R.string.coach_error_capture_failed,
                        canRetry = true,
                        fallbackToPicker = true
                    )
                )
            } finally {
                if (!isFinishing) {
                    finish()
                }
            }
        }
    }

    private fun stateStore(): ActivationCoachStateStore? =
        GlobalContext.getOrNull()?.getOrNull()

    companion object {
        private const val TAG = "Hisn_CoachPickerAct"

        fun launch(context: Context) {
            val intent = Intent(context.applicationContext, CoachPhotoPickerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            context.applicationContext.startActivity(intent)
        }
    }
}
