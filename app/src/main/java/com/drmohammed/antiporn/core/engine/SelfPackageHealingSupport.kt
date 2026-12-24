package com.drmohammed.antiporn.core.engine

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Throttle state, failure-diagnostic deduplication, and Android DPM/PM operations adapter
 * supporting [SelfPackageHealingGuard].
 */
internal object SelfPackageHealingSupport {

    private const val TAG = "AntiPorn_SelfHeal"
    internal const val HEALTHY_COOLDOWN_MS = 45_000L
    internal const val FAILURE_DIAGNOSTIC_COOLDOWN_MS = 30 * 60_000L

    private val lastHealthyHealElapsedMs = AtomicLong(-1L)
    private val lastBrandingElapsedMs = AtomicLong(-1L)
    private val lastFailureDiagnostics = ConcurrentHashMap<String, Pair<String, Long>>()

    fun isHealthyCooldownActive(nowMs: Long): Boolean =
        isWithinCooldown(lastHealthyHealElapsedMs.get(), nowMs, HEALTHY_COOLDOWN_MS)

    fun isBrandingCooldownActive(nowMs: Long): Boolean =
        isWithinCooldown(lastBrandingElapsedMs.get(), nowMs, HEALTHY_COOLDOWN_MS)

    fun markHealthy(nowMs: Long) {
        lastHealthyHealElapsedMs.set(nowMs)
    }

    fun markBrandingRefreshed(nowMs: Long) {
        lastBrandingElapsedMs.set(nowMs)
    }

    fun clearFailure(key: String) {
        lastFailureDiagnostics.remove(key)
    }

    fun recordFailureDeduped(
        ops: SelfPackageHealingGuard.HealingOperations,
        key: String,
        signature: String,
        nowMs: Long,
        action: String,
        details: String,
        error: String
    ) {
        val prev = lastFailureDiagnostics[key]
        if (prev != null && prev.first == signature && isWithinCooldown(prev.second, nowMs, FAILURE_DIAGNOSTIC_COOLDOWN_MS)) {
            return
        }
        lastFailureDiagnostics[key] = signature to nowMs
        ops.recordDiagnostic(action = action, isSuccess = false, details = details, error = error)
    }

    fun resetForTesting() {
        lastHealthyHealElapsedMs.set(-1L)
        lastBrandingElapsedMs.set(-1L)
        lastFailureDiagnostics.clear()
    }

    fun isWithinCooldown(lastMs: Long, nowMs: Long, cooldownMs: Long): Boolean =
        lastMs >= 0L && nowMs >= lastMs && (nowMs - lastMs) < cooldownMs

    fun safeElapsedRealtimeMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: RuntimeException) {
        System.nanoTime() / 1_000_000L
    }

    fun resolveDisallowedInstallRestrictions(apiLevel: Int): List<String> {
        val keys = mutableListOf(
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
        )
        if (apiLevel >= Build.VERSION_CODES.Q) {
            keys.add(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
        }
        return keys
    }

    fun createAndroidOperations(appContext: Context, selfPkg: String): SelfPackageHealingGuard.HealingOperations =
        object : SelfPackageHealingGuard.HealingOperations {
            override fun isDeviceOwner(): Boolean = SafeDpmGateway.isDeviceOwner(appContext)
            override fun isSelfDpmSuspended(): Boolean? =
                SafeDpmGateway.isPackageSuspendedBlocking(appContext, selfPkg, recordSuccess = false).getOrNull()
            override fun hasSelfSuspendedFlag(): Boolean? =
                SelfPackageStateInspector.isSelfFlagSuspended(appContext, selfPkg)
            override fun unsuspendSelf(): SelfPackageHealingGuard.UnsuspendCallResult {
                val res = SafeDpmGateway.setPackagesSuspendedBlocking(appContext, arrayOf(selfPkg), false)
                return SelfPackageHealingGuard.UnsuspendCallResult(res.isSuccess, res.getOrNull()?.toList().orEmpty())
            }
            override fun isSelfHidden(): Boolean? =
                SafeDpmGateway.isApplicationHiddenBlocking(appContext, selfPkg, recordSuccess = false).getOrNull()
            override fun unhideSelf(): Boolean =
                SafeDpmGateway.setApplicationHiddenBlocking(appContext, selfPkg, false).getOrNull() == true
            override fun getMainActivityEnabledState(): Int? =
                SelfPackageStateInspector.getMainActivityEnabledState(appContext, selfPkg)
            override fun restoreMainActivityEnabled(): Boolean =
                SelfPackageStateInspector.restoreMainActivityEnabled(appContext, selfPkg)
            override fun getSelfApplicationEnabledState(): Int? =
                SelfPackageStateInspector.getApplicationEnabledState(appContext, selfPkg)
            override fun restoreSelfApplicationEnabled(): Boolean =
                SelfPackageStateInspector.restoreApplicationEnabled(appContext, selfPkg)
            override fun getActiveUserRestrictions(): Set<String>? {
                val res = SafeDpmGateway.getUserRestrictionsBlocking(appContext)
                if (!res.isSuccess) return null
                val bundle = res.getOrNull() ?: return emptySet()
                return bundle.keySet()?.filter { key -> bundle.getBoolean(key, false) }?.toSet().orEmpty()
            }
            override fun clearUserRestriction(restrictionKey: String): Boolean =
                SafeDpmGateway.clearUserRestrictionBlocking(appContext, restrictionKey).isSuccess
            override fun applyBranding() {
                DeviceOwnerBrandingManager.applyBrandingBlocking(appContext)
            }
            override fun recordDiagnostic(action: String, isSuccess: Boolean, details: String, error: String?) {
                BlackBoxRecorder.recordDpm(appContext, action, 0L, isSuccess, details, error)
            }
        }

    fun runSafely(step: String, block: () -> Unit) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Self-healing step [%s] failed non-fatally", step)
        }
    }

    inline fun <T> runSafelyValue(block: () -> T): T? = try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Timber.tag(TAG).d(t, "Self-healing value read failed non-fatally")
        null
    }
}
