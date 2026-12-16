package com.drmohammed.antiporn.core.network

import android.system.ErrnoException
import android.system.OsConstants
import com.drmohammed.antiporn.core.network.SocketBlockClassifier.SocketFailureKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

class SocketBlockClassifierTest {

    @Test
    fun classifiesSocketErrorsAndExtractsLabels() {
        val eacces = IOException("wrapper", SocketException("Binding socket failed: EACCES"))
        val eperm = ConnectException("wrapper").apply { initCause(SocketException("EPERM")) }
        val refused = SocketException("ECONNREFUSED")
        val timedOut = SocketException("ETIMEDOUT")
        val hostUnreach = SocketException("EHOSTUNREACH")
        val netUnreach = SocketException("ENETUNREACH")

        assertEquals(SocketFailureKind.PERMISSION_DENIED, SocketBlockClassifier.classify(eacces))
        assertTrue(SocketBlockClassifier.isPermissionDenied(eacces))
        assertEquals("EACCES", SocketBlockClassifier.extractErrnoLabel(eacces))

        assertEquals(SocketFailureKind.PERMISSION_DENIED, SocketBlockClassifier.classify(eperm))
        assertTrue(SocketBlockClassifier.isPermissionDenied(eperm))
        assertEquals("EPERM", SocketBlockClassifier.extractErrnoLabel(eperm))

        assertEquals(SocketFailureKind.REFUSED, SocketBlockClassifier.classify(refused))
        assertEquals("ECONNREFUSED", SocketBlockClassifier.extractErrnoLabel(refused))

        assertEquals(SocketFailureKind.TIMEOUT, SocketBlockClassifier.classify(timedOut))
        assertEquals("ETIMEDOUT", SocketBlockClassifier.extractErrnoLabel(timedOut))

        assertEquals(SocketFailureKind.NO_ROUTE, SocketBlockClassifier.classify(hostUnreach))
        assertEquals("EHOSTUNREACH", SocketBlockClassifier.extractErrnoLabel(hostUnreach))

        assertEquals(SocketFailureKind.NO_ROUTE, SocketBlockClassifier.classify(netUnreach))
        assertEquals("ENETUNREACH", SocketBlockClassifier.extractErrnoLabel(netUnreach))
    }

    @Test
    fun fallsBackToMessageMatchingAndRespectsDepthLimitAndCycles() {
        val outer = SocketException("EACCES")
        val inner = SocketTimeoutException()
        outer.initCause(inner)
        inner.initCause(outer)
        assertEquals(SocketFailureKind.TIMEOUT, SocketBlockClassifier.classify(outer))

        val permMsg = ConnectException("failed").apply { initCause(SocketException("Permission denied")) }
        assertEquals(SocketFailureKind.PERMISSION_DENIED, SocketBlockClassifier.classify(permMsg))
        assertEquals("EACCES", SocketBlockClassifier.extractErrnoLabel(permMsg))

        var deep: Throwable = SocketException("EACCES")
        repeat(12) { idx ->
            deep = IOException("layer-$idx", deep)
        }
        assertEquals(SocketFailureKind.UNKNOWN, SocketBlockClassifier.classify(deep))
        assertNull(SocketBlockClassifier.extractErrnoLabel(deep))
    }

    @Test
    fun classifiesNoRouteTlsAndUnknown() {
        assertEquals(SocketFailureKind.NO_ROUTE, SocketBlockClassifier.classify(NoRouteToHostException("unreachable")))
        assertEquals(SocketFailureKind.TLS, SocketBlockClassifier.classify(SSLException("handshake failed")))
        assertEquals(SocketFailureKind.UNKNOWN, SocketBlockClassifier.classify(RuntimeException("other")))
    }

    @Test(expected = CancellationException::class)
    fun rethrowsCancellationException() {
        val wrapped = IOException("cancelled", CancellationException("job cancelled"))
        SocketBlockClassifier.classify(wrapped)
    }

    @Test
    fun fastLocalRefusalDetectsSub500MsConnectAndSocketExceptionsOnly() {
        assertTrue(SocketBlockClassifier.isFastLocalRefusal(ConnectException("refused"), 12L))
        assertTrue(SocketBlockClassifier.isFastLocalRefusal(IOException("wrap", SocketException("failed")), 499L))
        assertFalse(SocketBlockClassifier.isFastLocalRefusal(ConnectException("slow"), 500L))
        assertFalse(SocketBlockClassifier.isFastLocalRefusal(ConnectException("negative"), -1L))
        assertFalse(SocketBlockClassifier.isFastLocalRefusal(UnknownHostException("dns"), 10L))
        assertFalse(
            SocketBlockClassifier.isFastLocalRefusal(
                SocketException("wrap").apply { initCause(UnknownHostException("dns")) },
                10L
            )
        )
    }
}
