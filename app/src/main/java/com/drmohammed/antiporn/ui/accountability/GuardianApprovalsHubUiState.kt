package com.drmohammed.antiporn.ui.accountability

import java.util.Locale

data class GuardianApprovalsHubUiState(
    val allApprovals: List<WardApprovalModel> = emptyList(),
    val allLockRequests: List<GuardianApprovalHubItem.LockUnlockItem> = emptyList(),
    val selectedTypeFilter: ApprovalsHubTypeFilter = ApprovalsHubTypeFilter.ALL,
    val selectedTabIndex: Int = 0,
    val hasAutoSelectedTargetTab: Boolean = false,
    val hasScrolledToTarget: Boolean = false,
    val inFlightApprovalKeys: Set<String> = emptySet(),
    val isLoading: Boolean = true,
    val targetWardId: String? = null,
    val targetPackage: String? = null,
    val targetLockId: String? = null,
    val canonicalTargetWardId: String? = null,
    val availableWards: List<Pair<String, String>> = emptyList(),
    val selectedWardFilterId: String? = null,
    val searchQuery: String = ""
) {
    private fun targetStatusForSelectedTab(): String = when (selectedTabIndex) {
        0 -> GuardianApprovalHubItem.STATUS_BUCKET_PENDING
        1 -> GuardianApprovalHubItem.STATUS_BUCKET_APPROVED
        2 -> GuardianApprovalHubItem.STATUS_BUCKET_REJECTED
        else -> GuardianApprovalHubItem.STATUS_BUCKET_PENDING
    }

    private fun itemsForTypeFilter(): List<GuardianApprovalHubItem> = when (selectedTypeFilter) {
        ApprovalsHubTypeFilter.ALL ->
            allApprovals.map { GuardianApprovalHubItem.AppApprovalItem(it) } + allLockRequests
        ApprovalsHubTypeFilter.APPS ->
            allApprovals.map { GuardianApprovalHubItem.AppApprovalItem(it) }
        ApprovalsHubTypeFilter.LOCKS -> allLockRequests
    }

    fun filteredItemsForSelectedTab(): List<GuardianApprovalHubItem> {
        val targetStatus = targetStatusForSelectedTab()
        val normalizedQuery = searchQuery.trim().lowercase(Locale.ROOT)
        return itemsForTypeFilter()
            .filter { item ->
                (selectedWardFilterId == null || item.wardId == selectedWardFilterId) &&
                    GuardianApprovalHubItem.matchesTabBucket(item.statusBucket, targetStatus) &&
                    (normalizedQuery.isEmpty() || item.searchableText.contains(normalizedQuery))
            }
            .sortedByDescending { it.sortTimestampForTab(selectedTabIndex) }
    }

    fun countForStatus(status: String): Int {
        val normalizedQuery = searchQuery.trim().lowercase(Locale.ROOT)
        return itemsForTypeFilter().count { item ->
            (selectedWardFilterId == null || item.wardId == selectedWardFilterId) &&
                GuardianApprovalHubItem.matchesTabBucket(item.statusBucket, status) &&
                (normalizedQuery.isEmpty() || item.searchableText.contains(normalizedQuery))
        }
    }

    fun pendingCountForWard(wardId: String?): Int {
        val normalizedQuery = searchQuery.trim().lowercase(Locale.ROOT)
        return itemsForTypeFilter().count { item ->
            (wardId == null || item.wardId == wardId) &&
                item.statusBucket.equals(GuardianApprovalHubItem.STATUS_BUCKET_PENDING, ignoreCase = true) &&
                (normalizedQuery.isEmpty() || item.searchableText.contains(normalizedQuery))
        }
    }

    fun hasActiveFilters(): Boolean =
        selectedTypeFilter != ApprovalsHubTypeFilter.ALL ||
            selectedWardFilterId != null ||
            searchQuery.isNotBlank()
}

sealed class ApprovalsHubEvent {
    data class ShowToastRes(val resId: Int) : ApprovalsHubEvent()
}
