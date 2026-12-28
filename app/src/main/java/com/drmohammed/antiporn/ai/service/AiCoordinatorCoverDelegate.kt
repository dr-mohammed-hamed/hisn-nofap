package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.os.SystemClock
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.ai.core.policy.AiEngineFlags
import com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Internal delegate encapsulating [PrecautionaryCoverController] lifecycle, timeout scheduling,
 * capability resolution, and atomic curtain handoff orchestration for [AiInferenceCoordinator].
 */
internal class AiCoordinatorCoverDelegate(
    private val appContext: Context,
    private val metricsTracker: VisionAiMetricsTracker,
    private val overlayRenderDelegate: OverlayBoxRenderDelegate,
    private val isKltEnabled: Boolean,
    private val isCleanA11yCaptureReady: () -> Boolean,
    private val isRunning: () -> Boolean,
    private val getPolicySnapshot: () -> AiEnginePolicySnapshot,
    private val getSceneGenerationId: () -> Long,
    private val getBlurOverlayManagerOrNull: () -> ScreenBlurOverlayManager?,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallbacks: (Runnable) -> Unit,
    private val notifyMetricsUpdated: () -> Unit
) {
    private val coverTimeoutRunnables = ConcurrentHashMap<PrecautionaryCoverController.TimeoutToken, Runnable>()

    @Volatile
    private var isCleanWindowCaptureVerified: Boolean = false

    fun markCleanWindowCaptureVerified(verified: Boolean) {
        isCleanWindowCaptureVerified = verified
    }

    fun isCleanWindowCaptureVerified(): Boolean = isCleanWindowCaptureVerified

    val controller: PrecautionaryCoverController by lazy {
        PrecautionaryCoverController(
            maxBudgetMs = PrecautionaryCoverController.DEFAULT_MAX_BUDGET_MS,
            clockMs = {
                try {
                    SystemClock.elapsedRealtime()
                } catch (_: Throwable) {
                    System.nanoTime() / 1_000_000L
                }
            },
            scheduleTimeout = { delayMs, token, _ ->
                val runnable = Runnable {
                    coverTimeoutRunnables.remove(token)
                    val command = controller.onTimeoutFired(token)
                    if (command != null) {
                        publishRuntimeProtectionStatus(command.runtimeStatus)
                        getBlurOverlayManagerOrNull()?.let { overlay ->
                            overlayRenderDelegate.renderAtomicHandoff(command, overlay, getSceneGenerationId())
                        }
                    }
                }
                coverTimeoutRunnables[token] = runnable
                postDelayed(runnable, delayMs)
            },
            cancelTimeout = { token ->
                coverTimeoutRunnables.remove(token)?.let { removeCallbacks(it) }
            }
        )
    }

    fun getRuntimeProtectionStatus(): PrecautionaryCoverController.RuntimeProtectionStatus =
        controller.getRuntimeStatus()

    fun publishRuntimeProtectionStatus(status: PrecautionaryCoverController.RuntimeProtectionStatus) {
        metricsTracker.setCurtainTelemetry(status.curtainActiveDurationMs, status.curtainActiveRatio)
        metricsTracker.setRuntimeProtectionStatus(status.effectiveLevel.wireValue, status.fallbackReason.name)
    }

    fun resolveCaptureModeAndCleanVerified(): Pair<PrecautionaryCoverController.CaptureMode, Boolean> = when {
        isCleanA11yCaptureReady() -> PrecautionaryCoverController.CaptureMode.CLEAN_WINDOW to isCleanWindowCaptureVerified
        isKltEnabled -> PrecautionaryCoverController.CaptureMode.MEDIA_PROJECTION to false
        else -> PrecautionaryCoverController.CaptureMode.NONE_OR_UNVERIFIED to false
    }

    fun resolveOverlayAvailability(): Pair<Boolean, Boolean> {
        val overlay = getBlurOverlayManagerOrNull() ?: return true to false
        val touchRestricted = overlay.isOpaqueApplicationOverlayTouchRestricted()
        val hasPath = HisnAccessibilityService.instance != null || overlay.canDrawOverlays(appContext)
        return (!touchRestricted && hasPath) to touchRestricted
    }

    fun resolveEffectiveConfiguredLevel(): AiProtectionLevel {
        val snapshot = getPolicySnapshot()
        val isCurtainAllowed = snapshot.engineV2Enabled &&
            AiEngineFlags.isPrecautionaryCurtainEnabled &&
            AiEngineFlags.activePipelineMode == com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V2_FULL_SWEEP
        return if (!isCurtainAllowed && snapshot.configuredLevel == AiProtectionLevel.MAXIMUM) {
            AiProtectionLevel.STRICT
        } else {
            snapshot.configuredLevel
        }
    }

    /**
     * Keeps partial confirmed/protected boxes synchronized with the active precautionary curtain
     * across motion updates so timeout handoff uses post-scroll coordinates (zero gap / zero drift).
     */
    fun syncPartialBoxesIfCurtainActive(
        kltTracker: com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker?
    ) {
        if (!controller.getRuntimeStatus().isCurtainActive) return
        val currentBoxes = kltTracker?.getPaddedBoxes()?.map { r ->
            PrecautionaryCoverController.CoverRect(r.left, r.top, r.right, r.bottom)
        } ?: emptyList()
        controller.onPartialBoxesUpdated(getSceneGenerationId(), currentBoxes)
    }

    fun syncCoverCapabilities() {
        val (captureMode, cleanVerified) = resolveCaptureModeAndCleanVerified()
        val (isOverlayAvail, isTouchRestricted) = resolveOverlayAvailability()
        val effectiveConfiguredLevel = resolveEffectiveConfiguredLevel()
        val (changed, status) = controller.onCapabilitiesChanged(
            isScannerRunning = isRunning(),
            isOverlayAvailable = isOverlayAvail,
            isTouchPassthroughRestricted = isTouchRestricted,
            captureMode = captureMode,
            isCleanWindowVerified = cleanVerified,
            configuredLevel = effectiveConfiguredLevel
        )
        if (status.fallbackReason == AiProtectionFallbackReason.SCANNER_STOPPED ||
            status.fallbackReason == AiProtectionFallbackReason.OVERLAY_UNAVAILABLE ||
            status.fallbackReason == AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED
        ) {
            val overlay = getBlurOverlayManagerOrNull()
            if (overlay != null && overlay.getActiveCurtainRegions().isNotEmpty()) {
                overlay.dismissFast()
            }
        }
        publishRuntimeProtectionStatus(status)
        if (changed) notifyMetricsUpdated()
    }

    fun triggerSceneTransition(
        sceneGen: Long,
        targetBounds: List<PrecautionaryCoverController.CoverRect> = emptyList()
    ) {
        val (captureMode, cleanVerified) = resolveCaptureModeAndCleanVerified()
        val (isOverlayAvail, isTouchRestricted) = resolveOverlayAvailability()
        val effectiveConfiguredLevel = resolveEffectiveConfiguredLevel()
        val cmd = controller.onSceneTransition(
            sceneGenerationId = sceneGen,
            targetBounds = targetBounds,
            configuredLevel = effectiveConfiguredLevel,
            captureMode = captureMode,
            isCleanWindowVerified = cleanVerified,
            isScannerRunning = isRunning(),
            isOverlayAvailable = isOverlayAvail,
            isTouchPassthroughRestricted = isTouchRestricted
        )
        getBlurOverlayManagerOrNull()?.let { overlay ->
            overlayRenderDelegate.renderAtomicHandoff(cmd, overlay, sceneGen)
        }
        publishRuntimeProtectionStatus(cmd.runtimeStatus)
        notifyMetricsUpdated()
    }

    fun handleOwnedSnapshotCaptured(sceneGen: Long) {
        val cmd = controller.onOwnedSnapshotCaptured(sceneGen) ?: return
        getBlurOverlayManagerOrNull()?.let { overlay ->
            overlayRenderDelegate.renderAtomicHandoff(cmd, overlay, getSceneGenerationId())
        }
        publishRuntimeProtectionStatus(cmd.runtimeStatus)
        notifyMetricsUpdated()
    }

    fun renderOverlayAfterAnchor(
        halalifyLatency: Long,
        isSweepComplete: Boolean,
        kltTracker: com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker?,
        blurOverlayManager: ScreenBlurOverlayManager,
        detector: com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector?
    ) {
        val currentGen = getSceneGenerationId()
        val currentCoverRects = kltTracker?.getPaddedBoxes()?.map { r ->
            PrecautionaryCoverController.CoverRect(r.left, r.top, r.right, r.bottom)
        } ?: emptyList()
        if (isSweepComplete) {
            val handoffCmd = controller.onScanCompleted(currentGen, currentCoverRects)
            if (handoffCmd != null) {
                publishRuntimeProtectionStatus(handoffCmd.runtimeStatus)
                if (handoffCmd.isAtomicSwap) {
                    overlayRenderDelegate.renderAtomicHandoff(handoffCmd, blurOverlayManager, currentGen)
                    notifyMetricsUpdated()
                    return
                }
            }
        } else if (controller.getRuntimeStatus().isCurtainActive) {
            // Preserve partial confirmed/protected boxes for atomic timeout handoff (zero reveal gap).
            controller.onPartialBoxesUpdated(currentGen, currentCoverRects)
            return
        }
        overlayRenderDelegate.renderOverlayAfterAnchor(
            halalifyLatency = halalifyLatency,
            kltTracker = kltTracker,
            blurOverlayManager = blurOverlayManager,
            detector = detector,
            sceneGenerationId = currentGen
        )
    }

    companion object {
        /**
         * Converts trusted screen-space target window bounds into normalized `[0..1]` cover rects.
         * Returns an empty list when bounds are missing or degenerate — never falls back to a blind full-screen curtain.
         */
        fun computeTrustedCoverBounds(
            windowBounds: AiSceneSession.SceneWindowBounds,
            screenWidth: Int,
            screenHeight: Int
        ): List<PrecautionaryCoverController.CoverRect> {
            if (!windowBounds.isValid || screenWidth <= 0 || screenHeight <= 0) return emptyList()
            val sw = screenWidth.toFloat()
            val sh = screenHeight.toFloat()
            val l = (windowBounds.left / sw).coerceIn(0f, 1f)
            val t = (windowBounds.top / sh).coerceIn(0f, 1f)
            val r = (windowBounds.right / sw).coerceIn(0f, 1f)
            val b = (windowBounds.bottom / sh).coerceIn(0f, 1f)
            val rect = PrecautionaryCoverController.CoverRect(l, t, r, b)
            return if (rect.isValid()) listOf(rect) else emptyList()
        }
    }
}
