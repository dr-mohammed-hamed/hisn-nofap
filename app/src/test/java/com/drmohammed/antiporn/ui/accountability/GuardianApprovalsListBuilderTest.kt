package com.drmohammed.antiporn.ui.accountability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class GuardianApprovalsListBuilderTest {

    private val utc = TimeZone.getTimeZone("UTC")

    private fun utcMillis(year: Int, monthZeroBased: Int, day: Int, hour: Int = 12): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(year, monthZeroBased, day, hour, 0, 0)
        }.timeInMillis

    private fun appItem(pkg: String, requestedAt: Long, decidedAt: Long?, status: String): GuardianApprovalHubItem =
        GuardianApprovalHubItem.AppApprovalItem(
            WardApprovalModel(
                packageName = pkg,
                appName = pkg,
                wardId = "ward-1",
                wardName = "Ward 1",
                status = status,
                requestedAt = requestedAt,
                decidedAt = decidedAt
            )
        )

    @Test
    fun buildRows_pendingTab_returnsFlatRowsWithoutHeaders() {
        val now = utcMillis(2026, Calendar.DECEMBER, 30, 10)
        val items = listOf(
            appItem("com.a", requestedAt = now - 1_000L, decidedAt = null, status = "PENDING"),
            appItem("com.b", requestedAt = now - 10 * 86_400_000L, decidedAt = null, status = "PENDING")
        )

        val rows = GuardianApprovalsListBuilder.buildRows(items, tabIndex = 0, nowMs = now, timeZone = utc)

        assertEquals(2, rows.size)
        assertTrue(rows.all { it is GuardianApprovalsRow.RequestRow })
        assertEquals(listOf("app_ward-1_com.a", "app_ward-1_com.b"), rows.map { it.stableId })
    }

    @Test
    fun buildRows_resolvedTab_groupsIntoTodayYesterdayThisWeekAndOlder() {
        val now = utcMillis(2026, Calendar.DECEMBER, 30, 14)
        val today = appItem("com.today", requestedAt = utcMillis(2026, Calendar.DECEMBER, 1), decidedAt = utcMillis(2026, Calendar.DECEMBER, 30, 9), status = "APPROVED")
        val yesterday = appItem("com.yesterday", requestedAt = utcMillis(2026, Calendar.DECEMBER, 1), decidedAt = utcMillis(2026, Calendar.DECEMBER, 29, 23), status = "APPROVED")
        val thisWeek = appItem("com.week", requestedAt = utcMillis(2026, Calendar.DECEMBER, 1), decidedAt = utcMillis(2026, Calendar.DECEMBER, 24, 1), status = "APPROVED")
        val older = appItem("com.older", requestedAt = utcMillis(2026, Calendar.DECEMBER, 1), decidedAt = utcMillis(2026, Calendar.DECEMBER, 20, 12), status = "APPROVED")

        val rows = GuardianApprovalsListBuilder.buildRows(
            items = listOf(today, yesterday, thisWeek, older),
            tabIndex = 1,
            nowMs = now,
            timeZone = utc
        )

        assertEquals(8, rows.size)
        assertEquals(GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.TODAY, 1), rows[0])
        assertEquals("app_ward-1_com.today", rows[1].stableId)
        assertEquals(GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.YESTERDAY, 1), rows[2])
        assertEquals("app_ward-1_com.yesterday", rows[3].stableId)
        assertEquals(GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.THIS_WEEK, 1), rows[4])
        assertEquals("app_ward-1_com.week", rows[5].stableId)
        assertEquals(GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.OLDER, 1), rows[6])
        assertEquals("app_ward-1_com.older", rows[7].stableId)
    }

    @Test
    fun matchesTabBucket_rejectedTabIncludesCancelledLockRequests() {
        assertTrue(
            GuardianApprovalHubItem.matchesTabBucket(
                GuardianApprovalHubItem.STATUS_BUCKET_REJECTED,
                GuardianApprovalHubItem.STATUS_BUCKET_REJECTED
            )
        )
        assertTrue(
            GuardianApprovalHubItem.matchesTabBucket(
                GuardianApprovalHubItem.STATUS_BUCKET_CANCELLED,
                GuardianApprovalHubItem.STATUS_BUCKET_REJECTED
            )
        )
        assertFalse(
            GuardianApprovalHubItem.matchesTabBucket(
                GuardianApprovalHubItem.STATUS_BUCKET_CANCELLED,
                GuardianApprovalHubItem.STATUS_BUCKET_APPROVED
            )
        )
        assertFalse(
            GuardianApprovalHubItem.matchesTabBucket(
                GuardianApprovalHubItem.STATUS_BUCKET_CANCELLED,
                GuardianApprovalHubItem.STATUS_BUCKET_PENDING
            )
        )
    }

    @Test
    fun buildRows_emptyList_returnsEmpty() {
        val now = utcMillis(2026, Calendar.DECEMBER, 30, 14)
        assertTrue(GuardianApprovalsListBuilder.buildRows(emptyList(), tabIndex = 0, nowMs = now, timeZone = utc).isEmpty())
        assertTrue(GuardianApprovalsListBuilder.buildRows(emptyList(), tabIndex = 1, nowMs = now, timeZone = utc).isEmpty())
        assertTrue(GuardianApprovalsListBuilder.buildRows(emptyList(), tabIndex = 2, nowMs = now, timeZone = utc).isEmpty())
    }

    @Test
    fun buildRows_rejectedTab_fallsBackToRequestedAtAndCountsMultiplePerGroup() {
        val now = utcMillis(2026, Calendar.DECEMBER, 30, 14)
        val todayNullDecided = appItem("com.a", requestedAt = utcMillis(2026, Calendar.DECEMBER, 30, 8), decidedAt = null, status = "REJECTED")
        val todayZeroDecided = appItem("com.b", requestedAt = utcMillis(2026, Calendar.DECEMBER, 30, 7), decidedAt = 0L, status = "REJECTED")

        val rows = GuardianApprovalsListBuilder.buildRows(
            items = listOf(todayNullDecided, todayZeroDecided),
            tabIndex = 2,
            nowMs = now,
            timeZone = utc
        )

        assertEquals(3, rows.size)
        assertEquals(GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.TODAY, 2), rows[0])
    }

    @Test
    fun buildRows_exactMidnightBoundaries_classifyCorrectly() {
        val now = utcMillis(2026, Calendar.DECEMBER, 30, 14)
        val startOfToday = utcMillis(2026, Calendar.DECEMBER, 30, 0)
        val startOfYesterday = utcMillis(2026, Calendar.DECEMBER, 29, 0)
        val startOfThisWeek = utcMillis(2026, Calendar.DECEMBER, 24, 0)

        val items = listOf(
            appItem("com.today.start", requestedAt = 0L, decidedAt = startOfToday, status = "APPROVED"),
            appItem("com.yesterday.end", requestedAt = 0L, decidedAt = startOfToday - 1L, status = "APPROVED"),
            appItem("com.yesterday.start", requestedAt = 0L, decidedAt = startOfYesterday, status = "APPROVED"),
            appItem("com.week.end", requestedAt = 0L, decidedAt = startOfYesterday - 1L, status = "APPROVED"),
            appItem("com.week.start", requestedAt = 0L, decidedAt = startOfThisWeek, status = "APPROVED"),
            appItem("com.older.end", requestedAt = 0L, decidedAt = startOfThisWeek - 1L, status = "APPROVED")
        )

        val rows = GuardianApprovalsListBuilder.buildRows(items, tabIndex = 1, nowMs = now, timeZone = utc)

        val headers = rows.filterIsInstance<GuardianApprovalsRow.SectionHeader>()
        assertEquals(
            listOf(
                GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.TODAY, 1),
                GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.YESTERDAY, 2),
                GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.THIS_WEEK, 2),
                GuardianApprovalsRow.SectionHeader(ApprovalsDateGroup.OLDER, 1)
            ),
            headers
        )
    }
}
