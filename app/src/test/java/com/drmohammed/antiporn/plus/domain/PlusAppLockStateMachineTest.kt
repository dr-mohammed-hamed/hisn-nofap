package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.model.PlusAppLockTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusAppLockStateMachineTest {

    private companion object {
        const val MAIN_ACTIVITY = "com.drmohammed.antiporn.MainActivity"
        const val CUSTOMIZATION_ACTIVITY = "com.drmohammed.antiporn.plus.ui.PlusCustomizationActivity"
        const val TASK_ID = 4571
    }

    @Test
    fun coldStart_unlockAndReturnToMainActivity_doesNotRelockForAnyTimeout() {
        PlusAppLockTimeout.entries.forEach { timeout ->
            val sm = PlusAppLockStateMachine()

            // 1. Cold start: MainActivity.onStart() triggers lock interception.
            assertTrue(
                "Expected cold start intercept for $timeout",
                sm.onHostActivityStarted(
                    className = MAIN_ACTIVITY,
                    isPlusActive = true,
                    isLockEnabled = true,
                    timeout = timeout,
                    nowElapsedMs = 1_000L
                )
            )
            assertTrue(
                sm.tryAcquireLockLaunch(
                    hostTaskId = TASK_ID,
                    lockState = LockActivityState.NONE,
                    allowDebounceOverride = false,
                    nowElapsedMs = 1_000L
                )
            )

            // 2. PlusAppLockActivity covers MainActivity -> MainActivity.onStop() drops count to 0.
            sm.onLockScreenActive(TASK_ID)
            sm.onHostActivityStopped(
                hostTaskId = TASK_ID,
                lockState = LockActivityState.ALIVE_SAME_TASK,
                isChangingConfigurations = false,
                timeout = timeout,
                nowElapsedMs = 1_080L
            )

            // 3. Fingerprint succeeds -> markSessionUnlocked() while startedActivityCount == 0.
            sm.markSessionUnlocked(nowElapsedMs = 2_000L)
            assertTrue(sm.isSessionCurrentlyUnlocked())
            assertFalse(
                "Should not report unlock required immediately after markSessionUnlocked for $timeout",
                sm.isUnlockCurrentlyRequired(
                    className = MAIN_ACTIVITY,
                    isPlusActive = true,
                    isLockEnabled = true,
                    timeout = timeout,
                    nowElapsedMs = 2_050L
                )
            )

            // 4. MainActivity returns to foreground 95ms later -> must NOT re-lock!
            assertFalse(
                "Infinite loop regression: MainActivity re-locked after unlock for $timeout",
                sm.onHostActivityStarted(
                    className = MAIN_ACTIVITY,
                    isPlusActive = true,
                    isLockEnabled = true,
                    timeout = timeout,
                    nowElapsedMs = 2_095L
                )
            )
            assertFalse(
                "MainActivity.onResume should stay unlocked for $timeout",
                sm.onHostActivityResumed(isPlusActive = true, isLockEnabled = true)
            )
            assertTrue(sm.isSessionCurrentlyUnlocked())
        }
    }

    @Test
    fun onResumeWithinGraceOfInFlightOnStartLaunch_doesNotDoubleLaunchLockActivity() {
        val sm = PlusAppLockStateMachine()

        // MainActivity.onStart() fires launch #1 at T=10_000ms (activeLockRef still null -> NONE).
        assertTrue(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.SECONDS_30,
                nowElapsedMs = 10_000L
            )
        )
        assertTrue(
            sm.tryAcquireLockLaunch(
                hostTaskId = TASK_ID,
                lockState = LockActivityState.NONE,
                allowDebounceOverride = false,
                nowElapsedMs = 10_000L
            )
        )

        // MainActivity.onResume() runs 19ms later before PlusAppLockActivity.onCreate().
        assertTrue(sm.onHostActivityResumed(isPlusActive = true, isLockEnabled = true))
        assertFalse(
            "Duplicate startActivity must be suppressed while onStart launch is in flight",
            sm.tryAcquireLockLaunch(
                hostTaskId = TASK_ID,
                lockState = LockActivityState.NONE,
                allowDebounceOverride = true,
                nowElapsedMs = 10_019L
            )
        )

        // Once the previous lock screen is finishing/cleared by singleTask, re-launch is allowed.
        assertTrue(
            sm.tryAcquireLockLaunch(
                hostTaskId = TASK_ID,
                lockState = LockActivityState.FINISHING_OR_DESTROYED,
                allowDebounceOverride = true,
                nowElapsedMs = 10_050L
            )
        )
    }

    @Test
    fun genuineBackgroundAfterEnteringMainActivity_locksAccordingToTimeout() {
        val sm = PlusAppLockStateMachine()

        // Unlock and enter MainActivity.
        sm.markSessionUnlocked(nowElapsedMs = 1_000L)
        assertFalse(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.SECONDS_30,
                nowElapsedMs = 1_100L
            )
        )

        // User presses Home (no lock screen active).
        sm.onHostActivityStopped(
            hostTaskId = TASK_ID,
            lockState = LockActivityState.NONE,
            isChangingConfigurations = false,
            timeout = PlusAppLockTimeout.SECONDS_30,
            nowElapsedMs = 5_000L
        )

        // Return after 29.9s -> still unlocked.
        assertFalse(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.SECONDS_30,
                nowElapsedMs = 34_999L
            )
        )

        // Press Home again and return after 30.0s -> must lock.
        sm.onHostActivityStopped(
            hostTaskId = TASK_ID,
            lockState = LockActivityState.NONE,
            isChangingConfigurations = false,
            timeout = PlusAppLockTimeout.SECONDS_30,
            nowElapsedMs = 40_000L
        )
        assertTrue(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.SECONDS_30,
                nowElapsedMs = 70_000L
            )
        )
        assertFalse(sm.isSessionCurrentlyUnlocked())
    }

    @Test
    fun immediateTimeout_locksOnGenuineHomeButNotOnPostUnlockHandoff() {
        val sm = PlusAppLockStateMachine()

        // Unlock and enter MainActivity.
        sm.markSessionUnlocked(nowElapsedMs = 1_000L)
        assertFalse(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.IMMEDIATE,
                nowElapsedMs = 1_100L
            )
        )

        // Press Home -> IMMEDIATE must lock immediately.
        sm.onHostActivityStopped(
            hostTaskId = TASK_ID,
            lockState = LockActivityState.NONE,
            isChangingConfigurations = false,
            timeout = PlusAppLockTimeout.IMMEDIATE,
            nowElapsedMs = 2_000L
        )
        assertFalse(sm.isSessionCurrentlyUnlocked())
        assertTrue(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.IMMEDIATE,
                nowElapsedMs = 2_100L
            )
        )
    }

    @Test
    fun screenOffDuringPostUnlockHandoff_failsClosedImmediately() {
        val sm = PlusAppLockStateMachine()

        sm.markSessionUnlocked(nowElapsedMs = 1_000L)
        sm.onScreenOff()

        assertFalse(sm.isSessionCurrentlyUnlocked())
        assertTrue(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.MINUTE_1,
                nowElapsedMs = 1_050L
            )
        )
    }

    @Test
    fun abandonedPostUnlockPastGraceWindow_failsClosed() {
        val sm = PlusAppLockStateMachine()

        // Unlock succeeds, but user leaves before MainActivity.onStart() runs.
        sm.markSessionUnlocked(nowElapsedMs = 1_000L)

        // User returns after POST_UNLOCK_HANDOFF_GRACE_MS has expired.
        assertTrue(
            sm.onHostActivityStarted(
                className = MAIN_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.MINUTE_1,
                nowElapsedMs = 1_000L + PlusAppLockStateMachine.POST_UNLOCK_HANDOFF_GRACE_MS + 1L
            )
        )
        assertFalse(sm.isSessionCurrentlyUnlocked())
    }

    @Test
    fun android10InAppVerificationRoundtrip_underImmediateTimeout_doesNotRelockCustomizationActivity() {
        val sm = PlusAppLockStateMachine()

        // User is unlocked inside PlusCustomizationActivity with IMMEDIATE timeout.
        sm.markSessionUnlocked(nowElapsedMs = 1_000L)
        assertFalse(
            sm.onHostActivityStarted(
                className = CUSTOMIZATION_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.IMMEDIATE,
                nowElapsedMs = 1_050L
            )
        )

        // User taps toggle -> Android 10 opens ConfirmDeviceCredentialActivity -> Activity stops.
        sm.beginInAppVerification(nowElapsedMs = 2_000L)
        sm.onHostActivityStopped(
            hostTaskId = TASK_ID,
            lockState = LockActivityState.NONE,
            isChangingConfigurations = false,
            timeout = PlusAppLockTimeout.IMMEDIATE,
            nowElapsedMs = 2_050L
        )
        assertTrue(sm.isSessionCurrentlyUnlocked())

        // ConfirmDeviceCredentialActivity returns -> onStart runs BEFORE posted auth callback.
        assertFalse(
            sm.onHostActivityStarted(
                className = CUSTOMIZATION_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.IMMEDIATE,
                nowElapsedMs = 3_500L
            )
        )
        sm.endInAppVerification(authenticated = true, nowElapsedMs = 3_510L)
        assertTrue(sm.isSessionCurrentlyUnlocked())

        // Subsequent real Home press must lock immediately again.
        sm.onHostActivityStopped(
            hostTaskId = TASK_ID,
            lockState = LockActivityState.NONE,
            isChangingConfigurations = false,
            timeout = PlusAppLockTimeout.IMMEDIATE,
            nowElapsedMs = 5_000L
        )
        assertFalse(sm.isSessionCurrentlyUnlocked())
    }

    @Test
    fun screenOffDuringInAppVerification_cancelsGuardAndLocksImmediately() {
        val sm = PlusAppLockStateMachine()

        sm.markSessionUnlocked(nowElapsedMs = 1_000L)
        assertFalse(
            sm.onHostActivityStarted(
                className = CUSTOMIZATION_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.IMMEDIATE,
                nowElapsedMs = 1_050L
            )
        )
        sm.beginInAppVerification(nowElapsedMs = 2_000L)
        sm.onHostActivityStopped(
            hostTaskId = TASK_ID,
            lockState = LockActivityState.NONE,
            isChangingConfigurations = false,
            timeout = PlusAppLockTimeout.IMMEDIATE,
            nowElapsedMs = 2_050L
        )

        sm.onScreenOff()

        assertFalse(sm.isSessionCurrentlyUnlocked())
        assertTrue(
            sm.onHostActivityStarted(
                className = CUSTOMIZATION_ACTIVITY,
                isPlusActive = true,
                isLockEnabled = true,
                timeout = PlusAppLockTimeout.IMMEDIATE,
                nowElapsedMs = 2_500L
            )
        )
    }
}
