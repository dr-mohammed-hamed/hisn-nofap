package com.drmohammed.antiporn.core.network.dns

import com.drmohammed.antiporn.core.network.SocketBlockClassifier

internal enum class ProbeFailure { PERMISSION_DENIED, REFUSED, TIMEOUT, NO_ROUTE, TLS, UNKNOWN }

internal object ProbeFailureClassifier {
    fun classify(error: Throwable): ProbeFailure {
        return when (SocketBlockClassifier.classify(error)) {
            SocketBlockClassifier.SocketFailureKind.PERMISSION_DENIED -> ProbeFailure.PERMISSION_DENIED
            SocketBlockClassifier.SocketFailureKind.REFUSED -> ProbeFailure.REFUSED
            SocketBlockClassifier.SocketFailureKind.TIMEOUT -> ProbeFailure.TIMEOUT
            SocketBlockClassifier.SocketFailureKind.NO_ROUTE -> ProbeFailure.NO_ROUTE
            SocketBlockClassifier.SocketFailureKind.TLS -> ProbeFailure.TLS
            SocketBlockClassifier.SocketFailureKind.UNKNOWN -> ProbeFailure.UNKNOWN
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
