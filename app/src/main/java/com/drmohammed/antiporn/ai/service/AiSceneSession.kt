package com.drmohammed.antiporn.ai.service

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure, testable scene identity and generation coordinator for Screen AI Vision.
 *
 * All transitions are performed under a tiny in-memory lock with zero I/O, zero inference,
 * and zero listener invocations while holding the lock.
 */
class AiSceneSession(
    private val clockMs: () -> Long = { defaultMonotonicClockMs() }
) {
    enum class CaptureSource {
        NONE,
        CLEAN_WINDOW,
        MEDIA_PROJECTION
    }

    enum class TransitionReason {
        UNCHANGED,
        SCENE_ENTERED,
        PACKAGE_CHANGED,
        WINDOW_CHANGED,
        DISPLAY_CHANGED,
        ROTATION_CHANGED,
        HARD_CUT,
        POLICY_CHANGED,
        WORKER_CHANGED,
        INVALIDATED
    }

    enum class InvalidationReason {
        LEFT_TARGET,
        CONSENT_REVOKED,
        DISABLED_BY_POLICY,
        SYSTEM_OR_EXEMPT_WINDOW,
        SCREEN_OFF,
        SYSTEM_UI_OBSCURING,
        SERVICE_STOPPED
    }

    data class SceneWindowBounds(
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val isValid: Boolean get() = right > left && bottom > top
    }

    data class AiSceneIdentity(
        val sessionId: Long,
        val sceneGenerationId: Long,
        val policyRevision: Long,
        val workerId: Long,
        val captureSource: CaptureSource,
        val displayId: Int,
        val windowId: Int,
        val targetPackage: String,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val windowBounds: SceneWindowBounds,
        val rotation: Int,
        val startedAtMs: Long,
        val motionRevision: Long
    )

    data class AiFrameRequestToken(
        val sessionId: Long,
        val sceneGenerationId: Long,
        val frameId: Long,
        val policyRevision: Long,
        val workerId: Long,
        val captureSource: CaptureSource,
        val displayId: Int,
        val windowId: Int,
        val targetPackage: String,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val windowBounds: SceneWindowBounds,
        val rotation: Int,
        val capturedAtMs: Long,
        val motionRevision: Long
    )

    data class TransitionResult(
        val transitioned: Boolean,
        val reason: TransitionReason,
        val identity: AiSceneIdentity
    )

    private val lock = Any()
    private val frameIdCounter = AtomicLong(0L)

    private var sessionId: Long = 1L
    private var sceneGenerationId: Long = 0L
    private var policyRevision: Long = 0L
    private var workerId: Long = 1L
    private var motionRevision: Long = 0L
    private var isActive: Boolean = false
    private var captureSource: CaptureSource = CaptureSource.NONE
    private var displayId: Int = DEFAULT_DISPLAY_ID
    private var windowId: Int = UNKNOWN_WINDOW_ID
    private var targetPackage: String = ""
    private var sourceWidth: Int = 0
    private var sourceHeight: Int = 0
    private var windowBounds: SceneWindowBounds = SceneWindowBounds()
    private var rotation: Int = 0
    private var startedAtMs: Long = 0L
    private var lastInvalidationReason: InvalidationReason? = null

    fun startNewSession(): Long = synchronized(lock) {
        sessionId++
        sceneGenerationId++
        frameIdCounter.set(0L)
        motionRevision = 0L
        isActive = false
        captureSource = CaptureSource.NONE
        targetPackage = ""
        windowId = UNKNOWN_WINDOW_ID
        sourceWidth = 0
        sourceHeight = 0
        windowBounds = SceneWindowBounds()
        startedAtMs = clockMs()
        lastInvalidationReason = null
        sessionId
    }

    /**
     * Evaluates a foreground target transition.
     *
     * Transitions cleanly when:
     * - Entering from inactive state
     * - Switching from targeted package A to targeted package B
     * - Window ID, display ID, or rotation changes
     * - A hard scene cut is signaled
     *
     * Does NOT recreate the scene for identical target/window/display/rotation.
     */
    fun onTargetEnteredOrChanged(
        targetPackage: String,
        windowId: Int = UNKNOWN_WINDOW_ID,
        displayId: Int = this.displayId,
        rotation: Int = this.rotation,
        sourceWidth: Int = this.sourceWidth,
        sourceHeight: Int = this.sourceHeight,
        windowBounds: SceneWindowBounds = this.windowBounds,
        captureSource: CaptureSource = this.captureSource,
        isHardCut: Boolean = false
    ): TransitionResult = synchronized(lock) {
        val now = clockMs()
        val reason = when {
            isHardCut -> TransitionReason.HARD_CUT
            !isActive || this.targetPackage.isEmpty() -> TransitionReason.SCENE_ENTERED
            targetPackage != this.targetPackage -> TransitionReason.PACKAGE_CHANGED
            displayId != this.displayId -> TransitionReason.DISPLAY_CHANGED
            rotation != this.rotation -> TransitionReason.ROTATION_CHANGED
            windowId != UNKNOWN_WINDOW_ID && this.windowId != UNKNOWN_WINDOW_ID && windowId != this.windowId ->
                TransitionReason.WINDOW_CHANGED
            else -> TransitionReason.UNCHANGED
        }

        val transitioned = reason != TransitionReason.UNCHANGED
        if (transitioned) {
            sceneGenerationId++
            motionRevision = 0L
            startedAtMs = now
            this.isActive = true
            this.targetPackage = targetPackage
            this.windowId = windowId
            this.displayId = displayId
            this.rotation = rotation
            this.sourceWidth = sourceWidth.coerceAtLeast(0)
            this.sourceHeight = sourceHeight.coerceAtLeast(0)
            this.windowBounds = windowBounds
            if (captureSource != CaptureSource.NONE) {
                this.captureSource = captureSource
            }
            lastInvalidationReason = null
        } else {
            // Update non-identity dimensions smoothly without recreating the scene.
            if (sourceWidth > 0) this.sourceWidth = sourceWidth
            if (sourceHeight > 0) this.sourceHeight = sourceHeight
            if (windowBounds.isValid) this.windowBounds = windowBounds
            if (windowId != UNKNOWN_WINDOW_ID && this.windowId == UNKNOWN_WINDOW_ID) {
                this.windowId = windowId
            }
            if (captureSource != CaptureSource.NONE) {
                this.captureSource = captureSource
            }
        }
        TransitionResult(
            transitioned = transitioned,
            reason = reason,
            identity = snapshotIdentityLocked()
        )
    }

    fun invalidate(reason: InvalidationReason): Long = synchronized(lock) {
        sceneGenerationId++
        isActive = false
        targetPackage = ""
        windowId = UNKNOWN_WINDOW_ID
        sourceWidth = 0
        sourceHeight = 0
        windowBounds = SceneWindowBounds()
        captureSource = CaptureSource.NONE
        lastInvalidationReason = reason
        sceneGenerationId
    }

    fun updateWindowBounds(generation: Long, bounds: SceneWindowBounds) = synchronized(lock) {
        if (isActive && generation == sceneGenerationId && bounds.isValid) windowBounds = bounds
    }

    fun bumpGeneration(reason: TransitionReason = TransitionReason.HARD_CUT): Long = synchronized(lock) {
        sceneGenerationId++
        if (reason == TransitionReason.HARD_CUT) {
            motionRevision = 0L
            startedAtMs = clockMs()
        }
        sceneGenerationId
    }

    fun updatePolicyRevision(newPolicyRevision: Long): Boolean = synchronized(lock) {
        if (newPolicyRevision == policyRevision) return false
        policyRevision = newPolicyRevision
        sceneGenerationId++
        true
    }

    fun updateWorkerId(newWorkerId: Long): Boolean = synchronized(lock) {
        if (newWorkerId == workerId) return false
        workerId = newWorkerId
        sceneGenerationId++
        true
    }

    fun updateCaptureSource(newSource: CaptureSource): Boolean = synchronized(lock) {
        if (newSource == captureSource) return false
        captureSource = newSource
        true
    }

    fun bumpMotionRevision(): Long = synchronized(lock) {
        motionRevision++
        motionRevision
    }

    /**
     * Issues a frame token bound to the current scene identity and motion revision.
     * Returns null when the scene is inactive.
     */
    fun issueFrameToken(
        captureSource: CaptureSource = this.captureSource,
        sourceWidth: Int = this.sourceWidth,
        sourceHeight: Int = this.sourceHeight,
        windowBounds: SceneWindowBounds = this.windowBounds,
        rotation: Int = this.rotation,
        displayId: Int = this.displayId,
        windowId: Int = this.windowId,
        capturedAtMs: Long = clockMs()
    ): AiFrameRequestToken? = synchronized(lock) {
        if (!isActive || targetPackage.isEmpty()) return null
        val frameId = frameIdCounter.incrementAndGet()
        AiFrameRequestToken(
            sessionId = sessionId,
            sceneGenerationId = sceneGenerationId,
            frameId = frameId,
            policyRevision = policyRevision,
            workerId = workerId,
            captureSource = if (captureSource != CaptureSource.NONE) captureSource else this.captureSource,
            displayId = displayId,
            windowId = windowId,
            targetPackage = targetPackage,
            sourceWidth = sourceWidth.coerceAtLeast(0),
            sourceHeight = sourceHeight.coerceAtLeast(0),
            windowBounds = windowBounds,
            rotation = rotation,
            capturedAtMs = capturedAtMs,
            motionRevision = motionRevision
        )
    }

    /**
     * Checks whether [token] is still valid for the current session, scene generation,
     * policy revision, worker, target package, display, and rotation.
     */
    fun isTokenCurrent(token: AiFrameRequestToken): Boolean = synchronized(lock) {
        if (!isActive) return false
        if (token.sessionId != sessionId) return false
        if (token.sceneGenerationId != sceneGenerationId) return false
        if (token.policyRevision != policyRevision) return false
        if (token.workerId != workerId) return false
        if (token.targetPackage != targetPackage) return false
        if (token.displayId != displayId) return false
        if (token.rotation != rotation) return false
        if (token.windowId != UNKNOWN_WINDOW_ID && windowId != UNKNOWN_WINDOW_ID && token.windowId != windowId) {
            return false
        }
        if (token.captureSource != CaptureSource.NONE && captureSource != CaptureSource.NONE &&
            token.captureSource != captureSource
        ) {
            return false
        }
        if (token.sourceWidth > 0 && sourceWidth > 0 && token.sourceWidth != sourceWidth) return false
        if (token.sourceHeight > 0 && sourceHeight > 0 && token.sourceHeight != sourceHeight) return false
        if (token.windowBounds.isValid && windowBounds.isValid && token.windowBounds != windowBounds) {
            return false
        }
        true
    }

    fun currentIdentity(): AiSceneIdentity = synchronized(lock) {
        snapshotIdentityLocked()
    }

    fun currentGenerationId(): Long = synchronized(lock) { sceneGenerationId }

    fun currentSessionId(): Long = synchronized(lock) { sessionId }

    fun currentMotionRevision(): Long = synchronized(lock) { motionRevision }

    fun isSceneActive(): Boolean = synchronized(lock) { isActive }

    fun lastInvalidationReason(): InvalidationReason? = synchronized(lock) { lastInvalidationReason }

    private fun snapshotIdentityLocked(): AiSceneIdentity = AiSceneIdentity(
        sessionId = sessionId,
        sceneGenerationId = sceneGenerationId,
        policyRevision = policyRevision,
        workerId = workerId,
        captureSource = captureSource,
        displayId = displayId,
        windowId = windowId,
        targetPackage = targetPackage,
        sourceWidth = sourceWidth,
        sourceHeight = sourceHeight,
        windowBounds = windowBounds,
        rotation = rotation,
        startedAtMs = startedAtMs,
        motionRevision = motionRevision
    )

    companion object {
        const val DEFAULT_DISPLAY_ID = 0
        const val UNKNOWN_WINDOW_ID = -1

        private val KNOWN_IME_PACKAGES = setOf(
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.swiftkey.languageprovider",
            "com.touchtype.swiftkey",
            "com.baidu.input",
            "com.sohu.inputmethod.sogou",
            "com.huawei.ohos.inputmethod"
        )

        /**
         * Returns true for self-overlay windows or soft-keyboard (IME) packages that should
         * never recreate the active target scene.
         */
        fun isNoisePackageOrOverlay(
            packageName: String?,
            ownPackageName: String,
            isImeWindow: Boolean = false
        ): Boolean {
            if (isImeWindow) return true
            if (packageName.isNullOrBlank()) return false
            if (packageName == ownPackageName) return true
            return packageName in KNOWN_IME_PACKAGES
        }

        private fun defaultMonotonicClockMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        } catch (_: LinkageError) {
            System.nanoTime() / 1_000_000L
        }
    }
}
