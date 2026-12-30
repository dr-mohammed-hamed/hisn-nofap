package com.drmohammed.antiporn.core.network.dns

import android.net.Network
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CancellationException

/**
 * A network-bound resolver can block beyond socket timeouts. Keep all read-only work
 * off the evaluation thread, with no unbounded queue or late policy callbacks.
 */
internal object WifiDotDiagnostics {
    private val workers = ThreadPoolExecutor(
        0, 5, 15L, TimeUnit.SECONDS, SynchronousQueue(),
        java.util.concurrent.ThreadFactory { task ->
            Thread(task, "WifiDoTProbe").apply { isDaemon = true }
        }
    )

    fun probe(
        network: Network,
        primary: String,
        families: LinkIpFamilies,
        cellularRound: Int? = null
    ): Map<String, DnsResilienceProbeClient.DotProbeResult> {
        if (cellularRound != null) return probeCellular(network, primary, families, cellularRound)
        val hosts = (listOf(primary) + DnsResilienceProbeClient.ALTERNATE_FAMILY_PRESETS).distinct()
        val override = DnsResilienceManager.dotProbeOverride
        val detailedOverride = DnsResilienceManager.dotProbeDetailedOverride
        val tasks = hosts.map { host ->
            Callable {
                detailedOverride?.invoke(network, host, false)
                    ?: DnsResilienceProbeClient.probeDotHostDetailed(network, host, families, dotProbeOverride = override)
            }
        }
        val results = try {
            workers.invokeAll(tasks, 8L, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
            return emptyMap()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Wi-Fi diagnostic interrupted", e)
        }
        return buildMap {
            results.forEachIndexed { index, future ->
                if (!future.isCancelled) {
                    try {
                        put(hosts[index], future.get())
                    } catch (e: ExecutionException) {
                        val cause = e.cause
                        if (cause is CancellationException) throw cause
                        // A missing result is inconclusive. Never treat it as a working candidate.
                    }
                }
            }
        }
    }

    /** Sequential cellular probes share a wall-clock deadline including blocking host lookups. */
    private fun probeCellular(
        network: Network,
        primary: String,
        families: LinkIpFamilies,
        round: Int
    ): Map<String, DnsResilienceProbeClient.DotProbeResult> {
        val alternatives = DnsResilienceProbeClient.ALTERNATE_FAMILY_PRESETS.filterNot { it.equals(primary, true) }
        val hosts = mutableListOf(primary)
        if (DnsResilienceProbeClient.ALTERNATE_FAMILY_PRESETS.any { it.equals(primary, true) }) {
            repeat(minOf(2, alternatives.size)) {
                hosts += alternatives[((round % alternatives.size) * 2 + it) % alternatives.size]
            }
        }
        val override = DnsResilienceManager.dotProbeOverride
        val detailedOverride = DnsResilienceManager.dotProbeDetailedOverride
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val checked = mutableMapOf<String, DnsResilienceProbeClient.DotProbeResult>()
        for (host in hosts) {
            if (deadline <= System.nanoTime()) break
            val task = try {
                workers.submit(Callable {
                    detailedOverride?.invoke(network, host, false)
                        ?: DnsResilienceProbeClient.probeDotHostDetailed(network, host, families, dotProbeOverride = override)
                })
            } catch (_: RejectedExecutionException) {
                break
            }
            try {
                val result = task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                checked[host] = result
                if (result.reachable && (host != primary || result.systemDnsResolved)) break
            } catch (_: TimeoutException) {
                break
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is CancellationException) throw cause
                if (host == primary) break
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Cellular diagnostic interrupted", e)
            } finally {
                task.cancel(true)
            }
        }
        return checked
    }
}
