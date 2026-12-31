package io.github.rhythmcache.adb

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue

/**
 * Permanent regression tests for `AdbStream.read()` partial chunk reads, offset preservation,
 * and EOF semantics after removing `pending!!` (Package 4.3).
 */
class AdbStreamReadTest {

    private class ChunkedStreamTransport(
        private val chunks: List<ByteArray>
    ) : PacketTransport {
        private val inbound: BlockingQueue<AdbPacket> = LinkedBlockingQueue()

        init {
            inbound.put(AdbPacket(AdbCmd.CNXN, ADB_VERSION, 1_048_576, "device::\u0000".toByteArray()))
        }

        override fun send(pkt: AdbPacket) {
            if (pkt.command == AdbCmd.OPEN) {
                val localId = pkt.arg0
                val remoteId = 42
                inbound.put(AdbPacket(AdbCmd.OKAY, remoteId, localId, ByteArray(0)))
                for (chunk in chunks) {
                    inbound.put(AdbPacket(AdbCmd.WRTE, remoteId, localId, chunk))
                }
                inbound.put(AdbPacket(AdbCmd.CLSE, remoteId, localId, ByteArray(0)))
            }
        }

        override fun recv(): AdbPacket = inbound.take()

        override fun close() {
            inbound.offer(AdbPacket(AdbCmd.CLSE, 0, 0, ByteArray(0)))
        }
    }

    @Test
    fun read_partialChunkReadsPreservePendingOffsetAndReturnEofCleanly() = runBlocking {
        val transport = ChunkedStreamTransport(
            listOf(
                "HelloWorld".toByteArray(Charsets.UTF_8),
                "12345".toByteArray(Charsets.UTF_8)
            )
        )
        val conn = AdbConnection.connect(transport, MemoryKeyProvider(), handshakeTimeoutMs = 2_000L, skipInitialCnxn = true)
        try {
            val stream = conn.open("shell:partial", openTimeoutMs = 2_000L)
            try {
                val buf = ByteArray(10)

                // Zero-length read must return 0 without consuming any chunk.
                assertEquals(0, stream.read(buf, offset = 0, byteCount = 0))

                // Read "HelloWorld" in 3 partial slices: 3 + 4 + 3 bytes.
                assertEquals(3, stream.read(buf, offset = 0, byteCount = 3))
                assertEquals("Hel", String(buf, 0, 3, Charsets.UTF_8))

                assertEquals(4, stream.read(buf, offset = 2, byteCount = 4))
                assertEquals("loWo", String(buf, 2, 4, Charsets.UTF_8))

                assertEquals(3, stream.read(buf, offset = 0, byteCount = 5))
                assertEquals("rld", String(buf, 0, 3, Charsets.UTF_8))

                // Read second chunk "12345" in 2 partial slices: 2 + 3 bytes.
                assertEquals(2, stream.read(buf, offset = 0, byteCount = 2))
                assertEquals("12", String(buf, 0, 2, Charsets.UTF_8))

                assertEquals(3, stream.read(buf, offset = 0, byteCount = 8))
                assertEquals("345", String(buf, 0, 3, Charsets.UTF_8))

                // Repeated reads at EOF must consistently return -1.
                assertEquals(-1, stream.read(buf, offset = 0, byteCount = 4))
                assertEquals(-1, stream.read(buf, offset = 0, byteCount = 4))
            } finally {
                stream.close()
            }
        } finally {
            conn.close()
        }
    }
}
