package com.drmohammed.antiporn.core.network.dns

import java.util.ArrayDeque

/** One sliding window for every SIM and network id. A network loss never replenishes it. */
internal class CellularRecoveryPolicy {
    private val automatic = ArrayDeque<Long>()
    private var lastConsent: Long? = null
    private var lastManual: Long? = null
    private var lastNetwork: String? = null
    private var round = 0

    @Synchronized
    fun claim(netId: String, now: Long, manual: Boolean, consentApproved: Boolean = false): Int? {
        while (automatic.isNotEmpty() && now - automatic.first >= 300_000L) automatic.removeFirst()
        if (consentApproved) {
            if (lastConsent?.let { now - it < 15_000L } == true) return null
            lastConsent = now
        } else if (manual) {
            if (lastManual?.let { now - it < 15_000L } == true) return null
            lastManual = now
        } else {
            if (automatic.size >= 4) return null
            automatic.addLast(now)
        }
        if (netId != lastNetwork) round = 0
        lastNetwork = netId
        return round++
    }

    @Synchronized
    fun reset() {
        automatic.clear()
        lastConsent = null
        lastManual = null
        lastNetwork = null
        round = 0
    }
}
