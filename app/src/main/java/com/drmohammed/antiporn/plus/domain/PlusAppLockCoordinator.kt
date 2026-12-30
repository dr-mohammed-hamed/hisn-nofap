package com.drmohammed.antiporn.plus.domain

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.model.PlusAppLockTimeout
import com.drmohammed.antiporn.plus.ui.PlusAppLockActivity
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks foreground session unlock state, background timeout, and `ACTION_SCREEN_OFF` locking
 * for Hisn Plus biometric app lock, launching [PlusAppLockActivity] when required.
 */
class PlusAppLockCoordinator(
    context: Context,
    private val appearanceStore: PlusAppearanceStore,
    private val entitlementManager: PlusEntitlementManager
) {
    private val appContext: Context = context.applicationContext
    private val receiverRegistered = AtomicBoolean(false)
    private val stateLock = Any()
    private val securedActivities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    private var isSessionUnlocked: Boolean = false
    private var lastBackgroundedElapsedMs: Long? = null
    private var screenTurnedOffSinceLockCheck: Boolean = false
    private var startedActivityCount: Int = 0
    private var isLockScreenActive: Boolean = false
    private var lockLaunchRequestedAtElapsedMs: Long = 0L
    private var pendingLockTaskId: Int? = null
    private var activeLockActivityRef: WeakReference<PlusAppLockActivity>? = null
    private var rotatingConfigChangePending: Boolean = false
    private var rotatingConfigChangeAtElapsedMs: Long = 0L

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                synchronized(stateLock) {
                    isSessionUnlocked = false
                    screenTurnedOffSinceLockCheck = true
                }
            }
        }
    }

    fun registerScreenOffReceiver() {
        if (!receiverRegistered.compareAndSet(false, true)) return
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { throwable ->
            receiverRegistered.set(false)
            Timber.tag(TAG).w(throwable, "Failed registering ACTION_SCREEN_OFF receiver")
        }
    }

    fun canAuthenticate(context: Context): Int =
        BiometricManager.from(context).canAuthenticate(PlusAppLockPolicy.ALLOWED_AUTHENTICATORS)

    fun isDeviceSecure(context: Context): Boolean =
        runCatching {
            context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
        }.getOrDefault(false)

    fun shouldFailOpen(context: Context): Boolean =
        PlusAppLockPolicy.shouldFailOpenForBiometricStatus(
            canAuthenticateResult = canAuthenticate(context),
            isDeviceSecure = isDeviceSecure(context)
        )

    fun isSessionCurrentlyUnlocked(): Boolean = synchronized(stateLock) { isSessionUnlocked }

    fun isUnlockCurrentlyRequired(className: String): Boolean {
        val prefs = appearanceStore.currentPrefs()
        val isPlusActive = entitlementManager.isPlusActiveNow()
        if (!PlusAppLockPolicy.isLockFeatureActive(isPlusActive, prefs.appBiometricLockEnabled)) {
            return false
        }
        if (PlusAppLockPolicy.isExcludedActivity(className)) return false

        val nowElapsedMs = SystemClock.elapsedRealtime()
        val needsUnlock = synchronized(stateLock) {
            if (!isSessionUnlocked) {
                true
            } else if (screenTurnedOffSinceLockCheck) {
                true
            } else if (startedActivityCount == 0 && !isWithinRotationGraceLocked(nowElapsedMs)) {
                PlusAppLockPolicy.shouldLockForTimeout(
                    lastBackgroundedElapsedMs = lastBackgroundedElapsedMs,
                    nowElapsedMs = nowElapsedMs,
                    timeout = prefs.appBiometricLockTimeout,
                    screenTurnedOffWhileBackground = screenTurnedOffSinceLockCheck
                )
            } else {
                false
            }
        }
        if (!needsUnlock) return false
        return !shouldFailOpen(appContext)
    }

    fun markSessionUnlocked() {
        synchronized(stateLock) {
            isSessionUnlocked = true
            lastBackgroundedElapsedMs = null
            screenTurnedOffSinceLockCheck = false
            isLockScreenActive = false
            lockLaunchRequestedAtElapsedMs = 0L
            pendingLockTaskId = null
            activeLockActivityRef = null
            rotatingConfigChangePending = false
            rotatingConfigChangeAtElapsedMs = 0L
        }
    }

    fun onLockScreenCreated(activity: PlusAppLockActivity) {
        synchronized(stateLock) {
            activeLockActivityRef = WeakReference(activity)
            pendingLockTaskId = activity.taskId
            isLockScreenActive = true
        }
    }

    fun onLockScreenStarted(activity: PlusAppLockActivity) {
        synchronized(stateLock) {
            activeLockActivityRef = WeakReference(activity)
            pendingLockTaskId = activity.taskId
            isLockScreenActive = true
        }
    }

    fun onLockScreenDestroyed(activity: PlusAppLockActivity) {
        synchronized(stateLock) {
            if (activeLockActivityRef?.get() === activity) {
                activeLockActivityRef = null
                isLockScreenActive = false
                lockLaunchRequestedAtElapsedMs = 0L
                pendingLockTaskId = null
            }
        }
    }

    fun createLifecycleCallbacks(): Application.ActivityLifecycleCallbacks =
        object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                syncSecureFlag(activity)
            }

            override fun onActivityStarted(activity: Activity) {
                if (activity is PlusAppLockActivity) return
                syncSecureFlag(activity)

                if (PlusAppLockPolicy.isExcludedActivity(activity.javaClass.name)) return

                val prefs = appearanceStore.currentPrefs()
                val isPlusActive = entitlementManager.isPlusActiveNow()
                val nowElapsedMs = SystemClock.elapsedRealtime()
                val shouldIntercept = synchronized(stateLock) {
                    val wasInBackground = startedActivityCount == 0
                    startedActivityCount += 1

                    val isConfigRotationResume = wasInBackground && isWithinRotationGraceLocked(nowElapsedMs)
                    if (wasInBackground) {
                        rotatingConfigChangePending = false
                        rotatingConfigChangeAtElapsedMs = 0L
                    }

                    if (!PlusAppLockPolicy.isLockFeatureActive(isPlusActive, prefs.appBiometricLockEnabled)) {
                        return@synchronized false
                    }

                    if (wasInBackground && isSessionUnlocked) {
                        val shouldRelock = screenTurnedOffSinceLockCheck || (
                            !isConfigRotationResume &&
                                PlusAppLockPolicy.shouldLockForTimeout(
                                    lastBackgroundedElapsedMs = lastBackgroundedElapsedMs,
                                    nowElapsedMs = nowElapsedMs,
                                    timeout = prefs.appBiometricLockTimeout,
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
                        className = activity.javaClass.name,
                        isPlusActive = isPlusActive,
                        isLockEnabled = prefs.appBiometricLockEnabled,
                        isSessionUnlocked = isSessionUnlocked
                    )
                }
                if (!shouldIntercept) return

                if (shouldFailOpen(activity)) {
                    Timber.tag(TAG).w("Fail-open: no biometric/device credential enrolled")
                    markSessionUnlocked()
                    return
                }

                launchLockScreenIfNeeded(activity, allowDebounceOverride = false)
            }

            override fun onActivityResumed(activity: Activity) {
                if (activity is PlusAppLockActivity) return
                syncSecureFlag(activity)
                if (PlusAppLockPolicy.isExcludedActivity(activity.javaClass.name)) return

                val prefs = appearanceStore.currentPrefs()
                val isPlusActive = entitlementManager.isPlusActiveNow()
                val shouldReIntercept = synchronized(stateLock) {
                    if (!PlusAppLockPolicy.isLockFeatureActive(isPlusActive, prefs.appBiometricLockEnabled)) {
                        return@synchronized false
                    }
                    if (screenTurnedOffSinceLockCheck) {
                        isSessionUnlocked = false
                    }
                    !isSessionUnlocked
                }
                if (!shouldReIntercept) return

                if (shouldFailOpen(activity)) {
                    Timber.tag(TAG).w("Fail-open on resume: no biometric/device credential enrolled")
                    markSessionUnlocked()
                    return
                }

                // If a host activity reached onResume() while locked, any previous launch attempt
                // was dropped or cleared by singleTask; allow immediate re-launch.
                launchLockScreenIfNeeded(activity, allowDebounceOverride = true)
            }

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                if (activity is PlusAppLockActivity) return
                if (PlusAppLockPolicy.isExcludedActivity(activity.javaClass.name)) return

                val nowElapsedMs = SystemClock.elapsedRealtime()
                val timeout = appearanceStore.currentPrefs().appBiometricLockTimeout
                synchronized(stateLock) {
                    startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                    if (startedActivityCount != 0) return

                    if (activity.isChangingConfigurations) {
                        rotatingConfigChangePending = true
                        rotatingConfigChangeAtElapsedMs = nowElapsedMs
                        lastBackgroundedElapsedMs = nowElapsedMs
                        return
                    }
                    if (isLockScreenCurrentlyActiveLocked(hostTaskId = activity.taskId, nowElapsedMs = nowElapsedMs)) {
                        return
                    }

                    lastBackgroundedElapsedMs = nowElapsedMs
                    if (timeout == PlusAppLockTimeout.IMMEDIATE) {
                        isSessionUnlocked = false
                    }
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                synchronized(securedActivities) {
                    securedActivities.remove(activity)
                }
                if (activity is PlusAppLockActivity) {
                    onLockScreenDestroyed(activity)
                }
            }
        }

    private fun syncSecureFlag(activity: Activity) {
        if (activity is PlusAppLockActivity) return
        if (PlusAppLockPolicy.isExcludedActivity(activity.javaClass.name)) return
        val window = activity.window ?: return
        val lockActive = PlusAppLockPolicy.isLockFeatureActive(
            entitlementManager.isPlusActiveNow(),
            appearanceStore.currentPrefs().appBiometricLockEnabled
        )
        if (lockActive) {
            val alreadySecure = (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
            if (!alreadySecure) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                synchronized(securedActivities) {
                    securedActivities.add(activity)
                }
            }
        } else {
            val weAddedFlag = synchronized(securedActivities) {
                securedActivities.remove(activity)
            }
            if (weAddedFlag) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    private fun isWithinRotationGraceLocked(nowElapsedMs: Long): Boolean {
        if (!rotatingConfigChangePending) return false
        return (nowElapsedMs - rotatingConfigChangeAtElapsedMs) in 0L..CONFIG_ROTATION_GRACE_MS
    }

    private fun isLockScreenCurrentlyActiveLocked(hostTaskId: Int, nowElapsedMs: Long): Boolean {
        val activeLock = activeLockActivityRef?.get()
        if (activeLock != null && !activeLock.isFinishing && !activeLock.isDestroyed) {
            if (activeLock.taskId == hostTaskId) {
                return true
            }
        }
        val elapsedSinceLaunch = nowElapsedMs - lockLaunchRequestedAtElapsedMs
        return isLockScreenActive &&
            pendingLockTaskId == hostTaskId &&
            elapsedSinceLaunch in 0L..LOCK_LAUNCH_DEBOUNCE_MS
    }

    private fun launchLockScreenIfNeeded(hostActivity: Activity, allowDebounceOverride: Boolean) {
        if (hostActivity.isFinishing || hostActivity.isDestroyed) return
        val hostTaskId = hostActivity.taskId
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val shouldLaunch = synchronized(stateLock) {
            if (isSessionUnlocked) return@synchronized false
            if (!allowDebounceOverride && isLockScreenCurrentlyActiveLocked(hostTaskId, nowElapsedMs)) {
                return@synchronized false
            }
            if (allowDebounceOverride) {
                val activeLock = activeLockActivityRef?.get()
                if (activeLock != null && !activeLock.isFinishing && !activeLock.isDestroyed &&
                    activeLock.taskId == hostTaskId &&
                    (nowElapsedMs - lockLaunchRequestedAtElapsedMs) in 0L..LOCK_RESUME_OVERRIDE_GRACE_MS
                ) {
                    return@synchronized false
                }
            }
            isLockScreenActive = true
            lockLaunchRequestedAtElapsedMs = nowElapsedMs
            pendingLockTaskId = hostTaskId
            true
        }
        if (!shouldLaunch) return

        val lockIntent = Intent(hostActivity, PlusAppLockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching {
            hostActivity.startActivity(lockIntent)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                hostActivity.overridePendingTransition(0, 0)
            }
        }.onFailure { throwable ->
            synchronized(stateLock) {
                isLockScreenActive = false
                lockLaunchRequestedAtElapsedMs = 0L
                pendingLockTaskId = null
            }
            Timber.tag(TAG).e(throwable, "Failed launching PlusAppLockActivity; moving task to back")
            runCatching { hostActivity.moveTaskToBack(true) }
        }
    }

    companion object {
        private const val TAG = "Hisn_AppLock"
        private const val LOCK_LAUNCH_DEBOUNCE_MS = 1_500L
        private const val LOCK_RESUME_OVERRIDE_GRACE_MS = 400L
        private const val CONFIG_ROTATION_GRACE_MS = 2_000L
    }
}
