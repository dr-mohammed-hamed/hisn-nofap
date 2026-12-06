package com.drmohammed.antiporn.ota

import com.drmohammed.antiporn.ota.remote.OtaRemoteSource
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class OtaRemoteSourceTest {

    @Test
    fun parseTotalBytesFromContentRange_validHeader_returnsTotal() {
        assertEquals(
            30_467_706L,
            OtaRemoteSource.parseTotalBytesFromContentRange("bytes 1024-2047/30467706")
        )
    }

    @Test
    fun parseTotalBytesFromContentRange_unknownOrMalformed_returnsMinusOne() {
        assertEquals(-1L, OtaRemoteSource.parseTotalBytesFromContentRange("bytes 0-100/*"))
        assertEquals(-1L, OtaRemoteSource.parseTotalBytesFromContentRange(""))
        assertEquals(-1L, OtaRemoteSource.parseTotalBytesFromContentRange(null))
        assertEquals(-1L, OtaRemoteSource.parseTotalBytesFromContentRange("bytes 0-100/invalid"))
    }

    @Test
    fun isRetryableDownloadFailure_retriesTimeoutAndIoException_rejects404AndInsecureHttp() {
        assertTrue(OtaRemoteSource.isRetryableDownloadFailure(SocketTimeoutException("Read timed out")))
        assertTrue(OtaRemoteSource.isRetryableDownloadFailure(IOException("Connection reset")))
        assertTrue(OtaRemoteSource.isRetryableDownloadFailure(IOException("HTTP 416: Range Not Satisfiable")))
        assertTrue(OtaRemoteSource.isRetryableDownloadFailure(IOException("HTTP 429: Too Many Requests")))

        assertFalse(OtaRemoteSource.isRetryableDownloadFailure(IOException("APK download failed (HTTP 404: Not Found)")))
        assertFalse(OtaRemoteSource.isRetryableDownloadFailure(IOException("Insecure HTTP APK download URL rejected")))
        assertFalse(OtaRemoteSource.isRetryableDownloadFailure(CancellationException("cancelled")))
        assertFalse(OtaRemoteSource.isRetryableDownloadFailure(IllegalStateException("unexpected")))
    }
}
