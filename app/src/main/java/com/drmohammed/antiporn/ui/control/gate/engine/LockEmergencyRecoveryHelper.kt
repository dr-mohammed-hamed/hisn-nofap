package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.SharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import java.util.concurrent.TimeUnit

internal class LockEmergencyRecoveryHelper(
    private val prefs: SharedPreferences,
    private val qrManagerProvider: () -> SelfControlQrManager?,
    private val trustedTimeProvider: () -> Long,
    private val isTrustedTimeProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long,
    private val delayHoursProvider: () -> Int,
    private val guard: Any = Any()
) {
    fun request(type: SelfControlLockType): Boolean = synchronized(guard) {
        if (!type.supportsEmergencyDelay) return@synchronized false
        if (type == SelfControlLockType.QR_CODE) {
            return@synchronized qrManagerProvider()?.requestEmergencyDelay() ?: false
        }
        val prefix = prefix(type)
        if (isRequestedLocked(prefix)) {
            return@synchronized false
        }
        val elapsed = elapsedRealtimeProvider()
        val trusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && trusted > 0L
        val snapshotDelayHours = delayHoursProvider()
            .coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)
        prefs.edit()
            .putLong("${prefix}_req_at", if (isTrusted) trusted else 0L)
            .putLong("${prefix}_req_elapsed", elapsed)
            .putLong("${prefix}_accum_elapsed", 0L)
            .putInt("${prefix}_delay_hours", snapshotDelayHours)
            .putBoolean("${prefix}_offline", !isTrusted)
            .putString("${prefix}_req_id", java.util.UUID.randomUUID().toString())
            .commit()
        true
    }

    fun cancel(type: SelfControlLockType) = synchronized(guard) {
        if (!type.supportsEmergencyDelay) return@synchronized
        if (type == SelfControlLockType.QR_CODE) {
            qrManagerProvider()?.cancelEmergencyDelay()
            return@synchronized
        }
        clearKeys(type)
    }

    fun isRequested(type: SelfControlLockType): Boolean = synchronized(guard) {
        if (!type.supportsEmergencyDelay) return@synchronized false
        if (type == SelfControlLockType.QR_CODE) {
            return@synchronized qrManagerProvider()?.isEmergencyDelayRequested() == true
        }
        isRequestedLocked(prefix(type))
    }

    fun getRemainingMs(type: SelfControlLockType): Long = synchronized(guard) {
        if (!type.supportsEmergencyDelay) return@synchronized 0L
        if (type == SelfControlLockType.QR_CODE) {
            return@synchronized qrManagerProvider()?.getEmergencyDelayRemainingMs() ?: 0L
        }
        val prefix = prefix(type)
        if (!isRequestedLocked(prefix)) return@synchronized 0L

        val snapshotHours = prefs.getInt("${prefix}_delay_hours", 0)
            .takeIf { it > 0 }
            ?: delayHoursProvider()
        val totalDelayMs = TimeUnit.HOURS.toMillis(
            snapshotHours.coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS).toLong()
        )
        val isOffline = prefs.getBoolean("${prefix}_offline", false)
        val reqAt = prefs.getLong("${prefix}_req_at", 0L)
        val reqElapsed = prefs.getLong("${prefix}_req_elapsed", 0L)
        val accumElapsed = prefs.getLong("${prefix}_accum_elapsed", 0L).coerceAtLeast(0L)
        val nowElapsed = elapsedRealtimeProvider()
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L

        val monotonicElapsed = if (reqElapsed > 0L && nowElapsed >= reqElapsed) {
            (accumElapsed + (nowElapsed - reqElapsed)).coerceAtLeast(0L)
        } else {
            accumElapsed
        }

        val elapsed = if (!isOffline && isTrusted && reqAt > 0L) {
            (nowTrusted - reqAt).coerceAtLeast(0L)
        } else if (isOffline && isTrusted && reqAt == 0L) {
            // Safely anchor an offline recovery once trusted time becomes available
            val anchoredReqAt = (nowTrusted - monotonicElapsed).coerceAtLeast(1L)
            prefs.edit()
                .putLong("${prefix}_req_at", anchoredReqAt)
                .putLong("${prefix}_req_elapsed", nowElapsed)
                .putLong("${prefix}_accum_elapsed", monotonicElapsed)
                .putBoolean("${prefix}_offline", false)
                .apply()
            monotonicElapsed
        } else {
            if (isOffline && reqElapsed > 0L) {
                if (nowElapsed >= reqElapsed && monotonicElapsed > accumElapsed) {
                    prefs.edit()
                        .putLong("${prefix}_req_elapsed", nowElapsed)
                        .putLong("${prefix}_accum_elapsed", monotonicElapsed)
                        .apply()
                } else if (nowElapsed > 0L && nowElapsed < reqElapsed) {
                    // Unclean reboot without shutdown broadcast: re-anchor reqElapsed so countdown resumes
                    prefs.edit()
                        .putLong("${prefix}_req_elapsed", nowElapsed)
                        .apply()
                }
            }
            monotonicElapsed
        }
        (totalDelayMs - elapsed).coerceAtLeast(0L)
    }

    fun isElapsed(type: SelfControlLockType): Boolean = synchronized(guard) {
        if (!type.supportsEmergencyDelay || !isRequested(type)) return@synchronized false
        if (type == SelfControlLockType.QR_CODE) {
            return@synchronized qrManagerProvider()?.isEmergencyDelayActiveAndElapsed() == true
        }
        getRemainingMs(type) == 0L
    }

    fun checkpointAllOnShutdown() = synchronized(guard) {
        val nowElapsed = elapsedRealtimeProvider()
        if (nowElapsed <= 0L) return@synchronized
        val types = listOf(SelfControlLockType.RANDOM_SECRET_CODE, SelfControlLockType.NFC_TAG)
        val editor = prefs.edit()
        var changed = false
        for (type in types) {
            val prefix = prefix(type)
            if (!isRequestedLocked(prefix)) continue
            val isOffline = prefs.getBoolean("${prefix}_offline", false)
            val reqElapsed = prefs.getLong("${prefix}_req_elapsed", 0L)
            val accumElapsed = prefs.getLong("${prefix}_accum_elapsed", 0L).coerceAtLeast(0L)
            if (isOffline && reqElapsed > 0L && nowElapsed > reqElapsed) {
                val newAccum = (accumElapsed + (nowElapsed - reqElapsed)).coerceAtLeast(0L)
                editor
                    .putLong("${prefix}_req_elapsed", nowElapsed)
                    .putLong("${prefix}_accum_elapsed", newAccum)
                changed = true
            }
        }
        if (changed) {
            editor.commit()
        }
    }

    fun reanchorAllAfterBoot() = synchronized(guard) {
        val nowElapsed = elapsedRealtimeProvider()
        if (nowElapsed <= 0L) return@synchronized
        val types = listOf(SelfControlLockType.RANDOM_SECRET_CODE, SelfControlLockType.NFC_TAG)
        val editor = prefs.edit()
        var changed = false
        for (type in types) {
            val prefix = prefix(type)
            if (!isRequestedLocked(prefix)) continue
            val isOffline = prefs.getBoolean("${prefix}_offline", false)
            if (isOffline) {
                editor.putLong("${prefix}_req_elapsed", nowElapsed)
                changed = true
            }
        }
        if (changed) {
            editor.commit()
        }
    }

    fun getSnapshotDelayHours(type: SelfControlLockType): Int = synchronized(guard) {
        if (!type.supportsEmergencyDelay) return@synchronized delayHoursProvider()
        if (type == SelfControlLockType.QR_CODE) {
            return@synchronized qrManagerProvider()?.getEmergencyDelaySnapshotHours()
                ?: delayHoursProvider()
        }
        val prefix = prefix(type)
        prefs.getInt("${prefix}_delay_hours", 0)
            .takeIf { it > 0 }
            ?.coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)
            ?: delayHoursProvider().coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)
    }

    fun getRequestToken(type: SelfControlLockType): String? = synchronized(guard) {
        if (!type.supportsEmergencyDelay || !isRequested(type)) return@synchronized null
        if (type == SelfControlLockType.QR_CODE) {
            val qr = qrManagerProvider() ?: return@synchronized null
            val reqId = qr.getEmergencyDelayRequestId()?.takeIf { it.isNotBlank() }
            if (reqId != null) return@synchronized "qr_$reqId"
            val requestedAt = qr.getEmergencyDelayRequestedAt()
            val snapshot = qr.getEmergencyDelaySnapshotHours()
            return@synchronized "qr_${requestedAt}_$snapshot"
        }
        val prefix = prefix(type)
        val reqId = prefs.getString("${prefix}_req_id", null)?.takeIf { it.isNotBlank() }
        if (reqId != null) return@synchronized reqId
        val reqAt = prefs.getLong("${prefix}_req_at", 0L)
        val snapshot = prefs.getInt("${prefix}_delay_hours", 0)
        "legacy_${reqAt}_$snapshot"
    }

    fun clearKeys(type: SelfControlLockType) = synchronized(guard) {
        if (type == SelfControlLockType.QR_CODE) {
            qrManagerProvider()?.cancelEmergencyDelay()
            return@synchronized
        }
        val editor = prefs.edit()
        clearKeysInEditor(editor, type)
        editor.commit()
    }

    fun clearKeysInEditor(editor: SharedPreferences.Editor, type: SelfControlLockType) {
        if (type == SelfControlLockType.QR_CODE) return
        val prefix = prefix(type)
        editor
            .remove("${prefix}_req_at")
            .remove("${prefix}_req_elapsed")
            .remove("${prefix}_accum_elapsed")
            .remove("${prefix}_delay_hours")
            .remove("${prefix}_offline")
            .remove("${prefix}_req_id")
    }

    private fun isRequestedLocked(prefix: String): Boolean =
        prefs.getLong("${prefix}_req_at", 0L) > 0L ||
            prefs.getLong("${prefix}_req_elapsed", 0L) > 0L ||
            prefs.getLong("${prefix}_accum_elapsed", 0L) > 0L

    private fun prefix(type: SelfControlLockType): String = "emg_${type.storageKey}"
}
