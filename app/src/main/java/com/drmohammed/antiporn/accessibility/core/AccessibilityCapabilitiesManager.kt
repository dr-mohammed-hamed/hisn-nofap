package com.drmohammed.antiporn.accessibility.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import timber.log.Timber
import java.lang.ref.WeakReference

/**
 * Computes and synchronizes [AccessibilityServiceInfo] eventTypes and flags based on the union
 * of base core capabilities and active [HisnAccessibilityModule] requirements.
 *
 * Enforces check-before-write to avoid redundant binder writes to Android's AccessibilityManager.
 */
object AccessibilityCapabilitiesManager {

    private const val TAG = "AntiPorn_A11yCaps"
    private val capabilityLock = Any()

    const val BASE_EVENT_TYPES = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED

    const val BASE_FLAGS = AccessibilityServiceInfo.DEFAULT

    private const val NOTIFICATION_TIMEOUT_MS = 80L

    private var cachedServiceRef: WeakReference<AccessibilityService>? = null
    private var cachedEventTypes: Int = 0
    private var cachedFlags: Int = 0
    private var cachedTimeoutMs: Long = -1L

    @Volatile
    @VisibleForTesting
    var visionAiActiveProviderForTesting: (() -> Boolean)? = null

    fun <T> withCapabilityLock(block: () -> T): T = synchronized(capabilityLock) { block() }

    private fun defaultVisionAiActive(): Boolean {
        val override = visionAiActiveProviderForTesting
        if (override != null) return override.invoke()
        return try {
            HisnAccessibilityService.isStandaloneAiActive || ScreenAiProjectionService.isRunning
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading Vision AI active state")
            false
        }
    }

    /**
     * Returns `(eventTypes, flags)` combining least-privilege base capabilities, active Vision AI
     * needs and module requirements for [foregroundPackage].
     */
    fun computeDesiredCapabilities(
        foregroundPackage: String?,
        isVisionAiActive: () -> Boolean = { defaultVisionAiActive() }
    ): Pair<Int, Int> {
        var desiredEvents = BASE_EVENT_TYPES or AccessibilityModuleRegistry.computeRequiredEventTypes(foregroundPackage)
        var desiredFlags = BASE_FLAGS or AccessibilityModuleRegistry.computeRequiredFlags(foregroundPackage)
        if (isVisionAiActive.invoke()) {
            desiredEvents = desiredEvents or AccessibilityEvent.TYPE_VIEW_SCROLLED
            desiredFlags = desiredFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        return desiredEvents to desiredFlags
    }

    /**
     * Updates [service]'s [AccessibilityServiceInfo] only when `eventTypes` or `flags` differ
     * from the desired bitmasks for [foregroundPackage].
     *
     * @return true if `serviceInfo` was updated, false if already up to date or an error occurred.
     */
    fun syncServiceInfo(service: AccessibilityService, foregroundPackage: String?): Boolean {
        return syncServiceInfo(service) { foregroundPackage }
    }

    /**
     * Clears the cached capability state for [service] (or unconditionally when [service] is null).
     */
    fun invalidateCache(service: AccessibilityService? = null) {
        synchronized(capabilityLock) {
            val current = cachedServiceRef?.get()
            if (service == null || current === service || current == null) {
                cachedServiceRef = null
                cachedEventTypes = 0
                cachedFlags = 0
                cachedTimeoutMs = -1L
            }
        }
    }

    /**
     * Returns whether [AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS] is currently
     * enabled on [service], using the in-memory cache when available to avoid Binder IPC.
     */
    fun isInteractiveWindowsEnabled(service: AccessibilityService): Boolean {
        return synchronized(capabilityLock) {
            if (cachedServiceRef?.get() === service) {
                (cachedFlags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
            } else {
                try {
                    ((service.serviceInfo?.flags ?: 0) and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    /**
     * Atomically resolves the current foreground package via [foregroundPackageProvider] and updates
     * [service]'s [AccessibilityServiceInfo] under [capabilityLock].
     *
     * @return true if `serviceInfo` was updated, false if already up to date or an error occurred.
     */
    fun syncServiceInfo(service: AccessibilityService, foregroundPackageProvider: () -> String?): Boolean {
        return syncServiceInfoInternal(
            service = service,
            foregroundPackageProvider = foregroundPackageProvider,
            serviceInfoGetter = { service.serviceInfo },
            serviceInfoSetter = { info -> service.serviceInfo = info },
            serviceInfoFactory = { AccessibilityServiceInfo() }
        )
    }

    internal fun syncServiceInfo(
        service: AccessibilityService,
        foregroundPackageProvider: () -> String?,
        serviceInfoGetter: () -> AccessibilityServiceInfo?,
        serviceInfoSetter: (AccessibilityServiceInfo) -> Unit,
        serviceInfoFactory: () -> AccessibilityServiceInfo = { AccessibilityServiceInfo() }
    ): Boolean {
        return syncServiceInfoInternal(
            service = service,
            foregroundPackageProvider = foregroundPackageProvider,
            serviceInfoGetter = serviceInfoGetter,
            serviceInfoSetter = serviceInfoSetter,
            serviceInfoFactory = serviceInfoFactory
        )
    }

    internal fun syncServiceInfo(
        foregroundPackage: String?,
        serviceInfoGetter: () -> AccessibilityServiceInfo?,
        serviceInfoSetter: (AccessibilityServiceInfo) -> Unit,
        serviceInfoFactory: () -> AccessibilityServiceInfo = { AccessibilityServiceInfo() }
    ): Boolean {
        return syncServiceInfo(
            foregroundPackageProvider = { foregroundPackage },
            serviceInfoGetter = serviceInfoGetter,
            serviceInfoSetter = serviceInfoSetter,
            serviceInfoFactory = serviceInfoFactory
        )
    }

    internal fun syncServiceInfo(
        foregroundPackageProvider: () -> String?,
        serviceInfoGetter: () -> AccessibilityServiceInfo?,
        serviceInfoSetter: (AccessibilityServiceInfo) -> Unit,
        serviceInfoFactory: () -> AccessibilityServiceInfo = { AccessibilityServiceInfo() }
    ): Boolean {
        return syncServiceInfoInternal(
            service = null,
            foregroundPackageProvider = foregroundPackageProvider,
            serviceInfoGetter = serviceInfoGetter,
            serviceInfoSetter = serviceInfoSetter,
            serviceInfoFactory = serviceInfoFactory
        )
    }

    private fun syncServiceInfoInternal(
        service: AccessibilityService?,
        foregroundPackageProvider: () -> String?,
        serviceInfoGetter: () -> AccessibilityServiceInfo?,
        serviceInfoSetter: (AccessibilityServiceInfo) -> Unit,
        serviceInfoFactory: () -> AccessibilityServiceInfo
    ): Boolean {
        return synchronized(capabilityLock) {
            var resolvedPackage: String? = null
            try {
                resolvedPackage = foregroundPackageProvider()
                val (desiredEvents, desiredFlags) = computeDesiredCapabilities(resolvedPackage)
                if (service != null &&
                    cachedServiceRef?.get() === service &&
                    cachedEventTypes == desiredEvents &&
                    cachedFlags == desiredFlags &&
                    cachedTimeoutMs == NOTIFICATION_TIMEOUT_MS
                ) {
                    return@synchronized false
                }
                val currentInfo = serviceInfoGetter()
                if (currentInfo != null &&
                    currentInfo.eventTypes == desiredEvents &&
                    currentInfo.flags == desiredFlags &&
                    currentInfo.notificationTimeout == NOTIFICATION_TIMEOUT_MS
                ) {
                    if (service != null) {
                        cachedServiceRef = WeakReference(service)
                        cachedEventTypes = desiredEvents
                        cachedFlags = desiredFlags
                        cachedTimeoutMs = NOTIFICATION_TIMEOUT_MS
                    }
                    return@synchronized false
                }
                val infoToApply = currentInfo ?: serviceInfoFactory()
                infoToApply.eventTypes = desiredEvents
                infoToApply.flags = desiredFlags
                infoToApply.notificationTimeout = NOTIFICATION_TIMEOUT_MS
                serviceInfoSetter(infoToApply)
                if (service != null) {
                    cachedServiceRef = WeakReference(service)
                    cachedEventTypes = desiredEvents
                    cachedFlags = desiredFlags
                    cachedTimeoutMs = NOTIFICATION_TIMEOUT_MS
                }
                Timber.tag(TAG).d(
                    "Synced serviceInfo for pkg=%s: eventTypes=0x%x flags=0x%x",
                    resolvedPackage,
                    desiredEvents,
                    desiredFlags
                )
                true
            } catch (e: Exception) {
                if (service != null) {
                    invalidateCache(service)
                }
                Timber.tag(TAG).w(e, "Failed syncing AccessibilityServiceInfo for pkg=%s", resolvedPackage)
                false
            }
        }
    }
}
