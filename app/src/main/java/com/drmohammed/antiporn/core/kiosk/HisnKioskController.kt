package com.drmohammed.antiporn.core.kiosk

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Decoupled, reusable controller for Hisn's Device Owner Kiosk (LockTask) sessions.
 * Persists the active [KioskConfig] and coordinates policy application, host launch, and teardown.
 * Keeps DPM IPC, telemetry, and Activity launches outside [stateLock] to prevent UI stalls/deadlocks.
 */
object HisnKioskController {

    private const val TAG = "AntiPorn_KioskCtrl"
    internal const val PREFS_NAME = "hisn_kiosk_prefs"
    internal const val KEY_ACTIVE_KIOSK_CONFIG = "key_active_kiosk_config"

    private val stateLock = Any()
    private val _activeConfigFlow = MutableStateFlow<KioskConfig?>(null)
    val activeConfigFlow: StateFlow<KioskConfig?> = _activeConfigFlow.asStateFlow()

    @VisibleForTesting
    internal var gatewayApplyOverride: ((Context, KioskConfig) -> Boolean)? = null

    @VisibleForTesting
    internal var gatewayClearOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    internal var launchHostOverride: ((Context, KioskConfig) -> Boolean)? = null

    @VisibleForTesting
    internal var recordEventOverride: ((Context, String, Boolean, String) -> Unit)? = null

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun enterKiosk(context: Context, config: KioskConfig): Boolean {
        val appContext = context.applicationContext ?: context
        val applied = gatewayApplyOverride?.invoke(appContext, config)
            ?: KioskLockTaskGateway.applyLockTaskPolicy(appContext, config)
        if (!applied) {
            Timber.tag(TAG).w("enterKiosk aborted because LockTask policy was not applied")
            recordEvent(
                appContext,
                "KIOSK_ENTER_FAILED",
                isSuccess = false,
                details = "reason=policy_not_applied, owner=${config.ownerTag}, id=${config.sessionId}"
            )
            return false
        }

        val persisted = synchronized(stateLock) {
            val committed = runCatching {
                prefs(appContext).edit()
                    .putString(KEY_ACTIVE_KIOSK_CONFIG, config.toJson())
                    .commit()
            }.onFailure { error ->
                Timber.tag(TAG).e(error, "Failed committing active KioskConfig")
            }.getOrDefault(false)
            if (committed) {
                _activeConfigFlow.value = config
            }
            committed
        }

        if (!persisted) {
            Timber.tag(TAG).e("enterKiosk rolling back LockTask policy because prefs commit failed")
            clearGateway(appContext)
            recordEvent(
                appContext,
                "KIOSK_ENTER_FAILED",
                isSuccess = false,
                details = "reason=prefs_commit_failed, owner=${config.ownerTag}, id=${config.sessionId}"
            )
            return false
        }

        val hostLaunched = launchHost(appContext, config)
        recordEvent(
            appContext,
            if (hostLaunched) "KIOSK_ENTERED" else "KIOSK_ENTER_HOST_LAUNCH_FAILED",
            isSuccess = hostLaunched,
            details = "owner=${config.ownerTag}, id=${config.sessionId}, apps=${config.allowedPackages.size}"
        )
        return hostLaunched
    }

    fun updateActiveTiming(
        context: Context,
        ownerTag: String,
        sessionId: String,
        endElapsedMs: Long,
        endWallMs: Long
    ) {
        val appContext = context.applicationContext ?: context
        val current = getActiveConfig(appContext) ?: return
        if (current.ownerTag != ownerTag || current.sessionId != sessionId) return
        if (current.endElapsedMs == endElapsedMs && current.endWallMs == endWallMs) return
        val updated = current.copy(endElapsedMs = endElapsedMs, endWallMs = endWallMs)
        synchronized(stateLock) {
            val latest = _activeConfigFlow.value ?: current
            if (latest.ownerTag != ownerTag || latest.sessionId != sessionId) return
            val committed = runCatching {
                prefs(appContext).edit()
                    .putString(KEY_ACTIVE_KIOSK_CONFIG, updated.toJson())
                    .commit()
            }.onFailure { error ->
                Timber.tag(TAG).e(error, "Failed persisting updated Kiosk timing")
            }.getOrDefault(false)
            if (committed) {
                _activeConfigFlow.value = updated
            }
        }
    }

    fun exitKiosk(
        context: Context,
        reason: String,
        ownerTagFilter: String? = null,
        clearIfOrphaned: Boolean = false
    ) {
        val appContext = context.applicationContext ?: context
        val current = getActiveConfig(appContext)
        if (ownerTagFilter != null && current != null && current.ownerTag != ownerTagFilter) {
            return
        }
        if (ownerTagFilter != null && current == null) {
            if (!clearIfOrphaned) return
            val hasOrphan = gatewayClearOverride == null &&
                KioskLockTaskGateway.hasOrphanedLockTaskPackages(appContext)
            if (!hasOrphan) return
            Timber.tag(TAG).w("Clearing orphaned LockTask packages (reason=%s, filter=%s)", reason, ownerTagFilter)
            val cleared = clearGateway(appContext)
            recordEvent(
                appContext,
                "KIOSK_ORPHAN_CLEARED",
                isSuccess = cleared,
                details = "reason=$reason"
            )
            return
        }

        synchronized(stateLock) {
            runCatching {
                prefs(appContext).edit()
                    .remove(KEY_ACTIVE_KIOSK_CONFIG)
                    .commit()
            }.onFailure { error ->
                Timber.tag(TAG).e(error, "Failed removing active KioskConfig from prefs")
            }
            _activeConfigFlow.value = null
        }

        val cleared = clearGateway(appContext)
        recordEvent(
            appContext,
            "KIOSK_EXITED",
            isSuccess = cleared,
            details = "reason=$reason, policyCleared=$cleared"
        )
    }

    fun getActiveConfig(context: Context): KioskConfig? {
        val current = _activeConfigFlow.value
        if (current != null) return current
        val appContext = context.applicationContext ?: context
        return synchronized(stateLock) {
            _activeConfigFlow.value?.let { return@synchronized it }
            val raw = runCatching {
                prefs(appContext).getString(KEY_ACTIVE_KIOSK_CONFIG, null)
            }.onFailure { error ->
                Timber.tag(TAG).e(error, "Failed reading active KioskConfig from prefs")
            }.getOrNull()
            val parsed = KioskConfig.fromJsonOrNull(raw)
            if (parsed != null) {
                _activeConfigFlow.value = parsed
            }
            parsed
        }
    }

    fun clearForTeardown(context: Context) {
        exitKiosk(context, reason = "teardown", ownerTagFilter = null, clearIfOrphaned = true)
    }

    private fun launchHost(appContext: Context, config: KioskConfig): Boolean {
        val launcher = launchHostOverride
        if (launcher != null) {
            return runCatching { launcher.invoke(appContext, config) }
                .onFailure { Timber.tag(TAG).e(it, "launchHostOverride threw") }
                .getOrDefault(false)
        }
        return runCatching {
            val intent = Intent(appContext, HisnKioskHostActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val options = ActivityOptions.makeBasic().setLockTaskEnabled(true).toBundle()
                appContext.startActivity(intent, options)
            } else {
                appContext.startActivity(intent)
            }
            true
        }.onFailure { error ->
            Timber.tag(TAG).e(error, "Failed launching HisnKioskHostActivity")
        }.getOrDefault(false)
    }

    private fun clearGateway(appContext: Context): Boolean {
        val clearOverride = gatewayClearOverride
        return if (clearOverride != null) {
            runCatching { clearOverride.invoke(appContext) }
                .onFailure { Timber.tag(TAG).e(it, "gatewayClearOverride threw") }
                .getOrDefault(false)
        } else {
            KioskLockTaskGateway.clearLockTaskPolicy(appContext)
        }
    }

    private fun recordEvent(context: Context, action: String, isSuccess: Boolean, details: String) {
        val override = recordEventOverride
        if (override != null) {
            override.invoke(context, action, isSuccess, details)
        } else {
            BlackBoxRecorder.recordCurfew(
                context = context,
                action = action,
                isSuccess = isSuccess,
                details = details
            )
        }
    }

    @VisibleForTesting
    internal fun resetForTest() {
        gatewayApplyOverride = null
        gatewayClearOverride = null
        launchHostOverride = null
        recordEventOverride = null
        synchronized(stateLock) {
            _activeConfigFlow.value = null
        }
    }
}
