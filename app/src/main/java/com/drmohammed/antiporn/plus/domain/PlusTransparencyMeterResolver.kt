package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusMeterBaseline
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import com.drmohammed.antiporn.plus.model.PlusTransparencyMeter

enum class PlusMeterTone {
    GOLD_DEFAULT,
    AMBER_PENDING,
    GREEN_APPROVED
}

data class PlusMeterUiState(
    val visible: Boolean,
    val tone: PlusMeterTone,
    val displayPercent: Int,
    val serverSupportersCount: Int,
    val displaySupportersCount: Int,
    val userIncludedPending: Boolean,
    val userIncludedApproved: Boolean,
    val monthLabel: String,
    val note: String,
    val showNumericProgress: Boolean = true
)

/**
 * Resolves the interactive Server Transparency Meter display state so users see
 * instant feedback when pending or approved without double-counting once the admin
 * updates the server meter count.
 */
object PlusTransparencyMeterResolver {
    const val PENDING_BOOST_PERCENT = 2
    const val PENDING_MIN_PERCENT = 3
    const val APPROVED_MIN_PERCENT = 3
    const val MIN_PUBLIC_SUPPORTERS_FOR_BAR = 10
    const val MIN_PUBLIC_PERCENT_FOR_BAR = 15

    fun resolve(
        meter: PlusTransparencyMeter,
        entitlement: PlusEntitlementState,
        latestRequest: PlusPendingRequestSummary?,
        baseline: PlusMeterBaseline,
        isArabic: Boolean = true
    ): PlusMeterUiState {
        val monthLabel = if (isArabic) meter.monthLabelAr else meter.monthLabelEn
        val note = if (isArabic) meter.noteAr else meter.noteEn
        val baseCount = meter.activeSupportersCount.coerceAtLeast(0)
        val basePercent = meter.coveragePercent.coerceIn(0, 100)

        if (!meter.enabled) {
            return PlusMeterUiState(
                visible = false,
                tone = PlusMeterTone.GOLD_DEFAULT,
                displayPercent = basePercent,
                serverSupportersCount = baseCount,
                displaySupportersCount = baseCount,
                userIncludedPending = false,
                userIncludedApproved = false,
                monthLabel = monthLabel,
                note = note
            )
        }

        val isActive = entitlement is PlusEntitlementState.Active
        val isPending = !isActive && latestRequest?.status.equals("PENDING", ignoreCase = true)
        val showNumericProgress = isPending || isActive ||
            baseCount >= MIN_PUBLIC_SUPPORTERS_FOR_BAR ||
            basePercent >= MIN_PUBLIC_PERCENT_FOR_BAR

        return when {
            isPending -> PlusMeterUiState(
                visible = true,
                tone = PlusMeterTone.AMBER_PENDING,
                displayPercent = (basePercent + PENDING_BOOST_PERCENT).coerceIn(PENDING_MIN_PERCENT, 100),
                serverSupportersCount = baseCount,
                displaySupportersCount = baseCount + 1,
                userIncludedPending = true,
                userIncludedApproved = false,
                monthLabel = monthLabel,
                note = note,
                showNumericProgress = true
            )
            isActive -> {
                val (displayCount, displayPercent) = if (baseline.supportersCountAtSubmit >= 0) {
                    if (baseCount > baseline.supportersCountAtSubmit) {
                        baseCount to basePercent.coerceAtLeast(APPROVED_MIN_PERCENT)
                    } else {
                        (baseCount + 1) to (basePercent + PENDING_BOOST_PERCENT).coerceIn(APPROVED_MIN_PERCENT, 100)
                    }
                } else {
                    maxOf(baseCount, 1) to basePercent.coerceAtLeast(APPROVED_MIN_PERCENT)
                }
                PlusMeterUiState(
                    visible = true,
                    tone = PlusMeterTone.GREEN_APPROVED,
                    displayPercent = displayPercent,
                    serverSupportersCount = baseCount,
                    displaySupportersCount = displayCount,
                    userIncludedPending = false,
                    userIncludedApproved = true,
                    monthLabel = monthLabel,
                    note = note,
                    showNumericProgress = true
                )
            }
            else -> PlusMeterUiState(
                visible = true,
                tone = PlusMeterTone.GOLD_DEFAULT,
                displayPercent = basePercent,
                serverSupportersCount = baseCount,
                displaySupportersCount = baseCount,
                userIncludedPending = false,
                userIncludedApproved = false,
                monthLabel = monthLabel,
                note = note,
                showNumericProgress = showNumericProgress
            )
        }
    }
}
