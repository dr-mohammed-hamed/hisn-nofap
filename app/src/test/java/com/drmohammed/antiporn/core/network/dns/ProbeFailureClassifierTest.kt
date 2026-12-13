package com.drmohammed.antiporn.core.network.dns

import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

class ProbeFailureClassifierTest {
    private fun aggregate(vararg errors: Exception) = ProbeFailureClassifier.aggregate(
        errors.mapIndexed { index, error -> "endpoint$index" to ProbeFailureClassifier.classify(error) }
    )

    @Test fun latePermissionCodeAndWrappedCauseSurviveFormatting() {
        val error = SocketException("Binding socket to network 100 failed: EACCES")
        val wrapped = ConnectException().apply { initCause(SocketException("Permission denied")) }
        val result = aggregate(error, wrapped)
        assertTrue(result.allPermissionDenied)
        assertTrue(result.anyPermissionDenied)
        assertFalse(result.failureSummary.orEmpty().contains("Binding socket"))
    }

    @Test fun report72DoesNotProvePermissionDenial() {
        val result = aggregate(*Array(4) { ConnectException("failed to connect to /1.1.1.3 (port 443)") })
        assertFalse(result.allPermissionDenied)
        assertFalse(result.anyPermissionDenied)
        assertFalse(result.reachable)
    }

    @Test fun mixedEvidenceIncludesFifthFailureWithoutClaimingTotalBlock() {
        val result = aggregate(ConnectException(), SSLException("invalid"), SocketTimeoutException(),
            ConnectException("ECONNREFUSED"), SocketException("EACCES"))
        assertTrue(result.anyPermissionDenied)
        assertFalse(result.allPermissionDenied)
        assertFalse(result.failureSummary.orEmpty().contains("endpoint4"))
    }

    @Test fun cyclicChainStopsAndTimeoutTakesPrecedenceOverOuterMessage() {
        val outer = SocketException("EACCES")
        val inner = SocketTimeoutException()
        outer.initCause(inner)
        inner.initCause(outer)
        assertEquals(ProbeFailure.TIMEOUT, ProbeFailureClassifier.classify(outer))
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotConnectivityFailure() {
        ProbeFailureClassifier.classify(CancellationException())
    }
}
