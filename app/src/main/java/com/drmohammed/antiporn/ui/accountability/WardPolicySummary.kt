package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.core.model.DevicePolicyBundle

enum class WardConnectionStatus {
    LOADING,
    ONLINE_RECENTLY,
    OFFLINE_DAYS,
    BREAKOUT_PENDING,
    ACTIVE_DEFAULT,
    UNAVAILABLE
}

data class WardPolicySummary(
    val status: WardConnectionStatus = WardConnectionStatus.LOADING,
    val offlineDays: Int = 0,
    val lastHeartbeat: Long = 0L,
    val breakoutStatus: String? = null,
    val fetchedAtMs: Long = 0L
) {
    companion object {
        private const val ONE_DAY_MS = 24L * 3600L * 1000L

        fun fromPolicy(policy: DevicePolicyBundle?, nowMs: Long): WardPolicySummary {
            if (policy == null) {
                return WardPolicySummary(
                    status = WardConnectionStatus.UNAVAILABLE,
                    fetchedAtMs = nowMs
                )
            }
            if (policy.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_PENDING) {
                return WardPolicySummary(
                    status = WardConnectionStatus.BREAKOUT_PENDING,
                    lastHeartbeat = policy.lastHeartbeat,
                    breakoutStatus = policy.breakoutStatus,
                    fetchedAtMs = nowMs
                )
            }
            if (policy.lastHeartbeat > 0L) {
                val diff = (nowMs - policy.lastHeartbeat).coerceAtLeast(0L)
                return if (diff < ONE_DAY_MS) {
                    WardPolicySummary(
                        status = WardConnectionStatus.ONLINE_RECENTLY,
                        lastHeartbeat = policy.lastHeartbeat,
                        breakoutStatus = policy.breakoutStatus,
                        fetchedAtMs = nowMs
                    )
                } else {
                    val days = (diff / ONE_DAY_MS).toInt().coerceAtLeast(1)
                    WardPolicySummary(
                        status = WardConnectionStatus.OFFLINE_DAYS,
                        offlineDays = days,
                        lastHeartbeat = policy.lastHeartbeat,
                        breakoutStatus = policy.breakoutStatus,
                        fetchedAtMs = nowMs
                    )
                }
            }
            return WardPolicySummary(
                status = WardConnectionStatus.ACTIVE_DEFAULT,
                lastHeartbeat = policy.lastHeartbeat,
                breakoutStatus = policy.breakoutStatus,
                fetchedAtMs = nowMs
            )
        }
    }
}
