package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.model.PlusAppLockTimeout

/**
 * Snapshot of the currently attached lock Activity relative to a host Activity's task.
 */
internal enum class LockActivityState {
    /** No lock Activity instance is currently attached (e.g., none launched or launch still in flight). */
    NONE,

    /** A live, non-finishing, non-destroyed lock Activity is attached to the same task. */
    ALIVE_SAME_TASK,

    /** A previously attached lock Activity on this task is finishing or destroyed. */
    FINISHING_OR_DESTROYED,

    /** A live lock Activity is attached to a different task. */
    ALIVE_OTHER_TASK
}

/**
 * Thread-safe, pure-JVM session state machine for Hisn Plus biometric app lock.
 *
 * Separates foreground/background tracking, post-unlock handoff, in-app verification roundtrips
 * (such as Android 10's `ConfirmDeviceCredentialActivity`), and lock-launch deduplication from
 * Android framework APIs so full Activity lifecycle sequences are covered by plain JUnit tests.
 */
internal class PlusAppLockStateMachine {

    private val stateLock = Any()

    private var isSessionUnlocked: Boolean = false
    private var lastBackgroundedElapsedMs: Long? = null
    private var screenTurnedOffSinceLockCheck: Boolean = false
    private var startedActivityCount: Int = 0
    private var isLockScreenActive: Boolean = false
    private var lockLaunchRequestedAtElapsedMs: Long = 0L
    private var pendingLockTaskId: Int? = null
    private var rotatingConfigChangePending: Boolean = false
    private var rotatingConfigChangeAtElapsedMs: Long = 0L
    private var awaitingPostUnlockForeground: Boolean = false
    private var postUnlockAtElapsedMs: Long = 0L
    private var inAppVerificationActive: Boolean = false
    private var inAppVerificationStartedAtElapsedMs: Long = 0L

    fun isSessionCurrentlyUnlocked(): Boolean = synchronized(stateLock) { isSessionUnlocked }

    fun onScreenOff() {
        synchronized(stateLock) {
            isSessionUnlocked = false
            screenTurnedOffSinceLockCheck = true
            awaitingPostUnlockForeground = false
            postUnlockAtElapsedMs = 0L
            inAppVerificationActive = false
            inAppVerificationStartedAtElapsedMs = 0L
        }
    }

    fun markSessionUnlocked(nowElapsedMs: Long) {
        synchronized(stateLock) {
            isSessionUnlocked = true
            lastBackgroundedElapsedMs = null
            screenTurnedOffSinceLockCheck = false
            isLockScreenActive = false
            lockLaunchRequestedAtElapsedMs = 0L
            pendingLockTaskId = null
            rotatingConfigChangePending = false
            rotatingConfigChangeAtElapsedMs = 0L
            inAppVerificationActive = false
            inAppVerificationStartedAtElapsedMs = 0L
            if (startedActivityCount == 0) {
                awaitingPostUnlockForeground = true
                postUnlockAtElapsedMs = nowElapsedMs
            } else {
                awaitingPostUnlockForeground = false
                postUnlockAtElapsedMs = 0L
            }
        }
    }

    fun beginInAppVerification(nowElapsedMs: Long) {
        synchronized(stateLock) {
            if (!isSessionUnlocked) return
            inAppVerificationActive = true
            inAppVerificationStartedAtElapsedMs = nowElapsedMs
        }
    }

    fun endInAppVerification(authenticated: Boolean, nowElapsedMs: Long) {
        if (authenticated) {
            markSessionUnlocked(nowElapsedMs)
            return
        }
        synchronized(stateLock) {
            inAppVerificationActive = false
            inAppVerificationStartedAtElapsedMs = 0L
        }
    }

    fun onLockScreenActive(taskId: Int) {
        synchronized(stateLock) {
            pendingLockTaskId = taskId
            isLockScreenActive = true
        }
    }

    fun onLockScreenCleared() {
        synchronized(stateLock) {
            isLockScreenActive = false
            lockLaunchRequestedAtElapsedMs = 0L
            pendingLockTaskId = null
        }
    }

    fun onLockLaunchFailed() {
        onLockScreenCleared()
    }

    fun isUnlockCurrentlyRequired(
        className: String,
        isPlusActive: Boolean,
        isLockEnabled: Boolean,
        timeout: PlusAppLockTimeout,
        nowElapsedMs: Long
    ): Boolean {
        if (!PlusAppLockPolicy.isLockFeatureActive(isPlusActive, isLockEnabled)) return false
        if (PlusAppLockPolicy.isExcludedActivity(className)) return false

        return synchronized(stateLock) {
            if (!isSessionUnlocked) {
                true
            } else if (screenTurnedOffSinceLockCheck) {
                true
            } else if (
                startedActivityCount == 0 &&
                !isWithinRotationGraceLocked(nowElapsedMs) &&
                !isWithinPostUnlockGraceLocked(nowElapsedMs) &&
                !isInAppVerificationValidLocked(nowElapsedMs)
            ) {
                PlusAppLockPolicy.shouldLockForTimeout(
                    lastBackgroundedElapsedMs = lastBackgroundedElapsedMs,
                    nowElapsedMs = nowElapsedMs,
                    timeout = timeout,
                    screenTurnedOffWhileBackground = screenTurnedOffSinceLockCheck
                )
            } else {
                false
            }
        }
    }

    fun onHostActivityStarted(
        className: String,
        isPlusActive: Boolean,
        isLockEnabled: Boolean,
        timeout: PlusAppLockTimeout,
        nowElapsedMs: Long
    ): Boolean = synchronized(stateLock) {
        val wasInBackground = startedActivityCount == 0
        startedActivityCount += 1

        val isConfigRotationResume = wasInBackground && isWithinRotationGraceLocked(nowElapsedMs)
        val isPostUnlockHandoff = wasInBackground && isWithinPostUnlockGraceLocked(nowElapsedMs)
        val isInAppVerificationReturn = wasInBackground && isInAppVerificationValidLocked(nowElapsedMs)
        if (wasInBackground) {
            rotatingConfigChangePending = false
            rotatingConfigChangeAtElapsedMs = 0L
            awaitingPostUnlockForeground = false
            postUnlockAtElapsedMs = 0L
        }

        if (!PlusAppLockPolicy.isLockFeatureActive(isPlusActive, isLockEnabled)) {
            return@synchronized false
        }

        if (wasInBackground && isSessionUnlocked) {
            val shouldRelock = screenTurnedOffSinceLockCheck || (
                !isConfigRotationResume &&
                    !isPostUnlockHandoff &&
                    !isInAppVerificationReturn &&
                    PlusAppLockPolicy.shouldLockForTimeout(
                        lastBackgroundedElapsedMs = lastBackgroundedElapsedMs,
                        nowElapsedMs = nowElapsedMs,
                        timeout = timeout,
                        screenTurnedOffWhileBackground = screenTurnedOffSinceLockCheck
                    )
                )
            if (shouldRelock) {
                isSessionUnlocked = false
            } else {
                lastBackgroundedElapsedMs = null
            }
        }

        PlusAppLockPolicy.shouldInterceptActivity(
            className = className,
            isPlusActive = isPlusActive,
            isLockEnabled = isLockEnabled,
            isSessionUnlocked = isSessionUnlocked
        )
    }

    fun onHostActivityResumed(
        isPlusActive: Boolean,
        isLockEnabled: Boolean
    ): Boolean = synchronized(stateLock) {
        if (!PlusAppLockPolicy.isLockFeatureActive(isPlusActive, isLockEnabled)) {
            return@synchronized false
        }
        if (screenTurnedOffSinceLockCheck) {
            isSessionUnlocked = false
        }
        !isSessionUnlocked
    }

    fun onHostActivityStopped(
        hostTaskId: Int,
        lockState: LockActivityState,
        isChangingConfigurations: Boolean,
        timeout: PlusAppLockTimeout,
        nowElapsedMs: Long
    ) {
        synchronized(stateLock) {
            startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
            if (startedActivityCount != 0) return

            if (isChangingConfigurations) {
                rotatingConfigChangePending = true
                rotatingConfigChangeAtElapsedMs = nowElapsedMs
                lastBackgroundedElapsedMs = nowElapsedMs
                return
            }
            if (isLockScreenCurrentlyActiveLocked(hostTaskId, lockState, nowElapsedMs)) {
                return
            }
            if (isInAppVerificationValidLocked(nowElapsedMs)) {
                lastBackgroundedElapsedMs = nowElapsedMs
                return
            }

            lastBackgroundedElapsedMs = nowElapsedMs
            if (timeout == PlusAppLockTimeout.IMMEDIATE) {
                isSessionUnlocked = false
            }
        }
    }

    fun tryAcquireLockLaunch(
        hostTaskId: Int,
        lockState: LockActivityState,
        allowDebounceOverride: Boolean,
        nowElapsedMs: Long
    ): Boolean = synchronized(stateLock) {
        if (isSessionUnlocked) return@synchronized false

        if (!allowDebounceOverride) {
            if (isLockScreenCurrentlyActiveLocked(hostTaskId, lockState, nowElapsedMs)) {
                return@synchronized false
            }
        } else {
            val withinResumeGrace =
                (nowElapsedMs - lockLaunchRequestedAtElapsedMs) in 0L..LOCK_RESUME_OVERRIDE_GRACE_MS
            val hasInFlightLaunchSameTask = isLockScreenActive &&
                pendingLockTaskId == hostTaskId &&
                lockState == LockActivityState.NONE &&
                withinResumeGrace
            val hasLiveLockSameTask =
                lockState == LockActivityState.ALIVE_SAME_TASK && withinResumeGrace
            if (hasInFlightLaunchSameTask || hasLiveLockSameTask) {
                return@synchronized false
            }
        }

        isLockScreenActive = true
        lockLaunchRequestedAtElapsedMs = nowElapsedMs
        pendingLockTaskId = hostTaskId
        true
    }

    private fun isWithinRotationGraceLocked(nowElapsedMs: Long): Boolean =
        rotatingConfigChangePending &&
            (nowElapsedMs - rotatingConfigChangeAtElapsedMs) in 0L..CONFIG_ROTATION_GRACE_MS

    private fun isWithinPostUnlockGraceLocked(nowElapsedMs: Long): Boolean =
        awaitingPostUnlockForeground &&
            !screenTurnedOffSinceLockCheck &&
            (nowElapsedMs - postUnlockAtElapsedMs) in 0L..POST_UNLOCK_HANDOFF_GRACE_MS

    private fun isInAppVerificationValidLocked(nowElapsedMs: Long): Boolean =
        inAppVerificationActive &&
            !screenTurnedOffSinceLockCheck &&
            (nowElapsedMs - inAppVerificationStartedAtElapsedMs) in 0L..IN_APP_VERIFICATION_MAX_WINDOW_MS

    private fun isLockScreenCurrentlyActiveLocked(
        hostTaskId: Int,
        lockState: LockActivityState,
        nowElapsedMs: Long
    ): Boolean {
        if (lockState == LockActivityState.ALIVE_SAME_TASK) return true
        if (lockState == LockActivityState.FINISHING_OR_DESTROYED) return false
        val elapsedSinceLaunch = nowElapsedMs - lockLaunchRequestedAtElapsedMs
        return isLockScreenActive &&
            pendingLockTaskId == hostTaskId &&
            elapsedSinceLaunch in 0L..LOCK_LAUNCH_DEBOUNCE_MS
    }

    companion object {
        internal const val LOCK_LAUNCH_DEBOUNCE_MS = 1_500L
        internal const val LOCK_RESUME_OVERRIDE_GRACE_MS = 400L
        internal const val CONFIG_ROTATION_GRACE_MS = 2_000L
        internal const val POST_UNLOCK_HANDOFF_GRACE_MS = 3_000L
        internal const val IN_APP_VERIFICATION_MAX_WINDOW_MS = 120_000L
    }
}
