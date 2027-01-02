package com.drmohammed.antiporn.provisioning.coach.data

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiResult
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
import com.drmohammed.antiporn.assistant.data.remote.ImageProcessingResult
import com.drmohammed.antiporn.assistant.domain.AssembledContextWindow
import com.drmohammed.antiporn.assistant.domain.AssistantImageProcessor
import com.drmohammed.antiporn.assistant.domain.DeviceContextCollector
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.provisioning.coach.model.ActivationCoachSessionState
import com.drmohammed.antiporn.provisioning.coach.model.CoachAction
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.coach.model.CoachErrorCode
import com.drmohammed.antiporn.provisioning.coach.model.CoachReply
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates image compression (RAM-only), zero-PII device diagnostics assembly,
 * and `activation_coach` calls to the Cloudflare Worker proxy.
 */
class ActivationCoachRepository(
    context: Context,
    private val apiClient: AssistantApiClient,
    private val imageProcessor: AssistantImageProcessor,
    private val stateStore: ActivationCoachStateStore,
    private val selfControlLockStore: SelfControlLockStore? = null,
    private val plusEntitlementManager: PlusEntitlementManager? = null,
    private val plusAppearanceStore: PlusAppearanceStore? = null
) {

    private val appContext: Context = context.applicationContext
    private val activeRequestId = AtomicLong(0L)

    suspend fun askWithBitmap(
        bitmap: Bitmap,
        customPrompt: String? = null,
        fromPip: Boolean = false
    ): CoachAiState {
        val reqId = activeRequestId.incrementAndGet()
        stateStore.setAiState(CoachAiState.Analyzing)
        return try {
            when (val processed = imageProcessor.processBitmap(bitmap, recycleSource = true)) {
                is ImageProcessingResult.Success -> {
                    executeCoachRequest(
                        reqId = reqId,
                        userPrompt = customPrompt?.trim()?.takeIf { it.isNotEmpty() }
                            ?: if (fromPip) defaultPipScreenshotPrompt() else defaultScreenshotPrompt(),
                        images = listOf(processed.attachment),
                        fromPip = fromPip
                    )
                }
                is ImageProcessingResult.TooLarge,
                is ImageProcessingResult.UnsupportedOrInvalid -> {
                    publishErrorIfActive(reqId, R.string.coach_error_capture_failed, canRetry = true, fallbackToPicker = true)
                }
            }
        } catch (ce: CancellationException) {
            resetAnalyzingIfActive(reqId)
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to prepare screenshot bitmap for coach")
            publishErrorIfActive(reqId, R.string.coach_error_capture_failed, canRetry = true, fallbackToPicker = true)
        }
    }

    suspend fun askWithAttachment(
        attachment: AssistantImageAttachment,
        customPrompt: String? = null,
        fromPip: Boolean = false
    ): CoachAiState {
        val reqId = activeRequestId.incrementAndGet()
        stateStore.setAiState(CoachAiState.Analyzing)
        return executeCoachRequest(
            reqId = reqId,
            userPrompt = customPrompt?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (fromPip) defaultPipScreenshotPrompt() else defaultScreenshotPrompt(),
            images = listOf(attachment),
            fromPip = fromPip
        )
    }

    suspend fun askWithText(question: String): CoachAiState {
        val cleanQuestion = question.trim()
        if (cleanQuestion.isEmpty()) return CoachAiState.Idle
        val reqId = activeRequestId.incrementAndGet()
        stateStore.setAiState(CoachAiState.Analyzing)
        return executeCoachRequest(
            reqId = reqId,
            userPrompt = cleanQuestion,
            images = emptyList()
        )
    }

    suspend fun askForCurrentError(errorCode: CoachErrorCode): CoachAiState {
        stateStore.recordError(errorCode)
        val reqId = activeRequestId.incrementAndGet()
        stateStore.setAiState(CoachAiState.Analyzing)
        val isArabic = isArabicLocale()
        val prompt = if (isArabic) {
            "ظهر لي خطأ في تفعيل الحماية القصوى (${errorCode.name}). اشرح باختصار كيف أحله على جهازي."
        } else {
            "I hit a Device Owner activation error (${errorCode.name}). Tell me briefly how to fix it on my device."
        }
        return executeCoachRequest(reqId = reqId, userPrompt = prompt, images = emptyList())
    }

    private suspend fun executeCoachRequest(
        reqId: Long,
        userPrompt: String,
        images: List<AssistantImageAttachment>,
        fromPip: Boolean = false
    ): CoachAiState = withContext(Dispatchers.IO) {
        try {
            val snapshot = stateStore.state.value
            val startStep = snapshot.wizardStep
            val oemInfo = OemRomDetector.detect()
            val extras = buildCoachExtras(snapshot, oemInfo, fromPip = fromPip)
            val hasLocks = runCatching {
                selfControlLockStore?.let { store ->
                    store.clearExpiredTimeLockIfElapsed()
                    store.hasAnyActiveLock()
                } ?: false
            }.getOrDefault(false)
            val baseContext = DeviceContextCollector.collect(
                context = appContext,
                hasAnySelfControlLock = hasLocks,
                selfControlLockStore = selfControlLockStore,
                plusEntitlementManager = plusEntitlementManager,
                plusAppearanceStore = plusAppearanceStore
            )
            val enrichedContext = baseContext.copy(activationCoachExtras = extras)

            val history = stateStore.getMiniHistory()
            val contextWindow = AssembledContextWindow(
                rollingSummary = "",
                memoryNotes = emptyList(),
                recentMessages = history,
                approxCharCount = history.sumOf { it.content.length }
            )

            val apiResult = apiClient.sendChat(
                sessionId = ActivationCoachStateStore.COACH_SESSION_ID,
                userMessage = userPrompt,
                mode = COACH_MODE,
                contextWindow = contextWindow,
                deviceContext = enrichedContext,
                images = images,
                isArabic = isArabicLocale()
            )

            mapApiResult(reqId, startStep, userPrompt, apiResult)
        } catch (ce: CancellationException) {
            resetAnalyzingIfActive(reqId)
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Activation coach request failed unexpectedly")
            publishErrorIfActive(reqId, R.string.coach_error_generic, canRetry = true, fallbackToPicker = false)
        }
    }

    private fun mapApiResult(
        reqId: Long,
        startStep: com.drmohammed.antiporn.provisioning.coach.model.CoachWizardStep,
        userPrompt: String,
        result: AssistantApiResult
    ): CoachAiState {
        return when (result) {
            is AssistantApiResult.Success -> {
                val parsed = parseCoachReply(
                    rawReply = result.reply,
                    usedWebSearch = result.usedWebSearch,
                    remainingToday = result.coachRemainingToday ?: result.remainingToday
                )
                val readyState = CoachAiState.Ready(parsed)
                if (activeRequestId.get() == reqId) {
                    if (stateStore.state.value.wizardStep == startStep) {
                        stateStore.incrementRetryCountOnStep()
                        stateStore.appendTurn(userPrompt, parsed.cleanText)
                    }
                    stateStore.setAiState(readyState)
                }
                readyState
            }
            is AssistantApiResult.Offline -> {
                publishErrorIfActive(reqId, R.string.coach_error_offline, canRetry = true, fallbackToPicker = false)
            }
            is AssistantApiResult.RateLimited -> {
                publishErrorIfActive(reqId, R.string.coach_error_rate_limited, canRetry = false, fallbackToPicker = false)
            }
            is AssistantApiResult.ServicePaused -> {
                publishErrorIfActive(reqId, R.string.coach_error_service_paused, canRetry = false, fallbackToPicker = false)
            }
            is AssistantApiResult.NotConfigured,
            is AssistantApiResult.Unauthorized -> {
                publishErrorIfActive(reqId, R.string.coach_error_not_configured, canRetry = false, fallbackToPicker = false)
            }
            is AssistantApiResult.Error -> {
                publishErrorIfActive(reqId, R.string.coach_error_generic, canRetry = true, fallbackToPicker = false)
            }
        }
    }

    private fun resetAnalyzingIfActive(reqId: Long) {
        if (activeRequestId.get() == reqId && stateStore.state.value.aiState is CoachAiState.Analyzing) {
            stateStore.setAiState(CoachAiState.Idle)
        }
    }

    private fun publishErrorIfActive(
        reqId: Long,
        messageRes: Int,
        canRetry: Boolean,
        fallbackToPicker: Boolean
    ): CoachAiState.Error {
        val state = CoachAiState.Error(
            messageRes = messageRes,
            canRetry = canRetry,
            fallbackToPicker = fallbackToPicker
        )
        if (activeRequestId.get() == reqId) {
            stateStore.setAiState(state)
        }
        return state
    }

    private fun buildCoachExtras(
        snapshot: ActivationCoachSessionState,
        oemInfo: OemRomInfo,
        fromPip: Boolean = false
    ): Map<String, Any> {
        val localeTag = Locale.getDefault().toLanguageTag().ifBlank { "ar" }
        val extras = mutableMapOf<String, Any>(
            "oemBrand" to oemInfo.oemBrand,
            "romSkin" to oemInfo.romSkin,
            "systemLocale" to localeTag,
            "wizardStep" to snapshot.wizardStep.name,
            "isWifiConnected" to snapshot.isWifiConnected,
            "isDevOptionsEnabled" to snapshot.isDevOptionsEnabled,
            "isWirelessAdbEnabled" to snapshot.isWirelessAdbEnabled,
            "hasPairingPort" to snapshot.hasPairingPort,
            "notifReadiness" to snapshot.notifReadinessTag,
            "hasConflictingProfile" to snapshot.hasConflictingProfile,
            "lastProvisioningErrorCode" to snapshot.lastErrorCode.name,
            "coachRetryCount" to snapshot.retryCountOnStep
        )
        if (fromPip) {
            extras["fromPip"] = true
        }
        return extras
    }

    private fun defaultScreenshotPrompt(): String = if (isArabicLocale()) {
        "ما الخطوة التالية في هذه الشاشة لإكمال تفعيل الحماية القصوى؟"
    } else {
        "What is the next step on this screen to finish Device Owner activation?"
    }

    private fun defaultPipScreenshotPrompt(): String = if (isArabicLocale()) {
        "أعطني الخطوة التالية باختصار شديد (سطر إلى سطرين بالعربية البسيطة فقط) وتجاهل نافذة حصن الصغيرة في الزاوية."
    } else {
        "Give me the next step very briefly (1-2 short lines in plain language) and ignore the small Hisn PiP card in the corner."
    }

    private fun isArabicLocale(): Boolean =
        Locale.getDefault().language.startsWith("ar", ignoreCase = true)

    companion object {
        private const val TAG = "Hisn_CoachRepo"
        const val COACH_MODE = "activation_coach"
        private val COACH_ACTION_REGEX = Regex("\\[\\[ACTION:([A-Z0-9_]+)(?:\\|[^\\]]*)?\\]\\]")
        private val ANY_ACTION_TAG_REGEX = Regex("\\[\\[ACTION:[^\\]]*\\]\\]")

        @VisibleForTesting
        internal fun parseCoachReply(
            rawReply: String,
            usedWebSearch: Boolean = false,
            remainingToday: Int? = null
        ): CoachReply {
            var firstAction: CoachAction? = null
            for (match in COACH_ACTION_REGEX.findAll(rawReply)) {
                val candidate = match.groupValues.getOrNull(1).orEmpty()
                val action = CoachAction.fromTagName(candidate)
                if (action != null) {
                    firstAction = action
                    break
                }
            }
            val cleaned = ANY_ACTION_TAG_REGEX.replace(rawReply, "")
                .let(CoachReplyTextFormatter::formatForDisplay)
            return CoachReply(
                cleanText = cleaned,
                action = firstAction,
                usedWebSearch = usedWebSearch,
                remainingToday = remainingToday
            )
        }
    }
}
