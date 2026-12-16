package com.drmohammed.antiporn.core.network

import android.system.ErrnoException
import android.system.OsConstants
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/**
 * Classifies socket and transport [Throwable] cause chains into structured [SocketFailureKind]
 * categories, extracts POSIX errno labels (`EACCES`, `EPERM`, etc.), and detects fast local
 * socket refusals characteristic of eBPF / OEM UID firewall blocking.
 */
object SocketBlockClassifier {

    private const val MAX_CAUSE_DEPTH = 10
    const val FAST_LOCAL_REFUSAL_THRESHOLD_MS = 500L

    enum class SocketFailureKind {
        PERMISSION_DENIED,
        REFUSED,
        TIMEOUT,
        NO_ROUTE,
        TLS,
        UNKNOWN
    }

    /**
     * Traverses [error]'s cause chain up to [MAX_CAUSE_DEPTH] nodes (cycle-safe),
     * rethrowing any [CancellationException].
     */
    internal fun collectCauseChain(error: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        var cause: Throwable? = error
        while (cause != null && chain.size < MAX_CAUSE_DEPTH && chain.none { it === cause }) {
            if (cause is CancellationException) throw cause
            chain.add(cause)
            cause = cause.cause
        }
        return chain
    }

    fun classify(error: Throwable): SocketFailureKind {
        val chain = collectCauseChain(error)
        val errno = chain.filterIsInstance<ErrnoException>().firstOrNull()?.errno?.takeIf { it != 0 }
        return when {
            errno == OsConstants.EACCES || errno == OsConstants.EPERM -> SocketFailureKind.PERMISSION_DENIED
            errno == OsConstants.ECONNREFUSED -> SocketFailureKind.REFUSED
            errno == OsConstants.ETIMEDOUT || chain.any { it is SocketTimeoutException } -> SocketFailureKind.TIMEOUT
            errno == OsConstants.EHOSTUNREACH || errno == OsConstants.ENETUNREACH ||
                chain.any { it is NoRouteToHostException } -> SocketFailureKind.NO_ROUTE
            errno != null -> SocketFailureKind.UNKNOWN
            else -> chain.asReversed().firstNotNullOfOrNull { node ->
                val text = node.message.orEmpty()
                when {
                    isPermissionDeniedMessage(text) -> SocketFailureKind.PERMISSION_DENIED
                    text.contains("ECONNREFUSED", ignoreCase = true) -> SocketFailureKind.REFUSED
                    text.contains("ETIMEDOUT", ignoreCase = true) -> SocketFailureKind.TIMEOUT
                    text.contains("ENETUNREACH", ignoreCase = true) ||
                        text.contains("EHOSTUNREACH", ignoreCase = true) -> SocketFailureKind.NO_ROUTE
                    node is SSLException -> SocketFailureKind.TLS
                    else -> null
                }
            } ?: SocketFailureKind.UNKNOWN
        }
    }

    fun extractErrnoLabel(error: Throwable): String? {
        val chain = collectCauseChain(error)
        val errno = chain.filterIsInstance<ErrnoException>().firstOrNull()?.errno?.takeIf { it != 0 }
        if (errno != null) {
            return when (errno) {
                OsConstants.EACCES -> "EACCES"
                OsConstants.EPERM -> "EPERM"
                OsConstants.ECONNREFUSED -> "ECONNREFUSED"
                OsConstants.ETIMEDOUT -> "ETIMEDOUT"
                OsConstants.EHOSTUNREACH -> "EHOSTUNREACH"
                OsConstants.ENETUNREACH -> "ENETUNREACH"
                else -> "ERRNO_$errno"
            }
        }
        return chain.asReversed().firstNotNullOfOrNull { node ->
            extractErrnoLabelFromMessage(node.message)
        }
    }

    fun isPermissionDenied(error: Throwable): Boolean =
        classify(error) == SocketFailureKind.PERMISSION_DENIED

    fun isPermissionDeniedMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("EACCES", ignoreCase = true) ||
            message.contains("Permission denied", ignoreCase = true) ||
            message.contains("EPERM", ignoreCase = true)
    }

    internal fun extractErrnoLabelFromMessage(message: String?): String? {
        if (message.isNullOrBlank()) return null
        return when {
            message.contains("EACCES", ignoreCase = true) ||
                message.contains("Permission denied", ignoreCase = true) -> "EACCES"
            message.contains("EPERM", ignoreCase = true) -> "EPERM"
            message.contains("ECONNREFUSED", ignoreCase = true) -> "ECONNREFUSED"
            message.contains("ETIMEDOUT", ignoreCase = true) -> "ETIMEDOUT"
            message.contains("EHOSTUNREACH", ignoreCase = true) -> "EHOSTUNREACH"
            message.contains("ENETUNREACH", ignoreCase = true) -> "ENETUNREACH"
            else -> null
        }
    }

    /**
     * Detects fast local socket refusal (e.g., [ConnectException] or [SocketException] failing
     * in `< 500ms`, excluding [UnknownHostException]), which is characteristic of local UID
     * firewall / eBPF socket blocking when `ErrnoException` is stripped by wrappers.
     */
    fun isFastLocalRefusal(error: Throwable, elapsedMs: Long): Boolean {
        if (elapsedMs < 0L || elapsedMs >= FAST_LOCAL_REFUSAL_THRESHOLD_MS) return false
        val chain = collectCauseChain(error)
        if (chain.any { it is UnknownHostException }) return false
        return chain.any { it is ConnectException || it is SocketException }
    }
}
