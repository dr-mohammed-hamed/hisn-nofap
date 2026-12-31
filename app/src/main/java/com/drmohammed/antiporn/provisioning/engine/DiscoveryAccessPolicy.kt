package com.drmohammed.antiporn.provisioning.engine

import android.net.nsd.NsdManager

/**
 * Logical wireless ADB discovery channel.
 */
enum class DiscoveryChannel {
    PAIRING,
    CONNECT
}

/**
 * Terminal or non-terminal reason discovery stopped or returned early on a channel.
 */
enum class DiscoveryStopReason {
    NONE,
    PERMISSION_DENIED,
    SECURITY_EXCEPTION,
    INVALID_CONFIGURATION,
    TRANSIENT_EXHAUSTED,
    UNAVAILABLE
}

/**
 * Classification of `NsdManager` failure codes and synchronous start/register exceptions.
 */
enum class NsdErrorClass {
    PERMISSION_DENIED,
    SECURITY_EXCEPTION,
    INVALID_CONFIGURATION,
    BUSY,
    TRANSIENT
}

/**
 * Pure policy engine governing NSD error classification, bounded retries, and
 * auto-restart suppression after permission denial within an app session.
 */
object DiscoveryAccessPolicy {

    /**
     * `NsdManager.FAILURE_PERMISSION_DENIED` (value 7) introduced for local-network access enforcement.
     * Kept scoped exclusively to `NsdManager` callbacks — never generalized to unrelated network errors.
     */
    const val NSD_FAILURE_PERMISSION_DENIED = 7

    fun classifyNsdErrorCode(errorCode: Int): NsdErrorClass = when (errorCode) {
        NSD_FAILURE_PERMISSION_DENIED -> NsdErrorClass.PERMISSION_DENIED
        NsdManager.FAILURE_ALREADY_ACTIVE -> NsdErrorClass.BUSY
        else -> NsdErrorClass.TRANSIENT
    }

    fun classifyStartException(t: Throwable): NsdErrorClass = when (t) {
        is SecurityException -> NsdErrorClass.SECURITY_EXCEPTION
        is IllegalArgumentException -> NsdErrorClass.INVALID_CONFIGURATION
        else -> NsdErrorClass.TRANSIENT
    }

    fun toStopReason(errorClass: NsdErrorClass): DiscoveryStopReason = when (errorClass) {
        NsdErrorClass.PERMISSION_DENIED -> DiscoveryStopReason.PERMISSION_DENIED
        NsdErrorClass.SECURITY_EXCEPTION -> DiscoveryStopReason.SECURITY_EXCEPTION
        NsdErrorClass.INVALID_CONFIGURATION -> DiscoveryStopReason.INVALID_CONFIGURATION
        NsdErrorClass.BUSY, NsdErrorClass.TRANSIENT -> DiscoveryStopReason.TRANSIENT_EXHAUSTED
    }

    fun isTerminalAccessOrConfigError(errorClass: NsdErrorClass): Boolean =
        errorClass == NsdErrorClass.PERMISSION_DENIED ||
            errorClass == NsdErrorClass.SECURITY_EXCEPTION ||
            errorClass == NsdErrorClass.INVALID_CONFIGURATION

    fun shouldRetryStart(errorClass: NsdErrorClass, attempt: Int, maxRetries: Int): Boolean {
        if (isTerminalAccessOrConfigError(errorClass)) return false
        return attempt in 1..maxRetries
    }

    fun shouldRetryModernCallback(errorClass: NsdErrorClass, attempt: Int, maxRetries: Int): Boolean {
        if (isTerminalAccessOrConfigError(errorClass)) return false
        return attempt in 1..maxRetries
    }

    fun shouldAutoRestartChannel(
        currentStopReason: DiscoveryStopReason,
        explicitUserRetry: Boolean
    ): Boolean {
        if (explicitUserRetry) return true
        return currentStopReason != DiscoveryStopReason.PERMISSION_DENIED &&
            currentStopReason != DiscoveryStopReason.SECURITY_EXCEPTION &&
            currentStopReason != DiscoveryStopReason.INVALID_CONFIGURATION &&
            currentStopReason != DiscoveryStopReason.UNAVAILABLE
    }

    fun isDeniedStopReason(stopReason: DiscoveryStopReason): Boolean =
        stopReason == DiscoveryStopReason.PERMISSION_DENIED ||
            stopReason == DiscoveryStopReason.SECURITY_EXCEPTION

    fun isTerminalStopReason(stopReason: DiscoveryStopReason): Boolean =
        stopReason == DiscoveryStopReason.PERMISSION_DENIED ||
            stopReason == DiscoveryStopReason.SECURITY_EXCEPTION ||
            stopReason == DiscoveryStopReason.INVALID_CONFIGURATION ||
            stopReason == DiscoveryStopReason.UNAVAILABLE
}
