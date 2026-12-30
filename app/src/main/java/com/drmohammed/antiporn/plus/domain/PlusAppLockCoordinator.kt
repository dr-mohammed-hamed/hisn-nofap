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
import com.drmohammed.antiporn.plus.ui.PlusAppLockActivity
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates Hisn Plus biometric app lock across Activity lifecycles and `ACTION_SCREEN_OFF`,
 * delegating session state transitions to [PlusAppLockStateMachine] and launching
 * [PlusAppLockActivity] when authentication is required.
 */
class PlusAppLockCoordinator(
    context: Context,
    private val appearanceStore: PlusAppearanceStore,
    private val entitlementManager: PlusEntitlementManager
) {
    private val appContext: Context = context.applicationContext
    private val receiverRegistered = AtomicBoolean(false)
    private val activeLockRefLock = Any()
    private val securedActivities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())
    private val stateMachine = PlusAppLockStateMachine()
    private var activeLockActivityRef: WeakReference<PlusAppLockActivity>? = null

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                stateMachine.onScreenOff()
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

    fun isSessionCurrentlyUnlocked(): Boolean = stateMachine.isSessionCurrentlyUnlocked()

    fun isUnlockCurrentlyRequired(className: String): Boolean {
        val prefs = appearanceStore.currentPrefs()
        val isPlusActive = entitlementManager.isPlusActiveNow()
        val needsUnlock = stateMachine.isUnlockCurrentlyRequired(
            className = className,
            isPlusActive = isPlusActive,
            isLockEnabled = prefs.appBiometricLockEnabled,
            timeout = prefs.appBiometricLockTimeout,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
        if (!needsUnlock) return false
        return !shouldFailOpen(appContext)
    }

    fun markSessionUnlocked() {
        synchronized(activeLockRefLock) {
            activeLockActivityRef = null
        }
        stateMachine.markSessionUnlocked(SystemClock.elapsedRealtime())
    }

    fun onInAppVerificationStarted() {
        stateMachine.beginInAppVerification(SystemClock.elapsedRealtime())
    }

    fun onInAppVerificationFinished(authenticated: Boolean) {
        if (authenticated) {
            synchronized(activeLockRefLock) {
                activeLockActivityRef = null
            }
        }
        stateMachine.endInAppVerification(
            authenticated = authenticated,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    fun onLockScreenCreated(activity: PlusAppLockActivity) {
        val previousDuplicate = synchronized(activeLockRefLock) {
            val existing = activeLockActivityRef?.get()
            activeLockActivityRef = WeakReference(activity)
            existing?.takeIf { it !== activity && !it.isFinishing && !it.isDestroyed }
        }
        stateMachine.onLockScreenActive(activity.taskId)
        previousDuplicate?.let { duplicate ->
            runCatching { duplicate.finish() }
        }
    }

    fun onLockScreenStarted(activity: PlusAppLockActivity) {
        synchronized(activeLockRefLock) {
            activeLockActivityRef = WeakReference(activity)
        }
        stateMachine.onLockScreenActive(activity.taskId)
    }

    fun onLockScreenDestroyed(activity: PlusAppLockActivity) {
        val shouldClear = synchronized(activeLockRefLock) {
            if (activeLockActivityRef?.get() === activity) {
                activeLockActivityRef = null
                true
            } else {
                false
            }
        }
        if (shouldClear) {
            stateMachine.onLockScreenCleared()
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
                val shouldIntercept = stateMachine.onHostActivityStarted(
                    className = activity.javaClass.name,
                    isPlusActive = entitlementManager.isPlusActiveNow(),
                    isLockEnabled = prefs.appBiometricLockEnabled,
                    timeout = prefs.appBiometricLockTimeout,
                    nowElapsedMs = SystemClock.elapsedRealtime()
                )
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
                val shouldReIntercept = stateMachine.onHostActivityResumed(
                    isPlusActive = entitlementManager.isPlusActiveNow(),
                    isLockEnabled = prefs.appBiometricLockEnabled
                )
                if (!shouldReIntercept) return

                if (shouldFailOpen(activity)) {
                    Timber.tag(TAG).w("Fail-open on resume: no biometric/device credential enrolled")
                    markSessionUnlocked()
                    return
                }

                launchLockScreenIfNeeded(activity, allowDebounceOverride = true)
            }

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                if (activity is PlusAppLockActivity) return
                if (PlusAppLockPolicy.isExcludedActivity(activity.javaClass.name)) return

                stateMachine.onHostActivityStopped(
                    hostTaskId = activity.taskId,
                    lockState = resolveLockActivityState(activity.taskId),
                    isChangingConfigurations = activity.isChangingConfigurations,
                    timeout = appearanceStore.currentPrefs().appBiometricLockTimeout,
                    nowElapsedMs = SystemClock.elapsedRealtime()
                )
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

    private fun resolveLockActivityState(hostTaskId: Int): LockActivityState {
        val activeLock = synchronized(activeLockRefLock) { activeLockActivityRef?.get() }
            ?: return LockActivityState.NONE
        if (activeLock.isFinishing || activeLock.isDestroyed) {
            return LockActivityState.FINISHING_OR_DESTROYED
        }
        return if (activeLock.taskId == hostTaskId) {
            LockActivityState.ALIVE_SAME_TASK
        } else {
            LockActivityState.ALIVE_OTHER_TASK
        }
    }

    private fun launchLockScreenIfNeeded(hostActivity: Activity, allowDebounceOverride: Boolean) {
        if (hostActivity.isFinishing || hostActivity.isDestroyed) return
        val hostTaskId = hostActivity.taskId
        val shouldLaunch = stateMachine.tryAcquireLockLaunch(
            hostTaskId = hostTaskId,
            lockState = resolveLockActivityState(hostTaskId),
            allowDebounceOverride = allowDebounceOverride,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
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
            stateMachine.onLockLaunchFailed()
            Timber.tag(TAG).e(throwable, "Failed launching PlusAppLockActivity; moving task to back")
            runCatching { hostActivity.moveTaskToBack(true) }
        }
    }

    companion object {
        private const val TAG = "Hisn_AppLock"
    }
}
