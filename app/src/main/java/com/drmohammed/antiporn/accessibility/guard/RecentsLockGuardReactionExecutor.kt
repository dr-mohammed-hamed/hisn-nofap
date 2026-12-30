package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Executes Recents Lock Guard blocking reactions, verified `BACK -> HOME` escalations,
 * live active-window target checks, throttled user feedback, and privacy-safe diagnostics.
 */
internal class RecentsLockGuardReactionExecutor(
    private val toastShower: (Context) -> Unit = { ctx -> defaultShowBlockedToast(ctx) },
    private val recorder: (Context, action: String, isSuccess: Boolean, details: String) -> Unit =
        { ctx, action, isSuccess, details -> defaultRecordA11y(ctx, action, isSuccess, details) },
    private val clockMs: () -> Long = { RecentsLockGuardScanScheduler.defaultMonotonicNowMs() },
    private val globalActionPerformer: (AccessibilityService, Int) -> Boolean =
        { service, action -> service.performGlobalAction(action) },
    private val reactionCooldownMs: Long = DEFAULT_REACTION_COOLDOWN_MS,
    private val diagCooldownMs: Long = DEFAULT_DIAG_COOLDOWN_MS,
    private val backVerifyDelayMs: Long = DEFAULT_BACK_VERIFY_DELAY_MS,
    private val liveTargetChecker: ((AccessibilityService, String, String, (String) -> Boolean) -> Boolean)? = null
) {
    private val lastReactionElapsedMs = AtomicLong(0L)
    private val lastToastElapsedMs = AtomicLong(0L)
    private val lastDiagElapsedMs = AtomicLong(0L)

    fun isInCooldown(nowMs: Long): Boolean {
        val last = lastReactionElapsedMs.get()
        return last > 0L && (nowMs - last) in 0L until reactionCooldownMs
    }

    private fun tryClaimReactionCooldown(nowMs: Long): Long? {
        while (true) {
            val last = lastReactionElapsedMs.get()
            if (last > 0L && (nowMs - last) in 0L until reactionCooldownMs) return null
            if (lastReactionElapsedMs.compareAndSet(last, nowMs)) return last
        }
    }

    private fun releaseReactionClaim(claimedMs: Long, previousMs: Long) {
        lastReactionElapsedMs.compareAndSet(claimedMs, previousMs)
    }

    /**
     * Re-checks live foreground target state and executes either a normal `BACK` (+ verification)
     * block or a verified `HOME` escalation. Suppresses trailing dirty scans when acting.
     */
    fun executeVerifiedReaction(
        service: AccessibilityService,
        appCtx: Context,
        matchResult: RecentsGuardMatchResult,
        packageName: String,
        isVerificationScan: Boolean,
        scanStartMs: Long,
        scanMs: Long,
        nodeCount: Int,
        ownPackageName: String,
        isCachedLauncherValid: (String) -> Boolean,
        isStillValid: () -> Boolean,
        markSuppressTrailing: () -> Unit,
        onScheduleVerification: (delayMs: Long) -> Unit
    ): Boolean {
        val nowMs = clockMs()
        val claimedMs: Long?
        val prevReactionMs: Long?
        if (!isVerificationScan) {
            val prev = tryClaimReactionCooldown(nowMs) ?: return false
            claimedMs = nowMs
            prevReactionMs = prev
        } else {
            claimedMs = null
            prevReactionMs = null
        }

        val stillTarget = liveTargetChecker?.invoke(service, ownPackageName, packageName, isCachedLauncherValid)
            ?: isLiveActiveWindowStillTarget(
                service = service,
                ownPackageName = ownPackageName,
                expectedPackage = packageName,
                isCachedLauncherValid = isCachedLauncherValid,
                allowForegroundFallback = !isVerificationScan
            )
        if (!isStillValid() || !stillTarget || !isStillValid()) {
            if (claimedMs != null && prevReactionMs != null) {
                releaseReactionClaim(claimedMs, prevReactionMs)
            }
            return false
        }

        val acted = if (isVerificationScan) {
            executeEscalationHome(service, appCtx, matchResult, packageName, scanMs, nodeCount)
        } else {
            val shouldVerify = matchResult.matchType == RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU ||
                matchResult.matchType == RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER
            executeBlock(
                service, appCtx, matchResult, packageName, scanMs, nodeCount, shouldVerify
            ) { delayMs ->
                if (isStillValid()) {
                    onScheduleVerification(delayMs)
                }
            }
        }
        if (!acted && claimedMs != null && prevReactionMs != null) {
            releaseReactionClaim(claimedMs, prevReactionMs)
        }
        if (acted) markSuppressTrailing()
        return acted
    }

    /**
     * Sends `GLOBAL_ACTION_BACK` first (falling back immediately to `GLOBAL_ACTION_HOME` if
     * `BACK` returns `false`), shows a single throttled Toast, logs telemetry, and optionally
     * schedules a verification scan to escalate swallowed `BACK` gestures to `HOME`.
     */
    fun executeBlock(
        service: AccessibilityService,
        appCtx: Context,
        matchResult: RecentsGuardMatchResult,
        packageName: String,
        scanMs: Long,
        nodeCount: Int,
        shouldVerifyBack: Boolean,
        onScheduleVerification: (delayMs: Long) -> Unit
    ): Boolean {
        if (matchResult.matchType == RecentsGuardMatchType.NONE) return false

        var sentBack = false
        val acted = try {
            sentBack = globalActionPerformer(service, AccessibilityService.GLOBAL_ACTION_BACK)
            if (sentBack) true else globalActionPerformer(service, AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed performing global action to block Recents unlock")
            false
        }

        val now = clockMs()
        if (acted) {
            lastReactionElapsedMs.set(now)
            maybeShowBlockedToast(appCtx, now)
        }

        val details = "pkg=$packageName, type=${matchResult.matchType}, signal=${matchResult.matchedSignal}, scanMs=$scanMs, nodes=$nodeCount"
        Timber.tag(TAG).i("Blocked Recents unlock: $details acted=$acted")
        runCatching { recorder(appCtx, ACTION_BLOCKED, acted, details) }
            .onFailure { Timber.tag(TAG).w(it, "Failed recording Recents lock guard block event") }

        if (shouldVerifyBack && sentBack) {
            onScheduleVerification(backVerifyDelayMs)
        }
        return acted
    }

    /**
     * Escalates a verified unclosed lock/unlock menu to `GLOBAL_ACTION_HOME` without showing a
     * duplicate Toast.
     */
    fun executeEscalationHome(
        service: AccessibilityService,
        appCtx: Context,
        matchResult: RecentsGuardMatchResult,
        packageName: String,
        scanMs: Long,
        nodeCount: Int
    ): Boolean {
        val acted = try {
            globalActionPerformer(service, AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed escalating Recents unlock block to HOME")
            false
        }

        if (acted) {
            lastReactionElapsedMs.set(clockMs())
        }

        val details = "pkg=$packageName, type=${matchResult.matchType}, signal=${matchResult.matchedSignal}, scanMs=$scanMs, nodes=$nodeCount"
        Timber.tag(TAG).i("Escalated Recents unlock block to HOME: $details acted=$acted")
        runCatching { recorder(appCtx, ACTION_ESCALATED_HOME, acted, details) }
            .onFailure { Timber.tag(TAG).w(it, "Failed recording Recents lock guard escalation event") }
        return acted
    }

    /**
     * Handles an unblocked scan result: records a rate-limited diagnostic when an open Recents
     * action menu is present and returns whether a follow-up settle scan is allowed.
     */
    fun handleUnblockedScan(
        appCtx: Context,
        packageName: String,
        eventType: Int,
        isLauncherOrSysUi: Boolean,
        isVerificationScan: Boolean,
        hasOpenMenuInSnapshots: Boolean,
        hasRawHisnAnchor: Boolean,
        recentAnchorActive: Boolean,
        otherCardSuppressed: Boolean,
        scanStartMs: Long,
        scanMs: Long,
        nodeCount: Int
    ): Boolean {
        if (isLauncherOrSysUi && !isVerificationScan && hasOpenMenuInSnapshots) {
            recordUnblockedMenuDiagnostic(
                appCtx, packageName, eventType,
                hasRawHisnAnchor, recentAnchorActive, otherCardSuppressed, nodeCount, scanMs
            )
        }
        return !isVerificationScan && !isInCooldown(clockMs())
    }

    /**
     * Records a rate-limited, privacy-safe diagnostic event when an open Recents action menu
     * is observed without triggering a block. Never includes user text or non-Hisn app names.
     */
    fun recordUnblockedMenuDiagnostic(
        appCtx: Context,
        packageName: String,
        eventType: Int,
        hasRawHisnAnchor: Boolean,
        effectiveRecentAnchor: Boolean,
        otherCardSuppressed: Boolean,
        nodeCount: Int,
        scanMs: Long
    ): Boolean {
        val now = clockMs()
        val last = lastDiagElapsedMs.get()
        if (last > 0L && (now - last) in 0L until diagCooldownMs) return false
        if (!lastDiagElapsedMs.compareAndSet(last, now)) return false
        val details = "pkg=$packageName, evt=$eventType, rawAnchor=$hasRawHisnAnchor, " +
            "recentAnchor=$effectiveRecentAnchor, otherSuppressed=$otherCardSuppressed, " +
            "nodes=$nodeCount, scanMs=$scanMs"
        Timber.tag(TAG).d("Unblocked Recents menu diagnostic: $details")
        runCatching { recorder(appCtx, ACTION_UNBLOCKED_MENU, true, details) }
            .onFailure { Timber.tag(TAG).w(it, "Failed recording unblocked Recents menu diagnostic") }
        return true
    }

    fun isLiveActiveWindowStillTarget(
        service: AccessibilityService,
        ownPackageName: String,
        expectedPackage: String,
        isCachedLauncherValid: (String) -> Boolean,
        allowForegroundFallback: Boolean = false
    ): Boolean {
        val root = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading rootInActiveWindow in live target check")
            null
        }
        if (root == null) {
            return allowForegroundFallback &&
                isForegroundFallbackStillTarget(ownPackageName, expectedPackage, isCachedLauncherValid)
        }
        return try {
            val livePkg = try {
                root.packageName?.toString().orEmpty()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading root.packageName in live target check")
                ""
            }
            if (livePkg.isBlank()) {
                return allowForegroundFallback &&
                    isForegroundFallbackStillTarget(ownPackageName, expectedPackage, isCachedLauncherValid)
            }
            if (ownPackageName.isNotEmpty() && livePkg == ownPackageName) return false
            if (BankingAppRegistry.isAllowed(livePkg)) return false
            livePkg == expectedPackage ||
                (RecentsLockGuardPackages.isLauncherOrRecentsPackage(expectedPackage, isCachedLauncherValid(expectedPackage)) &&
                    RecentsLockGuardPackages.isLauncherOrRecentsPackage(livePkg, isCachedLauncherValid(livePkg)))
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
    }

    private fun isForegroundFallbackStillTarget(
        ownPackageName: String,
        expectedPackage: String,
        isCachedLauncherValid: (String) -> Boolean
    ): Boolean {
        val fgPkg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (fgPkg.isNullOrBlank()) return false
        if (ownPackageName.isNotEmpty() && fgPkg == ownPackageName) return false
        if (BankingAppRegistry.isAllowed(fgPkg)) return false
        return fgPkg == expectedPackage ||
            (RecentsLockGuardPackages.isLauncherOrRecentsPackage(expectedPackage, isCachedLauncherValid(expectedPackage)) &&
                RecentsLockGuardPackages.isLauncherOrRecentsPackage(fgPkg, isCachedLauncherValid(fgPkg)))
    }

    fun reset() {
        lastReactionElapsedMs.set(0L)
        lastToastElapsedMs.set(0L)
        lastDiagElapsedMs.set(0L)
    }

    private fun maybeShowBlockedToast(appCtx: Context, nowMs: Long) {
        val lastToast = lastToastElapsedMs.get()
        if (lastToast > 0L && (nowMs - lastToast) in 0L until reactionCooldownMs) return
        if (!lastToastElapsedMs.compareAndSet(lastToast, nowMs)) return
        runCatching { toastShower(appCtx) }
            .onFailure { Timber.tag(TAG).w(it, "Failed showing Recents lock guard toast") }
    }

    companion object {
        private const val TAG = "AntiPorn_RecentsReact"
        const val ACTION_BLOCKED = "RECENTS_LOCK_GUARD_BLOCKED"
        const val ACTION_ESCALATED_HOME = "RECENTS_LOCK_GUARD_ESCALATED_HOME"
        const val ACTION_UNBLOCKED_MENU = "RECENTS_LOCK_GUARD_UNBLOCKED_MENU"
        const val DEFAULT_REACTION_COOLDOWN_MS = 800L
        const val DEFAULT_DIAG_COOLDOWN_MS = 3_000L
        const val DEFAULT_BACK_VERIFY_DELAY_MS = 180L

        private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

        private fun defaultShowBlockedToast(appCtx: Context) {
            runCatching {
                mainHandler.post {
                    runCatching {
                        Toast.makeText(appCtx, R.string.recents_lock_guard_blocked_toast, Toast.LENGTH_SHORT).show()
                    }.onFailure { Timber.tag(TAG).w(it, "Failed showing Recents lock guard toast") }
                }
            }.onFailure { Timber.tag(TAG).w(it, "Failed posting Recents lock guard toast") }
        }

        private fun defaultRecordA11y(ctx: Context, action: String, isSuccess: Boolean, details: String) {
            BlackBoxRecorder.recordA11y(context = ctx, action = action, isSuccess = isSuccess, details = details)
        }
    }
}
