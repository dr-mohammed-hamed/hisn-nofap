package com.drmohammed.antiporn.core.network

import android.net.Network
import android.net.VpnService
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import java.io.IOException
import java.net.DatagramSocket
import java.net.Socket

/**
 * Unified socket protection helper for [VpnService.protect] with short backoff retries
 * and [Network.bindSocket] fallback across DoT, DoH, and UDP upstream forwarders.
 */
object VpnSocketProtector {

    private const val TAG = "AntiPorn_SocketProtect"
    val DEFAULT_RETRY_SLEEPS_MS = longArrayOf(50L, 150L)

    data class ProtectOutcome(
        val protected: Boolean,
        val usedBindFallback: Boolean,
        val attempts: Int,
        val failureReason: String?
    )

    @VisibleForTesting
    @Volatile
    internal var sleeper: (Long) -> Unit = { ms ->
        if (ms > 0L) {
            try {
                Thread.sleep(ms)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun protectSocketWithFallback(
        vpnService: VpnService,
        socket: Socket,
        underlyingNetwork: Network? = PhysicalNetworkResolver.resolveActivePhysicalNetwork(vpnService),
        sleepsMs: LongArray = DEFAULT_RETRY_SLEEPS_MS
    ): ProtectOutcome = protectWithFallbackInternal(
        sleepsMs = sleepsMs,
        sleeper = sleeper,
        protectCall = { vpnService.protect(socket) },
        bindCall = underlyingNetwork?.let { network -> { network.bindSocket(socket) } }
    )

    fun protectSocketWithFallback(
        vpnService: VpnService,
        socket: DatagramSocket,
        underlyingNetwork: Network? = PhysicalNetworkResolver.resolveActivePhysicalNetwork(vpnService),
        sleepsMs: LongArray = DEFAULT_RETRY_SLEEPS_MS
    ): ProtectOutcome = protectWithFallbackInternal(
        sleepsMs = sleepsMs,
        sleeper = sleeper,
        protectCall = { vpnService.protect(socket) },
        bindCall = underlyingNetwork?.let { network -> { network.bindSocket(socket) } }
    )

    @VisibleForTesting
    internal inline fun protectWithFallbackInternal(
        sleepsMs: LongArray = DEFAULT_RETRY_SLEEPS_MS,
        sleeper: (Long) -> Unit = { ms -> VpnSocketProtector.sleeper(ms) },
        protectCall: () -> Boolean,
        noinline bindCall: (() -> Unit)?
    ): ProtectOutcome {
        var attempts = 1
        if (protectCall()) {
            return ProtectOutcome(
                protected = true,
                usedBindFallback = false,
                attempts = attempts,
                failureReason = null
            )
        }

        for (delayMs in sleepsMs) {
            if (delayMs > 0L) {
                sleeper(delayMs)
            }
            attempts++
            if (protectCall()) {
                return ProtectOutcome(
                    protected = true,
                    usedBindFallback = false,
                    attempts = attempts,
                    failureReason = null
                )
            }
        }

        var bindFailureReason: String? = null
        if (bindCall != null) {
            try {
                bindCall()
                Timber.tag(TAG).w("VpnService.protect() failed after %d attempts; bindSocket() fallback succeeded", attempts)
                return ProtectOutcome(
                    protected = true,
                    usedBindFallback = true,
                    attempts = attempts,
                    failureReason = null
                )
            } catch (e: IOException) {
                bindFailureReason = "bind_failed:${e.javaClass.simpleName}:${e.message}"
                Timber.tag(TAG).w(e, "VpnService.protect() and bindSocket() fallback both failed")
            } catch (e: SecurityException) {
                bindFailureReason = "bind_failed:${e.javaClass.simpleName}:${e.message}"
                Timber.tag(TAG).w(e, "VpnService.protect() and bindSocket() fallback both failed")
            }
        }

        return ProtectOutcome(
            protected = false,
            usedBindFallback = false,
            attempts = attempts,
            failureReason = bindFailureReason ?: "vpn_protect_false"
        )
    }

    @VisibleForTesting
    fun resetForTesting() {
        sleeper = { ms ->
            if (ms > 0L) {
                try {
                    Thread.sleep(ms)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }
}
