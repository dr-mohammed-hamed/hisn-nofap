package com.drmohammed.antiporn.ui.accountability

import java.util.Calendar
import java.util.TimeZone

enum class ApprovalsDateGroup {
    TODAY,
    YESTERDAY,
    THIS_WEEK,
    OLDER
}

sealed interface GuardianApprovalsRow {
    val stableId: String

    data class SectionHeader(
        val group: ApprovalsDateGroup,
        val count: Int
    ) : GuardianApprovalsRow {
        override val stableId: String = "header_${group.name}"
    }

    data class RequestRow(
        val item: GuardianApprovalHubItem
    ) : GuardianApprovalsRow {
        override val stableId: String = item.stableKey
    }
}

object GuardianApprovalsListBuilder {

    fun buildRows(
        items: List<GuardianApprovalHubItem>,
        tabIndex: Int,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): List<GuardianApprovalsRow> {
        if (items.isEmpty()) return emptyList()
        if (tabIndex == 0) {
            return items.map { GuardianApprovalsRow.RequestRow(it) }
        }

        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val startOfToday = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val startOfYesterday = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, -5)
        val startOfThisWeek = cal.timeInMillis

        val grouped = linkedMapOf<ApprovalsDateGroup, MutableList<GuardianApprovalHubItem>>(
            ApprovalsDateGroup.TODAY to mutableListOf(),
            ApprovalsDateGroup.YESTERDAY to mutableListOf(),
            ApprovalsDateGroup.THIS_WEEK to mutableListOf(),
            ApprovalsDateGroup.OLDER to mutableListOf()
        )

        for (item in items) {
            val timestamp = item.sortTimestampForTab(tabIndex)
            val bucket = when {
                timestamp >= startOfToday -> ApprovalsDateGroup.TODAY
                timestamp >= startOfYesterday -> ApprovalsDateGroup.YESTERDAY
                timestamp >= startOfThisWeek -> ApprovalsDateGroup.THIS_WEEK
                else -> ApprovalsDateGroup.OLDER
            }
            grouped[bucket]?.add(item)
        }

        val rows = ArrayList<GuardianApprovalsRow>(items.size + ApprovalsDateGroup.entries.size)
        for ((group, groupItems) in grouped) {
            if (groupItems.isEmpty()) continue
            rows.add(GuardianApprovalsRow.SectionHeader(group = group, count = groupItems.size))
            for (item in groupItems) {
                rows.add(GuardianApprovalsRow.RequestRow(item))
            }
        }
        return rows
    }
}
