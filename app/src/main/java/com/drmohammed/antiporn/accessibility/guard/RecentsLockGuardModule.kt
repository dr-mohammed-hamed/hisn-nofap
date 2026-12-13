package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber

/**
 * Event-driven [HisnAccessibilityModule] that prevents unlocking/unpinning Hisn in OS Recents
 * or disabling its lock/autostart inside OEM Security Managers.
 *
 * Strictly zero-overhead outside the default launcher, SystemUI, and OEM security apps,
 * and completely inert whenever a banking app or teardown/cloak state is active.
 */
class RecentsLockGuardModule private constructor() : HisnAccessibilityModule {

    override val moduleId: String = MODULE_ID
    override val priority: Int = PRIORITY
    override val requirementReason: AccessibilityRequirementReason =
        AccessibilityRequirementReason.RECENTS_LOCK_GUARD
    override val displayNameResId: Int = R.string.feature_name_recents_lock_guard
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_recents_lock_guard_desc

    @Volatile
    private var isEnabled: Boolean = false

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var cachedLauncherPackage: String? = null

    @Volatile
    private var lastScanElapsedMs: Long = 0L

    @Volatile
    private var lastReactionElapsedMs: Long = 0L

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean =
        policy.isRecentsLockGuardEnabled

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        isEnabled = policy.isRecentsLockGuardEnabled
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext ?: service
    }

    override fun onServiceDisconnected() {
        lastScanElapsedMs = 0L
        lastReactionElapsedMs = 0L
    }

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        if (!isEnabled) return 0
        if (foregroundPackage.isNullOrBlank()) {
            return AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        }
        if (BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        return if (isMonitoredPackage(foregroundPackage)) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_CLICKED
        } else {
            0
        }
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        if (!isEnabled || foregroundPackage.isNullOrBlank()) return 0
        if (BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        return if (isMonitoredPackage(foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        } else {
            0
        }
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        return inspectAndProtect(service, packageName, event, alreadyBlockedByHigherPriority)
    }

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        val pkg = event.packageName?.toString().orEmpty()
        return inspectAndProtect(service, pkg, event, alreadyBlockedByHigherPriority)
    }

    private fun isMonitoredPackage(packageName: String): Boolean {
        if (RecentsLockGuardPackages.OEM_SECURITY_PACKAGES.contains(packageName)) return true
        if (packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE) return true
        if (packageName == cachedLauncherPackage) return true
        val ctx = appContextRef ?: return false
        val isLauncher = LauncherPackageCache.isDefaultLauncher(ctx, packageName)
        if (isLauncher) {
            cachedLauncherPackage = packageName
        }
        return isLauncher
    }

    private fun inspectAndProtect(
        service: AccessibilityService,
        fallbackPackageName: String,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (!isEnabled || alreadyBlockedByHigherPriority || ProtectionTransitionGuard.isTeardownInProgress) {
            return ModuleDispatchResult.IGNORED
        }
        val appCtx = service.applicationContext ?: service
        appContextRef = appCtx
        if (AccessibilitySelfActivator.isCloaked(appCtx)) {
            return ModuleDispatchResult.IGNORED
        }

        val pkg = event?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: fallbackPackageName
        if (pkg.isBlank() || BankingAppRegistry.isAllowed(pkg)) {
            return ModuleDispatchResult.IGNORED
        }

        val isLauncher = LauncherPackageCache.isDefaultLauncher(appCtx, pkg)
        if (isLauncher) {
            cachedLauncherPackage = pkg
        }
        val isSecurity = RecentsLockGuardPackages.OEM_SECURITY_PACKAGES.contains(pkg)
        val isSysUi = pkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
        if (!isLauncher && !isSecurity && !isSysUi) {
            return ModuleDispatchResult.IGNORED
        }

        val isContentChangeOnly = event?.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        val now = SystemClock.elapsedRealtime()
        if (isContentChangeOnly && now - lastScanElapsedMs < SCAN_DEBOUNCE_MS) {
            return ModuleDispatchResult.OBSERVED
        }
        lastScanElapsedMs = now

        val snapshots = collectSafeSnapshots(service, event)
        if (snapshots.isEmpty()) {
            return ModuleDispatchResult.OBSERVED
        }

        val result = RecentsLockGuardMatcher.evaluate(
            packageName = pkg,
            isDefaultLauncher = isLauncher,
            nodes = snapshots
        )
        if (!result.shouldBlock) {
            return ModuleDispatchResult.OBSERVED
        }

        if (now - lastReactionElapsedMs < REACTION_COOLDOWN_MS) {
            return ModuleDispatchResult.ACTION_TAKEN
        }
        lastReactionElapsedMs = now

        val acted = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ||
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        Handler(Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(appCtx, R.string.recents_lock_guard_blocked_toast, Toast.LENGTH_SHORT).show()
            }.onFailure { e ->
                Timber.tag(TAG).d(e, "Failed posting Recents Lock Guard toast")
            }
        }
        Timber.tag(TAG).i(
            "Blocked Recents unlock attempt: pkg=%s type=%s signal=%s acted=%s",
            pkg,
            result.matchType,
            result.matchedSignal,
            acted
        )
        BlackBoxRecorder.recordA11y(
            appCtx,
            action = "RECENTS_LOCK_GUARD_BLOCKED",
            isSuccess = acted,
            details = "pkg=$pkg, type=${result.matchType}, signal=${result.matchedSignal}"
        )
        return ModuleDispatchResult.ACTION_TAKEN
    }

    private fun collectSafeSnapshots(
        service: AccessibilityService,
        event: AccessibilityEvent?
    ): List<GuardNodeSnapshot> {
        val snapshots = ArrayList<GuardNodeSnapshot>(32)
        if (event != null) {
            val safeEventText = AccessibilityTreeWalker.extractSafeEventText(event)
            val eventDesc = if (event.isPassword) "" else event.contentDescription?.toString().orEmpty()
            if (safeEventText.isNotBlank() || eventDesc.isNotBlank()) {
                snapshots.add(
                    GuardNodeSnapshot(
                        text = safeEventText,
                        contentDescription = eventDesc,
                        className = event.className?.toString().orEmpty()
                    )
                )
            }
        }

        val root = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading rootInActiveWindow in RecentsLockGuardModule")
            null
        } ?: return snapshots

        try {
            AccessibilityTreeWalker.traverse(
                root = root,
                maxDepth = MAX_TREE_DEPTH,
                maxNodes = MAX_TREE_NODES,
                skipSensitiveNodes = true
            ) { node ->
                val text = try { node.text?.toString().orEmpty() } catch (_: Exception) { "" }
                val desc = try { node.contentDescription?.toString().orEmpty() } catch (_: Exception) { "" }
                val viewId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
                val className = try { node.className?.toString().orEmpty() } catch (_: Exception) { "" }
                val clickable = try { node.isClickable } catch (_: Exception) { false }
                if (text.isNotBlank() || desc.isNotBlank() || viewId.isNotBlank()) {
                    snapshots.add(
                        GuardNodeSnapshot(
                            text = text,
                            contentDescription = desc,
                            viewIdResourceName = viewId,
                            className = className,
                            isClickable = clickable
                        )
                    )
                }
                false
            }
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
        return snapshots
    }

    @VisibleForTesting
    internal fun setCachedLauncherForTesting(launcherPkg: String?) {
        cachedLauncherPackage = launcherPkg
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        isEnabled = false
        appContextRef = null
        cachedLauncherPackage = null
        lastScanElapsedMs = 0L
        lastReactionElapsedMs = 0L
    }

    companion object {
        private const val TAG = "AntiPorn_RecentsGuard"
        const val MODULE_ID = "recents_lock_guard"
        const val PRIORITY = 15
        private const val SCAN_DEBOUNCE_MS = 150L
        private const val REACTION_COOLDOWN_MS = 800L
        private const val MAX_TREE_DEPTH = 8
        private const val MAX_TREE_NODES = 90

        @Volatile
        private var instance: RecentsLockGuardModule? = null

        fun getInstance(): RecentsLockGuardModule {
            return instance ?: synchronized(this) {
                instance ?: RecentsLockGuardModule().also { instance = it }
            }
        }
    }
}
