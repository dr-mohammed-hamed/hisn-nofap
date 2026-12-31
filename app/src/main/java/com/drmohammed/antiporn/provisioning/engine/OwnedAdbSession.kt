package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.provisioning.engine.transport.BoundedTlsPacketTransport
import io.github.rhythmcache.adb.AdbConnection
import io.github.rhythmcache.adb.AdbDeviceMode
import io.github.rhythmcache.adb.AdbShell
import io.github.rhythmcache.adb.ShellResult
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns an authenticated wireless ADB session together with its underlying [OwnedSocketGuard]
 * and [BoundedTlsPacketTransport] so [close] immediately closes the raw socket (unblocking
 * `AdbConnection`'s reader coroutine and delivering EOF to the peer) before cancelling the
 * connection scope.
 */
internal class OwnedAdbSession internal constructor(
    private val connection: AdbConnection,
    private val transport: BoundedTlsPacketTransport,
    private val guard: OwnedSocketGuard
) : Closeable {

    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get() || connection.isClosed || transport.isClosed()

    val deviceMode: AdbDeviceMode
        get() = connection.deviceMode

    val bannerString: String
        get() = connection.bannerString

    suspend fun shell(command: String): ShellResult {
        val stream = connection.open("shell,v2,raw:$command")
        return stream.use { AdbShell.collectToResult(it) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Close the raw socket FIRST so the peer sees EOF immediately and AdbConnection's
        // blocking readerJob unwinds without waiting on coroutine cancellation alone.
        guard.closeSession()
        runCatching { connection.close() }
        runCatching { transport.close() }
    }

    internal fun awaitClosedAndReadersExited(timeoutMs: Long = 2_000L): Boolean =
        transport.awaitClosedAndReadersExited(timeoutMs)
}
