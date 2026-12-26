package com.drmohammed.antiporn.ui.control.curfew

/**
 * Per-app selection state presented inside the curfew/fortress app picker.
 * Pure UI mapping layer: persisted storage continues to use the existing
 * `(isRunAllowed, isNetAllowed)` flags without altering semantics.
 */
enum class CurfewAppSelectionState {
    BLOCKED,
    OPEN_NO_NET,
    OPEN_WITH_NET;

    companion object {
        fun fromFlags(
            isRunAllowed: Boolean,
            isNetAllowed: Boolean,
            allowNetSelection: Boolean
        ): CurfewAppSelectionState = when {
            !isRunAllowed -> BLOCKED
            allowNetSelection && isNetAllowed -> OPEN_WITH_NET
            else -> OPEN_NO_NET
        }

        fun toFlags(state: CurfewAppSelectionState): Pair<Boolean, Boolean> = when (state) {
            BLOCKED -> false to false
            OPEN_NO_NET -> true to false
            OPEN_WITH_NET -> true to true
        }
    }
}

/**
 * Aggregated counts of apps in each selection state for the picker summary header.
 */
data class CurfewSelectionCounts(
    val openWithNet: Int,
    val openNoNet: Int,
    val blocked: Int
) {
    companion object {
        fun fromItems(
            items: List<CurfewAppPickerBottomSheet.CurfewAppItem>,
            allowNetSelection: Boolean,
            isBlockMode: Boolean,
            hiddenSelectedRunPackages: Set<String> = emptySet(),
            hiddenSelectedNetPackages: Set<String> = emptySet()
        ): CurfewSelectionCounts {
            val visiblePkgs = items.mapTo(HashSet()) { it.packageName }
            val extraHiddenRun = hiddenSelectedRunPackages.count { it !in visiblePkgs }
            val extraHiddenNet = if (allowNetSelection) {
                hiddenSelectedNetPackages.count { it in hiddenSelectedRunPackages && it !in visiblePkgs }
            } else {
                0
            }
            if (isBlockMode) {
                val blockedCount = items.count { it.isRunAllowed } + extraHiddenRun
                return CurfewSelectionCounts(
                    openWithNet = 0,
                    openNoNet = items.count { !it.isRunAllowed },
                    blocked = blockedCount
                )
            }
            var withNet = extraHiddenNet
            var noNet = (extraHiddenRun - extraHiddenNet).coerceAtLeast(0)
            var blocked = 0
            items.forEach { item ->
                when (CurfewAppSelectionState.fromFlags(item.isRunAllowed, item.isNetAllowed, allowNetSelection)) {
                    CurfewAppSelectionState.OPEN_WITH_NET -> withNet++
                    CurfewAppSelectionState.OPEN_NO_NET -> noNet++
                    CurfewAppSelectionState.BLOCKED -> blocked++
                }
            }
            return CurfewSelectionCounts(
                openWithNet = withNet,
                openNoNet = noNet,
                blocked = blocked
            )
        }
    }
}
