package com.drmohammed.antiporn.core.network.dns

import android.system.ErrnoException
import android.system.OsConstants
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

internal enum class ProbeFailure { PERMISSION_DENIED, REFUSED, TIMEOUT, NO_ROUTE, TLS, UNKNOWN }

internal object ProbeFailureClassifier {
    fun classify(error: Throwable): ProbeFailure {
        val chain = mutableListOf<Throwable>()
        var cause: Throwable? = error
        while (cause != null && chain.size < 10 && chain.none { it === cause }) {
            if (cause is CancellationException) throw cause
            chain.add(cause)
            cause = cause.cause
        }
        val errno = chain.filterIsInstance<ErrnoException>().firstOrNull()?.errno
        return when {
            errno == OsConstants.EACCES || errno == OsConstants.EPERM -> ProbeFailure.PERMISSION_DENIED
            errno == OsConstants.ECONNREFUSED -> ProbeFailure.REFUSED
            errno == OsConstants.ETIMEDOUT || chain.any { it is SocketTimeoutException } -> ProbeFailure.TIMEOUT
            errno == OsConstants.EHOSTUNREACH || errno == OsConstants.ENETUNREACH ||
                chain.any { it is NoRouteToHostException } -> ProbeFailure.NO_ROUTE
            errno != null -> ProbeFailure.UNKNOWN
            else -> chain.asReversed().firstNotNullOfOrNull {
                val text = it.message.orEmpty()
                when {
                    text.contains("EACCES", true) || text.contains("Permission denied", true) ||
                        text.contains("EPERM", true) -> ProbeFailure.PERMISSION_DENIED
                    text.contains("ECONNREFUSED", true) -> ProbeFailure.REFUSED
                    text.contains("ETIMEDOUT", true) -> ProbeFailure.TIMEOUT
                    text.contains("ENETUNREACH", true) || text.contains("EHOSTUNREACH", true) -> ProbeFailure.NO_ROUTE
                    it is SSLException -> ProbeFailure.TLS
                    else -> null
                }
            } ?: ProbeFailure.UNKNOWN
        }
    }

    fun aggregate(errors: List<Pair<String, ProbeFailure>>): DnsResilienceProbeClient.Tls443ProbeResult {
        val denied = errors.count { it.second == ProbeFailure.PERMISSION_DENIED }
        return DnsResilienceProbeClient.Tls443ProbeResult(
            reachable = false,
            failureSummary = errors.take(4).joinToString("; ") { (ip, reason) -> "$ip:$reason" }.ifBlank { null },
            allPermissionDenied = denied > 0 && denied == errors.size,
            anyPermissionDenied = denied > 0
        )
    }
}
